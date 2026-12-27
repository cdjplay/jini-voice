package com.jini.voice

/**
 * v3.0: sherpa-onnx 실시간 한국어 전사(partial/final)에서 호출어를 찾는다.
 *
 * 1) 공백·문장부호를 지우고 비교 — 정확히 포함되면 즉시 일치 (예: "뚱이 대답" → "뚱이대답")
 * 2) 정확히 없으면 **발음 비교(한글 자모 분해 + 흔한 혼동 정리)** 로 비슷한 발음도 인정:
 *      - 자음: 된소리·거센소리 → 예사소리 (ㄸ→ㄷ, ㅆ→ㅅ, ㅋ→ㄱ, ㅌ→ㄷ, ㅍ→ㅂ …)
 *      - 모음: ㅐ/ㅔ, ㅚ/ㅙ/ㅞ, ㅟ/ㅢ, ㅜ/ㅡ→ㅗ, ㅑ/ㅒ→ㅏ, ㅛ→ㅗ, ㅠ→ㅗ
 *      - 받침: 대표음 (ㅅㅆㅈㅊㅌ→ㄷ, ㅋ→ㄱ, ㅍ→ㅂ, ㅎ→없음 …)
 *    예) 전사 "동의대답" → 발음 "동이대답" == "뚱이대답" (100%),
 *        "등 대답" → "동대답" ≈ "동이대답" (80%), "진이 나와" ≈ "지니나와" (80%)
 * 3) 비교는 **단어(공백) 창** 단위로 한다 — 전사 문장 속 연속된 1~4개 단어를 이어 붙인 창과 호출어 전체를 비교.
 *    (문장 전체를 글자 단위로 훑으면 "지니가 예뻐요" 같은 다른 말이 "지니 나와"에 걸리기 쉬워서)
 * 4) 민감도 슬라이더(0.10 엄격 ~ 0.90 관대) 연동:
 *      유사도 기준 = 0.90 − (민감도 − 0.10) × (0.30 / 0.80)
 *      → 0.10: 0.90 · 0.75(기본): 0.656 · 0.90: 0.60
 * 5) 한 글자·두 글자 호출어는 발음 유사 비교를 하지 않는다 (오탐 방지 — 정확 포함만 인정).
 */
object WakeMatcher {
    private val NON_WORD = Regex("[^가-힣a-zA-Z0-9]+")

    /** 호출어 일치 결과 */
    data class WakeMatch(
        val phrase: String,      // 설정에 적힌 호출어 원문 (예: "뚱이 대답")
        val exact: Boolean,      // 공백 제거 후 정확히 포함됐는지
        val similarity: Float    // 1.0 = 정확/발음 완전 일치, 미만이면 발음 유사도
    )

    private const val CHOSEONG = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
    private const val JUNGSEONG = "ㅏㅐㅑㅒㅓㅔㅕㅖㅗㅘㅙㅚㅛㅜㅝㅞㅟㅠㅡㅢㅣ"
    private val JONGSEONG = arrayOf(
        "", "ㄱ", "ㄲ", "ㄳ", "ㄴ", "ㄵ", "ㄶ", "ㄷ", "ㄹ", "ㄺ", "ㄻ", "ㄼ", "ㄽ", "ㄾ", "ㄿ", "ㅀ",
        "ㅁ", "ㅂ", "ㅄ", "ㅅ", "ㅆ", "ㅇ", "ㅈ", "ㅊ", "ㅋ", "ㅌ", "ㅍ", "ㅎ"
    )

    private fun mapCho(c: Char): String = when (c) {
        'ㄲ' -> "ㄱ"; 'ㄸ' -> "ㄷ"; 'ㅃ' -> "ㅂ"; 'ㅆ' -> "ㅅ"; 'ㅉ' -> "ㅈ"
        'ㅊ' -> "ㅈ"; 'ㅋ' -> "ㄱ"; 'ㅌ' -> "ㄷ"; 'ㅍ' -> "ㅂ"
        else -> c.toString()
    }

    private fun mapJung(c: Char): String = when (c) {
        'ㅐ', 'ㅒ' -> "ㅔ"
        'ㅚ', 'ㅞ' -> "ㅙ"
        'ㅟ', 'ㅢ' -> "ㅣ"
        'ㅜ', 'ㅡ' -> "ㅗ"
        'ㅑ' -> "ㅏ"
        'ㅛ', 'ㅠ' -> "ㅗ"
        else -> c.toString()
    }

