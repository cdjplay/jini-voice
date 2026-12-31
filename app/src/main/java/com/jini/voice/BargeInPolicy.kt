package com.jini.voice

/**
 * v3.5.9-bargein-end: 답변 낭독(TTS · SPEAKING) 중 호출어("지니야")로 말을 끊는 바지인(barge-in) 정책 — Android 의존 없음 · JVM 단위시험 가능.
 *
 * 폰 스피커 소리(TTS)가 마이크로 다시 들어와 스스로를 끊지 않도록, 평소 호출 대기보다 엄격하게 판정한다.
 *  - 낭독 시작 뒤 [ECHO_IGNORE_MS](350ms) 동안은 후보를 아예 받지 않는다 (시작 에코 무시).
 *  - 같은 호출어라도 문턱값(threshold)을 [THRESHOLD_MARGIN] 올리고 가산점(boost)을 [BOOST_REDUCTION] 낮춘다.
 *  - 배경 대비 음량은 평소 dB 게이트 기준보다 [EXTRA_DELTA_DB] 더 높고(조용한 방 완화가 적용돼도 평소 기준 아래로는 내려가지 않음),
 *    피크는 [MIN_PEAK] 이상이어야 한다.
 *  - 한 번 끊은 뒤 [COOLDOWN_MS] 동안은 다시 잡지 않는다.
 *
 * v3.6.2-online-stt (실사고 2026-12-31 09:36:36~09:40:04 수정):
 *  답변 낭독 중 중단 대기에 `threshold 0.200 · boost 1.4` 가 쓰여 평소 호출(0.080 · 2.4)보다 2.5배 둔감했다 —
 *  사용자가 답변을 읽는 동안 "지니야" 라고 불러도 한 번도 끊기지 못했다.
 *  → 바지인 문턱값 0.200 → 0.120(+0.04) · 가산점 1.4 → 2.0(−0.4). 그래도 평소 호출(0.080 · 2.4)보다
 *  엄격해 스피커 자기 트리거(에코)는 계속 막는다. 350ms 에코 무시 · dB 추가 기준 · 피크 하한 · 쿨다운은 그대로다.
 */
object BargeInPolicy {
    const val DEFAULT_ENABLED = true
    /** 평소 dB 게이트 기본값 (Settings.DEFAULT_DB_GATE_MIN_DELTA_DB 와 같음) */
    const val DEFAULT_IDLE_DELTA_DB = 6.5f
    /** 낭독 시작 직후 폰 스피커 시작 에코를 무시하는 시간 (ms) */
    const val ECHO_IGNORE_MS = 350L
    /** 바지인 문턱값을 평소보다 올리는 폭 (v3.6.2: 0.12 → 0.04 · 0.080 → 0.120) */
    const val THRESHOLD_MARGIN = 0.04f
    /** 바지인 문턱값 하한 (v3.6.2: 평소 0.080 → 0.120) */
    const val MIN_THRESHOLD = 0.12f
    /** 바지인 문턱값 상한 (평소 0.450 까지 올라가는 설정도 0.450 그대로) */
    const val MAX_THRESHOLD = 0.45f
    /** 바지인 가산점을 평소보다 낮추는 폭 (v3.6.2: 1.0 → 0.4 · 2.4 → 2.0) */
    const val BOOST_REDUCTION = 0.4f
    /** 바지인 가산점 하한 */
    const val MIN_BOOST = 1.0f
    /** 바지인 dB 게이트 추가 요구 (평소 기준 + 3.0dB) */
    const val EXTRA_DELTA_DB = 3.0f
    /** 바지인 최소 피크 (평소 400 보다 높게) */
    const val MIN_PEAK = 1200
    /** 바지인 감지 뒤 재감지 쿨다운 (ms) */
    const val COOLDOWN_MS = 2500L
    /** 답변 도중 말을 끊을 때 부르는 호출어 (설정의 호출어와 함께 항상 등록) */
    const val INTERRUPT_WAKE_WORD = "지니야"

