package com.jini.voice

/**
 * v3.5.1-quiet-wake: 조용한 방(TV OFF) 호출 인식 정책 — 순수 계산 함수 모음(Android 의존 없음).
 *
 *  - v3.2.1~v3.5.0 은 배경 RMS < 50 일 때만 '조용한 방'으로 봤다. 실제 거실 TV OFF 측정값은
 *    배경 RMS 97~127 이라(2026-12-27~29 로그) 조용한 방 정책이 거의 켜지지 않았고,
 *    KeywordSpotter 입력도 `ambient×400`(ambient ≥ 82 면 32768 로 포화) 기준으로 나뉘어
 *    작은 목소리가 원본/32768 수준의 아주 작은 파형으로 모델에 들어갔다.
 *  - v3.5.1 은 배경 RMS 가 낮을수록 완화 강도를 키우는 연속 계수 [quietFactor] 를 둔다.
 *      · amb ≤ [QUIET_FULL_RMS](130) → 1.0 (완화 100%)
 *      · 130 < amb < [QUIET_ROOM_RMS](150) → 1.0~0.0 선형 (경계 완충 — 조용한 TV 소리 방어)
 *      · amb ≥ 150 (시끄러운 방/TV ON) → 0.0 (v3.5.0 과 100% 동일)
 *  - 완화 내용(계수 f 만큼 적용):
 *      1) 입력 정규화 기준 max(6800, framePeak) ~ ambient×400 를 f 로 보간 — 배경 기준선을 덜어 낸다.
 *      2) 발화 프레임에만 최대 [QUIET_BOOST_MAX](4배) 소프트 게인 + 피크 클리핑 방지 상한.
 *      3) 최소 발화 RMS(adaptiveMinRms: 100+2·amb → 80+amb) · dB 게이트(설정값 − [QUIET_DB_RELIEF]dB) ·
 *         피크 하한(max(60, amb×2), 최대 400) 을 f 만큼 완만하게 낮춘다.
 *  - 5초 배경 학습 전(settled=false)은 기존 그대로.
 *
 * v3.6.29-wake-tight (2027-01-02 실로그 08:21:51 · 08:20:31):
 *  1) 매우 조용한 방(amb < 50) 자동 통과에 물리 바닥을 둔다 — 발화 RMS ≥ 280 이고 피크 ≥ 900 이어야 통과한다.
 *     실로그 08:21:51: 발화=229 · 피크=790 · 배경=43 이 "조용한 방 자동 통과" 로 통과해 구글 STT 무음 오류 7 이 3연속 났다.
 *  2) TV/큰 소음 잠금(roomLockedNoisy) — 현재 방이 TV 또는 LOUD 이면 순간 배경이 150 미만(또는 50 미만)으로
 *     내려가도 조용한 방 완화(dB −2.0dB · 게인 ≤4배 · 정규화 바닥 낮춤)와 자동 통과를 절대 열지 않는다.
 *     실로그 08:20:28 TV 수준 전환 3초 뒤 08:20:31 배경=124 로 내려가자 +4.5dB 완화가 열린 것을 막는다.
 *
 * v3.6.30-wake-smooth (GPT 독립 검증 #3 — RMS 49→50 불연속):
 *  - v3.6.29 는 amb 49.9 → 50 에서 피크 하한이 900 → 100, 최소 발화가 280 → 130 으로 급변했다.
 *    같은 발화(229 · 피크 790)가 배경 43·49 에서는 막히고 50 에서는 통과했다.
 *  - 물리 바닥(발화 280 · 피크 900)을 amb 50~90 구간에서 보통 조용한 방 기준(발화 170 · 피크 180)으로
 *    선형으로 풀어(quietFloorFade · physicalMinUtterRms · physicalMinPeak · effectiveMinRms) 경계를 이었다.
 *    · amb ≤ 50 → 물리 바닥 그대로(280 · 900), amb 90 이상 → v3.6.29 와 완전히 동일.
 *    · 08:21:51 같은 발화 229 · 피크 790 은 amb 50~68 구간에서도 계속 차단(최소 발화가 229 아래로 내려오기 전까지).
 *    · 실제 작은 호출(43: 700·2600 / 110: 250·1100, 190·600 / 127: 220·900 / 140: 400·900)은 그대로 통과.
 *
 * v3.6.31-wake-final (dB 게이트 OFF 경로의 amb 90 불연속):
 *  - v3.6.30 은 dB 게이트 OFF 분기에서 physicalMinUtterRms(amb) 를 그대로 써서, amb 89.9 → 90.0 에서 170 → 0 으로
 *    급변했다(발화 150 · 피크 500 이 89.9 에서 차단, 90.0 에서 통과).
 *  - dB 게이트 OFF 분기만 dbGateOffMinUtterRms(amb) 를 쓴다 — amb 50~90 에서 280 → 0 으로 완만하게 줄어 amb 90 의 0 과 이어진다.
 *    · dB 게이트 ON 경로(decide 의 else · effectiveMinRms · physicalMinUtterRms · peakFloor)와 amb < 50 / amb ≥ 90 판정은
 *      100% 그대로다(감도·문턱·피크 하한 한 글자도 바꾸지 않았다).
 */