    private fun mapJong(c: String): String = when (c) {
        "ㄲ", "ㅋ", "ㄳ", "ㄺ" -> "ㄱ"
        "ㅅ", "ㅆ", "ㅈ", "ㅊ", "ㅌ" -> "ㄷ"
        "ㅍ", "ㄿ", "ㅄ" -> "ㅂ"
        "ㅎ" -> ""
        "ㄶ", "ㄵ" -> "ㄴ"
        "ㅀ" -> "ㄹ"
        "ㄻ" -> "ㅁ"
        "ㄼ", "ㄽ", "ㄾ" -> "ㄹ"
        else -> c
    }

    /** 한글을 자모로 풀고 흔한 발음 혼동을 정리한 비교용 문자열 */
    fun phonetic(text: String): String {
        val sb = StringBuilder(text.length * 3)
        for (ch in text) {
            val code = ch.code
            if (code in 0xAC00..0xD7A3) {
                val i = code - 0xAC00
                val cho = CHOSEONG[i / 588]
                val jung = JUNGSEONG[(i % 588) / 28]
                val jong = JONGSEONG[i % 28]
                sb.append(mapCho(cho)).append(mapJung(jung)).append(mapJong(jong))
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** 공백·문장부호 제거 */
    fun normalize(text: String): String = NON_WORD.replace(text, "").lowercase()

    /** 공백 기준 단어 토큰 (문장부호는 공백으로 바꿔 분리) */
    fun tokens(text: String): List<String> =
        NON_WORD.replace(text.lowercase(), " ").split(" ").filter { it.isNotEmpty() }

    /** 민감도 0.10 → 0.90(엄격) … 0.75(기본) → 0.656 … 0.90 → 0.60(관대) */
    fun similarityThreshold(sensitivity: Float): Float {
        val s = sensitivity.coerceIn(0.1f, 0.9f)
        return 0.90f - (s - 0.1f) * (0.30f / 0.8f)
    }

    /** 일치한 호출어 원문을 돌려주고, 없으면 null (기존 API 유지) */
    fun match(recognized: String, wakeWords: List<String>, sensitivity: Float): String? =
        find(recognized, wakeWords, sensitivity)?.phrase

    /** 상세 일치 결과 — 호출어가 없으면 null */
    fun find(recognized: String, wakeWords: List<String>, sensitivity: Float): WakeMatch? {
        val rn = normalize(recognized)
        if (rn.isEmpty()) return null
        // 1) 정확 포함 우선 (가장 긴 호출어 우선)
        val sorted = wakeWords.sortedByDescending { normalize(it).length }
        for (phrase in sorted) {
            val word = normalize(phrase)
            if (word.isEmpty()) continue
            if (rn.contains(word)) return WakeMatch(phrase, true, 1f)
        }
        // 2) 발음 유사 비교 — 단어 창 단위
        val toks = tokens(recognized)
        if (toks.isEmpty()) return null
        val threshold = similarityThreshold(sensitivity)
        var best: WakeMatch? = null
        var bestSim = 0f
        for (phrase in sorted) {
            val word = normalize(phrase)
            if (word.length < 3) continue
            val k = tokens(phrase).size.coerceAtLeast(1)
            var sim = 0f
            for (size in (k - 1)..(k + 2)) {
                if (size < 1 || size > toks.size) continue
                var i = 0
                while (i + size <= toks.size) {
                    val window = toks.subList(i, i + size).joinToString("")
                    val s = phoneticSimilarity(window, word)
                    if (s > sim) sim = s
                    i++
                }
            }
            if (sim >= threshold && sim > bestSim) {
                bestSim = sim
                best = WakeMatch(phrase, false, sim)
            }
        }
        return best
    }

    /** 자모 발음 문자열 기준 유사도 (0.0~1.0) */
    fun phoneticSimilarity(a: String, b: String): Float {
        val pa = phonetic(a)
        val pb = phonetic(b)
        val longer = Math.max(pa.length, pb.length)
        if (longer == 0) return 0f
        val dist = levenshtein(pa, pb)
        return 1f - dist.toFloat() / longer.toFloat()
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
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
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
