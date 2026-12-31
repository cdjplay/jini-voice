package com.jini.voice

import java.util.Arrays

/**
 * v3.5.5-wake114-eco: Jini-WakeCheck-1.14 `QuietCommand` 이식 (명령 문장 3단계 보정 · Android 의존 없음).
 *
 *  - 한 번의 명령만 담당한다. (생성자 ambient = 호출 직전 배경 RMS — TTS·발화와 무관하게 유지)
 *  - [apply]: 실시간 프레임에 게인을 적용하고 원음(PCM16)을 recent 링(21초)에 보관.
 *  - [retry]: 원음(PCM16) 기준 2차 재인식 — 20ms 에너지 분포에서 바닥을 빼고 3/4 분위 기준으로 한 번에 키워
 *             부드러운 리미터(0.70 + 0.28·tanh)로 넘긴다. 앞부분(안내 프롬프트 구간 lead)은 제외.
 *  - [localRetry]: 3차 구간별 음량 보정 — 20ms 프레임마다 앞뒤 0.2초의 80% 분위를 기준으로 게인을 다시 잡아
 *             "앞의 큰 소리가 뒤의 작은 말을 묻지 않게" tanh 로 누른다. 안내 꼬리(lead)는 버리고 나머지는 전부 유지.
 *
 * v3.6.1-capture-fix (2026-12-31 08:55~08:58 실사고 수정 — `QuietCommand.apply` 실시간 게인만 교체, retry/localRetry 는 그대로):
 *  실사고: ① 배경이 호출 순간 값(253.1)으로 대화 내내 고정된 채 실제 방 바닥은 30 이었고
 *          ② 조용한 방(배경 30.1)에서 `배경×1.8`(54) 넘는 숨소리·음절 꼬리까지 ×4 게인 + ÷6800 정규화로 **실효 19.2배**
 *             까지 증폭됐으며 ③ 큰 말 프레임은 `divisor = framePeak` 로 매 프레임 피크가 정확히 1.00 이 되도록 정규화돼
 *             (실효 게인 19배↔2배, 100ms 마다 출렁) 오프라인 STT 가 "아"(1자)·0자로 무너졌다.
 *  고친 방식(1.14 의 3단계 재인식 구조는 유지, 1차 실시간 처리만 안정화):
 *   1) 배경 바닥은 호출 때 받은 ambient 를 힌트로만 쓰고 **min(ambient, 최근 프레임 RMS 의 20% 분위)**로 직접 잰다
 *      (호출 배경이 낡았거나 부풀려져도 1초 안에 실제 바닥으로 수렴하고, 링이 말소리로만 차도 힌트가 바닥을 지킨다). → [floorRms]
 *   2) 발화 프레임(`rms ≥ max(100, 바닥×2.2)`)만 레벨 추정에 쓰고, **캡처 전체에 하나의 완만한 게인**
 *      (목표 0.10 RMS · 1.0~[MAX_TOTAL_GAIN] 배 · 올라갈 때 0.15/내려갈 때 0.35 평활)을 적용한다.
 *      배경·숨소리·꼬리 프레임은 게인을 올리지 않고, `바닥×게인 ≤ 0.012`(−38dBFS) 로 묶어 배경이 말소리처럼 커지지 않는다.
 *   3) 프레임별 피크 정규화(`÷framePeak`, 피크=1.00) 제거. 대신 이 프레임 피크가 [PEAK_LIMIT](0.95)을 넘을 때만
 *      그 프레임 게인을 낮추는 **투명 리미터**(1.0 미만 허용 — v3.5.5 의 `coerceAtLeast(1.0)` 은 0.95 피크 상한을 무력화했다).
 *   4) [maxScale] 은 이제 "원음 대비 실제 최대 게인"(≤ [MAX_TOTAL_GAIN]) — 로그 "최대 N배"가 실제 적용 배수다.
 *   5) [tailAmbient] — 캡처 꼬리 무음(마지막 1.2초)의 20% 분위 원음 RMS. 연속 대화의 다음 문장 배경으로 쓴다.
 *   6) [minGain] · [maxGain] · [limitedFrames] · [peakOut] · [voicedFrames] · [totalFrames] · [floorRms] — 원음 진단 로그용.
 */
class QuietCommand(ambient: Double) {
    val ambient: Double = Math.max(0.0, ambient)
    private var gain: Double = 1.0

