package com.jini.voice

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 로그 한 줄 (태그 · 본문) — LogBus.add(tag, message) 로 그대로 전달 */
data class DiagLine(val tag: String, val message: String)

/**
 * v3.5.2-diag-gpt-ui + v3.6.9-final: 상세 진단 로그 포맷터 + GPT 설정 상속·해제 표시 문구 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  - [formatLegacy]: 기존 v3.5.1 로그 3줄(문맥 · 보정 질문 · 검색 요청) 그대로
 *  - [formatDetailed]: 8095 HOTFIX7+ 응답 diagnostic 의 상세 필드를 읽어 로그 줄로 만든다.
 *    구버전 서버에서 없는 필드는 "미지원"/"-" 로 안전하게 표시한다.
 *  - v3.6.9: 상세 진단 필드가 없다는 이유만으로 "구버전 서버" 로 판단하지 않는다.
 *    [responseKind] 로 응답 경로를 구분해 카카오 로컬 · 일반 기기제어 · 예약 · 일반 로컬 응답(AI 미사용)과
 *    AI 위임(상세 있음/없음)을 나누고, 구버전 경고는 서버 버전이 실제로 HOTFIX7 미만임이 확인될 때만 남긴다.
 *    [adoptedModelLabel] 로 최종 답변을 채택한 AI(예: Tavily + Groq)를 정확히 표시한다.
 *  - 개인정보·인증정보는 [VoicePrivacy.safe] 로 마스킹한다.
 *  - GPT 설정 화면 문구(상속 출처 · 환경변수 우선 · OpenAI 상태 · 제한 해제)도 여기서 만든다.
 */
object VoiceDiagnostic {
    /** 앱 버전 (app/build.gradle.kts versionName 과 같게 유지) */
    const val APP_VERSION = "3.6.23-stt-timeout-cooldown"

    /** HOTFIX7+ 에서만 생기는 상세 진단 키 — 하나라도 있으면 상세 진단 지원 서버 */
    private val DETAILED_KEYS = arrayOf(
        "stt_original", "corrected_question", "search_kind", "search_language", "search_queries",
        "retry_search", "responders", "ai_attempts", "synthesis_provider", "fact_check",
        "gpt_detail", "call_counts", "g1_usage", "excluded_providers",
        "versions", "hotfix"
    )

    private val ENV_NAMES = mapOf(
        "gpt_collab_enabled" to "G1_GPT_COLLAB",
        "fallback_to_gpt" to "G1_AI_FALLBACK_TO_GPT",
        "gpt_supplement_suggest" to "G1_GPT_SUPPLEMENT_SUGGEST",
        "gpt_daily_limit" to "G1_GPT_DAILY_LIMIT",
        "gpt_hourly_limit" to "G1_GPT_HOURLY_LIMIT",
        "gpt_input_max" to "G1_GPT_INPUT_MAX",
        "gpt_limits_bypass" to "G1_GPT_LIMITS_BYPASS"
    )

    private fun mask(text: String): String = VoicePrivacy.safe(text)

    private fun str(o: JSONObject?, key: String): String {
        if (o == null || !o.has(key) || o.isNull(key)) return ""
        val v = o.optString(key, "").trim()
        return if (v == "null") "" else v
    }

    private fun intOf(o: JSONObject?, vararg keys: String): Int? {
        if (o == null) return null
        for (k in keys) {
            val n = strictIntOf(o, k)
            if (n != null) return n
        }
        return null
    }

