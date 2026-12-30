package com.jini.voice

import java.util.Arrays

/**
 * v3.5.5-wake114-eco: Jini-WakeCheck-1.14 `QuietCommand` 이식 (명령 문장 3단계 보정 · Android 의존 없음).
 *
 *  - 한 번의 명령만 담당한다. (생성자 ambient = 호출 직전 배경 RMS — TTS·발화와 무관하게 유지)
 *  - [apply]: 실시간 프레임에 QuietWakePolicy 정규화·소프트 게인을 적용하고 원음(PCM16)을 recent 링(21초)에 보관.
 *  - [retry]: 원음(PCM16) 기준 2차 재인식 — 20ms 에너지 분포에서 바닥을 빼고 3/4 분위 기준으로 한 번에 키워
 *             부드러운 리미터(0.70 + 0.28·tanh)로 넘긴다. 앞부분(안내 프롬프트 구간 lead)은 제외.
 *  - [localRetry]: 3차 구간별 음량 보정 — 20ms 프레임마다 앞뒤 0.2초의 80% 분위를 기준으로 게인을 다시 잡아
 *             "앞의 큰 소리가 뒤의 작은 말을 묻지 않게" tanh 로 누른다. 안내 꼬리(lead)는 버리고 나머지는 전부 유지.
 */
class QuietCommand(ambient: Double) {
    val ambient: Double = Math.max(0.0, ambient)
    private var gain: Double = 1.0

    var lastRms: Double = 0.0
        private set
    var maxScale: Double = 0.0
    var maxRms: Double = 0.0
    var nonzeroFrames: Int = 0
    var voiceFrames: Int = 0
    var used: Int = 0

    /** 최근 원음 PCM16 — 21초(336000샘플) */
    private val recent = ShortArray(RECENT_CAPACITY)

    /** 2차 재인식에 쓴 원음 배율(로그용) */
    var retryScale: Double = 0.0
    /** 재인식을 건너뛴 이유 (로그용) */
    var skip: String = "입력 없음"

    fun retry(): FloatArray? = retry(0)

    /** 원음 기준 2차 재인식용 float 배열. lead = 안내 프롬프트 구간 샘플 수(제외). */
    fun retry(lead: Int): FloatArray? {
        if (lead < 0 || lead > used) throw IllegalArgumentException()
        if (used == lead || nonzeroFrames == 0) {
            skip = "입력 전체 0"
            return null
        }
        val energy = DoubleArray((used - lead + FRAME_20MS - 1) / FRAME_20MS)
        var count = 0
        var off = lead
        while (off < used) {
            val end = Math.min(used, off + FRAME_20MS)
            var ss = 0.0
            for (j in off until end) {
                val v = recent[j].toDouble()
                ss += v * v
            }
            energy[count++] = Math.sqrt(ss / (end - off))
            off += FRAME_20MS
        }
        Arrays.sort(energy)
        val floor = energy[count / 5]
        val threshold = Math.max(4.0, 1.55 * floor)
        var lo = 0
        while (lo < count && energy[lo] < threshold) lo++
        if (count - lo < 4) {
            skip = "유효 신호 80ms 미만"
            return null
        }
        val ref = energy[lo + (count - lo - 1) * 3 / 4]
        retryScale = Math.max(0.25, Math.min(120.0, 0.07 * 32768 / Math.max(1.0, ref)))
        val out = FloatArray(used)
        for (i in 0 until used) {
            var v = recent[i] * retryScale / 32768.0
            val x = Math.abs(v)
            if (x > SOFT_LIMIT_KNEE) v = Math.copySign(SOFT_LIMIT_KNEE + (SOFT_LIMIT_RANGE) * Math.tanh((x - SOFT_LIMIT_KNEE) / SOFT_LIMIT_RANGE), v)
            out[i] = v.toFloat()
        }
        return out
    }

