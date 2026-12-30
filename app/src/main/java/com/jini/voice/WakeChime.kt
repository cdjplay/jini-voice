package com.jini.voice

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * v3.5.6-chime: 호출 응답음(시작음) 선택 · 볼륨 · 파형 합성 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  - dingdong (기본): "딩동 (부드러운 2음)" — G5 784Hz → E5 659Hz, 부드러운 사인 + 배음 엔벨로프, 260ms
 *  - tingting       : "띵띵 (경쾌한 2음)" — A5 880Hz 두 번(2연타), 짧고 또렷한 엔벨로프, 210ms
 *  - beep           : "기존 단음 (삐)" — ToneGenerator.TONE_PROP_BEEP 80ms (파형 합성 없음 · WakeChimePlayer 가 재생)
 *  - off            : "끄기" — 소리 없음
 *
 *  파형은 16-bit PCM 모노(44100Hz)로 합성하며, 앞뒤를 0 에서 시작/종료하는 짧은 페이드로 감싸 클릭·팝이 없다.
 *  최대 진폭은 볼륨(20~100)에 정비례한다: peak = FULL_VOLUME_PEAK × volume / 100 (100 에서도 32767 미만 → 클리핑 없음).
 */
object WakeChime {
    const val OPTION_DINGDONG = "dingdong"
    const val OPTION_TINGTING = "tingting"
    const val OPTION_BEEP = "beep"
    const val OPTION_OFF = "off"
    const val DEFAULT_OPTION = OPTION_DINGDONG

    const val VOLUME_MIN = 20
    const val VOLUME_MAX = 100
    const val DEFAULT_VOLUME = 80

    const val SAMPLE_RATE = 44100

    const val DINGDONG_DURATION_MS = 260
    const val TINGTING_DURATION_MS = 210
    const val BEEP_DURATION_MS = 80

    /** 100% 볼륨에서의 최대 진폭 — Short.MAX_VALUE(32767)의 90% 라서 클리핑이 없다. */
    const val FULL_VOLUME_PEAK: Double = 32767.0 * 0.90

    // dingdong: G5 784Hz → E5 659Hz (부드러운 2음, 20ms 겹침)
    private const val DING_FREQ_1 = 784.0
    private const val DING_FREQ_2 = 659.25
    private const val DING_NOTE_MS = 140.0
    private const val DING_OVERLAP_START_MS = 120.0
    private const val DING_ATTACK_MS = 6.0
    private const val DING_RELEASE_MS = 12.0
    private const val DING_TAU_MS = 46.0
    private const val DING_H2 = 0.20
    private const val DING_H3 = 0.06

    // tingting: A5 880Hz 두 번 (경쾌한 2연타, 30ms 간격 · 90ms + 90ms = 210ms)
    private const val TING_FREQ = 880.0
    private const val TING_PULSE_MS = 90.0
    private const val TING_PULSE2_START_MS = 120.0
    private const val TING_ATTACK_MS = 2.0
    private const val TING_RELEASE_MS = 8.0
    private const val TING_TAU_MS = 26.0
    private const val TING_H2 = 0.32
    private const val TING_H3 = 0.14
    private const val TING_PULSE2_GAIN = 0.92

    /** 잘못된 값이면 기본값(dingdong)으로 되돌린다. 앞뒤 공백·대문자는 정리한다. */
    fun normalizeOption(value: String?): String {
        val v = value?.trim()?.lowercase(Locale.US) ?: return DEFAULT_OPTION
        return when (v) {
            OPTION_DINGDONG, OPTION_TINGTING, OPTION_BEEP, OPTION_OFF -> v
            else -> DEFAULT_OPTION
        }
    }

    /** 볼륨 20~100 범위로 맞춘다 (기본 80). */
    fun normalizeVolume(value: Int): Int = value.coerceIn(VOLUME_MIN, VOLUME_MAX)

    /** 설정 화면·로그에 쓰는 이름 */
    fun label(option: String): String = when (normalizeOption(option)) {
        OPTION_TINGTING -> "띵띵 (경쾌한 2음)"
        OPTION_BEEP -> "기존 단음 (삐)"
        OPTION_OFF -> "끄기"
        else -> "딩동 (부드러운 2음)"
    }

    /** 소리 길이(ms) — off 는 0 */
    fun durationMs(option: String): Int = when (normalizeOption(option)) {
        OPTION_DINGDONG -> DINGDONG_DURATION_MS
        OPTION_TINGTING -> TINGTING_DURATION_MS
        OPTION_BEEP -> BEEP_DURATION_MS
        else -> 0
    }

    /** 44100Hz 기준 샘플 수 (off = 0) */
    fun samplesFor(option: String): Int = SAMPLE_RATE * durationMs(option) / 1000