object QuietWakePolicy {
    /** 최근 5초 배경 추적 창 (0.1초 프레임 50개) */
    const val AMBIENT_WINDOW_FRAMES = 50
    /** 배경 RMS 가 이보다 작으면 '매우 조용한 방' — v3.2.1~v3.5.0 처럼 dB 게이트 자동 통과 */
    const val QUIET_RMS = 50.0
    /** v3.5.1: 배경 RMS 가 이보다 작으면 조용한 방 정책(경계 완충) 적용 — 이상은 v3.5.0 그대로 */
    const val QUIET_ROOM_RMS = 150.0
    /** v3.5.1: 배경 RMS 가 이 이하이면 완화 100% */
    const val QUIET_FULL_RMS = 130.0
    /** 최소 발화 피크 — 시끄러운 방 하한 (v1.4~ 그대로) */
    const val MIN_PEAK = 400
    /** v3.5.1: 조용한 방 소프트 게인 최대 배수 */
    const val QUIET_BOOST_MAX = 4.0
    /** v3.5.1: 조용한 방에서 KeywordSpotter 로 넘길 목표 정규화 RMS (0~1 스케일) */
    const val QUIET_NORMALIZE_RMS = 0.09
    /** 조용한 방 입력 정규화 바닥 (raw PCM peak 기준 · v3.2.1 의 6800 유지) */
    const val QUIET_INPUT_FLOOR = 6800.0
    /** 시끄러운 방 입력 정규화 최소 기준 (raw PCM peak · v3.2.1 그대로) */
    const val NOISY_INPUT_FLOOR = 6800.0
    /** 시끄러운 방 배경 기준선 배율 (v3.2.1 그대로: ambient × 400) */
    const val NOISY_AMBIENT_SCALE = 400.0

