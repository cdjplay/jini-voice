package com.jini.voice

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Arrays

/**
 * v3.6.3-whisper: 무료 서버 Whisper(8095 `POST /voice/stt` → 8096 Groq `whisper-large-v3-turbo`) STT 클라이언트.
 * Android 의존 없음 · JVM 단위시험 가능.
 *
 *  - 호출어("지니야")는 그대로 1.14 오프라인 KWS 가 잡고, 깨어난 뒤 본문·명령만 이 경로로 받는다.
 *  - 녹음은 16kHz 모노 PCM16 원음 그대로 모아 [buildWav16kMono] 로 표준 44바이트 RIFF/WAVE 로 만든다.
 *  - 앞뒤 무음이 길면 [trimSilencePcm16] 로 다듬되 앞뒤 250ms 는 남겨 첫·마지막 음절을 절대 자르지 않는다.
 *  - 직전 대화의 사용자 발화 · 지니 답변에서 짧은 힌트([buildHint], ≤ 160자)를 만들어 `?hint=` 로 보낸다
 *    (Whisper 가 "산티탐 무카타" · "다낭" 같은 후속 발화의 고유명사를 바로잡게 해 준다).
 *  - 실패(구서버 HTTP 404 · 429 · 시간 초과 · 연결 실패 · 빈 응답 · ok=false)면 VoiceService 가
 *    구글 SpeechRecognizer(ko-KR) 로 대체하고, 그마저 네트워크 오류면 기존 오프라인 1.14 로 이어 간다.
 *  - v3.6.4-whisper-fix: 업로드 전에 [hasEnoughSpeech] 로 '진짜 말소리'인지 먼저 본다 — 호출 응답음 꼬리
 *    (1프레임 · 신호 0ms · 0.3초 10KB)나 배경 잡음 조각은 Whisper 로 보내지 않고 조용히 다시 듣는다.
 *  - v3.6.4-whisper-fix: 서버가 무음·환각 판정으로 돌려준 `no_speech: true` · 빈 텍스트는 오류가 아니라
 *    조용히 다시 듣기(handleSilence)로 처리한다 ("아" · "오븐 비공자" 같은 헛인식이 AI 로 가지 않는다).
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
    /** v3.6.4-whisper-fix: 발화가 그보다 짧을 때의 마지막 기준 — 다듬은 오디오 길이(ms). 한 음절(≈600ms)은 통과, 응답음 꼬리(≈350~450ms)는 탈락 */
    const val MIN_SPEECH_AUDIO_MS = 500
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
     * v3.6.4-whisper-fix: 이 녹음이 Whisper 로 보낼 만한 '진짜 말소리'인가.
     *  - 실사고(2026-12-31 10:38:43 · 10:38:59 · 10:39:17): 호출 응답음(띵띵) 꼬리 1프레임만 잡혀
     *    `발화 1/21프레임 · 신호 0ms · 0.3초 (10 KB)` 를 그대로 올려 Whisper 가 "아" 로 받아썼다.
     *  - 실사고(10:41:23): 아무 말도 없는데 "오븐 비공자" — 말소리 없는 조각을 올려 생긴 무음 환각.
     *  - 통과: [voicedFrames] ≥ [MIN_VOICED_FRAMES](3) 이고 [activeMs] ≥ [MIN_ACTIVE_MS](300ms) —
     *    실제 발화("종료" 5/28프레임 · 500ms · 31KB, "사무실 보조등 꺼." 16/42프레임 · 1600ms · 77KB) 전부 통과.
     *  - 그보다 짧으면 다듬은 오디오가 [MIN_SPEECH_AUDIO_MS](500ms) 이상일 때만 통과 —
     *    '꺼'·'켜'·'응' 같은 한 음절(1프레임 + 앞뒤 250ms 여백 = 600ms ≈ 19KB)은 통과하고,
     *    녹음 맨 앞 1~2프레임 응답음 꼬리(100~200ms + 꼬리 여백 250ms = 350~450ms ≈ 11~14KB)는 걸러진다.
     *  - 발화 프레임이 하나도 없으면([voicedFrames] < 1) 길이와 무관하게 탈락.
     *  - [trimmedBytes] 는 44바이트 WAV 헤더를 포함한 WAV 전체 크기.
     */
    fun hasEnoughSpeech(voicedFrames: Int, activeMs: Int, trimmedBytes: Int): Boolean {
        if (voicedFrames < 1) return false
        val audioBytes = trimmedBytes - WAV_HEADER_BYTES
        if (audioBytes < BYTES_PER_MS) return false
        if (voicedFrames >= MIN_VOICED_FRAMES && activeMs >= MIN_ACTIVE_MS) return true
        val audioMs = audioBytes / BYTES_PER_MS
        return audioMs >= MIN_SPEECH_AUDIO_MS
    }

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