    var lastRms: Double = 0.0
        private set
    /** 원음 대비 실제 적용된 최대 게인(배) — 로그 "최대 %.1f배" */
    var maxScale: Double = 0.0
    /** 원음 최대 프레임 RMS */
    var maxRms: Double = 0.0
    /** 원음 최대 |샘플| (0~32768) */
    var maxPeak: Int = 0
        private set
    var nonzeroFrames: Int = 0
    var voiceFrames: Int = 0
    var used: Int = 0

    /** v3.6.1-capture-fix: 현재 게인(원음 대비 배) · 프레임에 적용된 게인 범위 */
    var gainNow: Double = 1.0
        private set
    var minGain: Double = 1.0
        private set
    var maxGain: Double = 1.0
        private set
    /** 처리 후 최대 |값| (0~1) */
    var peakOut: Double = 0.0
        private set
    /** 리미터가 이 프레임 게인을 깎은 프레임 수 */
    var limitedFrames: Int = 0
        private set
    /** 발화 프레임 수 / 전체 프레임 수 */
    var voicedFrames: Int = 0
        private set
    var totalFrames: Int = 0
        private set
    /** 자체 측정 배경 바닥 RMS (최근 프레임 20% 분위 · 프레임이 모이기 전에는 ambient) */
    var floorRms: Double = Math.max(0.0, ambient)
        private set

    private var voiceRms: Double = 0.0
    private val floorRing = DoubleArray(FLOOR_RING)
    private var floorPos: Int = 0
    private var floorCount: Int = 0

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

    /**
     * 실시간 프레임 처리 — 캡처 전체에 하나의 완만한 게인(원음 대비 1.0~[MAX_TOTAL_GAIN] 배)을 적용한 float 배열을
     * 돌려주고 원음(PCM16)을 recent 에 쌓는다. (v3.6.1-capture-fix: 프레임별 피크 정규화·과증폭 제거)
     */
    fun apply(pcm: ShortArray, n: Int): FloatArray {
        if (n <= 0 || n > pcm.size) throw IllegalArgumentException("PCM length")
        var peak = 0
        var power = 0.0
        for (i in 0 until n) {
            val v = pcm[i].toInt()
            val a = Math.abs(v)
            if (a > peak) peak = a
            power += v.toDouble() * v.toDouble()
        }
        if (peak > 0) nonzeroFrames++
        val rms = Math.sqrt(power / n)
        lastRms = rms
        maxRms = Math.max(rms, maxRms)
        if (peak > maxPeak) maxPeak = peak
        totalFrames++

        // 1) 자체 배경 바닥 — min(호출 ambient 힌트, 최근 프레임 RMS 20% 분위).
        //    · ambient 가 낡아 높으면(253.1) 링 분위가 실제 바닥(30)으로 끌어내리고,
        //    · ambient 가 실제 바닥(30)인데 링이 말소리로만 차도(소곤소곤 계속 말함) 힌트가 바닥을 지킨다.
        floorRing[floorPos] = rms
        floorPos = (floorPos + 1) % FLOOR_RING
        if (floorCount < FLOOR_RING) floorCount++
        floorRms = if (floorCount >= MIN_FLOOR_FRAMES) {
            val ringFloor = percentile(floorRing, floorCount, FLOOR_PERCENTILE)
            if (ambient > 0.0) Math.min(ambient, ringFloor) else ringFloor
        } else ambient

        // 2) 발화 프레임만 레벨 추정·게인 갱신 — 배경·숨소리·꼬리는 게인을 올리지 않는다
        val voiced = rms >= Math.max(MIN_VOICED_RMS, floorRms * VOICED_OVER_FLOOR)
        if (voiced) {
            voicedFrames++
            voiceFrames++
            voiceRms = if (voiceRms <= 0.0) rms else Math.max(rms, voiceRms * VOICE_LEVEL_DECAY)
            val target = (TARGET_VOICED_RMS * 32768.0 / Math.max(voiceRms, 1.0)).coerceIn(1.0, MAX_TOTAL_GAIN)
            val floorCap = (FLOOR_CEILING * 32768.0 / Math.max(floorRms, 1.0)).coerceAtLeast(1.0)
            val goal = Math.min(target, floorCap)
            gain += (goal - gain) * (if (goal > gain) GAIN_UP_RATE else GAIN_DOWN_RATE)
            gain = gain.coerceIn(1.0, MAX_TOTAL_GAIN)
        }
        gainNow = gain

        // 3) 투명 리미터 — 이 프레임 피크가 PEAK_LIMIT(0.95)을 넘지 않을 때만 그 프레임 게인을 낮춘다 (1.0 미만 허용)
        val limitGain = if (peak > 0) PEAK_LIMIT * 32768.0 / peak else MAX_TOTAL_GAIN
        val frameGain = Math.min(gain, limitGain)
        if (peak > 0) {
            if (frameGain < gain) limitedFrames++
            if (frameGain > maxScale) maxScale = frameGain
            if (gain > maxGain) maxGain = gain
            if (gain < minGain) minGain = gain
        }

        val out = FloatArray(n)
        val k = frameGain / 32768.0
        for (i in 0 until n) {
            val v = pcm[i] * k
            out[i] = v.toFloat()
            val a = Math.abs(v)
            if (a > peakOut) peakOut = a
        }

        // 원음(PCM16) 보관 — 2·3차 재인식은 항상 이 원음에서 다시 한다
        val keep = Math.min(n, recent.size - used)
        System.arraycopy(pcm, 0, recent, used, keep)
        used += keep
        return out
    }

