package com.jini.voice

import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream

/**
 * Vosk Grammar(호출어 전용 모드) 구문 계획 (v1.2)
 *
 * 실측(vosk-model-small-ko-0.22) 사실:
 *  - 이 모델의 단어 사전에는 "[unk]" 가 없다 → Vosk 는 사전에 없는 단어를 경고만 남기고 버린다.
 *  - 사전에 없는 호출어(예: "지니야", "나와")만 있으면 빈 문법이 되어 아무것도 못 잡는다.
 *  - 반대로 사전에 있는 단어만 문법에 넣으면 "없는 말"이 사라져서 TV 소리도 전부 호출어 단어로 바뀐다.
 *    (그래서 엔진은 확정 결과의 '호출어 여부' + '신뢰 점수'로 한 번 더 거른다)
 *
 * 그래서 모델의 실제 사전(graph/Gr.fst 안의 출력 심볼 테이블)을 읽어
 *  - 문법(grammar): 사전에 있는 호출어 원문 구문 + 개별 단어(공백 변형) + "[unk]"
 *    (개별 단어는 TV 잡음을 다른 단어로 흡수하는 decoy 용도로만 남긴다)
 *  - 인정 구문(acceptEntries): v1.4 부터 **2단어 이상 전체 구문만**.
 *    (“둥이” 같은 1단어 단독 결과는 아무 말 없이도 잡히는 오탐이 잦아 깨우지 않는다.
 *    사용자가 1단어 호출어만 넣었거나 “지니야 나와”처럼 사전에 있는 토큰이 1개뿐인 구문도
 *    excludedSingles 로 밀어내고 로그에 “1단어 단독 제외: 지니” 로 알린다)
 * 를 만든다. 사전에 없는 단어는 비슷한 사전 단어로 대신할 수 있으면 바꾼다(지니야 → 지니).
 */
object VoskGrammar {

    private const val FST_MAGIC = 0x7eb2fdd6
    private const val SYMTAB_MAGIC = 0x7eb2fb74
    private const val HAS_ISYMBOLS = 0x1
    private const val HAS_OSYMBOLS = 0x2
    private const val MAX_SYMTAB = 20_000_000L

    private val WS = Regex("\\s+")
    private val GRAMMAR_UNK = Regex("(?i)\\[unk\\]|<UNK>|<SPOKEN_NOISE>")

    class Plan(
        val grammar: List<String>,        // Vosk 에 넘기는 JSON 배열 원소 (끝에 "[unk]" 포함)
        val grammarJson: String,          // 위 목록의 JSON 문자열
        val acceptEntries: List<String>,  // 이 구문/핵심어로 확정되면 호출어로 인정
        val acceptNorms: Set<String>,     // acceptEntries 정규화
        val headNorms: Set<String>,       // 핵심어(첫 단어) 정규화 — 다른 호출어가 덧붙은 것 거부용
        val droppedTokens: List<String>,  // 사전에 없어 뺀 토큰
        val approx: Map<String, String>,  // 사전에 없어 비슷한 사전 단어로 대신한 것 (지니야 → 지니)
        val vocabAvailable: Boolean,
        val excludedSingles: List<String> = emptyList(), // v1.4: 1단어 단독이라 인정 구문에서 뺀 단어 (검색 그래프에는 decoy 로 남음)
        val reason: String? = null
    ) {
        fun summary(): String {
            val sb = StringBuilder()
            sb.append("검색 구문 ").append(grammar.size).append("개(인정 ").append(acceptEntries.size).append("개)")
            if (droppedTokens.isNotEmpty()) sb.append(" · 사전에 없어 제외: ").append(droppedTokens.joinToString(", "))
            if (excludedSingles.isNotEmpty()) sb.append(" · 1단어 단독 제외: ").append(excludedSingles.joinToString(", "))
            if (approx.isNotEmpty()) sb.append(" · 대체: ").append(approx.entries.joinToString(", ") { it.key + "→" + it.value })
            return sb.toString()
        }
    }

    private var cachedKey: String? = null
    private var cachedPlan: Plan? = null

    /** 모델 사전 읽기는 한 번만 (같은 모델·같은 호출어 목록이면 캐시) */
    @Synchronized
    fun planFor(modelDir: File, wakeWords: List<String>): Plan {
        val key = modelDir.absolutePath + "|" + wakeWords.joinToString("\u0001")
        val c = cachedPlan
        if (c != null && cachedKey == key) return c
        val p = build(modelDir, wakeWords)
        cachedKey = key
        cachedPlan = p
        return p
    }

