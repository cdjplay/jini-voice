package com.jini.voice

import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale

/**
 * 8095 음성 API 호출 결과
 * - error: 로그·화면용 자세한 오류
 * - errorSpeech: TTS 로 읽어 줄 짧은 안내
 */
data class JiniReply(
    val ok: Boolean,
    val text: String,
    val error: String = "",
    val errorSpeech: String = ""
)

/**
 * v2.6: 8095 /samsung/status 조회 결과
 * - ok: 응답 JSON 의 ok == true 여부
 * - power: 소문자로 정규화한 전원 상태("on" · "off" · "standby" …)
 * - error: 조회 실패·응답 오류 시의 짧은 사유
 */
data class TvStatusResult(
    val ok: Boolean,
    val power: String,
    val error: String = ""
)

/**
 * POST {baseUrl}/voice
 *   Authorization: Bearer {token}
 *   Content-Type: application/json
 *   {"text": "...", "session_id": "..."}
 * 응답: {"ok": true, "reply": "..."} — reply / text / message 중 있는 값을 사용
 *
 * v1.1: 오류 메시지에 실제 걸린 시간(ms/초)과 어느 단계(connect/send/read)에서
 * 시간 초과가 났는지, HTTP 응답 본문·예외 메시지를 그대로 남긴다.
 */
object JiniClient {
    const val CONNECT_TIMEOUT_MS = 10000
    const val READ_TIMEOUT_MS = 45000

    private const val STAGE_CONNECT = "연결(connect)"
    private const val STAGE_SEND = "요청 전송(send)"
    private const val STAGE_READ = "응답(read)"

