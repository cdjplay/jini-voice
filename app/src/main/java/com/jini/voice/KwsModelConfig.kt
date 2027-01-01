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
    /** v3.6.27: 중간 소음 단계 문턱값 */
    const val SOFT_MID_THRESHOLD = 0.100f
    /** v3.6.28: 큰 소음(배경 RMS ≥ 250) 단계 문턱값 — 가산점은 기존 2.0 (STANDARD_KEYWORD_BOOST) */
    const val SOFT_LOUD_THRESHOLD = 0.155f
    /** 기존 모드 키워드 가산점 (v3.1~v3.5.4 그대로) */
    const val STANDARD_KEYWORD_BOOST = KEYWORD_BOOST
    /** 기존 모드 기본 문턱값 (민감도 0.75 → 0.125) */
    const val STANDARD_DEFAULT_THRESHOLD = 0.125f

    /**
     * v3.6.28: 단계별 호출어 파일 이름 — threshold 와 boost 를 모두 반영해 서로 덮어쓰지 않게 한다.
     * v3.6.29: TV 수준도 보정 2.0(STANDARD_KEYWORD_BOOST)으로 통일 — 키워드 파일은 keywords-tv-0.125-b2.0.txt 로 분리한다
     *          (soft 기본 0.080/2.4 가 쓰는 keywords.txt 와 겹치지 않게).
     *  - 기본(작은 목소리 0.080 · 2.4): keywords.txt
     *  - 작은 목소리 0.100: keywords-soft-0.100.txt
     *  - TV 수준 0.125 · 보정 2.0: keywords-tv-0.125-b2.0.txt
     *  - 큰 소음 0.155 · 보정 2.0: keywords-loud-0.155-b2.0.txt
     *  - 기존 감도(standard)는 문턱값과 무관하게 keywords.txt 고정 (엔진 wakeFileFor 가 직접 KEYWORDS_FILE 을 준다)
     *  - 그 밖의 조합: keywords-b<boost>-<threshold>.txt (충돌 방지)
     */
    fun wakeFile(threshold: Float, boost: Float): String = when {
        boost == SOFT_KEYWORD_BOOST ->
            if (threshold == SOFT_THRESHOLD) KEYWORDS_FILE
            else "keywords-soft-" + formatThreshold(threshold) + ".txt"
        boost == STANDARD_KEYWORD_BOOST && threshold == SOFT_NOISY_THRESHOLD ->
            "keywords-tv-" + formatThreshold(threshold) + "-b" + formatBoost(boost) + ".txt"
        boost == STANDARD_KEYWORD_BOOST && threshold == SOFT_LOUD_THRESHOLD ->
            "keywords-loud-" + formatThreshold(threshold) + "-b" + formatBoost(boost) + ".txt"
        else -> "keywords-b" + formatBoost(boost) + "-" + formatThreshold(threshold) + ".txt"
    }

    fun formatBoost(boost: Float): String = String.format(Locale.US, "%.1f", boost)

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

// v3.6.28: 4단계 자동 전환 — 단계마다 문턱값과 가산점(boost)을 함께 바꾼다.
// v3.6.29-wake-tight: TV 수준 boost 2.4 → 2.0 통일 (큰 소음과 같은 STANDARD_KEYWORD_BOOST) · 전환 히스테리시스 강화.
// Each frame represents 100 ms. A direct jump does not require two hold periods.
enum class WakeRoom(val label: String, val threshold: Float, val boost: Float) {
    QUIET("조용한 환경", KwsModelConfig.SOFT_THRESHOLD, KwsModelConfig.SOFT_KEYWORD_BOOST),
    MID("중간 소음", KwsModelConfig.SOFT_MID_THRESHOLD, KwsModelConfig.SOFT_KEYWORD_BOOST),
    TV("TV 수준", KwsModelConfig.SOFT_NOISY_THRESHOLD, KwsModelConfig.STANDARD_KEYWORD_BOOST),
    LOUD("큰 소음", KwsModelConfig.SOFT_LOUD_THRESHOLD, KwsModelConfig.STANDARD_KEYWORD_BOOST)
}

