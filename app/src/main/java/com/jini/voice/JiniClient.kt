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
    val errorSpeech: String = "",
    val paidAnswer: Boolean = false,
    val evidence: String = "",
    /** v3.6.8-context-vad: 서버가 선택 필드(stt_hint · hint · context_hint · place_hint)로 보낸 확정 문맥 힌트 — 없으면 "" (기존 API 100% 호환) */
    val sttHint: String = "",
    /** v3.6.9-final: 서버 구조화 상태(quality · evidence_fallback · no_new_place · no_evidence · error · route · place_hint) — 없으면 기본값 */
    val status: ReplyStatus = ReplyStatus()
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
 * R11-HOTFIX6: 8095 GPT 공개 설정 API 결과 (GET/POST /voice/ai/config)
 * - config: 서버가 돌려준 공개 설정 JSON (gpt_* 6개 · token_configured · enabled · updated_at 등)
 * - error: 기계용 코드, message: 화면에 그대로 보여 줄 한국어 안내
 */
data class GptConfigResult(
    val ok: Boolean,
    val httpCode: Int = 0,
    val config: JSONObject? = null,
    val error: String = "",
    val message: String = ""
)

/**
 * POST {baseUrl}/voice
 *   Authorization: Bearer {token}
 *   Content-Type: application/json
 *   {"text": "...", "session_id": "...", "client_net": "internal|external"}
 *   (v3.6.17-url-loc: 위치 공유가 켜져 있고 권한이 있을 때만 "client_lat" · "client_lon" 도 함께)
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

    fun ask(
        baseUrl: String,
        token: String,
        text: String,
        sessionId: String,
        detailedDiagnostics: Boolean = true,
        clientLat: Double? = null,
        clientLon: Double? = null
    ): JiniReply {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) {
            return JiniReply(false, "", "8095 토큰이 설정되지 않았어요.", "설정에서 토큰을 입력해 주세요.")
        }
        val base = normalizeBaseUrl(baseUrl.trim())
        if (base.isEmpty()) {
            return JiniReply(false, "", "8095 주소가 비어 있어요.", "설정에서 주소를 확인해 주세요.")
        }
        val schedule = SchedulePanel.isSchedule(text)
        val endpoint = base.trimEnd('/') + if (schedule) "/voice/schedule" else "/voice"
        // v3.6.17-url-loc: client_net 은 항상(실제로 고른 주소 기준 internal/external),
        // 위치(client_lat · client_lon)는 있을 때만 반올림해 붙인다(없으면 조용히 생략)
        val payload = ClientInfoPolicy.buildVoicePayload(text, sessionId, base, clientLat, clientLon).toString()
        var conn: HttpURLConnection? = null
        val startedAt = SystemClock.elapsedRealtime()
        var stage = STAGE_CONNECT
        try {
            val c = URL(endpoint).openConnection() as HttpURLConnection
            conn = c
            c.instanceFollowRedirects = false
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
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val elapsed = elapsedText(elapsedMs)
            if (schedule && code == 404) return JiniReply(false, "8095 예약 모듈을 R2로 업데이트해 주세요.")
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
            return parseBody(raw, detailedDiagnostics, elapsedMs, schedule)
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

    /** R11-HOTFIX6: GPT 스위치·상한 설정 조회 — GET {baseUrl}/voice/ai/config, Bearer 토큰 */
    private const val GPT_CONFIG_TIMEOUT_MS = 12000

    fun fetchGptConfig(baseUrl: String, token: String): GptConfigResult =
        gptConfigRequest(baseUrl, token, "GET", null, "/voice/ai/config", "8095 서버 업데이트(HOTFIX6)가 필요합니다.")

    /** R11-HOTFIX6: GPT 스위치·상한 저장 — POST {baseUrl}/voice/ai/config, Bearer 토큰 */
    fun saveGptConfig(baseUrl: String, token: String, patch: JSONObject): GptConfigResult =
        gptConfigRequest(baseUrl, token, "POST", patch, "/voice/ai/config", "8095 서버 업데이트(HOTFIX6)가 필요합니다.")

    /** v3.5.2: OpenAI API 사용 가능 상태 조회 — GET {baseUrl}/voice/ai/status, Bearer 토큰(읽기 전용) */
    fun fetchAiStatus(baseUrl: String, token: String): GptConfigResult =
        gptConfigRequest(baseUrl, token, "GET", null, "/voice/ai/status", "8095 서버 상태 조회를 지원하지 않아요.")

    private fun gptConfigRequest(
        baseUrl: String,
        token: String,
        method: String,
        payload: JSONObject?,
        path: String = "/voice/ai/config",
        notFoundMessage: String = "8095 서버 업데이트(HOTFIX6)가 필요합니다."
    ): GptConfigResult {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) return GptConfigResult(false, 0, null, "no_token", "8095 토큰을 확인해 주세요.")
        val base = normalizeBaseUrl(baseUrl.trim())
        if (base.isEmpty()) return GptConfigResult(false, 0, null, "no_url", "8095 주소를 확인해 주세요.")
        val endpoint = base.trimEnd('/') + path
        var conn: HttpURLConnection? = null
        try {
            val c = URL(endpoint).openConnection() as HttpURLConnection
            conn = c
            c.instanceFollowRedirects = false
            c.requestMethod = method
            c.connectTimeout = GPT_CONFIG_TIMEOUT_MS
            c.readTimeout = GPT_CONFIG_TIMEOUT_MS
            c.setRequestProperty("Authorization", "Bearer " + trimmedToken)
            c.setRequestProperty("Accept", "application/json")
            if (payload != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = payload.toString().toByteArray(Charsets.UTF_8)
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { out ->
                    out.write(bytes)
                    out.flush()
                }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val raw = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
            }.orEmpty()
            val obj: JSONObject? = try {
                JSONObject(raw.trim())
            } catch (e: Exception) {
                null
            }
            if (code == 404) {
                return GptConfigResult(false, code, null, "not_updated", notFoundMessage)
            }
            if (code == 401) {
                return GptConfigResult(false, code, null, "unauthorized", "8095 토큰을 확인해 주세요.")
            }
            if (code == 429) {
                return GptConfigResult(false, code, obj, "too_many", "로그인 실패가 많아 잠시 막혔어요. 잠시 후 다시 시도해 주세요.")
            }
            if (code !in 200..299) {
                val msg = obj?.optString("message", "")?.trim().orEmpty()
                val err = obj?.optString("error", "")?.trim().orEmpty()
                val shown = msg.ifEmpty { err }.ifEmpty { raw.trim().take(200) }
                return GptConfigResult(false, code, obj, err.ifEmpty { "http_" + code }, "서버 오류 (HTTP " + code + "): " + shown)
            }
            if (obj == null) return GptConfigResult(false, code, null, "bad_json", "서버 응답을 읽지 못했어요.")
            if (!obj.optBoolean("ok", false)) {
                val msg = obj.optString("message", "").trim()
                val err = obj.optString("error", "").trim()
                return GptConfigResult(false, code, obj, err.ifEmpty { "server_error" }, msg.ifEmpty { "서버가 설정을 거부했어요." })
            }
            return GptConfigResult(true, code, obj, "", "")
        } catch (e: SocketTimeoutException) {
            return GptConfigResult(false, 0, null, "timeout", "8095 시간 초과 — Wi-Fi와 8095 주소를 확인해 주세요.")
        } catch (e: Exception) {
            val detail = (e.message ?: "").ifBlank { e.javaClass.simpleName }
            return GptConfigResult(false, 0, null, "network", "8095 연결 실패: " + detail)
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

    internal fun normalizeBaseUrl(input: String): String {
        if (input.isEmpty()) return ""
        return if (input.startsWith("http://") || input.startsWith("https://")) input else "https://" + input
    }

    private fun parseBody(
        raw: String,
        detailedDiagnostics: Boolean = true,
        elapsedMs: Long = 0,
        scheduleEndpoint: Boolean = false
    ): JiniReply {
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
        val route = obj.optString("routed_to", "local")
        val failure = obj.optString("error", "")
        val reason = obj.optString("g1_error", "")
        val info = obj.optJSONObject("diagnostic")
        // v3.6.9-final: 응답 경로를 정확히 구분한다 — 상세 AI 진단 필드가 없다고 구버전 서버로 단정하지 않는다.
        //  · 상세 AI 진단(detailed) · AI 위임(ai) · 카카오 로컬(kakao) · 일반 기기제어(control) · 예약(schedule) · 일반 로컬(local)
        val kind = VoiceDiagnostic.responseKind(obj, scheduleEndpoint)
        val isAiPath = kind == VoiceDiagnostic.KIND_DETAILED || kind == VoiceDiagnostic.KIND_AI
        if (isAiPath || !detailedDiagnostics) {
            // AI 경로는 기존 한 줄 그대로 · 로컬 경로(상세 ON)는 아래 블록의 [응답 경로] 가 보여 준다
            LogBus.add("응답 경로", "경로=$route · 오류=$failure · 무료 AI 결과=$reason")
        }
        // v3.5.2: 기존 로그(문맥·질문·검색어) — AI 진단 응답에 레거시 필드가 있을 때만 그대로 남긴다
        if (isAiPath && VoiceDiagnostic.hasLegacyFields(info)) {
            for (line in VoiceDiagnostic.formatLegacy(info!!)) LogBus.add(line.tag, line.message)
        }
        if (detailedDiagnostics) {
            when (kind) {
                VoiceDiagnostic.KIND_DETAILED -> for (line in VoiceDiagnostic.formatDetailed(info!!)) LogBus.add(line.tag, line.message)
                VoiceDiagnostic.KIND_AI -> for (line in VoiceDiagnostic.formatNoDetailDiagnostic(obj, route, elapsedMs)) LogBus.add(line.tag, line.message)
                else -> for (line in VoiceDiagnostic.formatLocalDiagnostic(obj, route, elapsedMs, scheduleEndpoint)) LogBus.add(line.tag, line.message)
            }
        }
        if (failure == "free_only") return JiniReply(false, "질문을 처음부터 다시 말씀해 주세요.")
        val reply = firstNonBlank(obj, "reply", "text", "message")
        if (reply.isEmpty()) {
            return JiniReply(false, "", "8095 응답에 답장이 없어요: " + t.take(200), "대답을 받지 못했어요.")
        }
        val ok = obj.optBoolean("ok", true)
        val evidence = buildString {
            val items = obj.optJSONArray("evidence")
            if (items != null) {
                for (i in 0 until minOf(3,items.length())) {
                    val row = items.optJSONObject(i) ?: continue
                    val host = row.optString("host","").take(120)
                    val quote = row.optString("excerpt","").take(115)
                    if (host.isBlank() || quote.isBlank()) continue
                    if (isEmpty()) append("\n\n검색 근거")
                    append("\n\n").append(host)
                    val count = row.optInt("domains",1)
                    if (count > 1) append(" · 상호 일치 ").append(count).append("개 도메인")
                    append("\n").append(quote)
                }
            }
        }
        return JiniReply(ok, reply, "", "", ok && obj.optString("routed_to")=="gpt_fallback" && obj.optString("provider")=="openai", evidence,
            WhisperHintPolicy.pickServerHintFromJson(obj),
            WhisperHintPolicy.statusFromJson(obj)
        )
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
