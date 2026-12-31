package com.jini.voice

import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * v3.6.11-mic-lifecycle: 마이크 소유권·입력 0 복구 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 * 실사고(2026-12-31 14:20:28 ~ 14:21:05): 대화 종료 직후 KWS 호출 대기에 돌아가는데
 * 약 35초 동안 PCM 피크가 0 이었다 (자동 재연결 3회: 기존 대기 3초 → 10초 → 15초 + 재개방 300ms).
 *
 * 원인 후보를 코드에서 확인한 결과:
 *  1) SherpaKwsWakeEngine 의 워커 finally 가 공유 필드 `record` 를 다시 읽어 stop/release 했다.
 *     이전 세대 워커의 finally 가 늦게 돌면 새 세대가 막 연 AudioRecord 를 대신 stop/release 해 버린다
 *     (세대 분리 없음 · 이전 세대 객체 재사용).
 *  2) stop() 이 join(800ms) 뒤 반환하면 새 start() 가 곧바로 새 AudioRecord 를 열어, 이전 세대의
 *     AudioRecord.stop/release 완료 전에 다음 경로가 마이크를 얻는 경쟁 상태가 생긴다.
 *  3) Whisper 녹음은 원음이 메모리에 다 모인 뒤에도 네트워크 업로드가 끝날 때까지 AudioRecord 를
 *     release 하지 않고 들고 있었다 (업로드 최대 12초).
 *  4) 1.14 캡처 복귀 경로가 stop → 400ms → startRecording → 곧바로 스레드 종료(finally stop/release)로
 *     중복 startRecording 을 했다.
 *  5) 입력 0 재연결 대기가 3/10/15초라 대화 종료 직후 첫 복구가 늦었다.
 *
 * 이 파일은 위 문제를 다루는 "순수 정책"만 담는다 (Android API 호출 없음).
 *  - [MicOwner] · [MicOwnership] : 한 시점에 마이크 소유자는 최대 1명. 소유자·세대(generation)가 맞는
 *    release 만 유효하다(이전 세대의 늦은 release 가 새 세대를 풀지 못한다). stop 완료 표시(markStopped)와
 *    release 완료 표시(release)를 분리해, 다음 소유자는 release 가 끝난 뒤에만 들어온다.
 *  - [MicRecoveryPolicy] · [MicInputHealth] : PCM 피크 0(완전 무음)과 조용한 환경(피크>0)을 구분한다.
 *    ERROR_DEAD_OBJECT(-6)는 즉시 객체 재생성, 시스템 무음(isClientSilenced)은 재생성하지 않고 회복만 감시.
 *    대화 종료 직후 KWS 복귀에 한해 초기 재연결 대기를 1초 → 2초 → 4초로 단축하고 그 뒤에는 기존
 *    장기 정책(3초 → 10초 → 15초 … · 최대 5회)을 그대로 쓴다.
 */
enum class MicOwner(val label: String) {
    KWS("호출어 대기"),
    WHISPER("Whisper 녹음"),
    BARGE_IN("바지인 감시"),
    SPEECH_RECOGNIZER("구글 음성인식"),
    OFFLINE_CAPTURE("오프라인 캡처")
}

/**
 * 마이크 소유권 상태 기계 (스레드 안전).
 *
 * 사용 규칙:
 *  - 작업 스레드: [acquire] (필요하면 다른 소유자의 release 를 기다린다) → AudioRecord 생성/startRecording
 *  - 작업 스레드 종료: AudioRecord.stop() → [markStopped] → AudioRecord.release() → [release]
 *  - 메인 스레드: [tryAcquire] 만 쓴다 (절대 대기하지 않는다) · 정지/해제 때 [forceRelease]
 *  - [activeCount] 는 항상 0 또는 1 이다 (동시 점유 0건). [maxActiveCount] 로 최대 동시 점유를 확인한다.
 */
class MicOwnership(startGeneration: Long = 0L) {

    data class Lease(val owner: MicOwner, val generation: Long, val acquiredAtMs: Long)

    private val lock = ReentrantLock()
    private val freed = lock.newCondition()

    private var lease: Lease? = null
    private var stoppedFor: Long = -1L
    private var generation = startGeneration
    private var maxActive = 0
    private var denied = 0
    private var staleReleases = 0
    private var lastDeniedOwner: MicOwner? = null
    private val events = ArrayDeque<String>()

    /** 지금 마이크를 쥔 소유자 (없으면 null) */
    fun current(): Lease? = lock.withLock { lease }

    fun isHeldBy(owner: MicOwner, generation: Long): Boolean = lock.withLock {
        val l = lease
        l != null && l.owner == owner && l.generation == generation
    }

    /** 현재 활성 녹음 소유자 수 (0 또는 1) */
    fun activeCount(): Int = lock.withLock { if (lease == null) 0 else 1 }

