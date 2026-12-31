package com.jini.voice

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Arrays
import java.util.Locale

/**
 * v3.6.3-whisper: 무료 서버 Whisper(8095 `POST /voice/stt` → 8096 Groq `whisper-large-v3-turbo`) STT 클라이언트.
 * Android 의존 없음 · JVM 단위시험 가능.
 *
 *  - 호출어("지니야")는 그대로 1.14 오프라인 KWS 가 잡고, 깨어난 뒤 본문·명령만 이 경로로 받는다.
 *  - 녹음은 16kHz 모노 PCM16 원음 그대로 모아 [buildWav16kMono] 로 표준 44바이트 RIFF/WAVE 로 만든다.
 *  - 앞뒤 무음이 길면 [trimSilencePcm16] 로 다듬되 앞뒤 250ms 는 남겨 첫·마지막 음절을 절대 자르지 않는다.
 *  - 직전 대화의 짧은 키워드 힌트(WhisperHintPolicy.buildKeywordHint · ≤ 32자)를 만들어 `?hint=` 로 보낸다
 *    (Whisper 가 "산티탐 무카타" · "다낭" 같은 후속 발화의 고유명사를 바로잡게 해 준다).
 *    v3.6.10-anti-echo: AI 답변 문장을 그대로 넣던 [buildHint] 는 더 이상 whisperHint 에 쓰지 않는다
 *    (13:54:38 에 Whisper 가 100자 답변을 그대로 복창한 실사고). [buildHint] 는 기존 함수 시험용으로만 남긴다.
 *  - 실패(구서버 HTTP 404 · 429 · 시간 초과 · 연결 실패 · 빈 응답 · ok=false)면 VoiceService 가
 *    구글 SpeechRecognizer(ko-KR) 로 대체하고, 그마저 네트워크 오류면 기존 오프라인 1.14 로 이어 간다.
 *  - v3.6.4-whisper-fix: 업로드 전에 [hasEnoughSpeech] 로 '진짜 말소리'인지 먼저 본다 — 호출 응답음 꼬리
 *    (1프레임 · 신호 0ms · 0.3초 10KB)나 배경 잡음 조각은 Whisper 로 보내지 않고 조용히 다시 듣는다.
 *  - v3.6.4-whisper-fix: 서버가 무음·환각 판정으로 돌려준 `no_speech: true` · 빈 텍스트는 오류가 아니라
 *    조용히 다시 듣기(handleSilence)로 처리한다 ("아" · "오븐 비공자" 같은 헛인식이 AI 로 가지 않는다).
 *  - v3.6.8-context-vad: [hasEnoughSpeech] 가 '앞뒤 여백을 포함한 WAV 전체 길이'로 통과시키던 마지막 예외를 없앴다.
 *    실사고(2026-12-31 12:40:07): `Whisper 녹음 2100ms · 신호 0ms · 발화 1/21프레임 · 1.8초 (55 KB)` → Whisper 가 "아".
 *    이제 [analyzeSpeech] 로 원음 20ms 프레임의 실제 음성 프레임 수 · 연속 구간 · 에너지 · 배경 대비 · 여백 제외
 *    유효 음성 길이 · 꼬리 모양(시작부터 단조 감쇠)을 재고, 짧은 발화는 그 근거가 충분할 때만 올린다.
 *    (음성 수집·문턱·220ms 여유·250ms 여백은 그대로 — 판단 근거만 바꿨다)
 *  - v3.6.10-anti-echo: 대비가 [LOW_CONTRAST_MAX_DB](22dB) 미만인 저대비 주변 잡음은 길이와 무관하게
 *    Whisper 로 보내지 않는다 (실사고 13:53:06~13:54:38: 대비 15.0~20.0dB · 140~660ms 잡음 5턴 → "눈을 감고").
 *    실제 발화 6턴은 31.0~37.2dB · 조용한 방 작은 목소리는 보통 24dB 이상 → 그대로 통과.
 *
 *  인증은 기존 8095 호출과 같다: `Authorization: Bearer {token}` · 본문은 `Content-Type: audio/wav` 원음 WAV.
 *  응답: {"ok": true, "text": "...", "provider": "groq", "model": "whisper-large-v3-turbo", "latency_ms": 812}
 *        {"ok": true, "text": "", "no_speech": true, ...}  → 무음·환각 판정 (다시 듣기)
 *        {"ok": false, "error": "..."}
 */
data class SttResult(
    val ok: Boolean,
    val text: String = "",
    val provider: String = "",
    val model: String = "",
    val latencyMs: Int = 0,
    val error: String = "",
    /** v3.6.4-whisper-fix: 서버가 무음·잡음 환각으로 판정 (no_speech: true) — 절대 askJini 로 보내지 않는다 */
    val noSpeech: Boolean = false
)

