package com.jini.voice

import java.util.Locale

/**
 * v3.1-kws: sherpa-onnx 전용 호출어 검출(KeywordSpotter) 모델 설정
 *  - 모델: kairess/ko-kws-zipformer-tiny (한국어 5,559시간 학습 · int8 약 8.9MB · Apache 2.0)
 *  - https://huggingface.co/kairess/ko-kws-zipformer-tiny
 *  - 내려받는 파일 4개는 크기와 SHA-256(Hugging Face LFS oid)을 함께 검증한다.
 *  - 호출어 keywords.txt 는 앱에 내장한 bpe.model(27,393 B)로 그때그때 만들어 쓴다.
 */
object KwsModelConfig {
    const val MODEL_NAME = "ko-kws-zipformer-tiny"
    const val HF_BASE = "https://huggingface.co/kairess/ko-kws-zipformer-tiny/resolve/main/"

    const val ENCODER_FILE = "encoder.int8.onnx"
    const val DECODER_FILE = "decoder.int8.onnx"
    const val JOINER_FILE = "joiner.int8.onnx"
    const val TOKENS_FILE = "tokens.txt"
    const val BPE_ASSET = "bpe.model"
    const val KEYWORDS_FILE = "keywords.txt"
    /** v3.5.9-bargein-end: 답변 낭독 중 "지니야" 바지인 전용 호출어 파일 (평소 keywords.txt 와 분리) */
    const val BARGEIN_KEYWORDS_FILE = "keywords-bargein.txt"

    /** 앱 assets 에 들어 있는 SentencePiece 모델 (tokens.txt 와 같은 2,000토큰) */
    const val BPE_BYTES = 27_393L
    const val BPE_SHA256 = "093fff9881e5192bd5ee69675f91c283ea9eef8b411bb24708bdc2671214dd99"

    data class ModelFile(val name: String, val bytes: Long, val sha256: String) {
        val url: String get() = HF_BASE + name
    }

    /** 순서 중요: 큰 encoder 먼저, tokens.txt 를 마지막에 (Hugging Face LFS oid = 파일 SHA-256) */
    val FILES: List<ModelFile> = listOf(
        ModelFile(ENCODER_FILE, 8_481_159L, "af27dc0c6513d84a310b300cd8757d95b24911e2374f8dc83af5162b4f28b331"),
        ModelFile(DECODER_FILE, 431_885L, "2869dbec007411fbc19f0106e2995033d7de068fffdee8880ba479a12130c4ed"),
        ModelFile(JOINER_FILE, 393_417L, "3c8d9607af03973f0ecf78ab7f152d8a8b6e9764cd2014f4273e8f14fa53e196"),
        ModelFile(TOKENS_FILE, 20_034L, "5ba64ac2c01404eb94393c844f8b009dff396dc286c79390cd9557b927f4e2ba"),
    )

    val TOTAL_BYTES: Long = FILES.sumOf { it.bytes } // 9,326,495 B (약 8.9MB)

    /** keywords.txt 한 줄에 붙는 키워드 가산점(boosting score) — 로컬 TTS 시뮬레이션에서 가장 안정적이었던 2.0 */
    const val KEYWORD_BOOST = 2.0f

    // ── v3.5.5-wake114-eco: 1.14 호출 감도 2단 ──
    /** 호출 감도 '작은 목소리' (1.14 soft.txt `:2.4 #0.080` 그대로) */
    const val WAKE_SENS_SOFT = "soft"
    /** 호출 감도 '기존' (1.14 keywords.txt `:2.0 #0.125` · 민감도 슬라이더 사용) */
    const val WAKE_SENS_STANDARD = "standard"
    /** 작은 목소리 모드 키워드 가산점 */
    const val SOFT_KEYWORD_BOOST = 2.4f
    /** 작은 목소리 모드 문턱값 */
    const val SOFT_THRESHOLD = 0.080f
    /** v3.6.18: 시끄러운 방(TV ON)에서 작은 목소리 모드가 자동으로 올리는 문턱값 */
    const val SOFT_NOISY_THRESHOLD = 0.125f
    /** 기존 모드 키워드 가산점 (v3.1~v3.5.4 그대로) */
    const val STANDARD_KEYWORD_BOOST = KEYWORD_BOOST
    /** 기존 모드 기본 문턱값 (민감도 0.75 → 0.125) */
    const val STANDARD_DEFAULT_THRESHOLD = 0.125f

    fun wakeSensitivityLabel(level: String): String =
        if (level == WAKE_SENS_STANDARD) "기존 (2.0 · 0.125)" else "작은 목소리 (2.4 · 0.080)"

    fun isStandardWakeSensitivity(level: String): Boolean =
        level == WAKE_SENS_STANDARD || level == "standard"

    /** 호출 감도 단계 → 키워드 가산점 (soft 2.4 / standard 2.0) */
    fun boostForWakeSensitivity(level: String): Float =
        if (level == WAKE_SENS_STANDARD) STANDARD_KEYWORD_BOOST else SOFT_KEYWORD_BOOST

    /**
     * 호출 감도 단계 → KeywordSpotter 문턱값.
     *  - soft(작은 목소리, 기본): 조용한 방(<150)에서는 1.14 와 같이 0.080 고정 (기존 그대로)
     *    · v3.6.18: 시끄러운 방(TV ON · `noisyRoom=true`)이면 0.125 로 자동 강화(오탐 줄임)
     *  - standard(기존): 민감도 슬라이더 식 그대로 (기본 0.75 → 0.125)
     */
    fun thresholdForWakeSensitivity(level: String, sliderSensitivity: Float, noisyRoom: Boolean = false): Float =
        if (level == WAKE_SENS_STANDARD) thresholdForSensitivity(sliderSensitivity)
        else if (noisyRoom) SOFT_NOISY_THRESHOLD else SOFT_THRESHOLD

    /**
     * 민감도 슬라이더(0.10 엄격 ~ 0.90 관대, 기본 0.75) → KeywordSpotter 문턱값(threshold)
     *   0.10 → 0.45 · 0.75(기본) → 0.125 · 0.90 → 0.075
     * 문턱값이 낮을수록 잘 잡고(놓침↓·오탐↑), 높을수록 엄격하다.
     */
    fun thresholdForSensitivity(sensitivity: Float): Float {
        val s = sensitivity.coerceIn(0.1f, 0.9f)
        return (0.45f - (s - 0.1f) * 0.50f).coerceIn(0.075f, 0.45f)
    }

    fun formatThreshold(threshold: Float): String = String.format(Locale.US, "%.3f", threshold)

    /** keywords.txt 의 @이름 — 공백·문장부호를 지운 호출어 (sherpa-onnx 는 @ 뒤에 공백을 허용하지 않는다) */
    fun keywordName(wakeWord: String): String = wakeWord.filter { it.isLetterOrDigit() }
}
