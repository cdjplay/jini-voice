package com.jini.voice

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * v3.6.6-chime-2x: 호출 응답음(시작음) 선택 · 볼륨 · PCM 파형 합성 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  네 가지 선택지 — 설정 화면 순서·이름 그대로:
 *   1. [OPTION_DING]         "1번 띵"       — E6 1318.5Hz 밝은 단음 벨, 220ms
 *   2. [OPTION_DINGDONG]     "2번 딩동"     — G5 784Hz → E5 659.25Hz 따뜻한 2음, 340ms
 *   3. [OPTION_DINGDONGDENG] "3번 딩동뎅"   — C5 523.25Hz → E5 659.25Hz → G5 784Hz 경쾌한 3음, 460ms
 *   4. [OPTION_OFF]          "4번 끄기"     — 소리 없음, 0ms
 *
 *  - 파형: 16-bit 모노 PCM 44100Hz (AudioTrack). 사인 + 2배음(0.18) + 3배음(0.04), 4ms 어택,
 *    지수 벨 감쇠(τ=120ms), 18ms 꼬리 페이드(코사인 · 마지막 샘플 정확히 0) → 클릭·팝 없음.
 *  - 소리 크기(2배): FULL_VOLUME_PEAK(0.92 FS) 기준으로 tanh 소프트 리미터를 통과시켜
 *    같은 볼륨 80 에서도 RMS 가 v3.6.5 응답음(띵띵 80: 5,327 · 딩동 80: 6,960)보다 약 1.8~2.6배로 커졌다.
 *    볼륨(20~100 · 기본 100) → 구동 이득: 20=0.45 … 50=0.765 … 80=1.08 … 100=1.16 (최대 99.2% FS · 하드 클리핑 없음).
 *    기존에 저장된 볼륨 80 도 그대로 큰 소리(구동 1.08)가 된다.
 *  - 예전 저장값 이전: "beep"(기존 단음) → "ding"(1번 띵), "tingting"(띵띵) → "dingdong"(2번 딩동).
 */
object WakeChime {
    const val OPTION_DING = "ding"
    const val OPTION_DINGDONG = "dingdong"
    const val OPTION_DINGDONGDENG = "dingdongdeng"
    const val OPTION_OFF = "off"

    /** v3.5.6 예전 키 — v3.6.6 부터 normalizeOption 이 새 키로 자동 이전한다. */
    const val LEGACY_OPTION_BEEP = "beep"
    const val LEGACY_OPTION_TINGTING = "tingting"

    const val DEFAULT_OPTION = OPTION_DINGDONG

    /** 설정 화면 라디오 버튼 순서 그대로 — 1번 띵 · 2번 딩동 · 3번 딩동뎅 · 4번 끄기 */
    val OPTIONS: List<String> = listOf(OPTION_DING, OPTION_DINGDONG, OPTION_DINGDONGDENG, OPTION_OFF)

    const val VOLUME_MIN = 20
    const val VOLUME_MAX = 100
    const val DEFAULT_VOLUME = 100

    const val SAMPLE_RATE = 44100

    const val DING_DURATION_MS = 220
    const val DINGDONG_DURATION_MS = 340
    const val DINGDONGDENG_DURATION_MS = 460
    const val OFF_DURATION_MS = 0

    /** 100% 볼륨(구동 1.0) 기준 최대 진폭 — Short.MAX_VALUE(32767)의 92% 라서 클리핑이 없다. */
    const val FULL_VOLUME_PEAK: Double = 32767.0 * 0.92

    // 음 높이 (Hz)
    private const val NOTE_C5 = 523.25
    private const val NOTE_E5 = 659.25
    private const val NOTE_G5 = 783.99
    private const val NOTE_E6 = 1318.51

    // 음 하나의 모양 — 4ms 어택 · 지수 벨 감쇠 τ=120ms · 18ms 꼬리 페이드 · 2배음 0.18 · 3배음 0.04
    private const val ATTACK_MS = 4.0
    private const val DECAY_TAU_MS = 120.0
    private const val TAIL_FADE_MS = 18.0
    private const val HARMONIC_2 = 0.18
    private const val HARMONIC_3 = 0.04