    /**
     * 합성 파형(double, 최대 진폭 = FULL_VOLUME_PEAK × volume/100).
     * beep·off 는 파형 합성이 없으므로 빈 배열을 돌려준다.
     */
    fun render(option: String, volume: Int): DoubleArray {
        val opt = normalizeOption(option)
        val vol = normalizeVolume(volume)
        val raw = when (opt) {
            OPTION_DINGDONG -> renderDingDong()
            OPTION_TINGTING -> renderTingTing()
            else -> return DoubleArray(0)
        }
        if (raw.isEmpty()) return raw
        var peak = 0.0
        for (v in raw) {
            val a = abs(v)
            if (a.isFinite() && a > peak) peak = a
        }
        if (!(peak > 0.0) || !peak.isFinite()) return DoubleArray(raw.size)
        val scale = FULL_VOLUME_PEAK * (vol / 100.0) / peak
        val limit = FULL_VOLUME_PEAK
        for (i in raw.indices) {
            val s = raw[i] * scale
            raw[i] = if (s.isFinite()) s.coerceIn(-limit, limit) else 0.0
        }
        return raw
    }

    /** AudioTrack 에 쓰는 16-bit PCM 모노(44100Hz). beep·off 는 빈 배열. */
    fun synthesize(option: String, volume: Int): ShortArray {
        val rendered = render(option, volume)
        if (rendered.isEmpty()) return ShortArray(0)
        val out = ShortArray(rendered.size)
        for (i in rendered.indices) {
            val s = rendered[i]
            val v = if (s.isFinite()) s.roundToInt() else 0
            out[i] = v.coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun renderDingDong(): DoubleArray {
        val out = DoubleArray(samplesForMs(DINGDONG_DURATION_MS))
        addNote(
            out, startMs = 0.0, lengthMs = DING_NOTE_MS, freq = DING_FREQ_1, gain = 1.0,
            attackMs = DING_ATTACK_MS, releaseMs = DING_RELEASE_MS, tauMs = DING_TAU_MS, h2 = DING_H2, h3 = DING_H3
        )
        addNote(
            out, startMs = DING_OVERLAP_START_MS, lengthMs = DING_NOTE_MS, freq = DING_FREQ_2, gain = 1.0,
            attackMs = DING_ATTACK_MS, releaseMs = DING_RELEASE_MS + 2.0, tauMs = DING_TAU_MS + 4.0, h2 = DING_H2, h3 = DING_H3
        )
        return out
    }

    private fun renderTingTing(): DoubleArray {
        val out = DoubleArray(samplesForMs(TINGTING_DURATION_MS))
        addNote(
            out, startMs = 0.0, lengthMs = TING_PULSE_MS, freq = TING_FREQ, gain = 1.0,
            attackMs = TING_ATTACK_MS, releaseMs = TING_RELEASE_MS, tauMs = TING_TAU_MS, h2 = TING_H2, h3 = TING_H3
        )
        addNote(
            out, startMs = TING_PULSE2_START_MS, lengthMs = TING_PULSE_MS, freq = TING_FREQ, gain = TING_PULSE2_GAIN,
            attackMs = TING_ATTACK_MS, releaseMs = TING_RELEASE_MS, tauMs = TING_TAU_MS, h2 = TING_H2, h3 = TING_H3
        )
        return out
    }

    private fun samplesForMs(ms: Int): Int = SAMPLE_RATE * ms / 1000

    /**
     * 사인 + 2·3배음을 한 음으로 더한다.
     *  - attack: 시작 0 → 1 선형 (첫 샘플 정확히 0)
     *  - release: 끝 1 → 0 선형 (마지막 샘플 정확히 0)
     *  - decay: exp(-t/tau) 로 자연스럽게 사그라듦
     */
    private fun addNote(
        out: DoubleArray, startMs: Double, lengthMs: Double, freq: Double, gain: Double,
        attackMs: Double, releaseMs: Double, tauMs: Double, h2: Double, h3: Double
    ) {
        val start = (startMs * SAMPLE_RATE / 1000.0).roundToInt()
        val len = (lengthMs * SAMPLE_RATE / 1000.0).roundToInt()
        if (len <= 2) return
        val attackSamples = Math.max(1, (attackMs * SAMPLE_RATE / 1000.0).roundToInt())
        val releaseSamples = Math.max(1, (releaseMs * SAMPLE_RATE / 1000.0).roundToInt())
        val norm = 1.0 / (1.0 + h2 + h3)
        for (i in 0 until len) {
            val idx = start + i
            if (idx < 0 || idx >= out.size) continue
            val attack = if (i >= attackSamples) 1.0 else i.toDouble() / attackSamples
            val rem = len - 1 - i
            val release = if (rem >= releaseSamples) 1.0 else rem.toDouble() / releaseSamples
            val tMs = (i * 1000.0) / SAMPLE_RATE
            val env = attack * release * exp(-tMs / tauMs)
            val w = 2.0 * PI * freq * i / SAMPLE_RATE
            val wave = (sin(w) + h2 * sin(2.0 * w) + h3 * sin(3.0 * w)) * norm
            out[idx] += wave * env * gain
        }
    }
}