    /** 정수만 인정한다 — null · 누락 · 비정수("unknown", 1.5, true 등)는 null (v3.5.3-safe-fix [P1-4]) */
    private fun strictIntOf(o: JSONObject?, key: String): Int? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Int -> v
            is Long -> if (v >= Int.MIN_VALUE.toLong() && v <= Int.MAX_VALUE.toLong()) v.toInt() else null
            is Double -> if (v.isFinite() && v == Math.floor(v) && v >= Int.MIN_VALUE && v <= Int.MAX_VALUE) v.toInt() else null
            is Number -> {
                val d = v.toDouble()
                if (d.isFinite() && d == Math.floor(d) && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else null
            }
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun boolOf(o: JSONObject?, key: String): Boolean? {
        if (o == null || !o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> when (v.trim().lowercase(Locale.US)) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
            else -> null
        }
    }

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val v = arr.opt(i)
            if (v == null || v == JSONObject.NULL) continue
            val s = when (v) {
                is JSONObject -> v.toString()
                else -> v.toString()
            }.trim()
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    /** ms → "812ms" · "2.44초" */
    fun msText(ms: Int): String =
        if (ms < 1000) ms.toString() + "ms" else String.format(Locale.US, "%.2f초", ms / 1000.0)

    /** 응답 diagnostic 에 HOTFIX7+ 상세 필드가 하나라도 있는가 */
    fun hasDetailedFields(info: JSONObject): Boolean {
        for (k in DETAILED_KEYS) {
            if (info.has(k) && !info.isNull(k)) return true
        }
        return false
    }

    /** v3.6.9: 기존 3줄 로그(문맥 · 보정 질문 · 검색 요청)에 실제 내용이 있는 응답인가 (로컬 응답의 빈 줄 방지) */
    fun hasLegacyFields(info: JSONObject?): Boolean {
        if (info == null) return false
        if (info.has("prior") && !info.isNull("prior")) return true
        for (k in arrayOf("question", "plan", "service", "quality", "search")) {
            if (str(info, k).isNotBlank()) return true
        }
        return false
    }

    /** 기존 v3.5.1 로그 3줄 그대로 — 상세 로그 OFF 여도 항상 남는다 */
    fun formatLegacy(info: JSONObject): List<DiagLine> {
        val out = ArrayList<DiagLine>()
        val count = info.optInt("prior", 0)
        val plan = info.optString("plan", "")
        val service = VoicePrivacy.safe(info.optString("service", ""))
        val quality = info.optString("quality", "")
        out += DiagLine("문맥", "참조 가능 " + count + "쌍 · 처리=" + plan + " · AI=" + service + " · 검증=" + quality)
        out += DiagLine("보정 질문", VoicePrivacy.safe(info.optString("question", "")))
        val search = info.optString("search", "")
        if (search.isNotBlank()) out += DiagLine("검색 요청", VoicePrivacy.safe(search))
        return out
    }

    /** HOTFIX7+ 상세 진단 → 로그 줄 목록. 없는 필드는 "미지원"/"-" 로 안전하게 표시. */
    fun formatDetailed(info: JSONObject): List<DiagLine> {
        val out = ArrayList<DiagLine>()

        // 1) STT 원문
        if (info.has("stt_original") && !info.isNull("stt_original")) {
            out += DiagLine("진단 STT", "STT 원문: " + mask(str(info, "stt_original")).ifBlank { "(빈 값)" })
        } else {
            out += DiagLine("진단 STT", "STT 원문: 미지원")
        }

        // 2) 문맥 보정 질문
        val corrected = str(info, "corrected_question")
        val legacyQ = str(info, "question")
        when {
            info.has("corrected_question") && !info.isNull("corrected_question") ->
                out += DiagLine("진단 질문", "문맥 보정 질문: " + mask(corrected).ifBlank { "(빈 값)" })
            legacyQ.isNotBlank() ->
                out += DiagLine("진단 질문", "문맥 보정 질문: " + mask(legacyQ))
            else ->
                out += DiagLine("진단 질문", "문맥 보정 질문: 미지원")
        }

        // 3) 검색 종류 · 언어 · 횟수 · 재검색 사유 · 실제 검색어
        val hasSearchMeta = info.has("search_kind") || info.has("search_language") ||
            info.has("search_queries") || info.has("retry_search")
        val queriesArr = info.optJSONArray("search_queries")
        val queries = stringList(queriesArr)
        val retryObj = info.optJSONObject("retry_search")
        val retried = boolOf(retryObj, "retried") ?: false
        val retryReason = str(retryObj, "reason")
        if (!hasSearchMeta) {
            out += DiagLine("진단 검색", "검색 정보: 미지원")
        } else {
            val kind = str(info, "search_kind")
            val lang = str(info, "search_language")
            val noSearch = kind.isBlank() && lang.isBlank() && queries.isEmpty() && !retried
            if (noSearch) {
                out += DiagLine("진단 검색", "검색 없음 (일반 대화)")
            } else {
                val count = when {
                    queries.isNotEmpty() -> queries.size
                    retried -> 2
                    kind.isNotBlank() || lang.isNotBlank() -> 1
                    else -> 0
                }
                val sb = StringBuilder()
                sb.append("검색 종류=").append(kind.ifBlank { "-" })
                sb.append(" · 언어=").append(lang.ifBlank { "-" })
                sb.append(" · 검색 시도 ").append(count).append("회")
                sb.append(" · 재검색=").append(if (retried) "예" else "아니오")
                if (retried && retryReason.isNotBlank()) sb.append(" (사유: ").append(mask(retryReason)).append(")")
                out += DiagLine("진단 검색", sb.toString())
                if (queries.isNotEmpty()) {
                    val shown = queries.take(4).joinToString(" / ") { "\"" + mask(it) + "\"" }
                    val more = if (queries.size > 4) " … 외 " + (queries.size - 4) + "건" else ""
                    out += DiagLine("진단 검색어", shown + more)
                }
            }
        }

        // 4) 참여 AI · 독립 분석 모델 수 vs 검색 서비스 수 · 제외 모델 · AI별 응답시간 · 종합 모델
        val responders = stringList(info.optJSONArray("responders"))
        val providers = stringList(info.optJSONArray("providers"))
        val participants = if (responders.isNotEmpty()) responders else providers
        val hasParticipants = info.optJSONArray("responders") != null || info.optJSONArray("providers") != null
        val cc = info.optJSONObject("call_counts")
        var modelCount: Int? = intOf(info, "model_count") ?: intOf(cc, "model_count")
        var searchCount: Int? = intOf(info, "search_service_count") ?: intOf(cc, "search_service_count")
        val attemptsArr = info.optJSONArray("ai_attempts")
        val attemptLines = ArrayList<String>()
        val derivedModels = LinkedHashSet<String>()
        val derivedSearch = LinkedHashSet<String>()
        if (attemptsArr != null) {
            for (i in 0 until attemptsArr.length()) {
                val a = attemptsArr.optJSONObject(i) ?: continue
                val stage = str(a, "stage")
                val provider = str(a, "provider").ifBlank { str(a, "service") }
                val model = str(a, "model")
                val name = provider.ifBlank { model }.ifBlank { "?" }
                val isSearch = stage == "search" || name.equals("tavily", true) || provider.equals("tavily", true) || model.equals("tavily", true)
                if (isSearch) derivedSearch += name.lowercase(Locale.US) else derivedModels += name.lowercase(Locale.US)
                if (attemptLines.size < 10) {
                    val okFlag = boolOf(a, "ok") ?: (str(a, "status") == "ok")
                    val status = str(a, "status")
                    val res = if (okFlag) "성공" else "실패" + if (status.isNotBlank() && status != "ok") "(" + status + ")" else ""
                    val ms = intOf(a, "ms")
                    val extra = if (model.isNotBlank() && model != name) " [" + model + "]" else ""
                    attemptLines += name + extra + (if (isSearch) "(검색)" else "") + " " + res +
                        (if (ms != null) " " + msText(ms) else "")
                }
            }
            if (attemptsArr.length() > 0) {
                if (modelCount == null) modelCount = derivedModels.size
                if (searchCount == null) searchCount = derivedSearch.size
            }
        }
        if (!hasParticipants && modelCount == null && searchCount == null) {
            out += DiagLine("진단 AI", "참여 AI: 미지원")
        } else {
            val p = when {
                participants.isNotEmpty() -> participants.joinToString(", ")
                hasParticipants -> "없음"
                else -> "미지원"
            }
            val c = "독립 분석 모델 " + (modelCount?.let { it.toString() + "개" } ?: "미지원") + " · 검색 서비스 " +
                (searchCount?.let { it.toString() + "개" } ?: "미지원")
            out += DiagLine("진단 AI", "참여 AI: " + p + " · " + c)
        }

        val exArr = info.optJSONArray("excluded_providers")
        if (exArr == null) {
            out += DiagLine("진단 제외 AI", "참여 제외: 미지원")
        } else if (exArr.length() == 0) {
            out += DiagLine("진단 제외 AI", "참여 제외: 없음")
        } else {
            val items = ArrayList<String>()
            for (i in 0 until exArr.length()) {
                when (val v = exArr.opt(i)) {
                    is JSONObject -> {
                        val name = str(v, "provider").ifBlank { str(v, "service") }
                            .ifBlank { str(v, "model") }.ifBlank { str(v, "name") }.ifBlank { "?" }
                        val reason = str(v, "reason").ifBlank { str(v, "detail") }.ifBlank { str(v, "why") }
                        items += name + if (reason.isNotBlank()) " (사유: " + mask(reason) + ")" else ""
                    }
                    null, JSONObject.NULL -> {}
                    else -> items += mask(v.toString().trim())
                }
            }
            out += DiagLine("진단 제외 AI", "참여 제외: " + items.joinToString(" · ").ifBlank { "없음" })
        }

        when {
            attemptsArr == null -> out += DiagLine("진단 AI 시도", "AI별 응답: 미지원")
            attemptLines.isEmpty() -> out += DiagLine("진단 AI 시도", "AI별 응답: 시도 기록 없음")
            else -> {
                val more = if (attemptsArr.length() > attemptLines.size)
                    " … 외 " + (attemptsArr.length() - attemptLines.size) + "건" else ""
                out += DiagLine("진단 AI 시도", attemptLines.joinToString(" · ") + more)
            }
        }

        if (!info.has("synthesis_provider")) {
            out += DiagLine("진단 종합", "최종 종합 모델: 미지원")
        } else {
            val sp = if (info.isNull("synthesis_provider")) "" else str(info, "synthesis_provider")
            out += DiagLine("진단 종합", "최종 종합 모델: " + sp.ifBlank { "없음 (단일 응답)" })
        }

        // 4-c) v3.6.9: 최종 답변을 실제로 채택한 AI 와 대체 사유 (병렬 완료 순서 · 마지막 호출이 아니라 채택 결과 기준)
        val adopted = adoptedModelLabel(info)
        val sub = substituteText(info)
        out += DiagLine(
            "진단 채택",
            if (adopted.isBlank()) "최종 채택 AI: 미확인 (시도 내역 참고)"
            else "최종 채택 AI: " + adopted + (if (sub.isNotBlank()) " · 대체 사유: " + sub else "")
        )

        // 5) 사실 검증 · 부분 제외
        val fact = info.optJSONObject("fact_check")
        if (fact == null) {
            out += DiagLine("진단 검증", "사실 검증: 미지원")
        } else {
            val level = str(fact, "level")
            val reason = str(fact, "reason")
            val lv = when (level) {
                "allow" -> "허용(allow)"
                "warn" -> "주의(warn)"
                "block" -> "차단(block)"
                "none" -> "없음(none)"
                "not_applicable" -> "해당 없음(not_applicable)"
                "" -> "미지원"
                else -> level
            }
            val sb = StringBuilder("사실 검증: ").append(lv)
            if (reason.isNotBlank() && reason != "ok") sb.append(" · 사유: ").append(mask(reason))
            out += DiagLine("진단 검증", sb.toString())
            val warns = stringList(fact.optJSONArray("warnings"))
            val blocked = stringList(fact.optJSONArray("blocked"))
            val parts = ArrayList<String>()
            for (w in warns) parts += mask(w)
            for (b in blocked) parts += "차단:" + mask(b)
            if (parts.isNotEmpty()) {
                out += DiagLine("진단 부분 제외", "부분 제외/주의: " + parts.joinToString(", "))
            }
        }

        // 6) GPT 사용 여부 · 사유 · 남은 한도 · 제한 해제(있을 때만)
        val gd = info.optJSONObject("gpt_detail")
        if (gd == null) {
            val legacyGpt = str(info, "gpt")
            if (legacyGpt.isBlank()) out += DiagLine("진단 GPT", "GPT: 미지원")
            else out += DiagLine("진단 GPT", "GPT: 상태=" + gptStatusLabel(legacyGpt))
        } else {
            val status = str(gd, "status").ifBlank { str(info, "gpt") }
            val reason = str(gd, "reason")
            val usedFlag = boolOf(gd, "used")
            val sb = StringBuilder("GPT: 상태=").append(gptStatusLabel(status))
            if (usedFlag != null) sb.append(" · 사용=").append(if (usedFlag) "예" else "아니오")
            if (reason.isNotBlank() && reason != status) sb.append(" · 사유=").append(mask(reason))
            val rem = gd.optJSONObject("remaining") ?: info.optJSONObject("gpt_remaining")
            if (rem != null) {
                val h = intOf(rem, "hourly")
                val hl = intOf(rem, "hourly_limit")
                val d = intOf(rem, "daily")
                val dl = intOf(rem, "daily_limit")
                val parts = ArrayList<String>()
                if (h != null) parts += "시간당 " + h + (if (hl != null) "/" + hl else "") + "회"
                if (d != null) parts += "오늘 " + d + (if (dl != null) "/" + dl else "") + "회"
                if (parts.isNotEmpty()) sb.append(" · 남은 한도: ").append(parts.joinToString(" · "))
            }
            val bypass = boolOf(gd, "gpt_limits_bypass") ?: boolOf(info, "gpt_limits_bypass")
            if (bypass != null) sb.append(" · 제한 해제=").append(if (bypass) "켜짐" else "꺼짐")
            out += DiagLine("진단 GPT", sb.toString())
        }

        // 7) G1 실제 차감량 (요청별 합산) · 오늘 누적/잔여
        // v3.5.3-safe-fix [P1-4]: g1_charged 가 null · 누락 · 비정수이거나 g1_charged_known == false /
        // g1_charged_status == "unknown" 이면 0건으로 단정하지 않고 "미확인"으로 표시한다(정확한 정수일 때만 숫자).
        val chargedTop = strictIntOf(info, "g1_charged")
        val chargedCc = strictIntOf(cc, "g1_charged")
        val knownRaw = boolOf(cc, "g1_charged_known") ?: boolOf(info, "g1_charged_known")
        val statusRaw = (if (cc != null && cc.has("g1_charged_status")) str(cc, "g1_charged_status")
        else str(info, "g1_charged_status")).trim().lowercase(Locale.US)
        val hasG1Keys = (cc != null && (cc.has("g1_charged") || cc.has("g1_charged_known") || cc.has("g1_charged_status"))) ||
            info.has("g1_charged") || info.has("g1_charged_known") || info.has("g1_charged_status")
        val unknownByFlag = knownRaw == false || statusRaw == "unknown" || statusRaw == "미확인"
        val charged: Int? = when {
            unknownByFlag -> null
            chargedCc != null -> chargedCc
            chargedTop != null -> chargedTop
            else -> null
        }
        if (cc == null && !hasG1Keys) {
            out += DiagLine("진단 G1", "G1 차감: 미지원")
        } else {
            val uq = strictIntOf(cc, "user_questions")
            val mc = strictIntOf(cc, "model_calls")
            val sc = strictIntOf(cc, "search_calls")
            val ta = strictIntOf(cc, "total_attempts")
            val sb = StringBuilder("G1 차감: ")
            if (charged != null) sb.append("이 질문 ").append(charged).append("건") else sb.append("미확인")
            val parts = ArrayList<String>()
            if (uq != null) parts += "질문 " + uq + "건"
            if (mc != null) parts += "모델 호출 " + mc
            if (sc != null) parts += "검색 호출 " + sc
            if (ta != null) parts += "전체 시도 " + ta
            if (parts.isNotEmpty()) sb.append(" (").append(parts.joinToString(" · ")).append(")")
            out += DiagLine("진단 G1", sb.toString())
        }

        val gu = info.optJSONObject("g1_usage")
        if (gu == null) {
            out += DiagLine("진단 G1 오늘", "G1 오늘 사용량: 미지원")
        } else {
            val src = gu.optJSONObject("g1") ?: gu
            val used = intOf(src, "used", "today_used", "daily_used", "used_today", "accumulated")
            val rem = intOf(src, "remaining", "left", "remain", "today_remaining")
            val limit = intOf(src, "limit", "daily_limit", "total", "quota")
            if (used == null && rem == null && limit == null) {
                out += DiagLine("진단 G1 오늘", "G1 오늘 사용량: 미지원")
            } else {
                val sb = StringBuilder("G1 오늘: ")
                sb.append(if (used != null) "누적 " + used + "건" else "누적 미지원")
                if (limit != null) sb.append(" / ").append(limit).append("건")
                sb.append(" · 잔여 ").append(if (rem != null) rem.toString() + "건" else "미지원")
                out += DiagLine("진단 G1 오늘", sb.toString())
            }
        }

        // 8) 응답 시간
        val elapsed = intOf(info, "elapsed_ms")
        val parallel = intOf(info, "parallel_ms")
        val upstream = intOf(info, "upstream_elapsed_ms")
        if (elapsed == null && parallel == null && upstream == null) {
            out += DiagLine("진단 시간", "응답 시간: 미지원")
        } else {
            val parts = ArrayList<String>()
            if (elapsed != null) parts += "전체 " + msText(elapsed)
            if (parallel != null && parallel > 0) parts += "병렬 " + msText(parallel)
            if (upstream != null && upstream > 0) parts += "8096 " + msText(upstream)
            out += DiagLine("진단 시간", "응답 시간: " + parts.joinToString(" · "))
        }

        // 9) 앱 · 8095 · 8096 · HOTFIX 버전
        val versions = info.optJSONObject("versions")
        val hotfixTop = str(info, "hotfix")
        if (versions == null && hotfixTop.isBlank()) {
            out += DiagLine("진단 버전", "버전: 앱 " + APP_VERSION + " · 8095 미지원 · 8096 미지원")
        } else {
            val router = (if (versions != null) str(versions, "router") else "").ifBlank { "-" }
            val hotfix = (if (versions != null) str(versions, "hotfix") else "").ifBlank { hotfixTop }.ifBlank { "-" }
            val g1 = (if (versions != null) str(versions, "g1_8096") else "").ifBlank { "-" }
            out += DiagLine(
                "진단 버전",
                "버전: 앱 " + APP_VERSION + " · 8095 " + router + " / " + hotfix + " · 8096 " + g1
            )
        }

        return out
    }

    // ───────────────────────── v3.6.9-final: 응답 경로 구분 · 최종 채택 AI · 로컬 경로 상세 진단 ─────────────────────────

    const val KIND_DETAILED = "detailed"
    const val KIND_AI = "ai"
    const val KIND_KAKAO = "kakao"
    const val KIND_CONTROL = "control"
    const val KIND_SCHEDULE = "schedule"
    const val KIND_LOCAL = "local"

    private val CONTROL_PREFIXES = arrayOf(
        "edge.", "tuya.", "tuya_group.", "group.", "samsung.", "climate.", "plan.status", "plan.control",
        "plan_blocked", "plan_offline", "device.", "ir.", "light.", "tv.", "multi.", "voice.guard",
        "voice.plan_", "voice.cond_", "voice.device"
    )

    /**
     * v3.6.9: 응답의 실제 경로를 구분한다 — 상세 AI 진단 필드가 없다고 구버전 서버로 단정하지 않는다.
     *  detailed(상세 진단 있음) · ai(AI 위임 · 상세 없음) · kakao(카카오 로컬/교통) ·
     *  control(일반 기기제어) · schedule(예약) · local(일반 로컬 응답)
     */
    fun responseKind(root: JSONObject, scheduleEndpoint: Boolean = false): String {
        val info = root.optJSONObject("diagnostic")
        if (info != null && hasDetailedFields(info)) return KIND_DETAILED
        if (scheduleEndpoint) return KIND_SCHEDULE
        val route = str(root, "routed_to")
        val source = str(root, "source")
        val action = str(root, "action")
        if (route == "g1_8096" || route == "gpt_fallback" || route == "gpt_control") return KIND_AI
        val h85 = info?.optJSONObject("hotfix85")
        val kakaoEntered = boolOf(h85, "kakao_entered") == true
        val finalPath = if (h85 != null) str(h85, "final_path") else ""
        if (source == "kakao" || action.startsWith("kakao.") || kakaoEntered || finalPath == "kakao") return KIND_KAKAO
        if (action.startsWith("schedule") || route == "schedule") return KIND_SCHEDULE
        if (isControlAction(action) || root.has("device") || root.has("device_reply")) return KIND_CONTROL
        return KIND_LOCAL
    }

    private fun isControlAction(action: String): Boolean {
        if (action.isEmpty()) return false
        if (action == "plan.reply") return false
        for (p in CONTROL_PREFIXES) if (action.startsWith(p)) return true
        return action == "status" || action == "on" || action == "off"
    }

    /** 로컬 경로 표시 이름 (v3.6.9) */
    fun localKindLabel(kind: String, root: JSONObject): String = when (kind) {
        KIND_KAKAO -> if (str(root, "action").startsWith("kakao.traffic")) "카카오 교통 정보" else "카카오 로컬 검색"
        KIND_CONTROL -> "일반 기기제어"
        KIND_SCHEDULE -> "예약 응답"
        else -> "일반 로컬 응답"
    }

    /** 응답이 실제로 알려 준 서버 버전 (예: "8095 R11 / HOTFIX8.5") — 확인되지 않으면 "" */
    fun serverVersionText(root: JSONObject?, info: JSONObject? = null): String {
        if (root == null) return ""
        val diag = info ?: root.optJSONObject("diagnostic")
        val versions = diag?.optJSONObject("versions") ?: root.optJSONObject("versions")
        val router = (if (versions != null) str(versions, "router") else "").ifBlank { str(root, "router") }
        val hotfix = (if (versions != null) str(versions, "hotfix") else "").ifBlank { str(diag, "hotfix") }.ifBlank { str(root, "hotfix") }
        val release = (if (versions != null) str(versions, "release") else "").ifBlank { str(root, "version") }
        return when {
            router.isNotEmpty() && hotfix.isNotEmpty() -> "8095 " + router + " / " + hotfix
            hotfix.isNotEmpty() -> hotfix
            release.isNotEmpty() -> release
            else -> ""
        }
    }

    /** "HOTFIX8.5" → 8.5 (숫자가 없으면 null) */
    fun hotfixNumber(text: String?): Double? {
        if (text == null) return null
        val m = Regex("HOTFIX\\s*([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE).find(text) ?: return null
        return m.groupValues[1].toDoubleOrNull()
    }

    /** 실제로 구버전임이 확인됐을 때만 true (HOTFIX7 미만) — 추정으로 경고하지 않는다 */
    fun isOldServer(text: String?): Boolean {
        val n = hotfixNumber(text) ?: return false
        return n < 7.0
    }

    /** 500ms → "0.5초" (측정값이 있을 때만 호출) */
    fun elapsedSecondsText(elapsedMs: Long): String = String.format(Locale.US, "%.1f초", elapsedMs / 1000.0)

    /**
     * v3.6.9: AI 를 쓰지 않는 로컬 경로의 상세 진단 블록.
     *   [상세 진단] 카카오 로컬 검색 / 일반 기기제어 / 예약 응답 / 일반 로컬 응답
     *   [응답 경로] smart_router · [AI 모델] 미사용 · [응답 시간] 0.5초(측정값이 있을 때만)
     */
    fun formatLocalDiagnostic(root: JSONObject, route: String, elapsedMs: Long, scheduleEndpoint: Boolean = false): List<DiagLine> {
        val out = ArrayList<DiagLine>()
        val kind = responseKind(root, scheduleEndpoint)
        val ver = serverVersionText(root)
        val error = str(root, "error")
        val label = localKindLabel(kind, root)
        out += DiagLine("상세 진단", label + (if (ver.isNotEmpty()) " · 서버 " + ver else ""))
        val shownRoute = route.ifBlank { if (kind == KIND_KAKAO) "smart_router" else "local" }
        out += DiagLine("응답 경로", shownRoute + (if (error.isNotBlank()) " · 오류=" + mask(error) else ""))
        out += DiagLine("AI 모델", "미사용")
        if (elapsedMs > 0) out += DiagLine("응답 시간", elapsedSecondsText(elapsedMs))
        return out
    }

    /** AI 경로인데 상세 진단 필드가 없는 응답 — 구버전 경고는 실제로 구버전임이 확인된 경우에만 */
    fun formatNoDetailDiagnostic(root: JSONObject, route: String, elapsedMs: Long): List<DiagLine> {
        val out = ArrayList<DiagLine>()
        val info = root.optJSONObject("diagnostic")
        val ver = serverVersionText(root, info)
        val label = when {
            isOldServer(ver) -> "미지원 (구버전 서버 — HOTFIX7 이상 필요)"
            ver.isNotEmpty() -> "상세 진단 정보 없음 (서버 " + ver + " 확인 · 이 응답에는 상세 키 없음)"
            else -> "상세 진단 정보 없음 (서버 버전 미확인)"
        }
        out += DiagLine("상세 진단", label)
        out += DiagLine("응답 경로", route.ifBlank { "g1_8096" })
        val model = adoptedModelLabel(info, root)
        out += DiagLine("AI 모델", model.ifBlank { rootModelText(root).ifBlank { "미확인" } })
        if (elapsedMs > 0) out += DiagLine("응답 시간", elapsedSecondsText(elapsedMs))
        return out
    }

    private val ROUTE_TAGS = setOf(
        "g1_8096", "local", "smart_router", "gpt_fallback", "gpt_control", "ai", "g1", "none", "unknown", "kakao", "schedule"
    )

    private fun isRouteTag(s: String): Boolean {
        val t = s.trim().lowercase(Locale.US)
        if (t.isEmpty()) return true
        if (ROUTE_TAGS.contains(t)) return true
        return t.startsWith("g1_") || t.startsWith("voice.") || t.startsWith("plan.")
    }

    /** AI 모델 이름 표기 통일 (groq → Groq, tavily → Tavily …) */
    fun prettyProvider(name: String): String {
        val n = name.trim().lowercase(Locale.US)
        return when (n) {
            "tavily" -> "Tavily"
            "groq" -> "Groq"
            "gemini" -> "Gemini"
            "cloudflare" -> "Cloudflare"
            "openrouter" -> "OpenRouter"
            "gpt", "openai" -> "GPT"
            "claude" -> "Claude"
            "" -> ""
            else -> name.trim()
        }
    }

    private fun normalizeModelList(s: String): String {
        val parts = s.split('+', ',', '/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return s.trim()
        return parts.joinToString(" + ") { prettyProvider(it) }
    }

    private fun firstText(root: JSONObject?, vararg keys: String): String {
        if (root == null) return ""
        for (k in keys) {
            if (!root.has(k) || root.isNull(k)) continue
            when (val v = root.opt(k)) {
                is JSONArray -> {
                    val items = stringList(v).map { it.trim() }.filter { it.isNotEmpty() }
                    if (items.isNotEmpty()) return items.joinToString(" + ")
                }
                else -> {
                    val s = root.optString(k, "").trim()
                    if (s.isNotEmpty() && !s.equals("null", true)) return s
                }
            }
        }
        return ""
    }

    private fun attemptOk(a: JSONObject): Boolean = boolOf(a, "ok") ?: (str(a, "status") == "ok")

    private fun isSearchAttempt(a: JSONObject): Boolean {
        val stage = str(a, "stage")
        val prov = str(a, "provider").ifBlank { str(a, "service") }
        val model = str(a, "model")
        return stage == "search" || prov.equals("tavily", true) || model.equals("tavily", true) || prov.equals("search", true)
    }

    private fun attemptName(a: JSONObject): String {
        val prov = str(a, "provider").ifBlank { str(a, "service") }
        return prov.ifBlank { str(a, "model") }
    }

    /** 성공한 검색 서비스 이름 (예: ["Tavily"]) */
    fun successfulSearchNames(info: JSONObject?): List<String> {
        val arr = info?.optJSONArray("ai_attempts") ?: return emptyList()
        val names = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            if (!attemptOk(a)) continue
            if (!isSearchAttempt(a)) continue
            val n = prettyProvider(attemptName(a))
            if (n.isNotEmpty()) names += n
        }
        return names.toList()
    }

    /** 성공한 AI(비검색) 시도가 정확히 하나일 때만 그 모델을 채택 후보로 파생 — 병렬 완료 순서와 무관 */
    fun deriveAdoptedFromAttempts(info: JSONObject?): String {
        val arr = info?.optJSONArray("ai_attempts") ?: return ""
        val models = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            if (!attemptOk(a)) continue
            if (isSearchAttempt(a)) continue
            val n = prettyProvider(attemptName(a))
            if (n.isNotEmpty()) models += n
        }
        if (models.size != 1) return ""
        val m = models.first()
        val searches = successfulSearchNames(info)
        return if (searches.isNotEmpty()) searches.joinToString(" + ") + " + " + m else m
    }

    private val MINIMAL_QUALITIES = setOf("evidence_fallback", "no_new_place", "no_evidence")

    /**
     * v3.6.9: 최종 답변을 채택한 AI. 우선순위
     *  1) 서버 명시 필드 adopted_model · final_model · adopted_ai · final_ai · adopted_provider · final_provider
     *  2) 검색 근거 기반 최소 답변 (quality = evidence_fallback / no_new_place / no_evidence)
     *  3) service (예: "Tavily + Groq")
     *  4) synthesis_provider (+ 성공한 검색 서비스)
     *  5) ai_attempts 파생 (성공한 비검색 모델이 정확히 하나일 때)
     * 없으면 "".
     */
    fun adoptedModelLabel(info: JSONObject?, root: JSONObject? = null): String {
        if (info == null) return ""
        val explicit = firstText(info, "adopted_model", "final_model", "adopted_ai", "final_ai", "adopted_provider", "final_provider", "final_answer_model")
            .ifBlank { firstText(root, "adopted_model", "final_model", "adopted_ai", "final_ai") }
        if (explicit.isNotEmpty() && !isRouteTag(explicit)) return normalizeModelList(explicit)
        val q = str(info, "quality").trim().lowercase(Locale.US)
        if (MINIMAL_QUALITIES.contains(q)) return "검색 근거 기반 최소 답변"
        val service = str(info, "service")
        if (service.isNotEmpty() && !isRouteTag(service)) return normalizeModelList(service)
        val synth = str(info, "synthesis_provider")
        if (synth.isNotEmpty() && !synth.equals("none", true) && !synth.equals("null", true)) {
            val s = prettyProvider(synth)
            val searches = successfulSearchNames(info)
            if (searches.isNotEmpty() && searches.none { it.equals(s, true) }) return searches.joinToString(" + ") + " + " + s
            return s
        }
        val derived = deriveAdoptedFromAttempts(info)
        if (derived.isNotEmpty()) return derived
        if (explicit.isNotEmpty()) return normalizeModelList(explicit)
        return rootModelText(root)
    }

    private fun rootModelText(root: JSONObject?): String {
        if (root == null) return ""
        val m = str(root, "model")
        return if (m.isNotEmpty() && !isRouteTag(m)) normalizeModelList(m) else ""
    }

    /** 실패·대체 사유 한 줄 (예: "gemini 실패(failed_http_502)") — 진단 표시 전용, 마스킹 적용 */
    fun substituteText(info: JSONObject?): String {
        if (info == null) return ""
        val parts = LinkedHashSet<String>()
        fun addFailure(name: String, status: String) {
            val n = name.trim().lowercase(Locale.US)
            if (n.isEmpty()) return
            val label = n + " 실패" + (if (status.isNotBlank() && status != "ok" && status != "failed") "(" + mask(status) + ")" else "")
            val existing = parts.firstOrNull { it == n + " 실패" || it.startsWith(n + " 실패(") }
            if (existing != null) {
                if (existing == n + " 실패" && label != existing) {
                    parts.remove(existing)
                    parts += label
                }
            } else {
                parts += label
            }
        }
        val arr = info.optJSONArray("ai_attempts")
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            if (attemptOk(a)) continue
            if (isSearchAttempt(a)) continue
            addFailure(attemptName(a), str(a, "status").ifBlank { str(a, "error") })
        }
        val ex = info.optJSONArray("excluded_providers")
        if (ex != null) for (i in 0 until ex.length()) {
            val o = ex.optJSONObject(i) ?: continue
            val name = str(o, "provider").ifBlank { str(o, "service") }.ifBlank { str(o, "model") }
            val r = str(o, "reason").ifBlank { str(o, "detail") }.ifBlank { str(o, "why") }
            if (name.isBlank() || r.isBlank()) continue
            val rl = r.lowercase(Locale.US)
            if (rl == "single_model_mode" || rl == "not_selected" || rl == "skipped" || rl == "redundant" || rl == "disabled") continue
            val isFailure = rl.contains("fail") || rl.contains("http") || rl.contains("timeout") ||
                rl.contains("error") || rl.contains("invalid") || rl.contains("limit") || rl.contains("blocked")
            if (!isFailure) continue
            addFailure(name, r)
        }
        return parts.joinToString(" · ")
    }