object WhisperSttClient {
    /** 16kHz · 모노 · PCM16 — WAV 헤더·녹음 모두 이 형식 */
    const val SAMPLE_RATE = 16000
    const val CHANNELS = 1
    const val BITS_PER_SAMPLE = 16
    const val WAV_HEADER_BYTES = 44
    /** 최대 녹음 20초 (320,000 샘플) */
    const val MAX_DURATION_SEC = 20
    const val MAX_SAMPLES = SAMPLE_RATE * MAX_DURATION_SEC
    /** 업로드 제한: 연결 5초 · 응답 12초 (timeoutMs 인자로 응답 제한을 바꾼다) */
    const val DEFAULT_TIMEOUT_MS = 12000
    const val CONNECT_TIMEOUT_MS = 5000
    /** Whisper 힌트 최대 글자 수 */
    const val HINT_MAX_CHARS = 160
    /** 무음 다듬기 여백 — 첫·마지막 음절 보호 (250ms = 4,000샘플) */
    const val TRIM_PADDING_MS = 250
    /** 무음 다듬기 프레임 (20ms = 320샘플) */
    const val TRIM_FRAME_SAMPLES = 320
    /** 이 RMS 미만이면 아예 말소리가 없는 녹음으로 본다 */
    const val TRIM_MIN_RMS = 30.0
    /** v3.6.4-whisper-fix: 업로드 최소 기준 — 이만큼 '발화 프레임'과 '신호 시간'이 있어야 Whisper 로 보낸다 */
    const val MIN_VOICED_FRAMES = 3
    const val MIN_ACTIVE_MS = 300
    /** v3.6.8-context-vad: 짧은 발화(3프레임 미만 또는 신호 300ms 미만)를 판단하는 실제 음성 근거 기준 — 여백 길이는 쓰지 않는다 */
    /** 여백 제외 유효 음성 길이 최소 (80ms = 20ms 프레임 4개) — 한 음절(100ms+)은 통과, 기침(60ms)·순간 충격음(20ms)은 탈락 */
    const val MIN_SHORT_VOICED_MS = 80
    /** 가장 긴 연속 발화 구간 최소 (80ms) — 떨어진 순간 잡음 여러 개로 길이를 늘리는 문제 차단 */
    const val MIN_SHORT_RUN_MS = 80
    /** 발화 RMS / 배경 RMS 최소 대비 (dB) — TV 배경음처럼 배경만 조금 위인 소리 탈락 */
    const val MIN_SHORT_CONTRAST_DB = 6.0
    /** 짧은 발화로 인정할 최소 발화 RMS — QuietCommand 발화 문턱(100)과 같은 값 */
    const val MIN_SHORT_VOICED_RMS = QuietCommand.MIN_VOICED_RMS
    /** v3.6.10-anti-echo: 이 대비(dB) 미만은 길이와 무관하게 저대비 주변 잡음으로 본다 — Whisper 로 보내지 않는다 */
    const val LOW_CONTRAST_MAX_DB = 22.0
    /** v3.6.10-anti-echo: 짧은 저대비 잡음 기준 — 연속 구간이 이 값(ms) 미만이고 대비 < 22dB */
    const val LOW_CONTRAST_RUN_MS = 300
    /** v3.6.10-anti-echo: 아주 짧은 저대비 잡음 기준 — 신호 ≤ 250ms 이고 대비 < 21dB */
    const val LOW_CONTRAST_SHORT_DB = 21.0
    const val LOW_CONTRAST_SHORT_ACTIVE_MS = 250
    /** CommandEnd 가 active 누적에서 빼는 첫 0.2초 — 응답음·TTS 꼬리가 떨어지는 창 */
    const val GUARD_TAIL_MS = CommandEnd.SOUND_SKIP_SAMPLES * 1000 / SAMPLE_RATE
    /** 꼬리 판정용 10ms 하위 프레임 (160샘플) */
    const val SUB_FRAME_SAMPLES = 160
    /** 16kHz 모노 PCM16 = 초당 32,000바이트 = 32바이트/ms */
    const val BYTES_PER_MS = SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8 / 1000

    /** 설정 화면 스위치 이름 · 한 줄 설명 (v3.6.3-whisper) */
    const val SWITCH_LABEL = "고정밀 음성인식 (Whisper, 권장)"
    const val SWITCH_NOTE = "고유명사·외래어 인식 최고 (무료 · 0.5~1초 더 걸림)"
    /** 기본값 — 고정밀 Whisper 사용 */
    const val DEFAULT_WHISPER_STT = true

    /** 본문 인식 경로 */
    const val MODE_WHISPER = "whisper"
    const val MODE_GOOGLE = "google"
    const val MODE_OFFLINE114 = "offline114"

    /**
     * 설정 두 스위치로 본문 인식 경로를 고른다.
     *  - whisperStt ON            → Whisper (서버 /voice/stt · 무료 Groq)
     *  - whisperStt OFF · online ON  → 구글 온라인 SpeechRecognizer (v3.6.2 그대로)
     *  - whisperStt OFF · online OFF → 오프라인 1.14 모델 캡처 (모델 없으면 구글 SpeechRecognizer)
     */
    fun commandSttMode(whisperStt: Boolean, onlineStt: Boolean): String = when {
        whisperStt -> MODE_WHISPER
        onlineStt -> MODE_GOOGLE
        else -> MODE_OFFLINE114
    }

