package com.jini.voice

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * v3.5.3-safe-fix → v3.5.4-safety-guard: GPT 설정 화면의 "과금 안전" 순수 로직 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  - [SAFE_PRESET] / [OFF_PRESET]: 추천 안전 세팅·전부 끄기 프리셋. 제한 해제(gpt_limits_bypass)는 항상 false.
 *  - [buildPatch]: 서버 GET 값과 비교해 "실제로 바꾼 키만" 부분 PATCH 로 만든다.
 *      · gpt_collab_enabled_inherited == true 이고 사용자가 자동 협업을 건드리지 않았으면 그 키를 보내지 않는다
 *        (서버의 inherited_fallback 상속 상태 보존).
 *      · 구버전 서버(gpt_limits_bypass 미지원)에는 gpt_limits_bypass 를 보내지 않는다.
 *  - [effectiveAfterPatch]: patch 적용 뒤 예상되는 자동 협업 최종(유효)값.
 *      상속 상태(inherited_true 또는 source=inherited_fallback)에서 gpt_collab_enabled 를 보내지 않으면
 *      서버 정책대로 fallback_to_gpt 값이 그대로 상속된다.
 *  - [isPaidSave]: 예상 최종값 기준으로 유료 저장(자동 협업 ON 입니다 / 대체 기능 ON / 제한 해제 ON)을 판정.
 *      v3.5.4 [P1]: 상속 상태에서 fallback_to_gpt=false→true 만 바꿔도 최종 자동 협업이 ON 이 되므로 유료 확인 대상.
 *  - [finalConfirmSummary]: 유료 상태 저장 직전 최종 확인 문구(상속으로 ON 예정 등 이유 표시).
 *  - [compareAfterSave]: 저장 응답과 재조회 GET 유효값을 요청(patch)과 비교해, 환경변수 우선 등으로
 *      실제 적용값이 다르면 "주의: 일부 값이 요청과 다름 (환경변수 우선 등)" 경고를 만든다.
 */
object GptConfigPolicy {
    const val KEY_COLLAB = "gpt_collab_enabled"
    const val KEY_EFFECTIVE = "gpt_collab_enabled_effective"
    const val KEY_INHERITED = "gpt_collab_enabled_inherited"
    const val KEY_SOURCE = "gpt_collab_source"
    const val KEY_FALLBACK = "fallback_to_gpt"
    const val KEY_SUGGEST = "gpt_supplement_suggest"
    const val KEY_DAILY = "gpt_daily_limit"
    const val KEY_HOURLY = "gpt_hourly_limit"
    const val KEY_INPUT_MAX = "gpt_input_max"
    const val KEY_BYPASS = "gpt_limits_bypass"
    const val KEY_ENV_KEYS = "env_override_keys"

    const val WARN_MISMATCH = "주의: 일부 값이 요청과 다름 (환경변수 우선 등)"
    // v3.5.7-simple-gpt: GPT 사용 한 개 스위치 상태 문구 (짧게)
    const val SIMPLE_ON_TEXT = "GPT: 켜짐"
    const val SIMPLE_OFF_TEXT = "GPT: 꺼짐"
    const val SAVE_BLOCKED_NOT_LOADED =
        "서버 설정을 먼저 불러와야 저장할 수 있어요 — '서버에서 불러오기'를 누른 뒤 다시 시도해 주세요."
    const val NOTHING_CHANGED = "변경된 값이 없어 저장할 내용이 없어요."
    // v3.5.4-safety-guard [P1]: 저장은 성공했으나 저장 후 재조회 GET 이 실패했을 때 안내(추가 저장 차단)
    const val POST_SAVE_REFETCH_FAILED =
        "저장 후 서버 재조회에 실패했습니다. 다시 '서버에서 불러오기'를 눌러 최신 상태를 확인해 주세요."

    data class UiState(
        val collab: Boolean,
        val fallback: Boolean,
        val suggest: Boolean,
        val daily: Int,
        val hourly: Int,
        val inputMax: Int,
        val bypass: Boolean
    )