    /** 평소 호출 threshold 보다 엄격한 바지인 threshold (v3.6.2: 0.080 → 0.120 · 0.125 → 0.165 · 최대 0.45) */
    fun thresholdFor(idleThreshold: Float): Float =
        (idleThreshold + THRESHOLD_MARGIN).coerceIn(MIN_THRESHOLD, MAX_THRESHOLD)

    /** 평소 호출 boost 보다 낮은 바지인 boost (v3.6.2: 2.4 → 2.0 · 2.0 → 1.6 · 최소 1.0) */
    fun boostFor(idleBoost: Float): Float =
        maxOf(MIN_BOOST, idleBoost - BOOST_REDUCTION)

    /** 낭독 시작 직후 에코 무시 구간인가 (0 이상 [ECHO_IGNORE_MS] 미만, 시계가 음수여도 무시) */
    fun isEchoWindow(elapsedSinceTtsStartMs: Long): Boolean =
        elapsedSinceTtsStartMs < ECHO_IGNORE_MS

    /** 쿨다운 — 마지막 바지인(0 이하 = 없음) 뒤 [COOLDOWN_MS] 가 지났는가 */
    fun cooldownOk(lastBargeInAtMs: Long, nowMs: Long): Boolean =
        lastBargeInAtMs <= 0L || nowMs - lastBargeInAtMs >= COOLDOWN_MS

    data class Decision(val pass: Boolean, val reason: String)

    /**
     * 답변 낭독 중 호출어 후보 판정.
     *  - enabled=false(설정 꺼짐) · 에코 무시 구간 · 쿨다운 · 피크 부족이면 즉시 탈락.
     *  - 나머지는 평소 호출 판정([QuietWakePolicy.decide])을 dB 게이트 켜고 기준만 [EXTRA_DELTA_DB] 올려 재사용한다.
     *    minDeltaDb 를 평소 기준(idleDeltaDb)으로 두어 조용한 방 완화가 적용돼도 평소 기준 아래로는 내려가지 않는다.
     */
    fun decide(
        enabled: Boolean,
        elapsedSinceTtsStartMs: Long,
        utterRms: Double,
        peak: Int,
        amb: Double,
        settled: Boolean,
        cooldownOk: Boolean,
        idleDeltaDb: Float = DEFAULT_IDLE_DELTA_DB
    ): Decision {
        if (!enabled) return Decision(false, "바지인 꺼짐")
        if (isEchoWindow(elapsedSinceTtsStartMs)) {
            return Decision(
                false,
                "에코 무시 구간 (낭독 시작 " + elapsedSinceTtsStartMs + "ms < " + ECHO_IGNORE_MS + "ms)"
            )
        }
        if (!cooldownOk) return Decision(false, "쿨다운 (" + COOLDOWN_MS + "ms)")
        if (peak < MIN_PEAK) return Decision(false, "소리 너무 작음 (피크=" + peak + " < " + MIN_PEAK + ")")
        val gate = QuietWakePolicy.decide(
            utterRms = utterRms,
            peak = peak,
            amb = amb,
            dbGateEnabled = true,
            userDeltaDb = idleDeltaDb + EXTRA_DELTA_DB,
            minDeltaDb = idleDeltaDb,
            settled = settled,
            cooldownOk = true
        )
        if (!gate.pass) {
            return Decision(
                false,
                "배경 대비 음량 부족 (발화=" + Math.round(utterRms) + " · 배경=" + Math.round(amb) +
                    " · 기준 +" + gate.effectiveDeltaDb + "dB · 최소 발화 " + gate.minRms + " · 피크>=" + gate.peakFloor + ")"
            )
        }
        return Decision(
            true,
            "통과 (기준 +" + gate.effectiveDeltaDb + "dB · 발화=" + Math.round(utterRms) +
                " · 배경=" + Math.round(amb) + " · 피크=" + peak + ")"
        )
    }
}