    /** Whisper 실패 시 대체 경로 — 구글 온라인 STT → (네트워크 오류면 기존 오프라인 1.14) */
    fun fallbackMode(): String = MODE_GOOGLE

    /** Whisper 응답이 실패인가 (→ 구글 STT 로 대체) */
    fun shouldFallbackToGoogle(result: SttResult): Boolean = !result.ok

    /**
     * 16kHz 모노 PCM16 → 표준 44바이트 RIFF/WAVE.
     *  - 비어 있거나 20초([MAX_SAMPLES])를 넘으면 IllegalArgumentException.
     *  - 헤더: RIFF · 크기 · WAVE · "fmt "(16 · PCM=1 · 모노 · 16000Hz · 32000B/s · 블록 2 · 16bit) · "data" · 크기.
     */
    fun buildWav16kMono(pcm: ShortArray): ByteArray {
        if (pcm.isEmpty()) throw IllegalArgumentException("PCM 이 비어 있어요")
        if (pcm.size > MAX_SAMPLES) {
            throw IllegalArgumentException("20초를 넘는 녹음이에요 (" + pcm.size + "샘플)")
        }
        val dataBytes = pcm.size * 2
        val out = ByteArray(WAV_HEADER_BYTES + dataBytes)
        putAscii(out, 0, "RIFF")
        putIntLE(out, 4, 36 + dataBytes)
        putAscii(out, 8, "WAVE")
        putAscii(out, 12, "fmt ")
        putIntLE(out, 16, 16)
        putShortLE(out, 20, 1)
        putShortLE(out, 22, CHANNELS)
        putIntLE(out, 24, SAMPLE_RATE)
        putIntLE(out, 28, SAMPLE_RATE * CHANNELS * BITS_PER_SAMPLE / 8)
        putShortLE(out, 32, CHANNELS * BITS_PER_SAMPLE / 8)
        putShortLE(out, 34, BITS_PER_SAMPLE)
        putAscii(out, 36, "data")
        putIntLE(out, 40, dataBytes)
        for (i in pcm.indices) putShortLE(out, WAV_HEADER_BYTES + i * 2, pcm[i].toInt())
        return out
    }

    /**
     * 앞뒤의 긴 무음을 잘라내고 잘린 경계 양쪽에 [paddingMs](기본 250ms)를 남긴다 — 첫·마지막 음절 보호.
     *  - 20ms 프레임 RMS 의 20% 분위를 바닥으로 보고, 발화 문턱은 QuietCommand/CommandEnd 와 같은
     *    `max(100, 바닥×2.2)` (ambientRms > 0 이면 바닥 = min(ambientRms, 20% 분위)).
     *  - 문턱을 넘는 프레임이 없으면: 최대 RMS 가 [TRIM_MIN_RMS] 미만이면 빈 배열(말소리 없음),
     *    그보다 크면(작은 소리) 원음 그대로 돌려준다.
     */
    fun trimSilencePcm16(
        pcm: ShortArray,
        paddingMs: Int = TRIM_PADDING_MS,
        ambientRms: Double = 0.0
    ): ShortArray {
        if (pcm.isEmpty()) return ShortArray(0)
        val frames = (pcm.size + TRIM_FRAME_SAMPLES - 1) / TRIM_FRAME_SAMPLES
        val rms = DoubleArray(frames)
        for (f in 0 until frames) {
            val from = f * TRIM_FRAME_SAMPLES
            val to = Math.min(pcm.size, from + TRIM_FRAME_SAMPLES)
            var ss = 0.0
            for (i in from until to) {
                val v = pcm[i].toDouble()
                ss += v * v
            }
            rms[f] = Math.sqrt(ss / (to - from))
        }
        val sorted = rms.copyOf()
        Arrays.sort(sorted)
        val p20 = sorted[Math.floor(0.20 * (frames - 1)).toInt().coerceIn(0, frames - 1)]
        val floor = if (ambientRms > 0.0) Math.min(ambientRms, p20) else p20
        val threshold = Math.max(QuietCommand.MIN_VOICED_RMS, floor * QuietCommand.VOICED_OVER_FLOOR)
        var first = -1
        var last = -1
        for (f in 0 until frames) {
            if (rms[f] >= threshold) {
                if (first < 0) first = f
                last = f
            }
        }
        if (first < 0) {
            var peak = 0.0
            for (v in rms) if (v > peak) peak = v
            return if (peak < TRIM_MIN_RMS) ShortArray(0) else pcm.copyOf()
        }
        val padSamples = (Math.max(paddingMs, 0) * SAMPLE_RATE / 1000)
        val from = Math.max(0, first * TRIM_FRAME_SAMPLES - padSamples)
        val to = Math.min(pcm.size, (last + 1) * TRIM_FRAME_SAMPLES + padSamples)
        return pcm.copyOfRange(from, to)
    }