    // ── v3.6.18: 시끄러운 방(TV ON) 자동 호출 문턱 강화 — 조용한 방(<150)은 기존 그대로 ──
    /** 시끄러운 방으로 볼 배경 RMS — 조용한 방 경계(QUIET_ROOM_RMS)와 같은 150 */
    const val NOISY_ROOM_ENTER_RMS = QUIET_ROOM_RMS
    /** 시끄러운 방에서 조용한 방으로 돌아가는 하한 — 135~150 사이는 히스테리시스 구간 */
    const val NOISY_ROOM_EXIT_RMS = 135.0
    /** 시끄러운 방 전환까지 연속으로 넘어야 하는 프레임 수 (0.1초 × 30 = 3초) */
    const val NOISY_ROOM_HOLD_FRAMES = 30
    /** 조용한 방 복귀까지 연속으로 내려가야 하는 프레임 수 (0.1초 × 50 = 5초) */
    const val NOISY_ROOM_RELEASE_FRAMES = 50
    /** 정규화 최대 기준 (raw PCM full scale) */
    const val MAX_DIVISOR = 32768.0
    /** v3.5.1: 조용한 방 dB 게이트 완화 최대 폭 (설정값 − 2.0dB, 최소 바닥은 설정 최소값 유지) */
    const val QUIET_DB_RELIEF = 2.0
    /** 발화 후보 최소 프레임 RMS 바닥 */
    const val MIN_SPEECH_FLOOR_RMS = 12.0
    /** 조용한 방 발화 판정: 배경 RMS × 1.8 이상 (v3.2.1 quietSpeech 그대로) */
    const val SPEECH_OVER_AMBIENT = 1.8

    // ── v3.6.29-wake-tight: 매우 조용한 방(amb < 50) 물리 바닥 — 자동 통과 구멍 차단 ──
    /** 매우 조용한 방 자동 통과에도 요구하는 최소 발화 RMS (08:21:51 실로그 발화=229 차단 · 실제 작은 호출은 이보다 훨씬 큼) */
    const val VERY_QUIET_MIN_UTTER_RMS = 280.0
    /** 매우 조용한 방 자동 통과에도 요구하는 최소 피크 (08:21:51 실로그 피크=790 차단) */
    const val VERY_QUIET_MIN_PEAK = 900

    // ── v3.6.30-wake-smooth (GPT 독립 검증 #3): RMS 50 경계 불연속 제거 ──
    /**
     * 물리 바닥(발화 280 · 피크 900)이 보통 조용한 방 기준(배경 90: 발화 170 · 피크 180)으로 완만하게 풀리는 상한 배경 RMS.
     *  - v3.6.29 는 amb 49.9 → 50 에서 피크 하한이 900 → 100 으로, 최소 발화가 280 → 130 으로 제 값 없이 떨어졌다
     *    (배경 50 · 발화 229 · 피크 790 이 08:21:51 과 똑같은 낮은 신호인데도 통과).
     *  - 이제 amb 50~90 구간에서는 물리 바닥이 280→170 · 900→180 으로 선형으로 풀려 경계가 이어진다.
     */
    const val VERY_QUIET_FLOOR_FADE_END_RMS = 90.0

    /**
     * v3.6.30: 배경 50~90 구간에서 물리 바닥이 풀리는 가중치.
     *  amb ≤ 50 → 1.0 (물리 바닥 그대로) · 50 < amb < 90 → 1.0→0.0 선형 · amb ≥ 90 → 0.0 (적용 안 함).
     */
    fun quietFloorFade(ambient: Double): Double = when {
        ambient <= QUIET_RMS -> 1.0
        ambient >= VERY_QUIET_FLOOR_FADE_END_RMS -> 0.0
        else -> (VERY_QUIET_FLOOR_FADE_END_RMS - ambient) / (VERY_QUIET_FLOOR_FADE_END_RMS - QUIET_RMS)
    }

    /** v3.6.30: 배경에 따른 물리 최소 발화 RMS — amb < 50: 280 · 50~90: 280→170 선형 · ≥ 90: 0 (적용 안 함) */
    fun physicalMinUtterRms(ambient: Double): Double {
        if (ambient >= VERY_QUIET_FLOOR_FADE_END_RMS) return 0.0
        val w = quietFloorFade(ambient)
        // 90 에서 보통 조용한 방 최소 발화(quietMinRms(90) = 170)와 만난다
        val endFloor = quietMinRms(VERY_QUIET_FLOOR_FADE_END_RMS).toDouble()
        return endFloor + (VERY_QUIET_MIN_UTTER_RMS - endFloor) * w
    }

