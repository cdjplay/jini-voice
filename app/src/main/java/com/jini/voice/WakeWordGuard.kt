package com.jini.voice

/**
 * v3.6.0-wake-guard: 본문 듣기(연속 대화 · 무음 재시도) 중 "짧은 호출어 단독" 발화를 가려내는 판정기 — Android 의존 없음 · JVM 단위시험 가능.
 *
 * 실사고(2026-12-31 08:11:40 · v3.5.9): 무음 재시도 뒤 주인님이 "지니야?"를 불렀는데 126MB 오프라인 한국어 STT 가
 * "기미야?"로 전사 → 8096 AI 가 '피부 기미(멜라닌)' 질문으로 착각 → 다낭 여행 문맥이 끊기고(참조 가능 0쌍) 4문장 설명이 나왔다.
 *
 * 판정은 "문장 전체가 짧은 호출어 한마디"일 때만 참이다.
 *  - 앞뒤 공백·문장부호(. , ! ? ~ 따옴표 …)를 떼고 공백을 무시한 문장 전체(compact)가
 *    내장 호출어·오인식 목록(길이 ≤ MAX_WAKE_LENGTH=4)과 같거나,
 *    설정에 적힌 호출어(예: "뚱이 대답" · "지니야 나와")와 통째로 같을 때만 인정한다.
 *  - "기미 없애는 법" · "기미가 뭐야?" · "기미 원인 알려 줘" · "김이야 뭐야" · "지니야 오늘 날씨 어때" · "지니야 불 켜"처럼
 *    호출어 뒤에 다른 말이 붙거나 호출어가 문장 속에 있는 질문·기기 제어는 절대 가로채지 않는다(AI로 그대로 전달).
 */
object WakeWordGuard {
    /** 단독 호출어로 인정하는 최대 길이(공백·문장부호 제외) */
    const val MAX_WAKE_LENGTH = 4

    /** 앞뒤에서 떼어 내고 비교에서 무시하는 문장부호 */
    private val PUNCT: Set<Char> = setOf(
        '.', ',', '!', '?', '~', '`', '\'', '"', '“', '”', '‘', '’', '…', '·',
        '。', '、', '？', '！', '，', '．', '：', ':', ';'
    )

    /** 정확한 호출어 + "지니야"의 흔한 한국어 STT 오인식 — 전부 짧은 한마디(≤ 4자) */
    private val BUILTIN: Set<String> = setOf(
        // 정확 · 분명한 호출어
        "지니", "지니야", "지니아", "진이야", "지니님", "지니요",
        // "지니야" 오인식 (2026-12-31 실사고 "기미야?" 포함)
        "기미야", "김이야", "지미야", "지니여", "진니야", "진이아",
        "지냐", "치니야", "시니야", "디니야", "지니예", "지리야"
    )

    /** 앞뒤 공백과 문장부호(따옴표 포함)만 떼어 낸다 */
    fun trimPunctuation(text: String): String {
        var from = 0
        var to = text.length
        while (from < to && isTrimChar(text[from])) from++
        while (to > from && isTrimChar(text[to - 1])) to--
        return text.substring(from, to)
    }

    /** 비교용 — 공백·문장부호·따옴표를 모두 지우고 소문자로 */
    fun compact(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isWhitespace() || ch in PUNCT) continue
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    /**
     * 이 발화가 "짧은 호출어 단독"인가.
     *  - 내장 호출어·오인식: 공백·문장부호를 뺀 문장 전체가 [BUILTIN] 과 같고 길이 ≤ [MAX_WAKE_LENGTH].
     *  - 설정 호출어([wakeWords]): 공백·문장부호를 뺀 문장 전체가 설정 호출어 하나와 통째로 같을 때만.
     *  호출어 뒤에 다른 말이 붙은 질문·명령("지니야 불 켜" · "기미가 뭐야?" 등)은 절대 참이 되지 않는다.
     */
    fun isWakeOnly(text: String?, wakeWords: List<String> = emptyList()): Boolean = match(text, wakeWords) != null

    /** 단독 호출어로 인정되면 비교용 일치 문자열을, 아니면 null */
    fun match(text: String?, wakeWords: List<String> = emptyList()): String? {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val stripped = trimPunctuation(raw)
        if (stripped.isEmpty()) return null
        val c = compact(stripped)
        if (c.isEmpty()) return null
        // 1) 내장 호출어 · 오인식 — 짧은 한마디(≤ 4자)만
        if (c.length <= MAX_WAKE_LENGTH && c in BUILTIN) return c
        // 2) 설정 호출어 — 문장 전체가 설정 호출어 하나와 통째로 같을 때만 (예: "뚱이 대답" · "지니야 나와")
        for (w in wakeWords) {
            val wc = compact(w)
            if (wc.isNotEmpty() && c == wc) return c
        }
        return null
    }

    private fun isTrimChar(ch: Char): Boolean = ch.isWhitespace() || ch in PUNCT
}