    /**
     * v3.6.8-context-vad: 원음 PCM 에서 잰 '실제 발화 근거' — 여백을 뺀 음성만 센다.
     *  - [voicedFrames] / [voicedMs]: 20ms 프레임 중 문턱(rms ≥ max(100, 바닥×2.2))을 넘은 프레임 수와 실제 길이 합.
     *  - [longestRunMs] / [longestRunStartMs]: 가장 긴 연속 발화 구간 길이와 시작 시각(ms).
     *  - [firstVoicedMs]: 첫 발화 프레임 시작(ms) — 없으면 -1.
     *  - [voicedRms] · [peakRms] · [backgroundRms] · [contrastDb]: 음성 에너지와 배경 대비.
     *  - [attackRatio] · [decayRatio] · [fadingTail]: 가장 긴 구간의 10ms 하위 프레임 모양 — 시작부터 최대 음량으로
     *    단조 감소하면(어택 없음) 호출 응답음·TTS 꼬리로 본다.
     */
    data class SpeechEvidence(
        val totalMs: Int,
        val voicedFrames: Int,
        val voicedMs: Int,
        val longestRunMs: Int,
        val longestRunStartMs: Int,
        val firstVoicedMs: Int,
        val voicedRms: Double,
        val peakRms: Double,
        val backgroundRms: Double,
        val contrastDb: Double,
        val attackRatio: Double,
        val decayRatio: Double,
        val fadingTail: Boolean
    )

    /** 업로드 판단 결과 — [send] 와 진단용 [reason] */
    data class SpeechDecision(val send: Boolean, val reason: String)

    /**
     * v3.6.8-context-vad: 원음 PCM(16kHz 모노 PCM16)을 20ms 프레임으로 재어 발화 근거를 만든다.
     *  - 바닥·문턱은 [trimSilencePcm16] 과 같은 식이다: floor = min(ambient, 20% 분위), threshold = max(100, floor×2.2).
     *  - [trimSilencePcm16] 앞뒤 250ms 여백과 달리 여기서는 여백을 전혀 세지 않는다.
     */
    fun analyzeSpeech(pcm: ShortArray, ambientRms: Double = 0.0): SpeechEvidence {
        if (pcm.isEmpty()) return SpeechEvidence(0, 0, 0, 0, -1, -1, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, false)
        val totalMs = (pcm.size * 1000L / SAMPLE_RATE).toInt()
        val frames = (pcm.size + TRIM_FRAME_SAMPLES - 1) / TRIM_FRAME_SAMPLES
        val rms = DoubleArray(frames)
        val ms = IntArray(frames)
        for (f in 0 until frames) {
            val from = f * TRIM_FRAME_SAMPLES
            val to = Math.min(pcm.size, from + TRIM_FRAME_SAMPLES)
            var ss = 0.0
            for (i in from until to) {
                val v = pcm[i].toDouble()
                ss += v * v
            }
            rms[f] = Math.sqrt(ss / (to - from))
            ms[f] = ((to - from) * 1000 / SAMPLE_RATE).coerceAtLeast(1)
        }
        val sorted = rms.copyOf()
        Arrays.sort(sorted)
        val p20 = sorted[Math.floor(0.20 * (frames - 1)).toInt().coerceIn(0, frames - 1)]
        val floor = if (ambientRms > 0.0) Math.min(ambientRms, p20) else p20
        val threshold = Math.max(QuietCommand.MIN_VOICED_RMS, floor * QuietCommand.VOICED_OVER_FLOOR)
        var voicedFrames = 0
        var voicedMs = 0
        var firstVoiced = -1
        var peakRms = 0.0
        var voicedSq = 0.0
        val bg = DoubleArray(frames)
        var bgCount = 0
        // 가장 긴 연속 발화 구간
        var bestStart = -1
        var bestEnd = -1
        var bestMs = 0
        var runStart = -1
        var runMs = 0
        for (f in 0 until frames) {
            if (rms[f] > peakRms) peakRms = rms[f]
            if (rms[f] >= threshold) {
                voicedFrames++
                voicedMs += ms[f]
                voicedSq += rms[f] * rms[f]
                if (firstVoiced < 0) firstVoiced = f
                if (runStart < 0) {
                    runStart = f
                    runMs = 0
                }
                runMs += ms[f]
                if (runMs > bestMs) {
                    bestMs = runMs
                    bestStart = runStart
                    bestEnd = f + 1
                }
            } else {
                bg[bgCount++] = rms[f]
                runStart = -1
                runMs = 0
            }
        }
        val voicedRms = if (voicedFrames > 0) Math.sqrt(voicedSq / voicedFrames) else 0.0
        val backgroundRms = if (bgCount > 0) {
            val b = bg.copyOf(bgCount)
            Arrays.sort(b)
            if (bgCount % 2 == 1) b[bgCount / 2] else (b[bgCount / 2 - 1] + b[bgCount / 2]) / 2.0
        } else 0.0
        val contrastDb = if (voicedRms > 0.0) 20.0 * Math.log10(voicedRms / Math.max(backgroundRms, 1.0)) else 0.0
        // 가장 긴 구간의 10ms 하위 프레임 모양 (어택·감쇠·꼬리)
        var attackRatio = 0.0
        var decayRatio = 0.0
        var fadingTail = false
        if (bestStart >= 0 && bestEnd > bestStart) {
            val from = bestStart * TRIM_FRAME_SAMPLES
            val to = Math.min(pcm.size, bestEnd * TRIM_FRAME_SAMPLES)
            val runSamples = to - from
            val subCount = Math.max(1, (runSamples + SUB_FRAME_SAMPLES - 1) / SUB_FRAME_SAMPLES)
            val sub = DoubleArray(subCount)
            for (s in 0 until subCount) {
                val a = from + s * SUB_FRAME_SAMPLES
                val b = Math.min(to, a + SUB_FRAME_SAMPLES)
                var ss = 0.0
                for (i in a until b) {
                    val v = pcm[i].toDouble()
                    ss += v * v
                }
                sub[s] = if (b > a) Math.sqrt(ss / (b - a)) else 0.0
            }
            var peakIdx = 0
            for (s in 1 until subCount) if (sub[s] > sub[peakIdx]) peakIdx = s
            attackRatio = sub[peakIdx] / Math.max(sub[0], 1.0)
            val q = Math.max(1, subCount / 4)
            val firstQ = combinedRms(sub, 0, q)
            val lastQ = combinedRms(sub, subCount - q, subCount)
            decayRatio = firstQ / Math.max(lastQ, 1.0)
            if (subCount >= 4) {
                val q2 = combinedRms(sub, q, 2 * q)
                val q3 = combinedRms(sub, 2 * q, 3 * q)
                fadingTail = peakIdx <= 1 &&
                    firstQ > q2 * 1.05 && q2 > q3 * 1.05 &&
                    firstQ / Math.max(lastQ, 1.0) >= 1.5
            }
        }
        return SpeechEvidence(
            totalMs = totalMs,
            voicedFrames = voicedFrames,
            voicedMs = voicedMs,
            longestRunMs = bestMs,
            longestRunStartMs = if (bestStart >= 0) bestStart * 20 else -1,
            firstVoicedMs = if (firstVoiced >= 0) firstVoiced * 20 else -1,
            voicedRms = voicedRms,
            peakRms = peakRms,
            backgroundRms = backgroundRms,
            contrastDb = contrastDb,
            attackRatio = attackRatio,
            decayRatio = decayRatio,
            fadingTail = fadingTail
        )
    }

