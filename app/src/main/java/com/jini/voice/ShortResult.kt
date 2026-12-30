package com.jini.voice

/**
 * v3.5.5-wake114-eco: Jini-WakeCheck-1.14 `ShortResult` 이식 (짧은 인식 결과 재검사·3후보 선택 · Android 의존 없음).
 *
 *  - [letters]: 공백·문장부호를 지운 글자만.
 *  - [check]: 결과가 비었거나, 9자 이하이면서 신호가 2초 이상이고 글자당 0.2초 이상 신호가 있었을 때만 재인식 검토.
 *  - [choose]: 실시간(1차) · 원음 재인식(2차) · 구간별 음량 보정(3차) 후보 중 최종 문장 선택.
 */
object ShortResult {
    private val LETTERS_EXCLUDE = Regex("[\\s.,!?。]")

    fun letters(x: String): String = LETTERS_EXCLUDE.replace(x, "")

    fun check(text: String, active: Int): Boolean {
        val n = letters(text).length
        return n == 0 || (n <= MAX_SHORT_CHARS && active >= MIN_ACTIVE_SAMPLES && n * 16000L <= 3L * active)
    }

    fun choose(first: String, second: String, third: String): String {
        val a = letters(first)
        val b = letters(second)
        val c = letters(third)
        if (a.isEmpty()) return if (b.isEmpty()) third else second
        if (b == c && b.length > a.length && b.length >= 4) return second
        if (a.length < 2) return first
        val bs = b.length >= a.length + 2 && b.contains(a)
        val cs = c.length >= a.length + 2 && c.contains(a)
        if (bs && cs && !b.contains(c) && !c.contains(b)) return first
        if (bs && cs) return if (b.length <= c.length) second else third
        return if (bs) second else if (cs) third else first
    }

    /** 재검사 대상 최대 글자 수 */
    const val MAX_SHORT_CHARS = 9
    /** 재검사 대상 최소 신호 길이 (2초 = 32000샘플) */
    const val MIN_ACTIVE_SAMPLES = 32000
}