    /** 이 게이트에서 한 번이라도 동시에 쥔 최대 소유자 수 (정상이면 1) */
    fun maxActiveCount(): Int = lock.withLock { maxActive }

    /** 즉시 확보 — 다른 소유자가 쥐고 있으면 null (기록만 남기고 대기하지 않는다 · 메인 스레드용) */
    fun tryAcquire(owner: MicOwner, nowMs: Long): Lease? = lock.withLock {
        val held = lease
        if (held != null) {
            denied++
            lastDeniedOwner = owner
            addEvent(nowMs, "거부 " + owner.label + " ← " + held.owner.label + "#" + held.generation)
            return null
        }
        issue(owner, nowMs)
    }

    /**
     * 다른 소유자의 release 가 끝날 때까지 이 스레드에서만 기다린다 (작업 스레드 전용 · 메인 스레드 금지).
     * timeoutMs 안에 못 얻으면 null.
     */
    fun acquire(owner: MicOwner, nowMs: Long, timeoutMs: Long): Lease? {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(0L) * 1_000_000L
        lock.lock()
        try {
            while (lease != null) {
                val left = deadline - System.nanoTime()
                if (left <= 0L) {
                    denied++
                    lastDeniedOwner = owner
                    addEvent(nowMs, "대기초과 " + owner.label + " ← " + lease!!.owner.label + "#" + lease!!.generation)
                    return null
                }
                try {
                    freed.awaitNanos(Math.min(left, 50_000_000L))
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            return issue(owner, nowMs)
        } finally {
            lock.unlock()
        }
    }

    private fun issue(owner: MicOwner, nowMs: Long): Lease {
        generation++
        val l = Lease(owner, generation, nowMs)
        lease = l
        stoppedFor = -1L
        if (1 > maxActive) maxActive = 1
        addEvent(nowMs, "획득 " + owner.label + "#" + l.generation)
        return l
    }

    /** AudioRecord.stop() 이 끝났다 — 아직 release 전이므로 소유권은 유지된다 */
    fun markStopped(owner: MicOwner, generation: Long): Boolean = lock.withLock {
        val l = lease
        if (l == null || l.owner != owner || l.generation != generation) {
            staleReleases++
            return false
        }
        stoppedFor = generation
        true
    }

    /** AudioRecord.release() 가 끝났다 — 소유자·세대가 일치할 때만 소유권을 놓는다 (이전 세대의 늦은 release 무시) */
    fun release(owner: MicOwner, generation: Long): Boolean {
        lock.lock()
        try {
            val l = lease
            if (l == null || l.owner != owner || l.generation != generation) {
                staleReleases++
                addEvent(0L, "무시된 해제 " + owner.label + "#" + generation)
                return false
            }
            lease = null
            stoppedFor = -1L
            addEvent(0L, "해제 " + owner.label + "#" + generation)
            freed.signalAll()
            return true
        } finally {
            lock.unlock()
        }
    }

    /** 정지·일시중지·서비스 종료처럼 강제로 회수할 때 (owner 를 주면 그 소유자일 때만) */
    fun forceRelease(owner: MicOwner? = null): Lease? {
        lock.lock()
        try {
            val l = lease ?: return null
            if (owner != null && l.owner != owner) return null
            lease = null
            stoppedFor = -1L
            addEvent(0L, "강제해제 " + l.owner.label + "#" + l.generation)
            freed.signalAll()
            return l
        } finally {
            lock.unlock()
        }
    }

    fun deniedCount(): Int = lock.withLock { denied }

    fun staleReleaseCount(): Int = lock.withLock { staleReleases }

    fun lastDeniedOwner(): MicOwner? = lock.withLock { lastDeniedOwner }

    /** 진단 로그용 한 줄 — 소유자·세대·활성 수·최대 동시·거부·늦은 해제 (토큰·원음 없음) */
    fun snapshot(): String = lock.withLock {
        val l = lease
        val who = if (l == null) "없음" else l.owner.label + "·세대=" + l.generation + if (stoppedFor == l.generation) "·stop완료" else ""
        "소유=" + who + " · 활성녹음=" + (if (l == null) 0 else 1) + " · 최대동시=" + maxActive +
            " · 거부=" + denied + " · 늦은해제=" + staleReleases
    }

    /** 최근 사건 기록 (오래된 것부터 · 최대 256줄) */
    fun history(): List<String> = lock.withLock { ArrayList(events) }

    private fun addEvent(nowMs: Long, text: String) {
        val t = if (nowMs > 0L) String.format(Locale.US, "%.1fs ", nowMs / 1000.0) else ""
        events.addLast(t + text)
        while (events.size > 256) events.removeFirst()
    }
}

enum class MicRecoveryAction { NONE, WAIT, RECREATE_NOW, MONITOR_SILENCED, GIVE_UP }

/** v3.6.11 마이크 입력 0 복구 정책 상수 · 순수 함수 */
object MicRecoveryPolicy {
    // 기존 장기 재시도 정책 (v1.5 부터 · 그대로 유지)
    const val ZERO_MIC_WAIT_FIRST_MS = 3000L
    const val ZERO_MIC_WAIT_SECOND_MS = 10000L
    const val ZERO_MIC_WAIT_MAX_MS = 15000L
    const val ZERO_MIC_MAX_ATTEMPTS = 5
    const val MIC_REOPEN_PAUSE_MS = 300L

    // v3.6.11: 대화 종료 직후 KWS 복귀 실패에 한한 초기 재시도 간격 (1차 1초 → 2차 2초 → 3차 4초)
    const val AFTER_CONVERSATION_RETRY_1_MS = 1000L
    const val AFTER_CONVERSATION_RETRY_2_MS = 2000L
    const val AFTER_CONVERSATION_RETRY_3_MS = 4000L
    const val AFTER_CONVERSATION_RETRY_COUNT = 3
    /** 입력 0 진단 로그 최소 간격 */
    const val ZERO_DIAG_LOG_MS = 1000L
    /** 시스템 무음 감시 로그 최소 간격 */
    const val SILENCED_MONITOR_LOG_MS = 5000L

    /** AudioRecord.ERROR_DEAD_OBJECT (API 24+) */
    const val ERROR_DEAD_OBJECT = -6
    /** AudioRecord.RECORDSTATE_RECORDING */
    const val RECORDSTATE_RECORDING = 3
    /** AudioRecord.RECORDSTATE_STOPPED */
    const val RECORDSTATE_STOPPED = 1

    fun isDeadObject(readResult: Int): Boolean = readResult == ERROR_DEAD_OBJECT

    /** PCM 피크가 정확히 0 — 조용한 방의 바닥 잡음(피크>0)과 구분한다 */
    fun isCompleteZero(framePeak: Int): Boolean = framePeak <= 0

    /**
     * zero 입력이 [attemptIndex]번(0부터) 지속된 뒤 다음 재연결까지 기다릴 시간(ms).
     *  - afterConversation=true: 1차 1000 → 2차 2000 → 3차 4000 → 이후 기존 장기 정책(3초 → 10초 → 15초 …)
     *  - afterConversation=false: 기존 그대로 3초 → 10초 → 15초 …
     */
    fun waitFor(attemptIndex: Int, afterConversation: Boolean): Long {
        val idx = attemptIndex.coerceAtLeast(0)
        if (afterConversation && idx < AFTER_CONVERSATION_RETRY_COUNT) {
            return when (idx) {
                0 -> AFTER_CONVERSATION_RETRY_1_MS
                1 -> AFTER_CONVERSATION_RETRY_2_MS
                else -> AFTER_CONVERSATION_RETRY_3_MS
            }
        }
        val longIndex = if (afterConversation) idx - AFTER_CONVERSATION_RETRY_COUNT else idx
        return when (longIndex) {
            0 -> ZERO_MIC_WAIT_FIRST_MS
            1 -> ZERO_MIC_WAIT_SECOND_MS
            else -> ZERO_MIC_WAIT_MAX_MS
        }
    }

    /** 진단 로그용 한 줄 (토큰·원음 없음) — 소유자·세대·활성 수·연속 0 시간·상태·무음 */
    fun diagLine(
        owner: MicOwner,
        generation: Long,
        activeCount: Int,
        zeroMs: Long,
        peak: Int,
        recordingState: Int,
        silenced: Boolean,
        routed: String,
        attempts: Int,
        afterConversation: Boolean
    ): String {
        val state = when (recordingState) {
            RECORDSTATE_RECORDING -> "RECORDING"
            RECORDSTATE_STOPPED -> "STOPPED"
            0 -> "UNINITIALIZED"
            else -> "STATE(" + recordingState + ")"
        }
        return "마이크 진단 · 소유자=" + owner.label + " · 세대=" + generation + " · 활성녹음=" + activeCount +
            " · PCM피크=" + peak + " · 연속0=" + zeroMs + "ms · 상태=" + state + " · 시스템무음=" + silenced +
            " · 입력장치=" + routed + " · 재연결시도=" + attempts + "/" + ZERO_MIC_MAX_ATTEMPTS +
            " · 대화직후=" + afterConversation
    }
}

/**
 * 호출어 대기 중 마이크 입력 상태 추적기 (순수 Kotlin · 단위시험 가능).
 *
 *  - framePeak > 0 (조용한 환경의 바닥 잡음 포함) → 정상. 재연결 카운터를 되돌린다.
 *  - framePeak == 0 (PCM 완전 0) → [zeroSinceMs] 부터 연속 0 시간을 잰다.
 *      · 시스템 무음(isClientSilenced) → MONITOR_SILENCED: 객체를 다시 만들지 않고 회복만 지켜본다 (무한 재생성 금지)
 *      · ERROR_DEAD_OBJECT → [onReadError] 가 즉시 RECREATE_NOW
 *      · 그 밖에는 [afterConversation] 에 따라 기다릴 시간이 지나면 RECREATE_NOW, 최대 횟수를 넘으면 GIVE_UP
 */
class MicInputHealth(private val maxAttempts: Int = MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS) {
    companion object {
        /** 녹음 상태가 RECORDING 이 아닐 때 재생성까지 기다리는 최소 시간 (ms) */
        const val STOPPED_STATE_GRACE_MS = 300L
    }

    /** 연속 PCM 0 이 시작된 시각 (ms) — 0 이 아니면 완전 무음 진행 중 */
    var zeroSinceMs: Long = -1L
        private set
    /** 지금까지 자동 재연결 시도 횟수 */
    var attempts: Int = 0
        private set
    var gaveUp: Boolean = false
        private set
    var silencedSinceMs: Long = -1L
        private set
    var deadObjectRecreates: Int = 0
        private set
    var silencedMonitorFrames: Int = 0
        private set
    var recreates: Int = 0
        private set
    var lastZeroMs: Long = 0L
        private set
    var lastWaitMs: Long = 0L
        private set

    /** 호출 인식 성공 · 대화 시작 등 — 다음 0 구간을 새로 잰다 */
    fun reset() {
        zeroSinceMs = -1L
        attempts = 0
        gaveUp = false
        silencedSinceMs = -1L
        lastWaitMs = 0L
    }

    /** 새 AudioRecord 로 다시 시작한 직후 — 0 구간을 이 시점부터 새로 잰다 */
    fun onRecreated(nowMs: Long) {
        recreates++
        zeroSinceMs = nowMs
        lastZeroMs = 0L
    }

    /** AudioRecord.read() 반환값 — ERROR_DEAD_OBJECT 면 즉시 객체 재생성 (재시도 횟수는 예산에 포함) */
    fun onReadError(readResult: Int): MicRecoveryAction {
        if (!MicRecoveryPolicy.isDeadObject(readResult)) return MicRecoveryAction.NONE
        if (attempts >= maxAttempts) {
            gaveUp = true
            return MicRecoveryAction.GIVE_UP
        }
        attempts++
        deadObjectRecreates++
        return MicRecoveryAction.RECREATE_NOW
    }

    /** 한 프레임의 입력 상태를 먹이고 다음 동작을 돌려준다 */
    fun onFrame(
        nowMs: Long,
        framePeak: Int,
        silenced: Boolean,
        recordingState: Int,
        afterConversation: Boolean
    ): MicRecoveryAction {
        // 1) 소리(또는 조용한 방의 바닥 잡음)가 들어온다 — 완전 0 이 아니다
        if (!MicRecoveryPolicy.isCompleteZero(framePeak)) {
            zeroSinceMs = -1L
            silencedSinceMs = -1L
            gaveUp = false
            attempts = 0
            deadObjectRecreates = 0
            lastZeroMs = 0L
            return MicRecoveryAction.NONE
        }
        // 2) PCM 완전 0 — 연속 0 시간을 잰다
        if (zeroSinceMs < 0L) zeroSinceMs = nowMs
        val zeroFor = nowMs - zeroSinceMs
        lastZeroMs = zeroFor
        // 3) 시스템이 명시적으로 무음 처리(isClientSilenced) — 객체를 다시 만들지 않는다 (무한 재생성 금지)
        if (silenced) {
            if (silencedSinceMs < 0L) silencedSinceMs = nowMs
            silencedMonitorFrames++
            return MicRecoveryAction.MONITOR_SILENCED
        }
        silencedSinceMs = -1L
        // 4) 녹음 상태가 RECORDING 이 아니면 짧게(300ms) 확인 뒤 재생성 대상 (한 프레임마다 연속 재생성하지 않는다)
        val waitMs = if (recordingState != MicRecoveryPolicy.RECORDSTATE_RECORDING) STOPPED_STATE_GRACE_MS
        else MicRecoveryPolicy.waitFor(attempts, afterConversation)
        lastWaitMs = waitMs
        if (zeroFor < waitMs) return MicRecoveryAction.WAIT
        if (attempts >= maxAttempts) {
            gaveUp = true
            return MicRecoveryAction.GIVE_UP
        }
        attempts++
        return MicRecoveryAction.RECREATE_NOW
    }
}