    private fun combinedRms(sub: DoubleArray, from: Int, to: Int): Double {
        val a = from.coerceIn(0, sub.size)
        val b = to.coerceIn(a, sub.size)
        if (b <= a) return 0.0
        var ss = 0.0
        for (i in a until b) ss += sub[i] * sub[i]
        return Math.sqrt(ss / (b - a))
    }

    /**
     * v3.6.8-context-vad: 이 녹음이 Whisper 로 보낼 만한 '진짜 말소리'인가 — 판단과 사유를 함께 돌려준다.
     *  - 실사고(2026-12-31 10:38:43): 응답음 꼬리 1프레임 → "아" / (12:40:07): `2100ms · 신호 0ms · 발화 1/21프레임 ·
     *    1.8초(55 KB)` → "아" — 주변에 흩어진 잡음이 앞뒤 250ms 여백을 늘려 전체 WAV 길이만 길어졌고, 예전 마지막 기준
     *    `다듬은 오디오 ≥ 500ms` 가 이를 통과시켰다.
     *  - 유지: [voicedFrames] == 0 차단 · 강한 발화([voicedFrames] ≥ 3 그리고 [activeMs] ≥ 300ms)는 길이와 무관하게 통과.
     *  - 짧은 발화는 전체 WAV 길이가 아니라 [analyzeSpeech] 의 실제 음성 근거로만 판단한다:
     *      여백 제외 유효 음성 ≥ [MIN_SHORT_VOICED_MS] · 가장 긴 연속 구간 ≥ [MIN_SHORT_RUN_MS] ·
     *      발화 RMS ≥ [MIN_SHORT_VOICED_RMS] · 배경 대비 ≥ [MIN_SHORT_CONTRAST_DB].
     *  - 첫 0.2초([GUARD_TAIL_MS]) 안에서 가장 긴 구간이 시작부터 단조 감소하는 꼬리 모양([SpeechEvidence.fadingTail])이면
     *    호출 응답음·TTS 잔향 꼬리로 보고 탈락 — 어택이 있는('초기 200ms'의 실제 짧은 한 음절) 발화는 통과한다.
     *  - [trimmedBytes] 는 44바이트 WAV 헤더를 포함한 WAV 전체 크기 (여기서는 '오디오가 있는지'만 본다).
     *  - v3.6.10-anti-echo: 배경 대비 < 22dB 인 저대비 주변 잡음([isLowContrastNoise])은
     *    짧든 길든 Whisper 로 보내지 않는다 (실사고 13:53:06~13:54:38 환각 루프).
     *    실제 발화(31~37dB) · 조용한 방 작은 목소리(보통 24dB 이상) · 보호 발화 11종은 그대로 통과.
     */
    fun evaluateSpeech(
        voicedFrames: Int,
        activeMs: Int,
        trimmedBytes: Int,
        evidence: SpeechEvidence
    ): SpeechDecision {
        if (voicedFrames < 1) return SpeechDecision(false, "발화 0프레임")
        val audioBytes = trimmedBytes - WAV_HEADER_BYTES
        if (audioBytes < BYTES_PER_MS) return SpeechDecision(false, "오디오 없음")
        val strong = voicedFrames >= MIN_VOICED_FRAMES && activeMs >= MIN_ACTIVE_MS
        if (!strong) {
            if (evidence.voicedFrames < 1) return SpeechDecision(false, "유효 음성 0프레임")
            if (evidence.voicedMs < MIN_SHORT_VOICED_MS) {
                return SpeechDecision(false, "유효 음성 짧음(" + evidence.voicedMs + "ms)")
            }
            if (evidence.longestRunMs < MIN_SHORT_RUN_MS) {
                return SpeechDecision(false, "연속 음성 짧음(" + evidence.longestRunMs + "ms)")
            }
            if (evidence.voicedRms < MIN_SHORT_VOICED_RMS) {
                return SpeechDecision(false, "음성 에너지 약함(" + Math.round(evidence.voicedRms) + ")")
            }
            if (evidence.contrastDb < MIN_SHORT_CONTRAST_DB) {
                return SpeechDecision(
                    false,
                    String.format(Locale.US, "배경 대비 약함(%.1fdB)", evidence.contrastDb)
                )
            }
            if (evidence.longestRunStartMs in 0 until GUARD_TAIL_MS && evidence.fadingTail) {
                return SpeechDecision(false, "호출 응답음 꼬리 의심(첫 " + evidence.longestRunStartMs + "ms · 단조 감쇠)")
            }
        }
        // v3.6.10-anti-echo: 저대비 주변 잡음 — 강한 발화(3프레임·300ms)라도 대비<22dB·보내지 않는다
        if (isLowContrastNoise(evidence, activeMs)) {
            return SpeechDecision(
                false,
                String.format(Locale.US, "저대비 잡음(대비 %.1fdB · 연속 %dms)", evidence.contrastDb, evidence.longestRunMs)
            )
        }
        if (strong) return SpeechDecision(true, "정상 발화")
        val why = if (voicedFrames == 1 && activeMs == 0) "짧은 한 음절(초기 구간)" else "짧은 발화"
        return SpeechDecision(true, why)
    }