    /** GPT 사용 상태 코드 → 읽기 쉬운 라벨 */
    fun gptStatusLabel(status: String): String = when (status.trim().lowercase(Locale.US)) {
        "" -> "미지원"
        "used" -> "사용함(used)"
        "not_needed" -> "불필요(not_needed)"
        "pending_approval" -> "승인 대기(pending_approval)"
        "blocked" -> "차단(blocked)"
        "disabled" -> "꺼짐(disabled)"
        "limit_reached" -> "한도 초과(limit_reached)"
        "not_configured" -> "미설정(not_configured)"
        "error" -> "오류(error)"
        "cancelled" -> "취소됨(cancelled)"
        else -> status
    }

    // ───────────────────────── GPT 자동 협업 · 상속 · 제한 해제 표시 문구 ─────────────────────────

    fun onOff(v: Boolean): String = if (v) "켜짐" else "꺼짐"

    /** gpt_collab_source + inherited → 사람이 읽는 출처 라벨 */
    fun gptSourceLabel(source: String, inherited: Boolean): String = when (source.trim()) {
        "inherited_fallback" -> "장애 전환 설정 상속 중"
        "config" -> "명시 설정"
        "env" -> "환경변수 우선 적용"
        "default" -> "기본값"
        "" -> if (inherited) "장애 전환 설정 상속 중" else "미지원"
        else -> if (inherited) "장애 전환 설정 상속 중" else source
    }

