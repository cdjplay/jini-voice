package com.jini.voice

/**
 * Vosk 한국어 인식 결과(부분/최종 문장)에서 호출어를 찾는다.
 * - 공백·문장부호를 지우고 비교
 * - 정확히 포함되면 바로 일치
 * - 민감도(0.1 엄격 ~ 0.9 관대)에 따라 비슷한 발음도 허용 (레벤슈타인 유사도)
 */
object WakeMatcher {
    private val NON_WORD = Regex("[^가-힣a-zA-Z0-9]+")

    fun normalize(text: String): String = NON_WORD.replace(text, "").lowercase()

    /** 민감도 0.1 → 0.92(엄격) … 0.9 → 0.55(관대) */
    fun similarityThreshold(sensitivity: Float): Float {
        val s = sensitivity.coerceIn(0.1f, 0.9f)
        return 0.92f - (s - 0.1f) * (0.37f / 0.8f)
    }

    /** 일치한 호출어 원문을 돌려주고, 없으면 null */
    fun match(recognized: String, wakeWords: List<String>, sensitivity: Float): String? {
        val text = normalize(recognized)
        if (text.isEmpty()) return null
        val threshold = similarityThreshold(sensitivity)
        for (phrase in wakeWords) {
            val word = normalize(phrase)
            if (word.isEmpty()) continue
            if (text.contains(word)) return phrase
            if (word.length >= 3) {
                val sim = bestWindowSimilarity(text, word)
                if (sim >= threshold) return phrase
            }
        }
        return null
    }

    private fun bestWindowSimilarity(text: String, word: String): Float {
        val n = word.length
        if (text.length < 2) return 0f
        var best = 0f
        val minLen = Math.max(2, n - 2)
        val maxLen = Math.min(text.length, n + 2)
        if (minLen > maxLen) return 0f
        for (len in minLen..maxLen) {
            var i = 0
            while (i + len <= text.length) {
                val sub = text.substring(i, i + len)
                val dist = levenshtein(sub, word)
                val longer = Math.max(sub.length, word.length).toFloat()
                val sim = 1f - dist.toFloat() / longer
                if (sim > best) best = sim
                i++
            }
        }
        return best
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                val del = cur[j - 1] + 1
                val ins = prev[j] + 1
                val sub = prev[j - 1] + cost
                cur[j] = Math.min(Math.min(del, ins), sub)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[n]
    }
}