    fun ask(baseUrl: String, token: String, text: String, sessionId: String): JiniReply {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) {
            return JiniReply(false, "", "8095 토큰이 설정되지 않았어요.", "설정에서 토큰을 입력해 주세요.")
        }
        val base = normalizeBaseUrl(baseUrl.trim())
        if (base.isEmpty()) {
            return JiniReply(false, "", "8095 주소가 비어 있어요.", "설정에서 주소를 확인해 주세요.")
        }
        val endpoint = base.trimEnd('/') + "/voice"
        val payload = JSONObject().put("text", text).put("session_id", sessionId).toString()
        var conn: HttpURLConnection? = null
        val startedAt = SystemClock.elapsedRealtime()
        var stage = STAGE_CONNECT
        try {
            val c = URL(endpoint).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "POST"
            c.connectTimeout = CONNECT_TIMEOUT_MS
            c.readTimeout = READ_TIMEOUT_MS
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer " + trimmedToken)
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.setRequestProperty("Accept", "application/json")
            val bytes = payload.toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(bytes.size)

            // 연결 단계를 분리해 connect 제한 초과인지 read 제한 초과인지 구분한다
            stage = STAGE_CONNECT
            c.connect()
            stage = STAGE_SEND
            c.outputStream.use { out ->
                out.write(bytes)
                out.flush()
            }
            stage = STAGE_READ
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            val elapsed = elapsedText(SystemClock.elapsedRealtime() - startedAt)
            when {
                code == 401 -> return JiniReply(
                    false, "", "토큰이 맞지 않아요 (HTTP 401 · " + elapsed + ").",
                    "토큰이 맞지 않아요. 설정을 확인해 주세요."
                )
                code == 429 -> return JiniReply(
                    false, "", "로그인 실패가 많아 잠시 막혔어요 (HTTP 429 · " + elapsed + ").",
                    "잠시 후에 다시 시도해 주세요."
                )
                code == 403 -> return JiniReply(
                    false, "", "8095가 허용하지 않았어요 (HTTP 403 · " + elapsed + ").",
                    "접속이 허용되지 않았어요. 설정을 확인해 주세요."
                )
                code !in 200..299 -> return JiniReply(
                    false, "",
                    "8095 응답 오류 (HTTP " + code + " · " + elapsed + "): " + raw.trim().take(200),
                    "잠시 후에 다시 말해 주세요."
                )
            }
            return parseBody(raw)
        } catch (e: SocketTimeoutException) {
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val where = when (stage) {
                STAGE_CONNECT -> STAGE_CONNECT + " 제한 " + CONNECT_TIMEOUT_MS / 1000 + "초"
                STAGE_SEND -> STAGE_SEND + " 중"
                else -> STAGE_READ + " 제한 " + READ_TIMEOUT_MS / 1000 + "초"
            }
            val detail = e.message ?: e.javaClass.simpleName
            return JiniReply(
                false, "",
                "8095 시간 초과 — " + where + ", 실제 " + elapsedText(elapsedMs) + " (" + detail + ")",
                "대답이 너무 늦어서 그만 들을게요. 다시 말해 주세요."
            )
        } catch (e: Exception) {
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val detail = (e.message ?: "").ifBlank { e.javaClass.simpleName }
            return JiniReply(
                false, "",
                "8095 연결 실패 — " + stage + ", 실제 " + elapsedText(elapsedMs) + ": " +
                    e.javaClass.simpleName + " " + detail,
                "연결하지 못했어요. 와이파이와 설정을 확인해 주세요."
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /** v2.6: 거실 삼성 TV 상태 조회 — GET {baseUrl}/samsung/status, Bearer 토큰, connect 2초 · read 3초 */
    const val TV_CONNECT_TIMEOUT_MS = 2000
    const val TV_READ_TIMEOUT_MS = 3000

    fun fetchSamsungStatus(baseUrl: String, token: String): TvStatusResult {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) return TvStatusResult(false, "", "8095 토큰이 없어요")
        val base = normalizeBaseUrl(baseUrl.trim())
        if (base.isEmpty()) return TvStatusResult(false, "", "8095 주소가 없어요")
        val endpoint = base.trimEnd('/') + "/samsung/status"
        var conn: HttpURLConnection? = null
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val c = URL(endpoint).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "GET"
            c.connectTimeout = TV_CONNECT_TIMEOUT_MS
            c.readTimeout = TV_READ_TIMEOUT_MS
            c.setRequestProperty("Authorization", "Bearer " + trimmedToken)
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            val elapsed = elapsedText(SystemClock.elapsedRealtime() - startedAt)
            if (code !in 200..299) {
                val body = raw.trim().take(120)
                return TvStatusResult(false, "", "HTTP " + code + " · " + elapsed + if (body.isNotEmpty()) ": " + body else "")
            }
            val obj = try {
                JSONObject(raw.trim())
            } catch (e: Exception) {
                return TvStatusResult(false, "", "JSON 아님 · " + elapsed)
            }
            val ok = obj.optBoolean("ok", false)
            val power = obj.optString("power", "").trim().lowercase(Locale.US)
            if (!ok) {
                val reason = obj.optString("reason", "").trim()
                return TvStatusResult(false, power, "ok=false" + if (reason.isNotEmpty()) " (" + reason + ")" else "")
            }
            return TvStatusResult(true, power, "")
        } catch (e: SocketTimeoutException) {
            return TvStatusResult(false, "", "시간 초과 · " + elapsedText(SystemClock.elapsedRealtime() - startedAt))
        } catch (e: Exception) {
            val detail = (e.message ?: "").ifBlank { e.javaClass.simpleName }
            return TvStatusResult(false, "", e.javaClass.simpleName + " " + detail)
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /** 실제 걸린 시간을 ms/초로 표시 (예: 812ms → "812ms (0.8초)") */
    private fun elapsedText(ms: Long): String =
        if (ms < 1000) ms.toString() + "ms"
        else String.format(Locale.US, "%.1f초(%dms)", ms / 1000.0, ms)

    private fun normalizeBaseUrl(input: String): String {
        if (input.isEmpty()) return ""
        return if (input.startsWith("http://") || input.startsWith("https://")) input else "https://" + input
    }

    private fun parseBody(raw: String): JiniReply {
        val t = raw.trim()
        if (t.isEmpty()) {
            return JiniReply(false, "", "8095가 빈 응답을 보냈어요.", "대답을 받지 못했어요.")
        }
        val obj: JSONObject? = try {
            JSONObject(t)
        } catch (e: Exception) {
            null
        }
        if (obj == null) {
            // JSON 이 아니면(format=text 같은 일반 텍스트 응답) 본문을 그대로 답으로 사용
            return JiniReply(true, t.take(1200), "", "")
        }
        val reply = firstNonBlank(obj, "reply", "text", "message")
        if (reply.isEmpty()) {
            return JiniReply(false, "", "8095 응답에 답장이 없어요: " + t.take(200), "대답을 받지 못했어요.")
        }
        val ok = obj.optBoolean("ok", true)
        return JiniReply(ok, reply, "", "")
    }

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optString(k, "").trim()
                if (v.isNotEmpty()) return v
            }
        }
        return ""
    }
}
