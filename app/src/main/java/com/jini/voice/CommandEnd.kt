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
 *      · 그 밖에 상한(24초 루프)에서 멈추면 "처리 시간 상한"
 */
class CommandEnd {
    var samples: Int = 0
    var active: Int = 0
    var quiet: Int = 0
    var nonzero: Int = 0
    var maxChars: Int = 0
    var reason: String = "처리 시간 상한"
        private set

    /** @return true = 수집 종료 */
    fun feed(n: Int, rms: Double, ambient: Double, chars: Int, endpoint: Boolean): Boolean {
        samples += n
        maxChars = Math.max(maxChars, chars)
        if (rms > 0.0) nonzero += n
        val sound = rms >= Math.max(MIN_SOUND_RMS, SOUND_OVER_AMBIENT * ambient)
        if (sound) {
            quiet = 0
            if (samples > SOUND_SKIP_SAMPLES) active += n
        } else {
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
        /** 소리 프레임 최소 RMS (배경이 아주 조용할 때) */
        const val MIN_SOUND_RMS = 9.0
        /** 소리 프레임: 배경 RMS × 1.48 이상 */
        const val SOUND_OVER_AMBIENT = 1.48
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
    }
}
