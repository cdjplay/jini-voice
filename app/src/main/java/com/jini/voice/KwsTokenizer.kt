package com.jini.voice

import android.content.Context
import java.security.MessageDigest
import java.util.Locale

/**
 * v3.1-kws: bpe.model (SentencePiece unigram, 2,000토큰) 직접 파싱 토크나이저.
 *  - Python `sentencepiece.encode(text, out_type=str)` 와 같은 Viterbi 알고리즘
 *    (work/jini-voice-v3.1-kws/simulate_v31.py 로 139개 표본 100% 일치 확인)
 *  - 입력 앞에 ▁ 를 붙이고 공백은 ▁ 로 바꾼 뒤, 조각 점수 합이 가장 큰 경로를 고른다.
 *  - 어휘에 없는 글자는 <unk> (최저점수 − 10) 로 표시되고, 호출어 등록에서는 걸러낸다.
 */
class KwsTokenizer(bpeModel: ByteArray) {
    companion object {
        const val TAG = "KwsTokenizer"

        @Volatile
        private var cached: KwsTokenizer? = null

        /** assets/bpe.model 을 읽어 크기·SHA-256 검증 후 토크나이저를 만든다 (한 번만 로드). */
        fun fromAssets(context: Context): KwsTokenizer {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val bytes = context.applicationContext.assets.open(KwsModelConfig.BPE_ASSET).use { it.readBytes() }
                val sha = sha256Hex(bytes)
                if (bytes.size.toLong() != KwsModelConfig.BPE_BYTES ||
                    !sha.equals(KwsModelConfig.BPE_SHA256, ignoreCase = true)
                ) {
                    throw IllegalStateException(
                        "내장 bpe.model 검증 실패 (" + bytes.size + " B, " + sha.take(12) + "…)"
                    )
                }
                val created = KwsTokenizer(bytes)
                cached = created
                return created
            }
        }

        private fun sha256Hex(bytes: ByteArray): String {
            val d = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(d.size * 2)
            for (b in d) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
            return sb.toString()
        }
    }

    private val vocab = HashMap<String, Double>()
    private var minScore = 0.0
    private var maxPieceLen = 0

    init {
        parseModel(bpeModel)
        for (piece in vocab.keys) {
            if (piece.isEmpty()) continue
            if (piece.length > maxPieceLen) maxPieceLen = piece.length
        }
        if (vocab.isEmpty() || maxPieceLen <= 0) {
            throw IllegalStateException("bpe.model 이 올바른 SentencePiece 모델이 아니에요")
        }
    }

    private fun parseModel(data: ByteArray) {
        var p = 0
        while (p < data.size) {
            val key = readVarint(data, p)
            p = key.second
            val field = (key.first ushr 3).toInt()
            when ((key.first and 7L).toInt()) {
                2 -> { // length-delimited
                    val len = readVarint(data, p)
                    p = len.second
                    val l = len.first.toInt()
                    if (l < 0 || p + l > data.size) return
                    val end = p + l
                    if (field == 1) parsePiece(data, p, end)
                    p = end
                }
                0 -> p = readVarint(data, p).second
                5 -> p += 4
                1 -> p += 8
                else -> return
            }
        }
    }

    private fun parsePiece(data: ByteArray, start: Int, end: Int) {
        var q = start
        var piece: String? = null
        var score = 0.0
        var type = 1L
        while (q < end) {
            val key = readVarint(data, q)
            q = key.second
            val field = (key.first ushr 3).toInt()
            when ((key.first and 7L).toInt()) {
                2 -> {
                    val len = readVarint(data, q)
                    q = len.second
                    val l = len.first.toInt()
                    if (l < 0 || q + l > end) return
                    if (field == 1) piece = String(data, q, l, Charsets.UTF_8)
                    q += l
                }
                5 -> {
                    if (q + 4 <= end && field == 2) {
                        val bits = (data[q].toInt() and 0xFF) or
                            ((data[q + 1].toInt() and 0xFF) shl 8) or
                            ((data[q + 2].toInt() and 0xFF) shl 16) or
                            ((data[q + 3].toInt() and 0xFF) shl 24)
                        score = Float.fromBits(bits).toDouble()
                    }
                    q += 4
                }
                0 -> {
                    val v = readVarint(data, q)
                    q = v.second
                    if (field == 3) type = v.first
                }
                1 -> q += 8
                else -> return
            }
        }
        val pc = piece
        if (pc != null && type == 1L) { // NORMAL 조각만 어휘로 사용
            vocab[pc] = score
            if (score < minScore) minScore = score
        }
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var p = start
        while (p < data.size && shift < 64) {
            val b = data[p].toInt() and 0xFF
            p++
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return Pair(result, p)
            shift += 7
        }
        return Pair(result, p)
    }

    /** 문장을 토큰 조각 목록으로 나눈다. (공백은 ▁ 로 바뀌고 맨 앞에도 ▁ 가 붙는다) */
    fun encode(text: String): List<String> {
        val s = "▁" + text.trim().replace(' ', '▁')
        val n = s.length
        if (n <= 0) return emptyList()
        val neg = -1.0e18
        val best = DoubleArray(n + 1) { neg }
        val prev = IntArray(n + 1) { -1 }
        val tokenAt = arrayOfNulls<String>(n + 1)
        best[0] = 0.0
        for (i in 0 until n) {
            if (best[i] <= neg / 2.0) continue
            val maxLen = Math.min(maxPieceLen, n - i)
            for (l in 1..maxLen) {
                val sub = s.substring(i, i + l)
                val sc = vocab[sub]
                if (sc != null) {
                    val cand = best[i] + sc
                    if (cand > best[i + l]) {
                        best[i + l] = cand
                        prev[i + l] = i
                        tokenAt[i + l] = sub
                    }
                }
            }
            val unk = best[i] + (minScore - 10.0)
            if (unk > best[i + 1]) {
                best[i + 1] = unk
                prev[i + 1] = i
                tokenAt[i + 1] = "<unk>"
            }
        }
        val out = ArrayList<String>()
        var j = n
        while (j > 0) {
            val i = prev[j]
            if (i < 0) break
            out.add(tokenAt[j] ?: "<unk>")
            j = i
        }
        out.reverse()
        return out
    }

    /** 모든 조각이 어휘에 있고 <unk> 가 없어야 호출어로 등록할 수 있다. */
    fun isValid(pieces: List<String>): Boolean =
        pieces.isNotEmpty() && pieces.all { it != "<unk>" && vocab.containsKey(it) }

    fun vocabContains(piece: String): Boolean = vocab.containsKey(piece)
}