    /** v3.6.30: 배경에 따른 물리 최소 피크 — amb < 50: 900 · 50~90: 900→180 선형 · ≥ 90: 0 (적용 안 함) */
    fun physicalMinPeak(ambient: Double): Int {
        if (ambient >= VERY_QUIET_FLOOR_FADE_END_RMS) return 0
        val w = quietFloorFade(ambient)
        // 90 에서 보통 조용한 방 피크 하한(quietPeakFloor(90) = 180)과 만난다
        val endFloor = quietPeakFloor(VERY_QUIET_FLOOR_FADE_END_RMS, true).toDouble()
        return Math.round(endFloor + (VERY_QUIET_MIN_PEAK - endFloor) * w).toInt()
    }

    /**
     * v3.6.31-wake-final: dB 게이트 OFF 판정에만 쓰는 최소 발화 RMS — amb 90 의 170 → 0 급변을 없앤다.
     *  - v3.6.30 은 이 분기에서 physicalMinUtterRms(amb) 를 그대로 썼는데, amb 89.9 → 90.0 에서 170 → 0 으로 떨어졌다.
     *    0 은 '하한 없음'이라 같은 발화(150 · 피크 500)가 89.9 에서 막히고 90.0 에서는 통과했다.
     *  - 그래서 amb 50~90 구간에서 physicalMinUtterRms 값을 (90-amb)/(90-50) 가중치로 0 까지 완만하게 줄여
     *    amb 90(하한 없음 = 0) 과 그대로 이어지게 한다(amb 50: 280 → amb 90: 0 · 연속).
     *    · amb ≤ 50: 280 그대로(decide 는 amb<50 을 매우 조용한 방 자동 통과 분기에서 먼저 처리한다)
     *    · amb ≥ 90: 0 그대로 — v3.6.29/3.6.30 과 100% 동일.
     *  - dB 게이트 ON 경로(effectiveMinRms·physicalMinUtterRms)와 피크 하한은 건드리지 않는다.
     */
    fun dbGateOffMinUtterRms(ambient: Double): Double {
        if (ambient >= VERY_QUIET_FLOOR_FADE_END_RMS) return 0.0
        if (ambient <= QUIET_RMS) return VERY_QUIET_MIN_UTTER_RMS
        val fadeToZero = (VERY_QUIET_FLOOR_FADE_END_RMS - ambient) / (VERY_QUIET_FLOOR_FADE_END_RMS - QUIET_RMS)
        return physicalMinUtterRms(ambient) * fadeToZero
    }

    /**
     * v3.6.30: 실제 최소 발화 RMS — 적응형 최소 발화(adaptiveMinRms)와 물리 바닥(보간) 중 큰 쪽.
     *  amb 43 → 280 · amb 50 → 280 · amb 60 → 253 · amb 70 → 225 · amb 80 → 198 · amb 90 → 170 (= 보통 조용한 방).
     */
    fun effectiveMinRms(ambient: Double, settled: Boolean = true, roomLockedNoisy: Boolean = false): Int {
        val base = adaptiveMinRms(ambient, settled, roomLockedNoisy)
        val floor = Math.round(physicalMinUtterRms(ambient)).toInt()
        return Math.max(base, floor)
    }

    /** 배경 RMS 가 조용한 방 구간(정책 완화 적용)인가 */
    fun isQuietZone(ambient: Double): Boolean = ambient < QUIET_ROOM_RMS

    /** 배경 RMS 가 매우 조용한 방(자동 통과)인가 */
    fun isVeryQuiet(ambient: Double): Boolean = ambient < QUIET_RMS