    /** 상속 여부 · 최종 적용값 한 줄 */
    fun gptInheritanceSummary(cfg: JSONObject?): String {
        if (cfg == null) return "상속·최종 적용: 서버에서 불러오면 확인돼요"
        val hasEffective = cfg.has("gpt_collab_enabled_effective") && !cfg.isNull("gpt_collab_enabled_effective")
        val hasInherited = cfg.has("gpt_collab_enabled_inherited") && !cfg.isNull("gpt_collab_enabled_inherited")
        val hasSource = cfg.has("gpt_collab_source") && !cfg.isNull("gpt_collab_source") &&
            str(cfg, "gpt_collab_source").isNotBlank()
        if (!hasEffective && !hasInherited && !hasSource) {
            return "상속·최종 적용: 미지원 (구버전 서버 — HOTFIX7 이상 필요)"
        }
        val effective = if (hasEffective) cfg.optBoolean("gpt_collab_enabled_effective", false)
        else cfg.optBoolean("gpt_collab_enabled", false)
        val inherited = cfg.optBoolean("gpt_collab_enabled_inherited", false)
        val source = str(cfg, "gpt_collab_source")
        return "상속·최종 적용: 최종 적용값 " + onOff(effective) +
            " · 상속 여부 " + (if (inherited) "상속 중" else "직접 설정") +
            " · 출처 " + gptSourceLabel(source, inherited) +
            " (source=" + source.ifBlank { "-" } + " · inherited=" + inherited + ")"
    }

