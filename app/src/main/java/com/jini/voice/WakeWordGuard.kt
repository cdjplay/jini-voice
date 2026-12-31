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
 *
 * v3.6.1-capture-fix: [isIncompleteFragment] — 본문이 1글자 조각·군말("아" · "음" · "ㅇ")로만 들어온 경우.
 *  실사고(2026-12-31 08:58:13 · v3.6.0): 4.6초 말씀하셨는데 오프라인 STT 가 "아"(1자)만 뱉었고, 그 1자를 8096 AI 로 보내
 *  '가리키는 재대상이 없습니다' 헛소리 답변이 나왔다. 이제 VoiceService 가 AI 호출 없이 "잘 못 들었어요, 다시 말씀해 주세요." 후 다시 듣는다.
 *  - 공백·문장부호를 떼고 자모(ㄱ~ㅎ · ㅏ~ㅣ)만 있거나,
 *  - 1글자이고 [FRAGMENT_SINGLE] 군말·감탄사(아 · 어 · 으 · 이 · 오 · 우 · 에 · 야 · 음 · 흠 · 하 · 흐 · 크 · 그 · 저 · 뭐)이면 참.
 *  - 1글자라도 실제 대답 [MEANINGFUL_SINGLE](네 · 응 · 예 · 노 · 켜 · 꺼)은 절대 가로채지 않는다.
 *  - 그 밖의 1글자(예: "달")는 발화가 0.6초 이상 있었을 때(strongSignal=true)만 잘린 파편으로 본다.
 *  - 2글자 이상 문장("다낭" · "아파" · "아냐" · "아침 날씨")은 절대 참이 되지 않는다.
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

    /** v3.6.1-capture-fix: 1글자라도 그대로 두어야 하는 실제 대답(긍정·부정·제어) */
    private val MEANINGFUL_SINGLE: Set<String> = setOf("네", "응", "예", "노", "켜", "꺼")

    /** v3.6.1-capture-fix: 1글자짜리 군말·감탄사 — 말이 잘린 파편으로 본다 */
    private val FRAGMENT_SINGLE: Set<String> = setOf(
        "아", "어", "으", "이", "오", "우", "에", "야", "음", "흠", "하", "흐", "크", "그", "저", "뭐"
    )

    /** 한글 자모(호환 자모 ㄱ~ㅎ · ㅏ~ㅣ 및 첫가끝 자모) */
    private fun isJamo(ch: Char): Boolean =
        ch in '\u3131'..'\u318E' || ch in '\u1100'..'\u11FF' || ch in '\uA960'..'\uA97F'

    /**
     * v3.6.1-capture-fix: 본문이 말이 잘린 1글자 조각·군말인가(→ AI 로 보내지 않고 다시 듣기).
     *  - 자모만("ㄱ", "ㅇ", "ㅏ", "ㅇㅇ") → 참
     *  - 1글자: [MEANINGFUL_SINGLE](네 · 응 · 예 · 노 · 켜 · 꺼) → 거짓 / [FRAGMENT_SINGLE] → 참
     *  - 그 밖의 1글자: [strongSignal] (1.14 캡처에서 소리가 0.6초 이상 있었는지) 일 때만 참
     *  - 공백·문장부호뿐이거나 2글자 이상 → 거짓
     */
    fun isIncompleteFragment(text: String?, strongSignal: Boolean = false): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val t = compact(trimPunctuation(raw))
        if (t.isEmpty()) return false
        if (t.all { isJamo(it) }) return true
        if (t.length >= 2) return false
        val ch = t[0].toString()
        if (ch in MEANINGFUL_SINGLE) return false
        if (ch in FRAGMENT_SINGLE) return true
        return strongSignal
    }

    private fun isTrimChar(ch: Char): Boolean = ch.isWhitespace() || ch in PUNCT
}