    /**
     * v3.6.18: 시끄러운 방(TV ON) 전환 상태 (히스테리시스).
     *  - quiet(<150)에서는 noisy=false 유지 — 문턱 0.080 동작 100% 그대로.
     *  - settled 후 배경이 150 이상으로 [NOISY_ROOM_HOLD_FRAMES]프레임 연속이면 noisy=true(더 엄격).
     *  - noisy 상태에서 배경이 135 이하로 [NOISY_ROOM_RELEASE_FRAMES]프레임 연속 내려가면 다시 quiet.
     *  - switched=true 이면 이 프레임에서 모드가 바뀌었다(로그 한 줄·문턱 재적용 신호).
     */
    data class NoisyRoomState(val noisy: Boolean, val streak: Int, val switched: Boolean)

    fun noisyRoomStep(noisy: Boolean, settled: Boolean, ambient: Double, streak: Int): NoisyRoomState {
        // 배경 학습 전(5초)에는 항상 조용한 기본값 — 기존 동작과 완전히 같다
        if (!settled) return NoisyRoomState(false, 0, noisy)
        val s = if (streak < 0) 0 else streak
        if (!noisy) {
            if (ambient >= NOISY_ROOM_ENTER_RMS) {
                val n = s + 1
                return if (n >= NOISY_ROOM_HOLD_FRAMES) NoisyRoomState(true, 0, true)
                else NoisyRoomState(false, n, false)
            }
            return NoisyRoomState(false, 0, false)
        }
        if (ambient <= NOISY_ROOM_EXIT_RMS) {
            val n = s + 1
            return if (n >= NOISY_ROOM_RELEASE_FRAMES) NoisyRoomState(false, 0, true)
            else NoisyRoomState(true, n, false)
        }
        return NoisyRoomState(true, 0, false)
    }

    /**
     * v3.6.1-capture-fix: 캡처(QuietCommand·CommandEnd)용 보수적 배경 추정 — 최근 5초 프레임 RMS 창의 10% 분위.
     * 25% 분위(engine.ambientPercentile)는 창 안에 호출어·앱 시작음·이전 TTS 가 2초 이상 섞이면 부풀려진다
     * (2026-12-31 08:55:42 실사고: 실제 바닥 30 인 방에서 배경=253 → 대화 내내 253.1 고정).
     * 10% 분위는 창의 90% 가 소리여도 바닥을 찾아낸다. 호출 판정(decide)은 기존 25% 분위 그대로다.
     */
    fun captureAmbientPercentile(samples: DoubleArray, count: Int): Double {
        val n = count.coerceIn(0, samples.size)
        if (n <= 0) return 0.0
        val arr = samples.copyOfRange(0, n)
        arr.sort()
        val idx = (n / 10).coerceIn(0, n - 1)
        return arr[idx]
    }

    /**
     * 완화 계수 0.0~1.0 — amb ≤ 130 이면 1.0, 130~150 은 선형 감소, 150 이상은 0.0.
     */
    fun quietFactor(ambient: Double): Double {
        if (ambient >= QUIET_ROOM_RMS) return 0.0
        if (ambient <= QUIET_FULL_RMS) return 1.0
        return (QUIET_ROOM_RMS - ambient) / (QUIET_ROOM_RMS - QUIET_FULL_RMS)
    }

    /**
     * v3.6.29: 실제로 적용하는 완화 계수.
     *  - 배경 5초 학습 전(settled=false)이거나 TV/큰 소음 잠금(roomLockedNoisy=true)이면 0.0 — 완화 없음.
     *  - 잠금 상태에서는 순간 배경이 150 미만으로 내려가도 dB 완화·소프트 게인·정규화 바닥 낮춤을 모두 닫는다.
     */
    fun effectiveQuietFactor(ambient: Double, settled: Boolean, roomLockedNoisy: Boolean = false): Double {
        if (!settled || roomLockedNoisy) return 0.0
        return quietFactor(ambient)
    }

    /** v3.5.0 최소 발화 RMS (100 + 2×amb) */
    fun baseMinRms(ambient: Double): Int = 100 + 2 * ambient.toInt()

