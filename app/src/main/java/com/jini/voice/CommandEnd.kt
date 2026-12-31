package com.jini.voice

/**
 * v3.5.5-wake114-eco: Jini-WakeCheck-1.14 `CommandEnd` 이식 (명령 문장 끝 판정 · Android 의존 없음).
 *
 *  - 16kHz 샘플 수 기준. 에너지만으로 마이크 데이터를 버리지 않는다 (판정만 한다).
 *  - 종료 조건 (1.14 와 동일):
 *      · 전체 20초 상한 → "20초 상한"
 *      · 글자가 있고 문장 종료(endpoint) + 1.2초 조용 → "문장 종료"
 *      · 글자가 있고 2초 조용 → "무음 2초"
 *      · 글자가 아직 없고, 4초 이상 + 신호 0.3초 이상 + 2.5초 조용 → "신호 후 무음"
 *      · 9초 이상 + 결과 없음 + 1초 조용 → "9초 결과 없음"
 *      · 그 밖에 상한(24초 루프)에서 멈추면 → "처리 시간 상한"
 *
 * v3.6.2-online-stt (실사고 2026-12-31 09:39:32 · 09:39:59 · 09:40:37 — 20초 멈춤 수정):
 *  실사고: 배경 32.9 인 조용한 방에서 옛 소리 문턱 `1.48×32.9=48.7` 이 방 바닥의 미세한 숨·잡음까지 '소리'로 세어
 *  quiet 가 2초를 채우지 못하고 세 번 모두 20초 상한까지 기다렸다. 실제 발화는 17~27/201 프레임(약 1~2초), 신호 13~15.9초.
 *  고침: 조용한 방([QuietWakePolicy.QUIET_ROOM_RMS] 미만 · TV 꺼짐)에서는 **자체 측정 바닥 × 2.2**(최소 100)을
 *  '발화(voiced)' 문턱으로 쓴다 — [QuietCommand] 의 발화 판정(`max(100, floorRms×2.2)`)과 같은 값이라 로그의 `발화 N/M프레임` 과
 *  `신호 Xms` 가 같은 기준이 된다. 바닥은 [QuietCommand.floorRms] 를 받거나(없으면 ambient) ambient 이하로 묶는다.
 *  시끄러운 방(배경 ≥ 150 · TV 켜짐)은 1.14 원래 문턱(1.48×배경) 그대로다.
 *  → 말이 끝나면 2.0초 뒤 "무음 2초"(글자 있음) 또는 2.5초 뒤 "신호 후 무음"으로 바로 끝나고, 20초 상한은 진짜 안전망으로만 남는다.
 *
 * v3.6.13 (P1-3) — TV·배경 소음이 있는 '높은 바닥' 환경의 발화 끝 판정:
 *  실사고(2026-12-31 20:48~20:54 · TV 켜짐): 10회 중 7회가 20초 상한. 사용자가 말을 멈춰도 TV 대사가 계속
 *  문턱(2.2×바닥)을 넘어 "무음 2초"가 시작되지 않았다.
 *  고침(마이크 감도·20초 상한은 그대로): 바닥이 높을 때(floor ≥ [ELEVATED_FLOOR_RMS] 60 — 조용한 방 바닥은 보통 30~52)
 *  **앞쪽 발화 수준([foregroundLevelRms])을 기억**하고, 그 수준보다 [ELEVATED_RETURN_RATIO] 0.5배(−6dB) 이하로 내려온
 *  프레임은 소리가 문턱보다 커도 "배경으로 돌아간 것"으로 보고 조용함(quiet)으로 센다.
 *  → 사용자가 말을 끝내고 TV 소리만 남으면 2초 뒤 정상 종료(20초 상한 아님).
 *  → 말이 이어지는 동안에는 수준이 유지되어 끝나지 않는다. 조용한 방(바닥 < 60)에서는 이 규칙을 쓰지 않는다 —
 *  느리게·쉬면서 말하는 사람을 끊지 않는다.
 */