    /**
     * v3.6.10-anti-echo: 저대비 주변 잡음 판정 (실사고 13:53:06 ~ 13:54:38).
     *  - 짧은 저대비 잡음: 대비 < 22dB && 연속 < 300ms — 13:53:27(15.0dB · 연속 160ms) ·
     *    13:53:52(19.2dB · 200ms) · 13:54:19(18.6dB · 200ms) · 13:54:38(20.0dB · 200ms)
     *  - 아주 짧은 저대비 잡음: 신호 ≤ 250ms && 대비 < 21dB
     *  - 긴 저대비 배경 잡음: 길지만 대비 < 22dB — 13:53:06(15.8dB · 14.7초 · 연속 660ms)
     *  - 실제 발화 6턴은 31.0~37.2dB · 조용한 방 작은 목소리는 보통 24dB 이상 → 보호된다.
     *  → 결국 대비 22dB 미만은 길이와 무관하게 Whisper 로 보내지 않는다.
     */
    fun isLowContrastNoise(evidence: SpeechEvidence, activeMs: Int): Boolean {
        val c = evidence.contrastDb
        val shortLowContrast = c < LOW_CONTRAST_MAX_DB && evidence.longestRunMs < LOW_CONTRAST_RUN_MS
        val veryShortLowContrast = activeMs <= LOW_CONTRAST_SHORT_ACTIVE_MS && c < LOW_CONTRAST_SHORT_DB
        val longLowContrast = c < LOW_CONTRAST_MAX_DB
        return shortLowContrast || veryShortLowContrast || longLowContrast
    }

    /** v3.6.8-context-vad: evaluateSpeech 의 통과 여부만 — 이름 유지 (hasEnoughSpeech) */
    fun hasEnoughSpeech(
        voicedFrames: Int,
        activeMs: Int,
        trimmedBytes: Int,
        evidence: SpeechEvidence
    ): Boolean = evaluateSpeech(voicedFrames, activeMs, trimmedBytes, evidence).send