    /** v3.5.1 조용한 방 최소 발화 RMS 바닥 (80 + amb) */
    fun quietMinRms(ambient: Double): Int = 80 + ambient.toInt()

    /**
     * 최소 발화 RMS — 완화 계수만큼 100+2·amb → 80+amb 로 보간.
     *  amb 100 → 179, 127 → 207, 140 → 300, 150 이상 → 100+2·amb (v3.5.0 그대로)
     *  settled=false(배경 5초 학습 전)는 v3.5.0 값(100+2·amb) 그대로.
     */
    fun adaptiveMinRms(ambient: Double, settled: Boolean = true, roomLockedNoisy: Boolean = false): Int {
        val base = baseMinRms(ambient)
        val f = effectiveQuietFactor(ambient, settled, roomLockedNoisy)
        if (f <= 0.0) return base
        val quiet = quietMinRms(ambient)
        return Math.round(base + (quiet - base) * f).toInt()
    }

    /** 발화 RMS 가 배경 RMS 보다 얼마나 큰지(dB) — 20·log10(발화 / max(배경, 50)) */
    fun relativeDb(utterRms: Double, ambientRms: Double): Double {
        val ambient = Math.max(ambientRms, 50.0)
        val utter = Math.max(utterRms, 1.0)
        return 20.0 * Math.log10(utter / ambient)
    }

    /** v3.5.1 dB 게이트 기준 — 설정값에서 최대 2.0dB 낮추되 최소 바닥(minDeltaDb)은 유지 */
    fun quietDbGateDelta(userDeltaDb: Float, minDeltaDb: Float, factor: Double = 1.0): Float {
        val relief = QUIET_DB_RELIEF * factor.coerceIn(0.0, 1.0)
        return Math.max(minDeltaDb, userDeltaDb - relief.toFloat())
    }

    /** v3.5.0 피크 하한 (amb < 50 → max(60, amb×3), 그 외 400 / 학습 전 180) */
    fun basePeakFloor(ambient: Double, settled: Boolean): Int =
        if (!settled) 180
        else if (ambient < QUIET_RMS) Math.max(60, (ambient * 3.0).toInt())
        else MIN_PEAK

    /** v3.5.1 조용한 방 피크 하한 (max(60, amb×2), 최대 400) */
    fun quietPeakFloor(ambient: Double, settled: Boolean): Int =
        if (!settled) 180
        else Math.max(60, (ambient * 2.0).toInt()).coerceAtMost(MIN_PEAK)

    /**
     * 배경 RMS 에 따른 최소 피크 하한 — 완화 계수만큼 보간 (v3.6.29: 잠금이면 완화 없음).
     * v3.6.30: 물리 바닥(amb<50: 900 · 50~90: 900→180 선형 · ≥90: 없음)과 비교해 큰 쪽을 쓴다.
     */
    fun peakFloor(ambient: Double, settled: Boolean, roomLockedNoisy: Boolean = false): Int {
        val base = basePeakFloor(ambient, settled)
        val f = effectiveQuietFactor(ambient, settled, roomLockedNoisy)
        val relaxed = if (f <= 0.0) base else {
            val quiet = quietPeakFloor(ambient, settled)
            Math.round(base + (quiet - base) * f).toInt()
        }
        return Math.max(relaxed, physicalMinPeak(ambient))
    }

    /**
     * KeywordSpotter 입력 정규화 기준(divisor).
     *  - v3.5.0: max(6800, framePeak, amb×400), 최대 32768
     *  - v3.5.1 조용한 방: max(6800, framePeak) — 배경 기준선을 f 만큼 덜어 낸다.
     *    (배경 100 인 방에서도 작은 발화가 6800 기준으로 정규화되어 모델에 들어간다)
     */
    fun inputDivisor(ambientBefore: Double, framePeak: Int, settled: Boolean, roomLockedNoisy: Boolean = false): Double {
        val f = effectiveQuietFactor(ambientBefore, settled, roomLockedNoisy)
        val noiseScale = ambientBefore.toInt() * NOISY_AMBIENT_SCALE * (1.0 - f)
        val raw = maxOf(NOISY_INPUT_FLOOR, framePeak.toDouble(), noiseScale)
        return raw.coerceAtMost(MAX_DIVISOR)
    }

