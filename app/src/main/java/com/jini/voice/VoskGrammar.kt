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
 *
 * v1.6: TV·일상 대화 잡음을 흡수하도록 모델 사전에 실제로 있는 decoy 단어 45~55개(DECOY_WORDS)를
 *  검색 그래프(grammar)에 자동으로 추가한다(호출어 자체 토큰과 겹치는 decoy 는 자동 제외).
 *  decoy 는 검색 그래프에만 들어가고 인정 구문(acceptEntries)에는 절대 들어가지 않는다.
 * v1.7: VoskWakeEngine 이 확정 결과의 result[] 단어 시퀀스에서 인정 구문 토큰이 **연속으로 등장하는
 *  구간**(예: "아니 지니 대답 그래" 속 "지니 대답")을 찾아 앞뒤에 decoy 가 붙어도 통과시킨다.
 *  isAcceptable 은 전체 문장 완전 일치 판정용으로 남겨 둔다.
 */
object VoskGrammar {

    /**
     * v1.6: TV·일상 대화에서 흔한 한국어 단어 — 호출어 검색 그래프에 넣어 TV 소리를 이 단어들로 흡수한다.
     * 모델 사전(graph/Gr.fst)에 실제로 있는 단어만 grammar 에 들어가고, 호출어 토큰과 겹치면 제외된다.
     * (vosk-model-small-ko-0.22 실측: 54개 중 48개가 사전에 있음 — 나도·너도·이게·저게·이제·가고 없음)
     * v2.5: "내일" 1개 제거 — "뚱이 대답"이 "내일 대답"으로 100% 확정되던 흡수 오인식 차단 (49 → 48개)
     */
    val DECOY_WORDS: List<String> = listOf(
        "안녕", "오늘", "지금", "여기", "거기", "이거", "저거", "무슨", "어디",
        "누구", "진짜", "정말", "근데", "그래서", "아니", "맞아", "그래", "알아", "몰라",
        "사람", "생각", "이야기", "시간", "문제", "좋아", "싫어", "나도", "우리", "너도",
        "그게", "이게", "저게", "하나", "다시", "그냥", "너무", "조금", "많이", "같이",
        "빨리", "천천히", "잠깐", "이제", "아직", "벌써", "계속", "항상", "보고", "듣고",
        "먹고", "가고", "오고", "하고", "되고"
    )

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
        val decoys: List<String> = emptyList(), // v1.6: TV 잡음 흡수용으로 검색 그래프에 실제로 추가된 단어 (인정 구문 아님)
        val decoyNorms: Set<String> = emptySet(),
        val reason: String? = null
    ) {
        fun summary(): String {
            val sb = StringBuilder()
            sb.append("호출어 ").append(acceptEntries.size).append("개")
            sb.append(" · 흡수 단어 ").append(decoys.size).append("개")
            sb.append(" · 검색 구문 ").append(grammar.size).append("개")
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
            Plan(emptyList(), "[]", emptyList(), emptySet(), emptySet(), emptyList(), emptyMap(), vocabOk,
                emptyList(), emptyList(), emptySet(), reason)
        }
        val phrases = wakeWords.map { it.trim().replace(WS, " ") }.filter { it.isNotEmpty() }.distinct()
        val tokenized = phrases.map { it.split(" ") }
        val wanted = LinkedHashSet<String>()
        for (toks in tokenized) for (t in toks) if (t.length >= 2) wanted.add(t)
        if (wanted.isEmpty()) return empty("호출어가 비어 있어요", false)

        // v1.6: 어떤 호출어를 쓰든 호출어 자체 토큰과 겹치지 않는 decoy 후보만 사전에서 찾는다
        val wakeTokenNorms = HashSet<String>()
        for (t in wanted) {
            val n = WakeMatcher.normalize(t)
            if (n.isNotEmpty()) wakeTokenNorms.add(n)
        }
        val decoyCandidates = LinkedHashSet<String>()
        for (d in DECOY_WORDS) {
            val n = WakeMatcher.normalize(d)
            if (n.length >= 2 && !wakeTokenNorms.contains(n)) decoyCandidates.add(d)
        }

        val scanOut = scanVocab(modelDir, wanted, decoyCandidates)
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
                dropped, approx, true, excludedSingles, emptyList(), emptySet(),
                "호출어가 모델 사전에 없어요" + (if (dropped.isNotEmpty()) " (" + dropped.joinToString(", ") + ")" else "")
            )
        }

        // v1.6: 사전에 실제로 있는 decoy 단어를 검색 그래프에만 추가한다 (호출어 토큰과 겹치면 제외, 인정 구문에는 넣지 않음)
        val wakeNorms = HashSet(wakeTokenNorms)
        for (e in grammarEntries) wakeNorms.add(WakeMatcher.normalize(e))
        for (e in acceptEntries) for (t in e.split(" ")) wakeNorms.add(WakeMatcher.normalize(t))
        val absorbed = ArrayList<String>()
        for (d in DECOY_WORDS) {
            if (!scan.decoyHits.contains(d)) continue
            val n = WakeMatcher.normalize(d)
            if (n.length < 2 || wakeNorms.contains(n)) continue
            if (grammarEntries.add(d)) absorbed.add(d)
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
            decoys = absorbed,
            decoyNorms = absorbed.map { WakeMatcher.normalize(it) }.filter { it.isNotEmpty() }.toSet(),
            reason = null
        )
    }

    /** Vosk 결과에서 [unk] 같은 무음·미지 토큰을 지우고 후보 텍스트만 남긴다. 비면 무음/미지 결과. */
    fun cleanCandidate(raw: String): String {
        val cleaned = GRAMMAR_UNK.replace(raw, " ").trim()
        return if (cleaned.isEmpty()) "" else cleaned.replace(WS, " ")
    }

    /**
     * 확정 결과가 호출어인지 판정 (v1.6: 인정 구문과 완전히 같을 때만 인정).
     * - 인정 구문(2단어 이상)과 정규화 후 정확히 같으면 OK (예: "뚱이 대답")
     * - decoy 단어가 앞뒤에 붙은 TV 문장은 거부 (예: "아니 뚱이 대답", "뚱이 대답 근데", "뚱이 대답 지금")
     * - "둥이"·"지니" 같은 1단어 호출어 단독과 decoy 단독("오늘", "사람")은 절대 인정하지 않는다.
     */
    fun isAcceptable(plan: Plan, candidate: String): Boolean {
        val candNorm = WakeMatcher.normalize(candidate)
        if (candNorm.length < 2) return false
        return plan.acceptNorms.contains(candNorm)
    }

    // ───────────────────────── 모델 사전 읽기 (Gr.fst 출력 심볼 테이블) ─────────────────────────

    private class ScanResult(
        val exact: Set<String>,
        val approx: Map<String, String>,
        val decoyHits: Set<String> = emptySet()
    )

    private class ScanOutcome(val result: ScanResult?, val error: String?)

    private class ScanFailure(message: String) : Exception(message)

    // v1.3: OpenFST 바이너리(Gr.fst·심볼 테이블)는 모두 little-endian 이다.
    //       DataInputStream.readInt()/readLong() 은 big-endian 이라 그대로 쓰면 magic 이 어긋나
    //       scanVocab 이 항상 실패했었다(→ Grammar 모드가 한 번도 켜지지 않음).
    private fun DataInputStream.readIntLE(): Int = Integer.reverseBytes(readInt())
    private fun DataInputStream.readLongLE(): Long = java.lang.Long.reverseBytes(readLong())

    private fun scanVocab(modelDir: File, wanted: Set<String>, decoys: Set<String>): ScanOutcome {
        val hclr = listOf(File(modelDir, "graph/HCLr.fst"), File(modelDir, "HCLr.fst")).firstOrNull { it.exists() }
            ?: return ScanOutcome(null, "hclr missing (" + File(modelDir, "graph/HCLr.fst").absolutePath + ")")
        val gr = listOf(File(modelDir, "graph/Gr.fst"), File(modelDir, "Gr.fst")).firstOrNull { it.exists() }
            ?: return ScanOutcome(null, "gr missing (" + File(modelDir, "graph/Gr.fst").absolutePath + ")")
        val exact = HashSet<String>()
        val approx = HashMap<String, String>()
        val decoyHits = HashSet<String>()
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
                    readSymTab(ins, "gr isymbols", null, null, null, null, null)
                }
                if ((flags and HAS_OSYMBOLS) == 0) {
                    throw ScanFailure("gr has no output symbols (flags=0x" + Integer.toHexString(flags) + ")")
                }
                readSymTab(ins, "gr osymbols", wanted, exact, approx, decoys, decoyHits)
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
        return ScanOutcome(ScanResult(exact, approxOnly, decoyHits), null)
    }

    private fun readSymTab(
        ins: DataInputStream,
        stage: String,
        wanted: Set<String>?,
        exactOut: MutableSet<String>?,
        approxOut: MutableMap<String, String>?,
        decoys: Set<String>?,
        decoyOut: MutableSet<String>?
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
            if (sym.length >= 2) {
                // v1.6: TV 흡수용 decoy 단어가 사전에 실제로 있는지
                if (decoys != null && decoyOut != null && decoys.contains(sym)) decoyOut.add(sym)
                if (wanted != null) {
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
