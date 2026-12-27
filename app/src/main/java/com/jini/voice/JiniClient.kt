package com.jini.voice

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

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
 * POST {baseUrl}/voice
 *   Authorization: Bearer {token}
 *   Content-Type: application/json
 *   {"text": "...", "session_id": "..."}
 * 응답: {"ok": true, "reply": "..."} — reply / text / message 중 있는 값을 사용
 */
object JiniClient {
    const val CONNECT_TIMEOUT_MS = 8000
    const val READ_TIMEOUT_MS = 45000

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
            c.outputStream.use { out ->
                out.write(bytes)
                out.flush()
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            when {
                code == 401 -> return JiniReply(
                    false, "", "토큰이 맞지 않아요 (HTTP 401).",
                    "토큰이 맞지 않아요. 설정을 확인해 주세요."
                )
                code == 429 -> return JiniReply(
                    false, "", "로그인 실패가 많아 잠시 막혔어요 (HTTP 429).",
                    "잠시 후에 다시 시도해 주세요."
                )
                code == 403 -> return JiniReply(
                    false, "", "8095가 허용하지 않았어요 (HTTP 403).",
                    "접속이 허용되지 않았어요. 설정을 확인해 주세요."
                )
                code !in 200..299 -> return JiniReply(
                    false, "", "8095 응답 오류 (HTTP " + code + ")",
                    "잠시 후에 다시 말해 주세요."
                )
            }
            return parseBody(raw)
        } catch (e: SocketTimeoutException) {
            return JiniReply(
                false, "", "8095 응답 시간 초과 (read " + READ_TIMEOUT_MS / 1000 + "초)",
                "대답이 너무 늦어서 그만 들을게요. 다시 말해 주세요."
            )
        } catch (e: Exception) {
            return JiniReply(
                false, "", "8095 연결 실패: " + e.javaClass.simpleName + " " + (e.message ?: ""),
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