    /**
     * 조용한 방에서만 적용하는 소프트 게인 목표 배수.
     *  - 배경 학습 후 + 발화 프레임(frameRms ≥ max(12, amb×1.8)) 일 때만
     *  - 정규화 RMS 가 QUIET_NORMALIZE_RMS(0.09) 가 되는 배수 (1.0 ~ 1+3×f 배)
     *  - 시끄러운 방·학습 전·조용한 배경 프레임은 1.0 (증폭 없음)
     */
    fun targetGain(ambientBefore: Double, frameRms: Double, divisor: Double, settled: Boolean, roomLockedNoisy: Boolean = false): Double {
        if (!settled || roomLockedNoisy) return 1.0
        val f = quietFactor(ambientBefore)
        if (f <= 0.0) return 1.0
        if (frameRms < Math.max(MIN_SPEECH_FLOOR_RMS, ambientBefore * SPEECH_OVER_AMBIENT)) return 1.0
        val cap = 1.0 + (QUIET_BOOST_MAX - 1.0) * f
        val desired = QUIET_NORMALIZE_RMS * divisor / Math.max(frameRms, 1.0)
        return desired.coerceIn(1.0, cap)
    }

    /** 게인 평활(상승 0.65 · 하강 0.35, v3.2.1 그대로) */
    fun smoothGain(current: Double, target: Double): Double {
        val rate = if (target > current) 0.65 else 0.35
        return current + (target - current) * rate
    }

    /** 피크 클리핑 방지 상한(divisor×0.95/framePeak)을 포함한 최종 게인 (1.0 이상) */
    fun safeGain(quietGain: Double, divisor: Double, framePeak: Int): Double =
        minOf(quietGain, divisor * 0.95 / Math.max(1, framePeak)).coerceAtLeast(1.0)

    /** 호출 판정 결과 */
    data class GateDecision(
        /** 완화 계수가 실제로 열렸는가 (f > 0) — 엔진 로그 "조용한 방 완화" 표시용 */
        val quietZone: Boolean,
        /** 매우 조용한 방(amb < 50)인가 — 물리 바닥(발화 ≥280 · 피크 ≥900) 적용 대상 */
        val veryQuiet: Boolean,
        val factor: Double,
        /** 최소 발화 RMS (v3.6.30: 물리 바닥 보간을 포함한 실제 최소 발화 · amb<50 은 280) */
        val minRms: Int,
        val effectiveDeltaDb: Float,
        /** 최종 피크 하한 — veryQuiet 이면 900 이상 */
        val peakFloor: Int,
        val levelOk: Boolean,
        val peakOk: Boolean,
        val pass: Boolean,
        /** v3.6.29: TV/큰 소음 잠금 상태로 판정했는가 */
        val roomLockedNoisy: Boolean = false,
        /** v3.6.29: 매우 조용한 방 자동 통과가 실제로 통과했는가 (잠금 아님 + 물리 바닥 충족) */
        val quietAutoPass: Boolean = false,
        /** v3.6.29: 매우 조용한 방 물리 바닥 충족 여부 (veryQuiet 이 아니면 항상 true) */
        val floorOk: Boolean = true,
        /** v3.6.29: 배경은 조용한 구간(<150)인데 잠금 때문에 완화가 닫혔는가 — 로그·시험용 */
        val lockBlockedRelief: Boolean = false
    )