/**
 * v3.6.29-wake-tight 방 전환 추적기.
 *  - 진입(상승) 경계: MID ≥130.0 · TV ≥150.0 · LOUD ≥250.0
 *  - 유지(하강) 경계 — 그 방에 머무는 동안에만 적용: MID >122.0 · TV >140.0 · LOUD >230.0
 *      · v3.6.28 은 MID 유지 조건이 `room != QUIET && rms > 125` 라서 LOUD/TV 에서 배경이 125~130 으로 내려가면
 *        먼저 MID 로 한 번 내려섰다가 다시 QUIET 으로 내려가 재로드(3.9초)를 두 번 했다(실로그 08:05:08 → 08:05:19).
 *      · 이제 하강 유지 경계는 "지금 그 방일 때"만 쓰므로 LOUD/TV → 130 미만은 곧바로 QUIET 직행(재로드 1회 절약).
 *      · 하강 여유를 MID 122 / TV 140 / LOUD 230 으로 넓혀 경계 근처 잡음으로 인한 왕복 전환을 줄인다.
 *  - 유지 프레임: 상승 30프레임(3초) · 하강 60프레임(6초 · v3.6.28 50프레임에서 강화) · 크게 변하면 한 번에 이동.
 *  - TV/큰 소음 잠금(lockedNoisy): TV 또는 LOUD 방에 머무는 동안에는 순간 배경이 150 미만으로 내려가도
 *    조용한 방 완화를 열지 않는다(QuietWakePolicy roomLockedNoisy).
 */
class WakeRoomTracker {
    companion object {
        /** 진입(상승) 경계 — v3.6.28 그대로 */
        const val MID_ENTER_RMS = 130.0
        const val TV_ENTER_RMS = 150.0
        const val LOUD_ENTER_RMS = 250.0
        /** 유지(하강) 경계 — 자기 방에 머무는 동안만 적용 (v3.6.29: 여유 확대 122 · 140 · 230) */
        const val MID_EXIT_RMS = 122.0
        const val TV_EXIT_RMS = 140.0
        const val LOUD_EXIT_RMS = 230.0
        /** 상승 유지 프레임 (0.1초 × 30 = 3초) — v3.6.28 그대로 */
        const val ASCENT_HOLD_FRAMES = 30
        /** 하강 유지 프레임 (0.1초 × 60 = 6초 · v3.6.28 은 50 = 5초) */
        const val DESCENT_HOLD_FRAMES = 60
    }

    var room = WakeRoom.QUIET
        private set
    private var pending = room
    private var count = 0

    /** v3.6.29: 이 방에 머무는 동안 조용한 방 완화·자동 통과를 닫아야 하는가 (TV · LOUD) */
    val lockedNoisy: Boolean get() = room == WakeRoom.TV || room == WakeRoom.LOUD

    fun step(settled: Boolean, rms: Double): Boolean {
        val target = when {
            !settled -> WakeRoom.QUIET
            rms >= LOUD_ENTER_RMS -> WakeRoom.LOUD
            room == WakeRoom.LOUD && rms > LOUD_EXIT_RMS -> WakeRoom.LOUD
            rms >= TV_ENTER_RMS -> WakeRoom.TV
            room == WakeRoom.TV && rms > TV_EXIT_RMS -> WakeRoom.TV
            rms >= MID_ENTER_RMS -> WakeRoom.MID
            room == WakeRoom.MID && rms > MID_EXIT_RMS -> WakeRoom.MID
            else -> WakeRoom.QUIET
        }
        if (target != pending || target == room) count = 0
        pending = target
        if (target == room) return false
        val hold = if (target > room) ASCENT_HOLD_FRAMES else DESCENT_HOLD_FRAMES
        if (settled && ++count < hold) return false
        room = target
        count = 0
        return true
    }
}
