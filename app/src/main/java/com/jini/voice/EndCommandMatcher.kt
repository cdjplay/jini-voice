package com.jini.voice

/**
 * v3.5.9-bargein-end: 연속 대화 종료어 판정 — Android 의존 없음 · JVM 단위시험 가능.
 *
 * 기존 기본 정규식 "^(끝|그만|종료|대화 끝|대화 종료|)$" 은 문장부호("그만.") · 자연스러운 변형("이제 그만", "그만해",
 * "종료해", "끄자") · 한국어 STT 오인식("금안", "크만", "종노" …)을 놓쳐 엉뚱한 AI 답변이 나왔다.
 *  - 기본 정규식일 때: 앞뒤 공백·문장부호·따옴표를 떼고 띄어쓰기를 무시한 "문장 전체"가 종료 표현([PHRASES])과 같을 때만 종료한다.
 *  - STT 오인식 변형([TYPOS])은 공백·문장부호를 뺀 길이가 [MAX_TYPO_LENGTH](6) 이하인 "짧은 한마디"일 때만 인정한다.
 *  - 질문·기기 제어("종료 시간 언제야?", "그만 먹을까?", "끝나고 뭐 할까?", "불 꺼", "히터 꺼줘", "음식 종류 알려 줘")는
 *    문장 전체가 종료 표현과 같지 않으므로 절대 종료하지 않는다.
 *  - 사용자가 설정에서 종료어 정규식을 기본값이 아닌 다른 식으로 바꿨으면 그 정규식만 따른다(기존 동작 그대로).
 *    정규식이 잘못돼 있으면 기본 종료어 판정으로 대체한다.
 */
object EndCommandMatcher {
    const val DEFAULT_END_REGEX = "^(끝|그만|종료|대화 끝|대화 종료|)$"
    /** STT 오인식 변형을 인정하는 최대 길이(공백·문장부호 제외) */
    const val MAX_TYPO_LENGTH = 6

    /** 앞뒤에서 떼어 내고 비교에서 무시하는 문장부호 */
    private val PUNCT: Set<Char> = setOf(
        '.', ',', '!', '?', '~', '`', '\'', '"', '“', '”', '‘', '’', '…', '·',
        '。', '、', '？', '！', '，', '．', '：', ':', ';'
    )

    /** 문장 전체가 이 표현(공백·문장부호 제거 · 소문자)과 같으면 종료 — 자연스러운 한마디 변형 포함 */
    private val PHRASES: Set<String> = setOf(
        // 끝
        "끝", "끝내", "끝내자", "끝내요", "끝내줘", "끝내라", "끝냅시다", "끝낼게", "끝낼래",
        // 그만
        "그만", "그만해", "그만하자", "그만할게", "그만해줘", "그만해라", "그만하세요", "그만해요",
        "그만합시다", "그만둬", "그만둘게", "그만둬줘", "그만둬요", "그만할래", "그만할래요",
        "그만해도돼", "그만해도되", "그만해도돼요", "그만좀해", "그만좀해줘",
        // 이제 그만 · 한마디 변형
        "이제그만", "이제그만해", "이제그만하자", "이제그만해줘", "이제그만할게", "이제그만해요",
        "이제끝", "이제끝내자", "됐어그만", "됐어끝", "오케이그만", "알았어그만", "알겠어그만",
        "고마워그만", "수고했어끝",
        // 대화 …
        "대화끝", "대화그만", "대화종료", "대화끝내", "대화끝내자", "대화끝내요", "대화그만해",
        "대화그만하자", "대화종료해", "대화꺼", "대화끄자",
        // 종료
        "종료", "종료해", "종료해줘", "종료하자", "종료할게", "종료해라", "종료하세요", "종료해요",
        "종료합시다", "종료할래",
        // 꺼 / 끄자 ("불 꺼" · "히터 꺼줘" 처럼 기기 이름이 붙으면 문장 전체가 달라 걸리지 않는다)
        "꺼", "꺼줘", "꺼주세요", "끄자", "끄세요",
        // 잘 자
        "잘자", "잘자요"
    )

    /**
     * 공백·문장부호를 뺀 길이가 [MAX_TYPO_LENGTH](6) 이하인 "짧은 한마디"일 때만 인정하는 STT 오인식 변형.
     *  - "종류" 는 넣지 않는다 ("음식 종류 알려 줘" 같은 질문 보호) — "종류해" · "대화종류" 처럼 종료로 굳어진 꼴만.
     */
    private val TYPOS: Set<String> = setOf(
        // 그만 계열
        "금안", "크만", "그먼", "그마", "그만야", "그마해", "그만헤", "그만해용", "그만여", "그만혀",
        "거만", "구만", "그맨", "그면", "그만해여",
        // 종료 계열
        "종노", "종뇨", "종요", "조료", "종료우", "종료여", "종료얌", "종료해용", "종류해", "대화종류", "대화종노",
        // 끝 계열
        "끔", "끄", "끗", "끄읕", "끝내욤", "끝내염", "끝내용"
    )

    /** 기본 정규식이거나 비어 있는가 (기본 종료어 판정을 쓴다) */
    fun isDefaultRegex(regex: String?): Boolean {
        val r = regex?.trim().orEmpty()
        return r.isEmpty() || r == DEFAULT_END_REGEX
    }

    /** 사용자 정규식으로 쓸 수 있는 식인가 (기본값·빈 값·올바른 정규식이면 true) */
    fun isValidRegex(regex: String?): Boolean {
        val r = regex?.trim().orEmpty()
        if (r.isEmpty() || r == DEFAULT_END_REGEX) return true
        return try {
            Regex(r)
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 앞뒤 공백과 문장부호(따옴표 포함)만 떼어 낸다 */
    fun trimPunctuation(text: String): String {
        var s = text.trim()
        var from = 0
        var to = s.length
        while (from < to && isTrimChar(s[from])) from++
        while (to > from && isTrimChar(s[to - 1])) to--
        s = s.substring(from, to)
        return s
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
     * 이 발화가 대화 종료 명령인가.
     *  - regex 가 기본값(또는 빈 값)이면 강화된 기본 종료어 판정([matchesHardened]).
     *  - 사용자가 바꾼 정규식이면 그 정규식 전체 일치만 따른다(잘못된 정규식이면 기본 종료어 판정으로 대체).
     */
    fun isEnd(text: String?, regex: String? = DEFAULT_END_REGEX): Boolean {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val pattern = regex?.trim().orEmpty()
        if (!isDefaultRegex(pattern)) {
            return try {
                Regex(pattern).matches(raw)
            } catch (t: Throwable) {
                matchesHardened(raw)
            }
        }
        return matchesHardened(raw)
    }

    /** 문장 전체 일치만 본다 — 질문·기기 제어 문장 속의 단어에는 걸리지 않는다 */
    fun matchesHardened(text: String): Boolean {
        val stripped = trimPunctuation(text)
        if (stripped.isEmpty()) return false
        val c = compact(stripped)
        if (c.isEmpty()) return false
        if (c in PHRASES) return true
        if (c.length <= MAX_TYPO_LENGTH && c in TYPOS) return true
        return false
    }

    private fun isTrimChar(ch: Char): Boolean = ch.isWhitespace() || ch in PUNCT
}