    fun build(modelDir: File, wakeWords: List<String>): Plan {
        val empty = { reason: String, vocabOk: Boolean ->
            Plan(emptyList(), "[]", emptyList(), emptySet(), emptySet(), emptyList(), emptyMap(), vocabOk, emptyList(), reason)
        }
        val phrases = wakeWords.map { it.trim().replace(WS, " ") }.filter { it.isNotEmpty() }.distinct()
        val tokenized = phrases.map { it.split(" ") }
        val wanted = LinkedHashSet<String>()
        for (toks in tokenized) for (t in toks) if (t.length >= 2) wanted.add(t)
        if (wanted.isEmpty()) return empty("호출어가 비어 있어요", false)

        val scanOut = scanVocab(modelDir, wanted)
        val scan = scanOut.result
            ?: return empty("모델 사전(graph/Gr.fst)을 읽지 못했어요 — " + (scanOut.error ?: "원인 불명"), false)

        val grammarEntries = LinkedHashSet<String>()
        val acceptEntries = LinkedHashSet<String>()
        val headTokens = LinkedHashSet<String>()
        val excludedSingles = ArrayList<String>() // v1.4: 1단어 단독 제외 목록
        val dropped = ArrayList<String>()
        val approx = LinkedHashMap<String, String>()
        for (t in wanted) {
            if (t !in scan.exact && scan.approx.containsKey(t)) approx[t] = scan.approx[t]!!
        }

        fun resolve(t: String): String? {
            if (scan.exact.contains(t)) return t
            return scan.approx[t]
        }

        for (toks in tokenized) {
            val resolved = toks.map { resolve(it) }
            val resolvedCount = resolved.count { it != null }
            if (toks.size > 1 && resolvedCount == toks.size) {
                // v1.4: 2단어 이상 전체 구문만 인정(깨우는 구문)
                val phrase = resolved.joinToString(" ")
                grammarEntries.add(phrase)
                acceptEntries.add(phrase)
            }
            for ((idx, t) in toks.withIndex()) {
                if (t.length < 2) continue
                val w = resolve(t)
                if (w == null) {
                    if (!dropped.contains(t)) dropped.add(t)
                    continue
                }
                // v1.4: 개별 단어는 검색 그래프에만 남긴다(잡음 흡수용 decoy). acceptEntries 에는 넣지 않는다.
                grammarEntries.add(w)
                if (idx == 0) headTokens.add(w)
            }
            // v1.4: 1단어 호출어만 입력했거나 사전에 있는 토큰이 1개뿐인 구문은 오탐 방지를 위해 인정 구문에서 뺀다
            if (resolvedCount == 1) {
                val only = resolved.filterNotNull().first()
                if (only.length >= 2 && !excludedSingles.contains(only)) excludedSingles.add(only)
            }
        }
        if (grammarEntries.isEmpty()) {
            return Plan(
                emptyList(), "[]", emptyList(), emptySet(), emptySet(),
                dropped, approx, true, excludedSingles,
                "호출어가 모델 사전에 없어요" + (if (dropped.isNotEmpty()) " (" + dropped.joinToString(", ") + ")" else "")
            )
        }
        val grammar = grammarEntries.toList() + "[unk]"
        val acceptList = acceptEntries.toList()
        return Plan(
            grammar = grammar,
            grammarJson = JSONArray(grammar).toString(),
            acceptEntries = acceptList,
            acceptNorms = acceptList.map { WakeMatcher.normalize(it) }.filter { it.isNotEmpty() }.toSet(),
            headNorms = headTokens.map { WakeMatcher.normalize(it) }.filter { it.isNotEmpty() }.toSet(),
            droppedTokens = dropped,
            approx = approx,
            vocabAvailable = true,
            excludedSingles = excludedSingles,
            reason = null
        )
    }

    /** Vosk 결과에서 [unk] 같은 무음·미지 토큰을 지우고 후보 텍스트만 남긴다. 비면 무음/미지 결과. */
    fun cleanCandidate(raw: String): String {
        val cleaned = GRAMMAR_UNK.replace(raw, " ").trim()
        return if (cleaned.isEmpty()) "" else cleaned.replace(WS, " ")
    }

    /**
     * 확정 결과가 호출어인지 판정 (v1.4: 2단어 이상 전체 구문만 인정).
     * - 인정 구문(2단어 이상)과 정확히 같으면 OK
     * - 인정 구문 뒤에 다른 단어 1개까지 붙은 경우 허용 (예: "뚱이 대답" + 한 단어)
     *   단, 뒤에 붙은 말이 다른 호출어 핵심어면 거부 (예: "뚱이 대답 둥이" → 거부)
     * - "둥이" 같은 1단어 단독은 절대 인정하지 않는다.
     */
    fun isAcceptable(plan: Plan, candidate: String): Boolean {
        val candNorm = WakeMatcher.normalize(candidate)
        if (candNorm.length < 2) return false
        val candTokCount = candidate.trim().split(WS).size
        for (entry in plan.acceptEntries) {
            val eNorm = WakeMatcher.normalize(entry)
            if (eNorm.isEmpty()) continue
            if (candNorm == eNorm) return true
            if (!candNorm.startsWith(eNorm)) continue
            val eTokCount = entry.trim().split(WS).size
            if (candTokCount > eTokCount + 1) continue
            val rest = candNorm.substring(eNorm.length)
            if (rest.isEmpty()) continue
            if (plan.headNorms.contains(rest) || plan.acceptNorms.contains(rest)) continue
            return true
        }
        return false
    }

    // ───────────────────────── 모델 사전 읽기 (Gr.fst 출력 심볼 테이블) ─────────────────────────