    /** 환경변수 이름 매핑 (모르는 키는 키 그대로) */
    fun envVarName(key: String): String = ENV_NAMES[key] ?: key

    /** env_override_keys 한 줄 */
    fun gptEnvSummary(cfg: JSONObject?): String {
        if (cfg == null) return "환경변수 우선 적용: 서버에서 불러오면 확인돼요"
        if (!cfg.has("env_override_keys") || cfg.isNull("env_override_keys")) {
            return "환경변수 우선 적용: 미지원 (구버전 서버)"
        }
        val keys = stringList(cfg.optJSONArray("env_override_keys"))
        if (keys.isEmpty()) return "환경변수 우선 적용: 없음 (파일·앱 설정이 그대로 적용)"
        return "환경변수 우선 적용 중: " + keys.joinToString(", ") { it + "(" + envVarName(it) + ")" }
    }

    /** 서버에 실제 적용된 최종값 요약 한 줄 */
    fun gptEffectiveSummary(cfg: JSONObject?): String {
        if (cfg == null) return "서버 최종값: 불러오기 전"
        val hasEffective = cfg.has("gpt_collab_enabled_effective") && !cfg.isNull("gpt_collab_enabled_effective")
        val effective = if (hasEffective) cfg.optBoolean("gpt_collab_enabled_effective", false)
        else cfg.optBoolean("gpt_collab_enabled", false)
        val fallback = cfg.optBoolean("fallback_to_gpt", false)
        val suggest = cfg.optBoolean("gpt_supplement_suggest", false)
        val hourly = cfg.optInt("gpt_hourly_limit", 2)
        val daily = cfg.optInt("gpt_daily_limit", 5)
        val inputMax = cfg.optInt("gpt_input_max", 1500)
        val sb = StringBuilder("서버 최종값: 자동 협업 ").append(onOff(effective))
            .append(" · 대체 기능 ").append(onOff(fallback))
            .append(" · 보완 제안 ").append(onOff(suggest))
            .append(" · 시간당 ").append(hourly).append("회 / 일일 ").append(daily).append("회")
            .append(" · 입력 ").append(inputMax).append("자")
        if (cfg.has("gpt_limits_bypass") && !cfg.isNull("gpt_limits_bypass")) {
            sb.append(" · 제한 해제 ").append(onOff(cfg.optBoolean("gpt_limits_bypass", false)))
        }
        return sb.toString()
    }