    /** 3차 재인식용 — 안내 꼬리(lead)를 버리고 남은 전부를 구간별 게인으로 보정. */
    fun localRetry(lead: Int): FloatArray? {
        val n = used - lead
        if (n < MIN_LOCAL_SAMPLES) return null
        val frames = (n + FRAME_20MS - 1) / FRAME_20MS
        val rms = DoubleArray(frames)
        for (i in 0 until frames) {
            val start = lead + i * FRAME_20MS
            val end = Math.min(start + FRAME_20MS, used)
            var e = 0.0
            for (j in start until end) {
                val v = recent[j].toDouble()
                e += v * v
            }
            rms[i] = Math.sqrt(e / (end - start))
        }
        val sorted = rms.copyOf()
        Arrays.sort(sorted)
        val floor = sorted[frames / 5]
        var voiced = 0
        for (v in rms) if (v >= Math.max(5.0, 1.45 * floor)) voiced++
        if (voiced < MIN_LOCAL_VOICED_FRAMES) return null
        val out = FloatArray(n)
        var prev = 1.0
        for (i in 0 until frames) {
            val local = rms.copyOfRange(Math.max(i - 10, 0), Math.min(i + 11, frames))
            Arrays.sort(local)
            val ref = local[(local.size - 1) * 4 / 5]
            var scale = Math.min(60.0, 2100.0 / Math.max(1.0, Math.max(ref, 3 * floor)))
            if (ref < Math.max(5.0, 1.25 * floor)) scale = Math.min(scale, 2.0)
            if (i == 0) prev = scale
            var j = 0
            while (j < FRAME_20MS && i * FRAME_20MS + j < n) {
                val g = prev + (scale - prev) * (j + 1) / FRAME_20MS
                out[i * FRAME_20MS + j] = Math.tanh(recent[lead + i * FRAME_20MS + j] * g / 32768.0).toFloat()
                j++
            }
            prev = scale
        }
        return out
    }

    fun clear() {
        Arrays.fill(recent, 0)
        used = 0
    }

    /** 실시간 프레임 처리 — 정규화·소프트 게인 적용 float 배열을 돌려주고 원음을 recent 에 쌓는다. */
    fun apply(pcm: ShortArray, n: Int): FloatArray {
        if (n <= 0 || n > pcm.size) throw IllegalArgumentException("PCM length")
        var peak = 0
        var power = 0.0
        for (i in 0 until n) {
            val v = pcm[i].toInt()
            peak = Math.max(peak, Math.abs(v))
            power += v.toDouble() * v.toDouble()
        }
        if (peak > 0) nonzeroFrames++
        val rms = Math.sqrt(power / n)
        lastRms = rms
        maxRms = Math.max(rms, maxRms)
        val divisor = QuietWakePolicy.inputDivisor(ambient, peak, true)
        val target = QuietWakePolicy.targetGain(ambient, rms, divisor, true)
        gain = QuietWakePolicy.smoothGain(gain, target)
        val safe = QuietWakePolicy.safeGain(gain, divisor, peak)
        if (peak > 0) maxScale = Math.max(maxScale, 32768.0 * safe / divisor)
        val out = FloatArray(n)
        for (i in 0 until n) {
            val v = pcm[i].toDouble() / divisor * safe
            out[i] = (if (v > 1.0) 1.0 else if (v < -1.0) -1.0 else v).toFloat()
        }
        if (rms >= Math.max(12.0, ambient * 1.8)) voiceFrames++
        val keep = Math.min(n, recent.size - used)
        System.arraycopy(pcm, 0, recent, used, keep)
        used += keep
        return out
    }

    companion object {
        /** 원음 보관 상한 — 21초(336000샘플) */
        const val RECENT_CAPACITY = 336000
        /** 20ms = 320샘플 */
        const val FRAME_20MS = 320
        /** 2차 재인식 리미터 무릎값 */
        const val SOFT_LIMIT_KNEE = 0.70
        /** 2차 재인식 리미터 폭 */
        const val SOFT_LIMIT_RANGE = 0.28
        /** 3차 재인식 최소 길이 (0.1초 = 1600샘플) */
        const val MIN_LOCAL_SAMPLES = 1600
        /** 3차 재인식 최소 유효 프레임 수 */
        const val MIN_LOCAL_VOICED_FRAMES = 5
    }
}