    /**
     * v3.6.8-context-vad: 녹음 종료 진단 로그 — 전체 녹음 시간 · activeMs · voicedFrames/totalFrames ·
     * 실제 음성 연속 구간 · 무음 제거 후 오디오 길이 · 앞뒤 여백 제외 유효 음성 길이 · 배경/대비.
     * 원음·발화 원문·토큰은 넣지 않는다.
     */
    fun formatRecordLog(
        reason: String,
        totalMs: Int,
        activeMs: Int,
        voicedFrames: Int,
        totalFrames: Int,
        evidence: SpeechEvidence,
        trimmedMs: Int
    ): String = String.format(
        Locale.US,
        "Whisper 녹음 종료 · %s · %dms · 신호 %dms · 발화 %d/%d프레임 · 연속 %dms · 유효음성 %dms · 무음제거후 %dms · 배경 %.0f · 대비 %.1fdB",
        reason, totalMs, activeMs, voicedFrames, totalFrames,
        evidence.longestRunMs, evidence.voicedMs, trimmedMs, evidence.backgroundRms, evidence.contrastDb
    )

    /** v3.6.8-context-vad: Whisper 전송 생략 사유 로그 (전송/차단 사유 · 유효 음성 길이 · 연속 구간) */
    fun formatRejectLog(
        decision: SpeechDecision,
        voicedFrames: Int,
        totalFrames: Int,
        activeMs: Int,
        totalMs: Int,
        trimmedMs: Int,
        wavBytes: Int,
        evidence: SpeechEvidence
    ): String = String.format(
        Locale.US,
        "Whisper 전송 생략 · 사유=%s · 발화 %d/%d프레임 · 신호 %dms · 녹음 %dms · 연속 %dms · 유효음성 %dms · 무음제거후 %dms (%.0f KB) → 올리지 않고 다시 듣기",
        decision.reason, voicedFrames, totalFrames, activeMs, totalMs,
        evidence.longestRunMs, evidence.voicedMs, trimmedMs, wavBytes / 1024.0
    )

    /** v3.6.8-context-vad: Whisper 전송 로그 (판단 사유 · 무음 제거 후 길이 · 힌트 글자 수만 — 힌트 원문 없음) */
    fun formatSendLog(
        decision: SpeechDecision,
        trimmedMs: Int,
        wavBytes: Int,
        hintChars: Int
    ): String = String.format(
        Locale.US,
        "Whisper 전송 · %dms (%.0f KB) · 사유=%s · 힌트 %d자",
        trimmedMs, wavBytes / 1024.0, decision.reason, hintChars
    )

    /**
     * 직전 대화 문맥 힌트 (≤ [HINT_MAX_CHARS]자). 비어 있으면 "".
     *  - 지니 답변 + 사용자 발화를 합쳐 160자 이하면 그대로, 넘으면 사용자 발화에 최대 60자,
     *    지니 답변에 남은 만큼(최소 20자)을 배분한다. 공백·줄바꿈은 한 칸으로 정리.
     */
    fun buildHint(lastUserText: String?, lastAssistantText: String?): String {
        val u = squash(lastUserText)
        val a = squash(lastAssistantText)
        if (u.isEmpty() && a.isEmpty()) return ""
        if (a.isEmpty()) return u.take(HINT_MAX_CHARS).trim()
        if (u.isEmpty()) return a.take(HINT_MAX_CHARS).trim()
        val combined = a + " " + u
        if (combined.length <= HINT_MAX_CHARS) return combined.trim()
        val uBudget = Math.min(u.length, 60)
        val aBudget = (HINT_MAX_CHARS - 1 - uBudget).coerceAtLeast(20)
        val aPart = a.take(aBudget)
        val uPart = u.take(Math.min(u.length, HINT_MAX_CHARS - 1 - aPart.length))
        if (uPart.isEmpty()) return aPart.take(HINT_MAX_CHARS).trim()
        return (aPart + " " + uPart).take(HINT_MAX_CHARS).trim()
    }