    // 볼륨 → 구동 이득 (tanh 리미터 입력 배율). 구동 1.0 = FULL_VOLUME_PEAK, 80 = 1.08, 100 = 1.16.
    private const val DRIVE_AT_MIN = 0.45
    private const val DRIVE_AT_80 = 1.08
    private const val DRIVE_AT_MAX = 1.16
    private const val DRIVE_REF = 1.0

    private const val NOTE_1_LENGTH_MS = 200.0
    private const val DINGDONG_NOTE2_START_MS = 140.0
    private const val DINGDONGDENG_NOTE2_START_MS = 130.0
    private const val DINGDONGDENG_NOTE3_START_MS = 260.0

    private class Note(val startMs: Double, val lengthMs: Double, val freq: Double)

    /**
     * 옵션 문자열을 정리한다. 앞뒤 공백·대문자는 정리하고, 예전 저장값은 새 키로 이전하며,
     * 모르는 값·null·빈 문자열은 기본값(2번 딩동)으로 되돌린다.
     *  - "beep"     → "ding"      (예전 "기존 단음 (삐)" → 1번 띵)
     *  - "tingting" → "dingdong"  (예전 "띵띵 (경쾌한 2음)" → 2번 딩동)
     */
    fun normalizeOption(value: String?): String {
        val v = value?.trim()?.lowercase(Locale.US) ?: return DEFAULT_OPTION
        return when (v) {
            OPTION_DING, OPTION_DINGDONG, OPTION_DINGDONGDENG, OPTION_OFF -> v
            LEGACY_OPTION_BEEP -> OPTION_DING
            LEGACY_OPTION_TINGTING -> OPTION_DINGDONG
            else -> DEFAULT_OPTION
        }
    }

    /** 볼륨 20~100 범위로 맞춘다 (기본 100). */
    fun normalizeVolume(value: Int): Int = value.coerceIn(VOLUME_MIN, VOLUME_MAX)

    /** 설정 화면·로그에 쓰는 이름 — "1번 띵" · "2번 딩동" · "3번 딩동뎅" · "4번 끄기" */
    fun label(option: String): String = when (normalizeOption(option)) {
        OPTION_DING -> "1번 띵"
        OPTION_DINGDONGDENG -> "3번 딩동뎅"
        OPTION_OFF -> "4번 끄기"
        else -> "2번 딩동"
    }

    /** 설정 화면 순서 그대로의 이름 목록 */
    fun labels(): List<String> = OPTIONS.map { label(it) }

    /** 소리 길이(ms) — 4번 끄기는 0 */
    fun durationMs(option: String): Int = when (normalizeOption(option)) {
        OPTION_DING -> DING_DURATION_MS
        OPTION_DINGDONG -> DINGDONG_DURATION_MS
        OPTION_DINGDONGDENG -> DINGDONGDENG_DURATION_MS
        else -> OFF_DURATION_MS
    }

    /** 44100Hz 기준 샘플 수 (4번 끄기 = 0) */
    fun samplesFor(option: String): Int = SAMPLE_RATE * durationMs(option) / 1000

    /**
     * 볼륨(20~100) → 구동 이득(tanh 리미터 입력 배율).
     *  - 20..80 : 0.45 → 1.08 선형 (기존 저장 80 도 곧바로 최대급 크기)
     *  - 80..100: 1.08 → 1.16 (소프트 리미터로 조금 더 조여 RMS 를 더 올린다 · 최대 99.2% FS)
     */
    fun volumeDrive(volume: Int): Double {
        val v = normalizeVolume(volume)
        return if (v <= 80) {
            DRIVE_AT_MIN + (v - VOLUME_MIN) * (DRIVE_AT_80 - DRIVE_AT_MIN) / (80 - VOLUME_MIN)
        } else {
            DRIVE_AT_80 + (v - 80) * (DRIVE_AT_MAX - DRIVE_AT_80) / (VOLUME_MAX - 80)
        }
    }