    /** 추천 안전 세팅: 자동 협업 ON · 대체/보완 OFF · 하루 5회 · 시간당 2회 · 1500자 · 제한 해제 OFF(강제) */
    val SAFE_PRESET = UiState(true, false, false, 5, 2, 1500, false)

    /** 전부 끄기(무료 전용): 자동 협업/대체/보완/제한 해제 모두 OFF · 기존 상한 숫자 유지 */
    val OFF_PRESET = UiState(false, false, false, 5, 2, 1500, false)

    // ── v3.5.7-simple-gpt: GPT 사용 ON/OFF 한 개 스위치 계약 ──

    /**
     * GET /voice/ai/config 응답에서 화면의 `GPT 사용` 스위치를 켤지 판단한다.
     *  - 자동 협업 최종(유효)값(gpt_collab_enabled_effective → gpt_collab_enabled) 이 true 이거나
     *  - 대체 기능(fallback_to_gpt) 이 true 이면 ON (상속 중이어도 effective 로 판단한다).
     *  - 응답이 없거나(null) 두 값이 모두 false/없으면 OFF.
     */
    fun simpleUseOn(server: JSONObject?): Boolean {
        if (server == null) return false
        val collab = boolOf(server, KEY_EFFECTIVE) ?: boolOf(server, KEY_COLLAB) ?: false
        val fallback = boolOf(server, KEY_FALLBACK) ?: false
        return collab || fallback
    }

    /** 화면의 짧은 상태 문구 — "GPT: 켜짐" / "GPT: 꺼짐" */
    fun simpleStateText(on: Boolean): String = if (on) SIMPLE_ON_TEXT else SIMPLE_OFF_TEXT

    /**
     * v3.5.7-simple-gpt: 스위치 ON/OFF 하나로 보내는 PATCH.
     *  - ON : gpt_collab_enabled=true · fallback_to_gpt=true · gpt_supplement_suggest=false · gpt_limits_bypass=false
     *  - OFF: gpt_collab_enabled=false · fallback_to_gpt=false · gpt_supplement_suggest=false · gpt_limits_bypass=false
     *  - 서버 안전: gpt_limits_bypass 는 어떤 경우에도 true 를 보내지 않는다(항상 false).
     *  - 구버전 서버(GET 응답에 gpt_limits_bypass 필드가 없음 · bypassSupported=false)에는
     *    그 키만 빼서 unknown_field 거부를 피한다(HOTFIX7.3·7.4 는 필드가 있어 4개 키를 그대로 보낸다).
     */
    fun simplePatch(useGpt: Boolean, bypassSupported: Boolean): JSONObject {
        val patch = JSONObject()
        patch.put(KEY_COLLAB, useGpt)
        patch.put(KEY_FALLBACK, useGpt)
        patch.put(KEY_SUGGEST, false)
        if (bypassSupported) patch.put(KEY_BYPASS, false)
        return patch
    }

    data class SaveCheck(
        val ok: Boolean,
        val mismatches: List<String>
    ) {
        fun warningText(): String =
            if (ok) "" else WARN_MISMATCH + " — " + mismatches.joinToString(" · ")
    }

    // ── JSON 값 읽기 ──