class CommandEnd {
    var samples: Int = 0
    var active: Int = 0
    var quiet: Int = 0
    var nonzero: Int = 0
    var maxChars: Int = 0
    var reason: String = "처리 시간 상한"
        private set

    /** 마지막 프레임에 쓴 발화 문턱 (로그·시험용) */
    var lastThreshold: Double = 0.0
        private set
    /** 발화(voiced) 프레임 수 / 전체 프레임 수 */
    var voicedFrames: Int = 0
        private set
    var totalFrames: Int = 0
        private set
    /** v3.6.13 (P1-3): 높은 바닥(TV·배경 소음) 모드가 켜졌는가 (floor ≥ [ELEVATED_FLOOR_RMS]) */
    var elevatedFloor: Boolean = false
        private set
    /** v3.6.13 (P1-3): 기억 중인 앞쪽 발화 수준(RMS) · 0 이면 아직 발화 없음 */
    var foregroundLevelRms: Double = 0.0
        private set
    /** v3.6.13 (P1-3): 앞쪽 발화 수준 대비 −6dB 이하로 내려와 '배경으로 돌아간' 것으로 센 프레임 수 */
    var returnedFrames: Int = 0
        private set

    /** @param floor v3.6.2: 자체 측정 배경 바닥(QuietCommand.floorRms). 0 이하면 ambient 를 쓴다. */
    /** @return true = 수집 종료 */
    fun feed(n: Int, rms: Double, ambient: Double, chars: Int, endpoint: Boolean, floor: Double = -1.0): Boolean {
        samples += n
        maxChars = Math.max(maxChars, chars)
        if (rms > 0.0) nonzero += n
        totalFrames++
        val th = voiceThreshold(ambient, floor)
        lastThreshold = th
        // v3.6.13 (P1-3): 바닥이 높은(TV·배경 소음) 환경인지 — 조용한 방 바닥은 보통 30~52
        val base = if (floor > 0.0) floor else Math.max(ambient, 0.0)
        elevatedFloor = base >= ELEVATED_FLOOR_RMS
        val sound = rms >= th
        // 앞쪽 발화(바닥보다 3배 = 약 +9.5dB 이상)가 있었고 지금 프레임이 그 수준보다 −6dB 이상 낮으면 TV·배경으로 돌아간 것으로 본다
        val foregroundSeen = elevatedFloor && foregroundLevelRms > 0.0 && foregroundLevelRms >= base * ELEVATED_SPEECH_OVER_FLOOR
        val returned = foregroundSeen && rms <= foregroundLevelRms * ELEVATED_RETURN_RATIO
        if (sound && !returned) {
            if (elevatedFloor) {
                foregroundLevelRms = if (foregroundLevelRms <= 0.0) rms else Math.max(rms, foregroundLevelRms * ELEVATED_LEVEL_DECAY)
            }
            voicedFrames++
            quiet = 0
            if (samples > SOUND_SKIP_SAMPLES) active += n
        } else {
            if (returned) returnedFrames++
            quiet += n
        }
        val stop: Boolean
        when {
            samples >= MAX_SAMPLES -> {
                reason = "20초 상한"
                stop = true
            }
            chars > 0 && endpoint && quiet >= ENDPOINT_QUIET_SAMPLES -> {
                reason = "문장 종료"
                stop = true
            }
            chars > 0 && quiet >= SILENCE_QUIET_SAMPLES -> {
                reason = "무음 2초"
                stop = true
            }
            chars == 0 && samples >= SIGNAL_WAIT_SAMPLES && active >= SIGNAL_ACTIVE_SAMPLES && quiet >= SIGNAL_QUIET_SAMPLES -> {
                reason = "신호 후 무음"
                stop = true
            }
            samples >= NO_RESULT_SAMPLES && maxChars == 0 && quiet >= NO_RESULT_QUIET_SAMPLES -> {
                reason = "9초 결과 없음"
                stop = true
            }
            else -> stop = false
        }
        return stop
    }