    /**
     * v3.6.1-capture-fix: 캡처 꼬리(마지막 1.2초)의 20% 분위 원음 RMS — 다음 문장 캡처의 배경(ambient) 추정 갱신용.
     * 캡처가 말소리로 끝났다면(꼬리가 조용하지 않으면) 이전 배경보다 낮아지지 않으므로 그대로 쓰면 된다.
     * 자료가 0.4초 미만이면 -1.0.
     */
    fun tailAmbient(): Double {
        if (used < TAIL_MIN_SAMPLES) return -1.0
        val from = Math.max(0, used - TAIL_SAMPLES)
        val frames = (used - from + FRAME_20MS - 1) / FRAME_20MS
        val energy = DoubleArray(frames)
        var c = 0
        var off = from
        while (off < used) {
            val end = Math.min(used, off + FRAME_20MS)
            var ss = 0.0
            for (j in off until end) {
                val v = recent[j].toDouble()
                ss += v * v
            }
            energy[c++] = Math.sqrt(ss / (end - off))
            off += FRAME_20MS
        }
        if (c <= 0) return -1.0
        Arrays.sort(energy)
        return energy[(c - 1) / 5]
    }

    private fun percentile(src: DoubleArray, count: Int, p: Double): Double {
        val n = Math.min(count, src.size)
        if (n <= 0) return 0.0
        val copy = src.copyOf(n)
        Arrays.sort(copy)
        val idx = Math.floor(p * (n - 1)).toInt().coerceIn(0, n - 1)
        return copy[idx]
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

        // ── v3.6.1-capture-fix: 실시간 게인 상수 ──
        /** 발화 프레임 RMS 목표 (0~1 스케일 · 3277 int16) — 정상 말소리를 약 0.10 RMS 로 맞춘다 */
        const val TARGET_VOICED_RMS = 0.10
        /** 원음 대비 최대 게인 (≈ +12dB). 실사고의 실효 19.2배 같은 과증폭 금지 */
        const val MAX_TOTAL_GAIN = 4.0
        /** 이 RMS 미만은 발화 프레임으로 보지 않는다 (절대 바닥) */
        const val MIN_VOICED_RMS = 100.0
        /** 발화 판정: 자체 배경 바닥 × 이 배율 이상 */
        const val VOICED_OVER_FLOOR = 2.2
        /** 배경이 증폭돼 말소리처럼 커지지 않도록: 바닥 × 게인 ≤ 0.012 (−38dBFS) */
        const val FLOOR_CEILING = 0.012
        /** 출력 피크 상한 (투명 리미터) */
        const val PEAK_LIMIT = 0.95
        /** 자체 배경 바닥 링 크기 (최근 프레임 수 — 100ms 프레임 기준 5초) */
        const val FLOOR_RING = 50
        /** 자체 배경 바닥 추정에 필요한 최소 프레임 수 */
        const val MIN_FLOOR_FRAMES = 8
        /** 자체 배경 바닥 분위 (20%) */
        const val FLOOR_PERCENTILE = 0.20
        /** 발화 레벨 평활 — 상승은 최댓값 즉시, 하강은 이 배율로 천천히 */
        const val VOICE_LEVEL_DECAY = 0.97
        /** 게인 평활 — 올라갈 때 0.15, 내려갈 때 0.35 */
        const val GAIN_UP_RATE = 0.15
        const val GAIN_DOWN_RATE = 0.35
        /** 꼬리 배경 추정 구간 (1.2초 = 19200샘플) */
        const val TAIL_SAMPLES = 19200
        /** 꼬리 배경 추정 최소 길이 (0.4초 = 6400샘플) */
        const val TAIL_MIN_SAMPLES = 6400
    }
}