    private fun intOf(o: JSONObject?, key: String): Int? {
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
            val s = v.toString().trim()
            if (s.isNotEmpty()) out += s
        }
        return out
    }

    private fun keysOf(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val it = o.keys()
        while (it.hasNext()) out += it.next()
        return out
    }

    // ── 서버 GET 값 해석 ──

    /** GET 응답의 자동 협업 최종(유효)값 — effective → gpt_collab_enabled 순 */
    fun serverCollabEffective(server: JSONObject?): Boolean? =
        boolOf(server, KEY_EFFECTIVE) ?: boolOf(server, KEY_COLLAB)

    /** 상속(장애 전환 fallback) 상태인가 — inherited == true 또는 source == "inherited_fallback" (v3.5.4) */
    fun serverInherited(server: JSONObject?): Boolean {
        if (boolOf(server, KEY_INHERITED) == true) return true
        val src = server?.optString(KEY_SOURCE, "").orEmpty().trim().lowercase(Locale.US)
        return src == "inherited_fallback"
    }

    /** gpt_limits_bypass 필드를 서버가 지원하는가 (구버전 unknown_field 방지) */
    fun bypassSupported(server: JSONObject?): Boolean =
        server != null && server.has(KEY_BYPASS) && !server.isNull(KEY_BYPASS)

    /** 서버 GET 값 → 화면 프리셋과 같은 형태의 현재 상태 (자동 협업 값이 없으면 null) */
    fun stateFromServer(server: JSONObject?): UiState? {
        if (server == null) return null
        val collab = serverCollabEffective(server) ?: return null
        return UiState(
            collab = collab,
            fallback = boolOf(server, KEY_FALLBACK) ?: false,
            suggest = boolOf(server, KEY_SUGGEST) ?: false,
            daily = intOf(server, KEY_DAILY) ?: 5,
            hourly = intOf(server, KEY_HOURLY) ?: 2,
            inputMax = intOf(server, KEY_INPUT_MAX) ?: 1500,
            bypass = boolOf(server, KEY_BYPASS) ?: false
        )
    }

    // ── 부분 PATCH ──

    /**
     * 서버 GET 값(server)과 화면 값(ui)을 비교해 실제로 바꾼 키만 patch 로 만든다.
     * @param bypassSupported false(구버전 서버)면 gpt_limits_bypass 를 절대 넣지 않는다.
     * @param explicitCollab true 면 자동 협업을 명시값으로 고정한다(추천 안전 세팅에서 상속 중인 ON 을 명시값으로).
     */
    fun buildPatch(
        server: JSONObject,
        ui: UiState,
        bypassSupported: Boolean,
        explicitCollab: Boolean = false
    ): JSONObject {
        val patch = JSONObject()
        val effCollab = serverCollabEffective(server)
        val inherited = serverInherited(server)
        if (explicitCollab && ui.collab) {
            // 상속 중(미명시)이거나 유효값이 꺼짐이면 명시값 true 로 고정한다. 이미 명시 true 면 다시 보낼 필요 없다.
            if (effCollab != true || inherited) patch.put(KEY_COLLAB, true)
        } else if (effCollab == null || ui.collab != effCollab) {
            patch.put(KEY_COLLAB, ui.collab)
        }
        if (boolOf(server, KEY_FALLBACK) != ui.fallback) patch.put(KEY_FALLBACK, ui.fallback)
        if (boolOf(server, KEY_SUGGEST) != ui.suggest) patch.put(KEY_SUGGEST, ui.suggest)
        if (intOf(server, KEY_DAILY) != ui.daily) patch.put(KEY_DAILY, ui.daily)
        if (intOf(server, KEY_HOURLY) != ui.hourly) patch.put(KEY_HOURLY, ui.hourly)
        if (intOf(server, KEY_INPUT_MAX) != ui.inputMax) patch.put(KEY_INPUT_MAX, ui.inputMax)
        if (bypassSupported) {
            val sBypass = boolOf(server, KEY_BYPASS) ?: false
            if (ui.bypass != sBypass) patch.put(KEY_BYPASS, ui.bypass)
        }
        return patch
    }

    // ── 저장 예정 patch 적용 후 예상 유효값 (v3.5.4 [P1]) ──

    /**
     * patch 를 적용한 뒤 예상되는 자동 협업 최종(유효)값.
     *  - patch 에 gpt_collab_enabled 가 명시되면 그 값
     *  - 아니고 기존 서버가 상속 상태(inherited==true 또는 source==inherited_fallback)면
     *    예상 fallback_to_gpt 값(patch 우선, 없으면 서버 값)을 그대로 상속
     *  - 그 외는 기존 서버 최종값 유지
     */
    fun effectiveAfterPatch(server: JSONObject?, patch: JSONObject?): Boolean? {
        boolOf(patch, KEY_COLLAB)?.let { return it }
        if (server == null) return null
        if (serverInherited(server)) {
            return boolOf(patch, KEY_FALLBACK) ?: boolOf(server, KEY_FALLBACK) ?: false
        }
        return serverCollabEffective(server)
    }

    /** patch 적용 후 예상 fallback_to_gpt 값 */
    fun fallbackAfterPatch(server: JSONObject?, patch: JSONObject?): Boolean =
        boolOf(patch, KEY_FALLBACK) ?: boolOf(server, KEY_FALLBACK) ?: false

    /** patch 적용 후 예상 gpt_limits_bypass 값 (구버전 서버는 항상 false) */
    fun bypassAfterPatch(server: JSONObject?, patch: JSONObject?, bypassSupported: Boolean): Boolean {
        if (!bypassSupported) return false
        return boolOf(patch, KEY_BYPASS) ?: boolOf(server, KEY_BYPASS) ?: false
    }

    /**
     * 유료 상태로 저장하려는가 — patch 적용 후 예상 최종값 기준 (v3.5.4 [P1] 강화).
     * 예상 자동 협업 최종값 == true · 예상 대체 기능 == true · 예상 제한 해제 == true 중 하나면 유료 최종 확인 필수.
     */
    fun isPaidSave(server: JSONObject?, ui: UiState, patch: JSONObject, bypassSupported: Boolean): Boolean {
        val collabEff = effectiveAfterPatch(server, patch)
        return collabEff == true ||
            fallbackAfterPatch(server, patch) ||
            bypassAfterPatch(server, patch, bypassSupported)
    }

    /** 서버 GET 성공으로 불러온 적이 없으면 저장을 막는 안내 문구 (가능하면 null) */
    fun saveBlockedMessage(loaded: Boolean, server: JSONObject?): String? =
        if (!loaded || server == null) SAVE_BLOCKED_NOT_LOADED else null

    fun keyLabel(key: String): String = when (key) {
        KEY_COLLAB -> "자동 협업"
        KEY_FALLBACK -> "대체 기능"
        KEY_SUGGEST -> "보완 제안"
        KEY_DAILY -> "일일 상한"
        KEY_HOURLY -> "시간당 상한"
        KEY_INPUT_MAX -> "입력 상한"
        KEY_BYPASS -> "제한 해제"
        else -> key
    }

    private fun displayValue(key: String, v: Any?): String = when {
        v == null -> "확인 불가"
        v is Boolean -> if (v) "켜짐" else "꺼짐"
        v is Int -> when (key) {
            KEY_DAILY, KEY_HOURLY -> v.toString() + "회"
            KEY_INPUT_MAX -> v.toString() + "자"
            else -> v.toString()
        }
        else -> v.toString()
    }

    /** 저장 직전 최종 확인 문구 — 실제 전송될 값(자동 협업/대체/보완/제한 해제/상한)과 변경분을 보여 준다. */
    fun finalConfirmSummary(
        server: JSONObject?,
        ui: UiState,
        patch: JSONObject,
        bypassSupported: Boolean
    ): String {
        val inherited = serverInherited(server)
        val collabSent = patch.has(KEY_COLLAB)
        val collabEff = effectiveAfterPatch(server, patch)
        val fallbackEff = fallbackAfterPatch(server, patch)
        val bypassEff = bypassAfterPatch(server, patch, bypassSupported)
        val sb = StringBuilder()
        sb.append("지금 저장하면 8095 서버에 아래 값이 적용됩니다.\n")
        // v3.5.4 [P1]: patch 적용 후 예상 최종값 기준으로 표시 — 상속 상태에서 fallback ON 이면 자동 협업도 ON 예정임을 명시
        if (!collabSent && inherited) {
            sb.append("· 자동 협업: ").append(if (collabEff == true) "상속으로 ON 예정 (fallback 연동)" else "상속으로 OFF 예정 (fallback 연동)")
        } else {
            sb.append("· 자동 협업: ").append(if (collabEff == true) "켜짐" else "꺼짐")
            if (!collabSent) sb.append(" (변경 없음 · 전송 안 함)")
        }
        sb.append("\n· 대체 기능: ").append(if (fallbackEff) "켜짐" else "꺼짐")
        if (fallbackEff) sb.append(" (장애 시 유료 GPT 대체 호출)")
        sb.append("\n· 보완 제안: ").append(if (ui.suggest) "켜짐" else "꺼짐")
        sb.append("\n· 제한 해제: ").append(
            if (bypassSupported) (if (bypassEff) "켜짐" else "꺼짐") else "미지원 (전송 안 함)"
        )
        sb.append("\n· 상한: 시간당 ").append(ui.hourly).append("회 · 일일 ").append(ui.daily)
            .append("회 · 입력 ").append(ui.inputMax).append("자")
        val keys = keysOf(patch).joinToString(", ") { keyLabel(it) }
        sb.append("\n· 전송 항목(변경분): ").append(if (keys.isBlank()) "없음" else keys)
        if (!collabSent && inherited && collabEff == true) {
            sb.append("\n· 주의: 장애 전환 상속 상태에서 대체 기능이 켜지면 자동 협업도 함께 켜집니다(유료 GPT 호출).")
        } else if (fallbackEff) {
            sb.append("\n· 주의: 대체 기능이 켜져 있어요 — 장애 시 유료 GPT로 대체 호출될 수 있습니다.")
        }
        return sb.toString()
    }

    // ── 저장 후 비교 ──

    private fun readActual(o: JSONObject?, key: String, isBool: Boolean): Any? {
        if (o == null) return null
        if (isBool) {
            return when (key) {
                KEY_COLLAB -> boolOf(o, KEY_EFFECTIVE) ?: boolOf(o, KEY_COLLAB)
                else -> boolOf(o, key)
            }
        }
        return intOf(o, key)
    }

    private fun matches(actual: Any?, wantBool: Boolean?, wantInt: Int?): Boolean {
        if (wantBool != null) return actual is Boolean && actual == wantBool
        if (wantInt != null) return actual is Int && actual == wantInt
        return false
    }

    /**
     * 저장 후 검증: 요청(patch) · 저장 응답(saved, 없으면 null) · 최종 재조회 GET 유효값(effective)을 비교한다.
     * 환경변수 우선(env_override_keys) · 상속 유지 · 값 누락 등으로 실제 적용값이 요청과 다르면 ok=false 이고
     * mismatches 에 항목별 사유가 담긴다 → 화면에는 "적용 확인됨" 대신 경고를 표시한다.
     */
    fun compareAfterSave(patch: JSONObject, saved: JSONObject?, effective: JSONObject): SaveCheck {
        val envKeys = LinkedHashSet<String>()
        envKeys += stringList(effective.optJSONArray(KEY_ENV_KEYS))
        if (saved != null) envKeys += stringList(saved.optJSONArray(KEY_ENV_KEYS))
        val mismatches = ArrayList<String>()
        for (key in keysOf(patch)) {
            val want = patch.opt(key)
            val isBool = want is Boolean
            val wantBool = if (want is Boolean) want else null
            val wantInt = if (!isBool) intOf(JSONObject().put("v", want), "v") else null
            val savedVal = readActual(saved, key, isBool)
            val effVal = readActual(effective, key, isBool)
            val inheritedStill = key == KEY_COLLAB && serverInherited(effective)
            val effDiffers = effVal == null || !matches(effVal, wantBool, wantInt) || inheritedStill
            val savedDiffers = saved != null && (savedVal == null || !matches(savedVal, wantBool, wantInt))
            if (!effDiffers && !savedDiffers) continue
            val notes = ArrayList<String>()
            if (savedDiffers) notes += "저장 응답 " + displayValue(key, savedVal)
            if (effDiffers) {
                val reason = when {
                    key in envKeys -> "환경변수 우선 " + VoiceDiagnostic.envVarName(key)
                    inheritedStill -> "상속 상태 유지"
                    effVal == null -> "재조회 값 없음"
                    else -> "서버 값 다름"
                }
                notes += "실제 " + displayValue(key, effVal) + " (" + reason + ")"
            }
            mismatches += keyLabel(key) + " 요청 " + displayValue(key, want) + " → " + notes.joinToString(" · ")
        }
        return SaveCheck(mismatches.isEmpty(), mismatches)
    }
}