    /**
     * 호출 후보 판정.
     *  - 시끄러운 방(amb ≥ 150)은 v3.5.0 과 동일: dB 게이트 설정값 그대로 · adaptiveMinRms=100+2amb · MIN_PEAK=400
     *  - 조용한 방(amb < 150): 완화 계수만큼 dB 게이트·최소 발화 RMS·피크 하한을 낮춘다.
     *  - 매우 조용한 방(amb < 50): dB 게이트 없이 자동 통과하되 v3.6.29 물리 바닥(발화 ≥280 · 피크 ≥900)을 요구한다.
     *  - v3.6.30: 그 물리 바닥은 amb 50~90 에서 보통 조용한 방 기준(170 · 180)으로 선형으로 풀린다 —
     *    RMS 50 경계에서 기준이 900→100 으로 급변하지 않고 이어지며, 08:21:51 같은 발화 229 · 피크 790 은
     *    amb 50~68 구간에서도 계속 차단된다. amb ≥ 90 은 v3.6.29 와 완전히 동일하다.
     *  - roomLockedNoisy=true (v3.6.29 TV/큰 소음 잠금): 완화 계수 0 · 자동 통과 없음 — 순간 배경이 내려가도 완화가 열리지 않는다.
     *  - v3.6.31: dB 게이트 OFF 분기의 최소 발화는 dbGateOffMinUtterRms(amb) — amb 50~90 에서 280 → 0 으로 완만하게 줄어
     *    amb 90(하한 없음) 과 이어진다. ON 분기·amb<50·amb≥90 은 v3.6.30 과 100% 동일하다.
     */
    fun decide(
        utterRms: Double,
        peak: Int,
        amb: Double,
        dbGateEnabled: Boolean,
        userDeltaDb: Float,
        minDeltaDb: Float,
        settled: Boolean,
        cooldownOk: Boolean,
        roomLockedNoisy: Boolean = false
    ): GateDecision {
        val rawQuietZone = isQuietZone(amb)
        val veryQuiet = isVeryQuiet(amb)
        val f = effectiveQuietFactor(amb, settled, roomLockedNoisy)
        val minRms = effectiveMinRms(amb, settled, roomLockedNoisy)
        val effectiveDelta = if (f > 0.0) quietDbGateDelta(userDeltaDb, minDeltaDb, f) else userDeltaDb
        val deltaDb = relativeDb(utterRms, amb)
        // v3.6.29: 매우 조용한 방 물리 바닥 — amb < 50 이면 자동 통과라도 발화 ≥280 · 피크 ≥900 이어야 한다
        val floorOk = !veryQuiet || (utterRms >= VERY_QUIET_MIN_UTTER_RMS && peak >= VERY_QUIET_MIN_PEAK)
        val quietAutoPass = veryQuiet && !roomLockedNoisy && floorOk
        val levelOk = when {
            quietAutoPass -> true
            veryQuiet -> utterRms >= VERY_QUIET_MIN_UTTER_RMS &&
                (!roomLockedNoisy || !dbGateEnabled || deltaDb >= effectiveDelta)
            !dbGateEnabled -> utterRms >= dbGateOffMinUtterRms(amb)
            else -> utterRms >= minRms.toDouble() && deltaDb >= effectiveDelta
        }
        // v3.6.30: peakFloor() 안에 물리 바닥(amb<50: 900 · 50~90: 900→180 선형)이 이미 포함된다
        val pFloor = peakFloor(amb, settled, roomLockedNoisy)
        val peakOk = peak >= pFloor
        return GateDecision(
            quietZone = f > 0.0,
            veryQuiet = veryQuiet,
            factor = f,
            minRms = minRms,
            effectiveDeltaDb = effectiveDelta,
            peakFloor = pFloor,
            levelOk = levelOk,
            peakOk = peakOk,
            pass = cooldownOk && levelOk && peakOk,
            roomLockedNoisy = roomLockedNoisy,
            quietAutoPass = quietAutoPass,
            floorOk = floorOk,
            lockBlockedRelief = roomLockedNoisy && rawQuietZone
        )
    }
}