    private class ScanResult(val exact: Set<String>, val approx: Map<String, String>)

    private class ScanOutcome(val result: ScanResult?, val error: String?)

    private class ScanFailure(message: String) : Exception(message)

    // v1.3: OpenFST 바이너리(Gr.fst·심볼 테이블)는 모두 little-endian 이다.
    //       DataInputStream.readInt()/readLong() 은 big-endian 이라 그대로 쓰면 magic 이 어긋나
    //       scanVocab 이 항상 실패했었다(→ Grammar 모드가 한 번도 켜지지 않음).
    private fun DataInputStream.readIntLE(): Int = Integer.reverseBytes(readInt())
    private fun DataInputStream.readLongLE(): Long = java.lang.Long.reverseBytes(readLong())

    private fun scanVocab(modelDir: File, wanted: Set<String>): ScanOutcome {
        val hclr = listOf(File(modelDir, "graph/HCLr.fst"), File(modelDir, "HCLr.fst")).firstOrNull { it.exists() }
            ?: return ScanOutcome(null, "hclr missing (" + File(modelDir, "graph/HCLr.fst").absolutePath + ")")
        val gr = listOf(File(modelDir, "graph/Gr.fst"), File(modelDir, "Gr.fst")).firstOrNull { it.exists() }
            ?: return ScanOutcome(null, "gr missing (" + File(modelDir, "graph/Gr.fst").absolutePath + ")")
        val exact = HashSet<String>()
        val approx = HashMap<String, String>()
        try {
            DataInputStream(BufferedInputStream(FileInputStream(gr), 64 * 1024)).use { ins ->
                val magicRaw = ins.readInt()
                val magicLE = Integer.reverseBytes(magicRaw)
                if (magicLE != FST_MAGIC) {
                    throw ScanFailure(
                        "gr bad magic: 0x" + Integer.toHexString(magicLE) +
                            " (expected 0x" + Integer.toHexString(FST_MAGIC) + ", be=0x" + Integer.toHexString(magicRaw) + ")"
                    )
                }
                readFstString(ins) // fsttype
                readFstString(ins) // arctype
                ins.readIntLE() // version
                val flags = ins.readIntLE()
                ins.readLongLE() // properties
                ins.readLongLE() // start
                ins.readLongLE() // numstates
                ins.readLongLE() // numarcs
                if ((flags and HAS_ISYMBOLS) != 0) {
                    readSymTab(ins, "gr isymbols", null, null, null)
                }
                if ((flags and HAS_OSYMBOLS) == 0) {
                    throw ScanFailure("gr has no output symbols (flags=0x" + Integer.toHexString(flags) + ")")
                }
                readSymTab(ins, "gr osymbols", wanted, exact, approx)
            }
        } catch (f: ScanFailure) {
            return ScanOutcome(null, f.message ?: "scan failed")
        } catch (t: Throwable) {
            return ScanOutcome(null, "exception: " + t.javaClass.simpleName + ": " + (t.message ?: ""))
        }
        val approxOnly = HashMap<String, String>()
        for ((tok, cand) in approx) {
            if (!exact.contains(tok)) approxOnly[tok] = cand
        }
        return ScanOutcome(ScanResult(exact, approxOnly), null)
    }

    private fun readSymTab(
        ins: DataInputStream,
        stage: String,
        wanted: Set<String>?,
        exactOut: MutableSet<String>?,
        approxOut: MutableMap<String, String>?
    ) {
        val magRaw = ins.readInt()
        val magLE = Integer.reverseBytes(magRaw)
        if (magLE != SYMTAB_MAGIC) {
            throw ScanFailure(
                stage + " symtab bad magic: 0x" + Integer.toHexString(magLE) +
                    " (expected 0x" + Integer.toHexString(SYMTAB_MAGIC) + ", be=0x" + Integer.toHexString(magRaw) + ")"
            )
        }
        readFstString(ins) // name
        ins.readLongLE() // available key
        val size = ins.readLongLE()
        if (size < 0 || size > MAX_SYMTAB) throw ScanFailure(stage + " symtab bad size: " + size)
        var i = 0L
        while (i < size) {
            val sym = readFstString(ins)
            ins.readLongLE() // key
            if (wanted != null && sym.length >= 2) {
                if (wanted.contains(sym)) {
                    exactOut?.add(sym)
                } else if (approxOut != null) {
                    // 사전에 없는 토큰의 앞부분과 사전 단어가 같으면 대체 후보 (지니야 → 지니)
                    for (t in wanted) {
                        if (t.length > sym.length && t.startsWith(sym)) {
                            val prev = approxOut[t]
                            if (prev == null || sym.length > prev.length) approxOut[t] = sym
                        }
                    }
                }
            }
            i++
        }
    }

    private fun readFstString(ins: DataInputStream): String {
        val len = ins.readIntLE()
        if (len < 0 || len > 1_000_000) throw ScanFailure("bad fst string length: " + len)
        val buf = ByteArray(len)
        ins.readFully(buf)
        return String(buf, Charsets.UTF_8)
    }
}