    companion object {
        /** 소리 프레임 최소 RMS (배경이 아주 조용할 때 · 시끄러운 방 문턱) */
        const val MIN_SOUND_RMS = 9.0
        /** 소리 프레임: 배경 RMS × 1.48 이상 (시끄러운 방 ≥ 150 · 1.14 그대로) */
        const val SOUND_OVER_AMBIENT = 1.48
        /** v3.6.2: 조용한 방(<150) 발화 문턱 — QuietCommand 와 같은 값 (최소 100 · 바닥 × 2.2) */
        const val MIN_VOICED_RMS = QuietCommand.MIN_VOICED_RMS
        const val VOICED_OVER_FLOOR = QuietCommand.VOICED_OVER_FLOOR
        /** 첫 0.2초(3200샘플)는 active 누적에서 제외 */
        const val SOUND_SKIP_SAMPLES = 3200
        /** 20초 상한 */
        const val MAX_SAMPLES = 320000
        /** 문장 종료(endpoint) 뒤 1.2초 조용 */
        const val ENDPOINT_QUIET_SAMPLES = 19200
        /** 글자 있는 뒤 2.0초 조용 */
        const val SILENCE_QUIET_SAMPLES = 32000
        /** 신호 후 무음: 4초 이상 · 신호 0.3초 이상 · 2.5초 조용 */
        const val SIGNAL_WAIT_SAMPLES = 64000
        const val SIGNAL_ACTIVE_SAMPLES = 4800
        const val SIGNAL_QUIET_SAMPLES = 40000
        /** 9초 결과 없음 */
        const val NO_RESULT_SAMPLES = 144000
        const val NO_RESULT_QUIET_SAMPLES = 16000
        // ── v3.6.13 (P1-3): 높은 바닥(TV·배경 소음) 발화 끝 판정 ──
        /** 이 바닥 RMS 이상이면 TV·배경 소음이 깔린 '높은 바닥'으로 본다 (조용한 방 바닥 30~52 · TV 켜짐 실측 82~139) */
        const val ELEVATED_FLOOR_RMS = 60.0
        /** 바닥보다 이만큼(배) 높은 소리가 들어와야 '앞쪽 발화'로 인정한다 (3배 ≈ +9.5dB) */
        const val ELEVATED_SPEECH_OVER_FLOOR = 3.0
        /** 앞쪽 발화 수준보다 이 비율(0.5 = −6dB) 이하로 내려오면 배경으로 돌아간 것으로 본다 */
        const val ELEVATED_RETURN_RATIO = 0.5
        /** 앞쪽 발화 수준 기억의 프레임당 감쇠 (100ms 프레임 · 0.97 → 1초에 약 −1.3dB) */
        const val ELEVATED_LEVEL_DECAY = 0.97

        /**
         * v3.6.2-online-stt: 프레임이 '발화(소리)'인지 가르는 문턱.
         *  - 조용한 방(ambient < 150): `max(100, 바닥×2.2)` — 바닥 = min(ambient, floor) (floor≤0 이면 ambient).
         *    배경 32.9 → 72.4 가 아니라 최소 100 → 실제 말소리(보통 수백~수천)만 발화로 센다.
         *  - 시끄러운 방(ambient ≥ 150 · TV 켜짐): `max(9, 1.48×ambient)` — 1.14 그대로.
         */
        fun voiceThreshold(ambient: Double, floor: Double): Double {
            if (ambient < QuietWakePolicy.QUIET_ROOM_RMS) {
                val f = if (floor > 0.0) Math.min(Math.max(ambient, 0.0), floor) else Math.max(ambient, 0.0)
                return Math.max(MIN_VOICED_RMS, VOICED_OVER_FLOOR * f)
            }
            return Math.max(MIN_SOUND_RMS, SOUND_OVER_AMBIENT * ambient)
        }
    }
}