    /** 제한 해제 스위치 아래 상태 문구 */
    fun gptBypassStateText(bypass: Boolean, supported: Boolean, hourly: Int, daily: Int): String = when {
        !supported -> "제한 해제: 미지원 (구버전 서버 — HOTFIX7.1 이상 필요)"
        bypass -> "제한 해제 중 (원래 상한: 시간당 " + hourly + " / 일일 " + daily + ")"
        else -> "제한 해제 아님 — 원래 상한 적용 중 (시간당 " + hourly + " / 일일 " + daily + ")"
    }

    /** OpenAI API 상태 코드 → 라벨 */
    fun openAiStateLabel(state: String): String = when (state.trim().lowercase(Locale.US)) {
        "last_success" -> "사용 가능 (최근 호출 성공)"
        "last_failure" -> "최근 호출 실패 (오류 상태)"
        "unverified" -> "설정됨 · 아직 사용 확인 전"
        "not_configured" -> "API 키 미설정"
        "disabled" -> "꺼짐"
        "not_selected" -> "미선택 (다른 AI 사용 중)"
        "unsupported_endpoint" -> "지원하지 않는 주소"
        "" -> "미지원"
        else -> state
    }

    /** /voice/ai/status 응답 → OpenAI API 사용 가능 상태 한 줄 */
    fun openAiStatusSummary(status: JSONObject?): String {
        if (status == null) return "OpenAI API 상태: 미지원 (서버 상태 조회 실패)"
        val state = str(status, "openai_state")
        if (state.isBlank() && !status.has("configured") && !status.has("provider")) {
            return "OpenAI API 상태: 미지원 (구버전 서버)"
        }
        val sb = StringBuilder("OpenAI API 상태: ").append(openAiStateLabel(state))
        val provider = str(status, "provider")
        val model = str(status, "model")
        val configured = boolOf(status, "configured")
        val enabled = boolOf(status, "enabled")
        if (provider.isNotBlank()) sb.append(" · provider=").append(provider)
        if (model.isNotBlank()) sb.append(" · model=").append(model)
        if (configured != null) sb.append(" · configured=").append(configured)
        if (enabled != null) sb.append(" · enabled=").append(enabled)
        return sb.toString()
    }
}