    /**
     * `POST {baseUrl}/voice/stt?hint=...` — Bearer 토큰 · `Content-Type: audio/wav` · 본문 WAV 원음.
     * 절대 예외를 던지지 않는다 — 실패는 [SttResult.ok]=false + [SttResult.error] 로 돌려준다.
     */
    fun uploadWav(
        baseUrl: String,
        token: String,
        wavBytes: ByteArray,
        hint: String,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): SttResult {
        val tk = token.trim()
        if (tk.isEmpty()) return SttResult(false, error = "토큰 없음")
        val base = normalizeBaseUrl(baseUrl.trim())
        if (base.isEmpty()) return SttResult(false, error = "주소 없음")
        if (wavBytes.isEmpty()) return SttResult(false, error = "WAV 비어 있음")
        val limit = if (timeoutMs > 0) timeoutMs else DEFAULT_TIMEOUT_MS
        val endpoint = base.trimEnd('/') + "/voice/stt" +
            if (hint.isNotBlank()) "?hint=" + URLEncoder.encode(hint.trim(), "UTF-8") else ""
        var conn: HttpURLConnection? = null
        val startedAt = System.nanoTime()
        try {
            val c = URL(endpoint).openConnection() as HttpURLConnection
            conn = c
            c.instanceFollowRedirects = false
            c.requestMethod = "POST"
            c.connectTimeout = Math.min(limit, CONNECT_TIMEOUT_MS)
            c.readTimeout = limit
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer " + tk)
            c.setRequestProperty("Content-Type", "audio/wav")
            c.setRequestProperty("Accept", "application/json")
            c.setFixedLengthStreamingMode(wavBytes.size)
            c.connect()
            c.outputStream.use { out ->
                out.write(wavBytes)
                out.flush()
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            val elapsedMs = ((System.nanoTime() - startedAt) / 1000000L).toInt()
            if (code !in 200..299) {
                val parsed = parseSttResponse(raw)
                val jsonOk = parsed.error != "JSON 아님" && parsed.error != "빈 응답"
                val reason = if (jsonOk) parsed.error else raw.trim().take(80)
                val lat = if (parsed.latencyMs > 0) parsed.latencyMs else elapsedMs
                return SttResult(
                    ok = false,
                    text = parsed.text,
                    provider = parsed.provider,
                    model = parsed.model,
                    latencyMs = lat,
                    error = "HTTP " + code + (if (reason.isNotEmpty()) " " + reason else ""),
                    noSpeech = parsed.noSpeech
                )
            }
            val r = parseSttResponse(raw)
            val lat = if (r.latencyMs > 0) r.latencyMs else elapsedMs
            return r.copy(latencyMs = lat)
        } catch (e: SocketTimeoutException) {
            return SttResult(false, error = "시간 초과(" + limit + "ms)")
        } catch (e: Exception) {
            val detail = (e.message ?: "").ifBlank { e.javaClass.simpleName }
            return SttResult(
                false,
                error = "연결 실패 " + e.javaClass.simpleName + " " + detail.take(60)
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /**
     * 서버 응답 JSON 파싱.
     *  - {"ok": true, "text": "...", "provider": "groq", "model": "whisper-large-v3-turbo", "latency_ms": 812}
     *  - {"ok": true, "text": "", "no_speech": true, ...}  → 무음·환각 판정 (v3.6.4-whisper-fix)
     *  - {"ok": false, "error": "rate_limited"} / {"ok": false, "message": "..."}
     */
    fun parseSttResponse(json: String): SttResult {
        val t = json.trim()
        if (t.isEmpty()) return SttResult(false, error = "빈 응답")
        val obj: JSONObject = try {
            JSONObject(t)
        } catch (e: Exception) {
            return SttResult(false, error = "JSON 아님")
        }
        val ok = obj.optBoolean("ok", false)
        val text = obj.optString("text", "").trim()
        val provider = obj.optString("provider", "").trim()
        val model = obj.optString("model", "").trim()
        val latency = if (obj.has("latency_ms")) obj.optInt("latency_ms", 0) else obj.optInt("latencyMs", 0)
        val noSpeech = obj.optBoolean("no_speech", false) || obj.optBoolean("noSpeech", false)
        var error = obj.optString("error", "").trim()
        if (!ok && error.isEmpty()) error = obj.optString("message", "").trim()
        if (!ok && error.isEmpty()) error = "서버 오류"
        return SttResult(ok, text, provider, model, latency, error, noSpeech)
    }

    /** https:// 가 없으면 붙인다 (JiniClient.normalizeBaseUrl 과 같은 규칙 · Android 의존 없이 복제) */
    internal fun normalizeBaseUrl(input: String): String {
        if (input.isEmpty()) return ""
        return if (input.startsWith("http://") || input.startsWith("https://")) input else "https://" + input
    }

    private fun squash(input: String?): String {
        if (input == null) return ""
        val sb = StringBuilder(input.length)
        var prevSpace = false
        for (ch in input) {
            if (ch.isWhitespace()) {
                if (!prevSpace && sb.isNotEmpty()) sb.append(' ')
                prevSpace = true
            } else {
                sb.append(ch)
                prevSpace = false
            }
        }
        return sb.toString().trim()
    }

    private fun putAscii(out: ByteArray, off: Int, s: String) {
        for (i in s.indices) out[off + i] = s[i].code.toByte()
    }

    private fun putIntLE(out: ByteArray, off: Int, v: Int) {
        out[off] = (v and 0xFF).toByte()
        out[off + 1] = ((v shr 8) and 0xFF).toByte()
        out[off + 2] = ((v shr 16) and 0xFF).toByte()
        out[off + 3] = ((v shr 24) and 0xFF).toByte()
    }

    private fun putShortLE(out: ByteArray, off: Int, v: Int) {
        out[off] = (v and 0xFF).toByte()
        out[off + 1] = ((v shr 8) and 0xFF).toByte()
    }
}
