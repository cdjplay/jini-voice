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
 *
 * v3.6.12 (2026-12-31 GPT 교차검증 P1 5건 + P2 최소 수정):
 *  - [MicOpenFlow] (P1-1): 소유권 획득 즉시 세대에 저장하고, 생성자 예외·생성 실패·시작 실패·취소 어느 경로에서도
 *    정확히 한 번 반납한다.
 *  - [MicInputHealth] (P1-3): 정상 입력이 HEALTHY_RESET_MS(10초) 연속으로 이어졌을 때만 장애 카운터를 초기화하고,
 *    시간창(RECREATE_WINDOW_MS = 10분 · RECREATE_WINDOW_MAX = 10회) 안의 전체 재생성 상한을 둔다.
 *    [MicRecreateBudget] 을 VoiceService 가 하나 만들어 엔진 재시작(서비스 자동 재시작)을 넘어 공유한다.
 *  - [NativeModelGate] (P1-4): 작업 스레드가 살아 있는 동안에는 네이티브 모델을 해제하지 않는다 — 마지막 스레드가
 *    종료할 때, 또는 스레드가 없을 때만 해제한다(메인 스레드 join 없음).
 *  - [MicOwnership] attachRecord/detachRecord (P2-3 · P2-6): 실제 녹음 객체 수명주기를 게이트 규약과 따로 추적한다.
 *  - [AcceptGenerationGate] (P2-5): 700ms 호출 수락 대기 만료 뒤 늦게 실행되는 수락 요청을 세대 번호로 무효화한다.
 *  - [MicRecoveryPolicy.silencedStateLabel] (P2-2) · shouldClearAfterConversation (P2-1).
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

    // ── v3.6.12: 실제 녹음 객체(AudioRecord) 수명주기 추적 (P2-3 자기 녹음 확인 · P2-6 실제 객체 수 추적) ──
    private val attached = ArrayList<Any>()
    private var maxAttached = 0
    private var attachWithoutLease = 0

    /**
     * v3.6.12: 실제로 열린 녹음 객체를 등록한다 (소유권 획득 뒤 · 객체 생성 직후).
     * [maxAttachedCount] 로 게이트 규약과 별개로 "실제 객체가 동시에 몇 개 살아 있었는지"를 확인한다.
     * 소유권 없이 등록하면 [attachWithoutLeaseCount] 가 올라간다 (규약 위반 진단).
     */
    fun attachRecord(tag: Any?): Boolean {
        if (tag == null) return false
        lock.lock()
        try {
            if (lease == null) attachWithoutLease++
            for (i in 0 until attached.size) if (attached[i] === tag) return true
            attached.add(tag)
            if (attached.size > maxAttached) maxAttached = attached.size
            return true
        } finally {
            lock.unlock()
        }
    }

    /** v3.6.12: stop/release 완료 뒤 녹음 객체 등록을 푼다 */
    fun detachRecord(tag: Any?) {
        if (tag == null) return
        lock.lock()
        try {
            for (i in attached.size - 1 downTo 0) {
                if (attached[i] === tag) {
                    attached.removeAt(i)
                    break
                }
            }
        } finally {
            lock.unlock()
        }
    }

    /** 지금 살아 있는(등록된) 실제 녹음 객체 수 */
    fun attachedCount(): Int = lock.withLock { attached.size }

    /** 한 번이라도 동시에 살아 있던 실제 녹음 객체 최대 수 (정상이면 1) */
    fun maxAttachedCount(): Int = lock.withLock { maxAttached }

    /** 소유권 없이 녹음 객체를 등록한 횟수 (0 이어야 정상) */
    fun attachWithoutLeaseCount(): Int = lock.withLock { attachWithoutLease }

    /** v3.6.12: 지금 살아 있는 실제 녹음 객체 — API 29+ AudioRecordingCallback 에서 자기 설정을 확인할 때 쓴다 */
    fun attachedRecord(): Any? = lock.withLock { if (attached.isEmpty()) null else attached[attached.size - 1] }

    fun lastDeniedOwner(): MicOwner? = lock.withLock { lastDeniedOwner }

    /** 진단 로그용 한 줄 — 소유자·세대·활성 수·최대 동시·거부·늦은 해제 (토큰·원음 없음) */
    fun snapshot(): String = lock.withLock {
        val l = lease
        val who = if (l == null) "없음" else l.owner.label + "·세대=" + l.generation + if (stoppedFor == l.generation) "·stop완료" else ""
        "소유=" + who + " · 활성녹음=" + (if (l == null) 0 else 1) + " · 최대동시=" + maxActive +
            " · 녹음객체=" + attached.size + "(최대" + maxAttached + ")" +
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

/**
 * v3.6.12: 마이크 소유권 획득 → 녹음 객체 생성 → 시작 → 등록 순서를 한 곳으로 모은 헬퍼 (Android 의존 없음 · JVM 시험 가능).
 *
 *  1) [MicOwnership.acquire] 가 성공하면 곧바로 [bindLease] 로 그 세대에 소유권을 저장한다.
 *     (v3.6.11 은 객체를 다 만든 뒤 저장해서, 생성자가 예외를 던지면 소유권을 반납할 방법이 없었다 — P1-1)
 *  2) 생성 실패(null) · 생성 예외 · 시작 실패 · 시작 예외 · 도중 취소 어느 경로에서도
 *     [releaseAll] 로 stop/release + 소유권 반납을 정확히 한 번 마친다. (엔진의 releaseAll/releaseOwned 는 멱등)
 *  3) 성공하면 [bindObject] → [attach] 로 실제 녹음 객체를 등록하고 객체를 돌려준다.
 */
object MicOpenFlow {
    inline fun <T> open(
        mic: MicOwnership,
        owner: MicOwner,
        nowMs: Long,
        timeoutMs: Long,
        canContinue: () -> Boolean,
        bindLease: (MicOwnership.Lease) -> Unit,
        create: () -> T?,
        start: (T) -> Boolean,
        bindObject: (T) -> Unit,
        attach: (T) -> Unit,
        releaseAll: () -> Unit,
        onFail: (String) -> Unit = {}
    ): T? {
        val lease = mic.acquire(owner, nowMs, timeoutMs)
        if (lease == null) {
            onFail("소유권 대기 시간 초과")
            return null
        }
        // 소유권을 얻은 즉시 이 세대에 저장한다 — 아래 어느 경로에서 실패해도 releaseAll 이 반납한다
        bindLease(lease)
        try {
            if (!canContinue()) {
                onFail("취소")
                releaseAll()
                return null
            }
            val obj = create()
            if (obj == null) {
                onFail("생성 실패")
                releaseAll()
                return null
            }
            bindObject(obj)
            attach(obj)
            if (!canContinue()) {
                onFail("취소")
                releaseAll()
                return null
            }
            val started = try {
                start(obj)
            } catch (t: Throwable) {
                onFail("시작 예외: " + t.javaClass.simpleName)
                releaseAll()
                return null
            }
            if (!started) {
                onFail("시작 실패")
                releaseAll()
                return null
            }
            return obj
        } catch (t: Throwable) {
            onFail("생성 예외: " + t.javaClass.simpleName)
            try {
                releaseAll()
            } catch (t2: Throwable) {
                // releaseAll 자체의 예외는 삼킨다 — 소유권 반납은 releaseAll 안에서 이미 시도했다
            }
            return null
        }
    }
}

/**
 * v3.6.12: 네이티브 모델(키워드 스포터·인식기) 해제를 "그 모델을 쓰는 작업 스레드가 모두 끝난 뒤"로 미루는 게이트
 * (순수 Kotlin · JVM 시험 가능).
 *
 *  - v3.6.11 은 join 타임아웃(600ms/1500ms) 뒤에도 스레드가 살아 있으면 그대로 모델을 해제했다 — 작업 스레드가
 *    아직 디코드 중인 네이티브 모델을 풀어버리는 경쟁(P1-4).
 *  - [workerStarted] / [workerExited] 로 살아 있는 작업 스레드를 추적한다. [requestModelRelease] 는 지금 스레드가
 *    없을 때만 true(호출한 스레드가 바로 해제). 살아 있으면 보류하고, 마지막 스레드가 [workerExited] 할 때 true 를 받는다.
 *  - [retire]: 스포터 교체처럼 옛 모델을 다른 스레드가 아직 쓰고 있으면 보관했다가 마지막 스레드 종료 때 함께 해제한다.
 *  - 메인 스레드는 절대 오래 기다리지 않는다 (join 없음).
 */
class NativeModelGate {
    /** 보류된 옛 모델 — [waitFor] 작업 스레드들이 모두 종료되면 해제한다 */
    class Retired internal constructor(internal val waitFor: Set<Long>, private val releaser: () -> Unit) {
        fun release() = releaser()
    }

    class ReleasePlan internal constructor(val freeCurrentModels: Boolean, val retired: List<Retired>)

    private val lock = Any()
    private val workerThreads = ArrayList<Thread>()
    private val workerIds = HashMap<Thread, Long>()
    private var nextWorkerId = 0L
    private val retired = ArrayList<Retired>()
    private var pendingRelease = false
    private var deferredCount = 0

    fun workerStarted(t: Thread) {
        synchronized(lock) {
            // 새 작업이 시작되면 이전 해제 보류는 취소한다 (다시 쓰기 시작한 엔진)
            pendingRelease = false
            if (!workerThreads.contains(t)) {
                workerThreads.add(t)
                workerIds[t] = ++nextWorkerId
            }
        }
    }

    fun liveWorkerCount(): Int = synchronized(lock) { workerThreads.size }

    /**
     * 옛 모델 해제를 보류할지 결정한다 (true = 보류됨 · false = 지금 해제함).
     * 이 순간 살아 있는 ‘다른’ 작업 스레드가 이 모델을 아직 쓰고 있으면 그 스레드들이 모두 끝날 때까지 보관한다.
     */
    fun retire(releaser: () -> Unit): Boolean {
        synchronized(lock) {
            val cur = Thread.currentThread()
            val wait = HashSet<Long>()
            for (w in workerThreads) {
                if (w !== cur && w.isAlive) {
                    val id = workerIds[w]
                    if (id != null) wait.add(id)
                }
            }
            if (wait.isNotEmpty()) {
                retired.add(Retired(wait, releaser))
                return true
            }
        }
        try {
            releaser()
        } catch (t: Throwable) {
            // 무시
        }
        return false
    }

    /** 서비스 종료·모드 변경 — 지금 작업 스레드가 없으면 true (호출한 스레드가 바로 해제), 살아 있으면 보류 */
    fun requestModelRelease(): Boolean {
        synchronized(lock) {
            if (workerThreads.isEmpty()) {
                pendingRelease = false
                return true
            }
            pendingRelease = true
            deferredCount++
            return false
        }
    }

    /**
     * 작업 스레드 종료 — 그 스레드를 기다리던 보류 옛 모델을 돌려준다 (해제는 작업 스레드들 바깥에서 안전해진 것만).
     * 마지막 스레드였으면 [ReleasePlan.freeCurrentModels] = true — 호출한 스레드가 현재 모델을 해제한다.
     */
    fun workerExited(t: Thread): ReleasePlan {
        synchronized(lock) {
            workerThreads.remove(t)
            workerIds.remove(t)
            val ready = ArrayList<Retired>()
            val it = retired.iterator()
            while (it.hasNext()) {
                val r = it.next()
                var stillAlive = false
                for (id in r.waitFor) {
                    if (workerIds.containsValue(id)) {
                        stillAlive = true
                        break
                    }
                }
                if (!stillAlive) {
                    ready.add(r)
                    it.remove()
                }
            }
            if (workerThreads.isNotEmpty()) return ReleasePlan(false, ready)
            val free = pendingRelease
            pendingRelease = false
            return ReleasePlan(free, ready)
        }
    }

    fun deferredReleaseCount(): Int = synchronized(lock) { deferredCount }
}

/**
 * v3.6.12: 엔진 세션(서비스 자동 재시작 포함)을 넘어 공유하는 재생성 예산 — 일정 시간창 안의 전체 재생성 상한.
 * VoiceService 가 하나를 만들어 모든 호출어 엔진에 넘긴다. 엔진이 마이크 장애로 다시 시작돼도(새 MicInputHealth)
 * 이 예산은 그대로라, 시간창 안의 재생성 총량을 넘기면 더 만들지 않고 멈춘다 (배터리 소모·무한 재생성 방지).
 */
class MicRecreateBudget(
    private val windowMs: Long = MicRecoveryPolicy.RECREATE_WINDOW_MS,
    private val maxInWindow: Int = MicRecoveryPolicy.RECREATE_WINDOW_MAX
) {
    private val lock = Any()
    private val times = ArrayDeque<Long>()

    private fun prune(nowMs: Long) {
        while (times.isNotEmpty() && nowMs - times.first() >= windowMs) times.removeFirst()
    }

    /** 시간창 안에 재생성 예산이 남아 있으면 하나 쓰고 true, 아니면 false */
    fun tryConsume(nowMs: Long): Boolean {
        synchronized(lock) {
            prune(nowMs)
            if (times.size >= maxInWindow) return false
            times.addLast(nowMs)
            return true
        }
    }

    fun countInWindow(nowMs: Long): Int = synchronized(lock) {
        prune(nowMs)
        times.size
    }

    fun windowMs(): Long = windowMs
    fun maxInWindow(): Int = maxInWindow
}

/**
 * v3.6.12: 700ms 호출 수락 대기(메인 스레드 동기 호출)가 만료된 뒤, 늦게 실행되는 수락 요청을 세대 번호로 무효화한다 (P2-5).
 *  - 요청마다 [next] 로 새 세대를 받는다. 메인 스레드에 등록된 실행은 [isCurrent] 일 때만 수락한다.
 *  - 호출 스레드가 시간 안에 응답을 못 받으면 [invalidate] 로 그 세대를 무효화한다 — 뒤늦게 도는 실행은 수락하지 않는다.
 */
class AcceptGenerationGate {
    private val current = java.util.concurrent.atomic.AtomicLong(0L)

    fun next(): Long = current.incrementAndGet()

    fun isCurrent(gen: Long): Boolean = current.get() == gen

    /** 만료된 세대만 무효화한다 (그 사이 새 세대가 시작됐으면 건드리지 않는다) */
    fun invalidate(gen: Long): Boolean = current.compareAndSet(gen, gen + 1L)

    fun currentGeneration(): Long = current.get()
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

    /** v3.6.12: 정상 입력이 이만큼 연속으로 이어져야 장애 카운터(재연결 시도·dead object)를 초기화한다 */
    const val HEALTHY_RESET_MS = 10000L
    /** v3.6.12: 일정 시간창(10분) 안에 허용하는 전체 재생성 상한 (엔진 재시작을 넘어 공유) */
    const val RECREATE_WINDOW_MS = 600000L
    const val RECREATE_WINDOW_MAX = 10
    /** v3.6.12: 시스템 무음 감시 상태 구간 (지속 5초 · 장기 60초) */
    const val SILENCED_PERSIST_MS = 5000L
    const val SILENCED_LONG_MS = 60000L

    /** v3.6.12: 시스템 무음(isClientSilenced) 감시 상태를 진단용으로 명확히 (P2-2) */
    fun silencedStateLabel(silencedMs: Long): String {
        val sec = silencedMs / 1000L
        return when {
            silencedMs >= SILENCED_LONG_MS ->
                "장기 무음 " + sec + "초 — 시스템/통화 정책 확인 필요 · 객체 재생성 금지(회복 감시 중)"
            silencedMs >= SILENCED_PERSIST_MS ->
                "시스템 무음 지속 " + sec + "초 — 객체 재생성 금지(회복 감시 중)"
            else -> "시스템 무음 감시 " + sec + "초"
        }
    }

    /** v3.6.12: 대화 종료 직후 단축 재시도 상태를 정상 입력이 돌아오면 해제한다 (P2-1) */
    fun shouldClearAfterConversation(wasZero: Boolean, framePeak: Int): Boolean =
        wasZero && !isCompleteZero(framePeak)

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
class MicInputHealth(
    private val maxAttempts: Int = MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS,
    /** v3.6.12: 엔진 재시작을 넘어 공유하는 재생성 예산 (없으면 시간창 상한만 이 객체 안에서 센다) */
    private val budget: MicRecreateBudget? = null
) {
    companion object {
        /** 녹음 상태가 RECORDING 이 아닐 때 재생성까지 기다리는 최소 시간 (ms) */
        const val STOPPED_STATE_GRACE_MS = 300L
        /** v3.6.12: 정상 입력이 이만큼 연속으로 이어져야 장애 카운터를 초기화한다 */
        const val HEALTHY_RESET_MS = MicRecoveryPolicy.HEALTHY_RESET_MS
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
    /** v3.6.12: 지금 이어지고 있는 정상(피크>0) 연속 입력의 시작 시각 (-1 = 없음) */
    var healthySinceMs: Long = -1L
        private set
    /** v3.6.12: 마지막으로 잰 시스템 무음 지속 시간 (진단 상태 표시용) */
    var lastSilencedMs: Long = 0L
        private set
    /** v3.6.12: budget 이 없을 때 이 객체 안에서 세는 시간창 재생성 시각 */
    private val ownRecreates = ArrayDeque<Long>()

    /** 호출 인식 성공 · 대화 시작 등 — 다음 0 구간을 새로 잰다 */
    fun reset() {
        zeroSinceMs = -1L
        attempts = 0
        gaveUp = false
        silencedSinceMs = -1L
        lastWaitMs = 0L
        lastZeroMs = 0L
        healthySinceMs = -1L
        lastSilencedMs = 0L
    }

    /** 새 AudioRecord 로 다시 시작한 직후 — 0 구간을 이 시점부터 새로 잰다 */
    fun onRecreated(nowMs: Long) {
        recreates++
        zeroSinceMs = nowMs
        lastZeroMs = 0L
        healthySinceMs = -1L
    }

    private fun pruneOwn(nowMs: Long) {
        while (ownRecreates.isNotEmpty() && nowMs - ownRecreates.first() >= MicRecoveryPolicy.RECREATE_WINDOW_MS) {
            ownRecreates.removeFirst()
        }
    }

    /** v3.6.12: 시간창 안의 재생성 수 (공유 예산이 있으면 그쪽 기준) */
    fun windowRecreates(nowMs: Long): Int {
        if (budget != null) return budget.countInWindow(nowMs)
        pruneOwn(nowMs)
        return ownRecreates.size
    }

    /** v3.6.12: 시간창 상한 확인·기록 — budget 이 있으면 공유 예산에서 하나 쓴다. 시각 없는 호출(nowMs<0)은 건너뛴다 */
    private fun consumeBudget(nowMs: Long): Boolean {
        if (nowMs < 0L) return true
        if (budget != null) return budget.tryConsume(nowMs)
        pruneOwn(nowMs)
        if (ownRecreates.size >= MicRecoveryPolicy.RECREATE_WINDOW_MAX) return false
        ownRecreates.addLast(nowMs)
        return true
    }

    /** AudioRecord.read() 반환값 — ERROR_DEAD_OBJECT 면 즉시 객체 재생성 (재시도 횟수·시간창 예산에 포함) */
    fun onReadError(readResult: Int, nowMs: Long = -1L): MicRecoveryAction {
        if (!MicRecoveryPolicy.isDeadObject(readResult)) return MicRecoveryAction.NONE
        if (attempts >= maxAttempts || !consumeBudget(nowMs)) {
            gaveUp = true
            return MicRecoveryAction.GIVE_UP
        }
        attempts++
        deadObjectRecreates++
        gaveUp = false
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
            lastZeroMs = 0L
            lastSilencedMs = 0L
            // v3.6.12 (P1-3): 정상 입력이 HEALTHY_RESET_MS(10초) 연속으로 이어졌을 때만 장애 카운터를 초기화한다.
            // 2026-12-31 GPT 시험: ERROR_DEAD_OBJECT → 재생성 → peak=1 한 프레임 → ERROR_DEAD_OBJECT 반복에서
            // 예전에는 한 프레임마다 attempts=0 으로 돌아가 최대 5회 제한이 무력화됐다.
            if (healthySinceMs < 0L) healthySinceMs = nowMs
            if (nowMs - healthySinceMs >= HEALTHY_RESET_MS) {
                gaveUp = false
                attempts = 0
                deadObjectRecreates = 0
            }
            return MicRecoveryAction.NONE
        }
        healthySinceMs = -1L
        // 2) PCM 완전 0 — 연속 0 시간을 잰다
        if (zeroSinceMs < 0L) zeroSinceMs = nowMs
        val zeroFor = nowMs - zeroSinceMs
        lastZeroMs = zeroFor
        // 3) 시스템이 명시적으로 무음 처리(isClientSilenced) — 객체를 다시 만들지 않는다 (무한 재생성 금지)
        if (silenced) {
            if (silencedSinceMs < 0L) silencedSinceMs = nowMs
            lastSilencedMs = nowMs - silencedSinceMs
            silencedMonitorFrames++
            return MicRecoveryAction.MONITOR_SILENCED
        }
        silencedSinceMs = -1L
        lastSilencedMs = 0L
        // 4) 녹음 상태가 RECORDING 이 아니면 짧게(300ms) 확인 뒤 재생성 대상 (한 프레임마다 연속 재생성하지 않는다)
        val waitMs = if (recordingState != MicRecoveryPolicy.RECORDSTATE_RECORDING) STOPPED_STATE_GRACE_MS
        else MicRecoveryPolicy.waitFor(attempts, afterConversation)
        lastWaitMs = waitMs
        if (zeroFor < waitMs) return MicRecoveryAction.WAIT
        if (attempts >= maxAttempts || !consumeBudget(nowMs)) {
            gaveUp = true
            return MicRecoveryAction.GIVE_UP
        }
        attempts++
        gaveUp = false
        return MicRecoveryAction.RECREATE_NOW
    }
}

/**
 * v3.6.13 (P1-3): Android `NoiseSuppressor` 안전 연결 수명주기 (Android 의존 없음 — JVM 단위시험 가능).
 *
 * 실사고(2026-12-31 20:48~20:54 · TV 켜짐): Whisper 녹음 10회 중 7회가 20초 상한이었고, TV 대사가 섞여 들어왔다.
 *  - Android `NoiseSuppressor.isAvailable()` 이 true 인 기기에서만, Whisper 녹음의 AudioRecord(audioSessionId)에
 *    조용히 붙여 본다. 지원하지 않으면 시도조차 하지 않는다.
 *  - `create` → null · 예외 → "생성 실패" (녹음은 그대로 계속)
 *  - `enable` → false · 예외 → 만든 효과를 곧바로 `release` 하고 "활성 실패" (녹음은 그대로 계속)
 *  - 절대 예외를 밖으로 던지지 않는다 — 이 클래스의 어떤 실패도 Whisper 녹음을 막지 않는다.
 *  - [close] 는 몇 번을 불러도 실제 `release` 는 정확히 한 번 (stop/release 경로와 finally 가 겹쳐도 안전).
 *  - 한계: 표준 NoiseSuppressor 는 기기·제조사마다 동작이 다르고, 한 마이크로 다른 스피커(TV)의 말소리를
 *    완전히 분리하지 못한다. 연결 여부·결과만 로그로 남기고 성능을 보장하지 않는다.
 */
class NoiseSuppressorLifecycle(
    private val available: Boolean,
    private val create: (Int) -> Any?,
    private val enable: (Any) -> Boolean,
    private val release: (Any) -> Unit
) {
    private var effect: Any? = null

    /** 마지막 연결 결과 상태 (진단 로그용): 미시도 · 미지원 · 세션 없음 · 생성 실패 · 활성 실패 · 연결됨 · 해제됨 */
    var state: String = "미시도"
        private set
    /** 지금 기기에 억제 효과가 실제로 붙어 켜져 있는가 */
    var active: Boolean = false
        private set
    var attachCalls: Int = 0
        private set
    var createCalls: Int = 0
        private set
    var enableCalls: Int = 0
        private set
    var releaseCalls: Int = 0
        private set
    var errorCount: Int = 0
        private set

    /** AudioRecord 생성 직후(세션 id 확보 뒤) 한 번 호출 — 결과를 한 줄 로그 문구로 돌려준다 */
    fun attach(sessionId: Int): String {
        if (active) return "노이즈억제 이미 연결됨"
        attachCalls++
        if (!available) {
            state = "미지원"
            return "노이즈억제 미지원 — 그대로 녹음"
        }
        if (sessionId <= 0) {
            state = "세션 없음"
            return "노이즈억제 세션 없음 — 그대로 녹음"
        }
        createCalls++
        val fx = try {
            create(sessionId)
        } catch (t: Throwable) {
            errorCount++
            null
        }
        if (fx == null) {
            state = "생성 실패"
            return "노이즈억제 연결 실패(생성) — 그대로 녹음"
        }
        enableCalls++
        val ok = try {
            enable(fx)
        } catch (t: Throwable) {
            false
        }
        if (!ok) {
            errorCount++
            try {
                releaseCalls++
                release(fx)
            } catch (t: Throwable) {
                errorCount++
            }
            state = "활성 실패"
            return "노이즈억제 활성 실패 — 그대로 녹음"
        }
        effect = fx
        active = true
        state = "연결됨"
        return "노이즈억제(NoiseSuppressor) 연결 — 기기 기본 억제 켬"
    }

    /** 녹음 stop/release 때 호출 — 실제 release 는 한 번만, 예외는 삼킨다 */
    fun close(): String {
        val fx = effect
        effect = null
        active = false
        if (fx == null) {
            if (state == "연결됨") state = "해제됨"
            return "노이즈억제 해제 — 연결된 것 없음"
        }
        releaseCalls++
        return try {
            release(fx)
            state = "해제됨"
            "노이즈억제 해제 완료"
        } catch (t: Throwable) {
            errorCount++
            state = "해제 오류"
            "노이즈억제 해제 오류 무시"
        }
    }
}