    /**
     * 합성 파형(double, Short 범위 ±32767 스케일).
     *  - 원 파형을 최대 진폭 1.0 으로 맞춘 뒤 tanh 소프트 리미터로 FULL_VOLUME_PEAK 기준에 맞춰 키운다.
     *    y = (FULL_VOLUME_PEAK / tanh(1.0)) × tanh(drive × x)
     *  - 4번 끄기는 빈 배열.
     */
    fun render(option: String, volume: Int): DoubleArray {
        val opt = normalizeOption(option)
        val raw = renderRaw(opt)
        if (raw.isEmpty()) return DoubleArray(0)
        var peak = 0.0
        for (v in raw) {
            val a = abs(v)
            if (a.isFinite() && a > peak) peak = a
        }
        if (!(peak > 0.0) || !peak.isFinite()) return DoubleArray(raw.size)
        val drive = volumeDrive(volume)
        val scale = FULL_VOLUME_PEAK / tanh(DRIVE_REF)
        val limit = 32767.0
        for (i in raw.indices) {
            val x = raw[i] / peak
            val s = scale * tanh(drive * x)
            raw[i] = if (s.isFinite()) s.coerceIn(-limit, limit) else 0.0
        }
        return raw
    }

    /** AudioTrack 에 쓰는 16-bit PCM 모노(44100Hz). 4번 끄기는 빈 배열. */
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

    private fun renderRaw(opt: String): DoubleArray = when (opt) {
        OPTION_DING -> renderNotes(
            samplesForMs(DING_DURATION_MS),
            arrayOf(Note(0.0, DING_DURATION_MS.toDouble(), NOTE_E6))
        )
        OPTION_DINGDONG -> renderNotes(
            samplesForMs(DINGDONG_DURATION_MS),
            arrayOf(
                Note(0.0, NOTE_1_LENGTH_MS, NOTE_G5),
                Note(DINGDONG_NOTE2_START_MS, NOTE_1_LENGTH_MS, NOTE_E5)
            )
        )
        OPTION_DINGDONGDENG -> renderNotes(
            samplesForMs(DINGDONGDENG_DURATION_MS),
            arrayOf(
                Note(0.0, NOTE_1_LENGTH_MS, NOTE_C5),
                Note(DINGDONGDENG_NOTE2_START_MS, NOTE_1_LENGTH_MS, NOTE_E5),
                Note(DINGDONGDENG_NOTE3_START_MS, NOTE_1_LENGTH_MS, NOTE_G5)
            )
        )
        else -> DoubleArray(0)
    }

    private fun renderNotes(totalSamples: Int, notes: Array<Note>): DoubleArray {
        val out = DoubleArray(totalSamples)
        for (n in notes) addNote(out, n.startMs, n.lengthMs, n.freq)
        return out
    }

    private fun samplesForMs(ms: Int): Int = SAMPLE_RATE * ms / 1000

    /**
     * 사인 + 2·3배음을 한 음으로 더한다.
     *  - attack: 첫 4ms 0 → 1 선형 (첫 샘플 정확히 0)
     *  - decay : exp(-t/τ) 벨 감쇠 (τ=120ms · 따뜻하게 이어지는 여운)
     *  - tail  : 마지막 18ms 를 코사인으로 0 에 부드럽게 닿게 (마지막 샘플 정확히 0 · 클릭·팝 없음)
     */
    private fun addNote(out: DoubleArray, startMs: Double, lengthMs: Double, freq: Double) {
        val start = (startMs * SAMPLE_RATE / 1000.0).roundToInt()
        val len = (lengthMs * SAMPLE_RATE / 1000.0).roundToInt()
        if (len <= 2) return
        val attackSamples = Math.max(1, (ATTACK_MS * SAMPLE_RATE / 1000.0).roundToInt())
        val tailSamples = Math.max(1, (TAIL_FADE_MS * SAMPLE_RATE / 1000.0).roundToInt())
        val norm = 1.0 / (1.0 + HARMONIC_2 + HARMONIC_3)
        for (i in 0 until len) {
            val idx = start + i
            if (idx < 0 || idx >= out.size) continue
            val attack = if (i >= attackSamples) 1.0 else i.toDouble() / attackSamples
            val rem = len - 1 - i
            val tail = if (rem >= tailSamples) 1.0 else 0.5 - 0.5 * cos(PI * rem / tailSamples)
            val tMs = i * 1000.0 / SAMPLE_RATE
            val env = attack * tail * exp(-tMs / DECAY_TAU_MS)
            val w = 2.0 * PI * freq * i / SAMPLE_RATE
            val wave = (sin(w) + HARMONIC_2 * sin(2.0 * w) + HARMONIC_3 * sin(3.0 * w)) * norm
            out[idx] += wave * env
        }
    }
}
