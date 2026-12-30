package com.jini.voice

import java.util.Arrays

/**
 * v3.5.5-wake114-eco: Jini-WakeCheck-1.14 `StandbyGate` 이식 (배터리 절약 모드 · Android 의존 없음).
 *
 *  - 절전(eco)은 전원이 연결돼 있지 않을 때만 동작한다 (`eco(enabled, plugged) = enabled && !plugged`).
 *  - 절전 중에는 최근 0.5초(float 8000샘플) 프리롤 링을 계속 채워 두고,
 *    1.6초 이상 조용하면(20ms 묶음마다 배경 floor의 1.45배(최소 6) 초과 소리가 없으면) 잠들어 추론을 멈춘다.
 *  - 잠든 동안 `feed` 이 false 를 돌려주면 호출부(SherpaKwsWakeEngine)는 디코딩을 건너뛰고
 *    0.2초(3200샘플) 묶음으로 읽는다. 소리가 들리면 `resume()` 이 프리롤 링을 그대로 돌려줘 새 스트림에 이어 붙인다.
 *  - 모든 상태는 오디오 워커 스레드 하나에만 속한다. 길이는 모두 16kHz 샘플 수 기준.
 */
class StandbyGate {
    private val history = FloatArray(PRE_ROLL_SAMPLES)
    private var pos = 0
    private var size = 0
    private var hold = 0

    @Volatile
    var asleep: Boolean = false

    var input: Long = 0
    var submitted: Long = 0
    var decodes: Long = 0
    var resumes: Int = 0

    companion object {
        /** 절전 프리롤 링 길이 — 0.5초(16kHz) */
        const val PRE_ROLL_SAMPLES = 8000
        /** 소리가 들린 뒤 깨어 있는 유지 시간 — 1.6초 */
        const val AWAKE_HOLD_SAMPLES = 25600
        /** 절전 진입 전 초기 유지 시간 — 1초 (배경 학습 직후 바로 잠들지 않게) */
        const val INITIAL_HOLD_SAMPLES = 16000
        /** `audible` 이 소리로 보는 20ms 묶음 길이 */
        const val AUDIBLE_STEP_SAMPLES = 320
        /** `audible` 최소 에너지 기준 (배경이 아주 조용할 때) */
        const val AUDIBLE_MIN_LIMIT = 6.0
        /** `audible` 배경 대비 배수 — floor × 1.45 */
        const val AUDIBLE_FLOOR_MULTIPLIER = 1.45

        /** 절전 모드가 켜져 있고(설정) 전원이 연결돼 있지 않을 때만 절전 (1.14 와 동일) */
        @JvmStatic
        fun eco(enabled: Boolean, plugged: Boolean): Boolean = enabled && !plugged

        /** 배터리 절약 모드 설정값 — 자동(배터리 사용 시 · 기본) / 항상 켜기 / 끄기 */
        const val MODE_AUTO = "auto"
        const val MODE_ON = "on"
        const val MODE_OFF = "off"

        /** 설정 3단 + 전원 상태 → 지금 절전(eco)이 동작해야 하는가 (on = 항상 켜기) */
        @JvmStatic
        fun ecoActive(mode: String, plugged: Boolean): Boolean = when (mode) {
            MODE_ON -> true
            MODE_OFF -> false
            else -> !plugged
        }

        /**
         * 이 프레임에 (20ms 묶음 기준) 배경 floor 의 1.45배(최소 6)를 넘는 소리가 있는가.
         */
        @JvmStatic
        fun audible(raw: ShortArray, n: Int, floor: Double): Boolean {
            val limit = Math.max(AUDIBLE_MIN_LIMIT, AUDIBLE_FLOOR_MULTIPLIER * floor)
            var off = 0
            while (off < n) {
                val end = Math.min(n, off + AUDIBLE_STEP_SAMPLES)
                var energy = 0.0
                for (i in off until end) {
                    val v = raw[i].toDouble()
                    energy += v * v
                }
                if (energy >= (end - off) * limit * limit) return true
                off += AUDIBLE_STEP_SAMPLES
            }
            return false
        }
    }

    /**
     * @return true = 모델(KWS)에 보낼 프레임. false = 잠든 상태(디코딩·전송 생략).
     */
    fun feed(eco: Boolean, settled: Boolean, raw: ShortArray, n: Int, floor: Double): Boolean {
        input += n
        if (!eco || !settled) {
            hold = INITIAL_HOLD_SAMPLES
            return true
        }
        if (audible(raw, n, floor)) {
            hold = AWAKE_HOLD_SAMPLES
            return true
        }
        if (hold > 0) {
            hold = Math.max(0, hold - n)
            return true
        }
        asleep = true
        return false
    }

    /** 정규화된 float 프레임을 프리롤 링에 기억한다. */
    fun remember(samples: FloatArray) {
        for (x in samples) {
            history[pos] = x
            pos = (pos + 1) % history.size
        }
        size = Math.min(history.size, size + samples.size)
    }

    /** 잠들기 전 0.5초 프리롤을 시간순으로 돌려주고 잠을 깬다. */
    fun resume(): FloatArray {
        val frames = FloatArray(size)
        for (i in 0 until size) frames[i] = history[(pos + history.size - size + i) % history.size]
        if (asleep) resumes++
        asleep = false
        submitted += size
        return frames
    }

    fun reset() {
        Arrays.fill(history, 0f)
        size = 0
        pos = 0
        hold = 0
        asleep = false
    }

    /** 로그·진단용 요약 (1.14 와 같은 문구) */
    fun report(eco: Boolean): String =
        (if (eco) "절전" else "일반") + " · 대기 입력 " + input / 16 + "ms · 모델 입력 " + submitted / 16 +
            "ms · 추론 " + decodes + "회 · 재개 " + resumes + "회"
}
