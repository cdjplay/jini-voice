package com.jini.voice

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/** 앱 설정 묶음 (화면 표시·서비스 전달용) */
data class AppConfig(
    val baseUrl: String,
    val token: String,
    val wakeWords: List<String>,
    val sensitivity: Float,
    val cooldownSec: Float,
    val endRegex: String,
    val ttsRate: Float,
    val playEndSound: Boolean,
    val wakeLock: Boolean,
    val autoStart: Boolean,
    val micSource: String,
    val voskLog: Boolean,
    val grammarOnly: Boolean,
    val dbGateEnabled: Boolean,
    val dbGateDeltaDb: Float
)

/** SharedPreferences 저장소 — 비밀값(토큰)은 이 폰 앱 내부에만 저장된다. */
object Settings {
    private const val PREF_NAME = "jini_voice_settings"

    const val DEFAULT_BASE_URL = "https://myhome8095.duckdns.org"
    const val DEFAULT_WAKE_WORDS = "뚱이 대답, 지니야 나와, 둥이 대답, 지니 나와"
    const val DEFAULT_END_REGEX = "^(끝|그만|종료|대화 끝|대화 종료|)$"
    // v1.5: 기본 민감도 0.75. (v1.6 단어별 확률 평균 점수 기준 → 기준 점수 60)
    const val DEFAULT_SENSITIVITY = 0.75f
    const val DEFAULT_COOLDOWN = 2.5f
    const val DEFAULT_TTS_RATE = 1.0f

    // v1.8: 배경(TV) 대비 데시벨(dB) 게이트 기준 — v1.7 하드코딩 +4.0dB 대체. 기본 +6.5dB, 2.0~15.0dB (0.5dB 단위)
    const val DEFAULT_DB_GATE_MIN_DELTA_DB = 6.5f
    const val MIN_DB_GATE_DELTA_DB = 2.0f
    const val MAX_DB_GATE_DELTA_DB = 15.0f
    const val DB_GATE_DELTA_STEP = 0.5f

    // 마이크 입력 소스 — 기본은 일반 마이크(MIC), 설정에서 음성 인식용(VOICE_RECOGNITION)으로 변경 가능
    const val MIC_SOURCE_MIC = "mic"
    const val MIC_SOURCE_VOICE = "voice"
    const val DEFAULT_MIC_SOURCE = MIC_SOURCE_MIC

    private fun sp(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun baseUrl(context: Context): String {
        val v = sp(context).getString("base_url", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        return v.trim().ifEmpty { DEFAULT_BASE_URL }
    }

    fun setBaseUrl(context: Context, value: String) {
        sp(context).edit().putString("base_url", value.trim()).apply()
    }

    fun token(context: Context): String = sp(context).getString("token", "") ?: ""

    fun setToken(context: Context, value: String) {
        sp(context).edit().putString("token", value.trim()).apply()
    }

    fun wakeWordsText(context: Context): String =
        sp(context).getString("wake_words", DEFAULT_WAKE_WORDS) ?: DEFAULT_WAKE_WORDS

    fun setWakeWordsText(context: Context, value: String) {
        sp(context).edit().putString("wake_words", value).apply()
    }

    /** 쉼표 또는 줄바꿈으로 구분된 호출어 목록 */
    fun wakeWords(context: Context): List<String> =
        wakeWordsText(context).split(",", "\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun sensitivity(context: Context): Float =
        sp(context).getFloat("sensitivity", DEFAULT_SENSITIVITY).coerceIn(0.1f, 0.9f)

    fun setSensitivity(context: Context, value: Float) {
        sp(context).edit().putFloat("sensitivity", value.coerceIn(0.1f, 0.9f)).apply()
    }

    fun cooldown(context: Context): Float =
        sp(context).getFloat("cooldown", DEFAULT_COOLDOWN).coerceIn(1.0f, 5.0f)

    fun setCooldown(context: Context, value: Float) {
        sp(context).edit().putFloat("cooldown", value.coerceIn(1.0f, 5.0f)).apply()
    }

    fun endRegex(context: Context): String {
        val v = sp(context).getString("end_regex", DEFAULT_END_REGEX) ?: DEFAULT_END_REGEX
        return v.ifBlank { DEFAULT_END_REGEX }
    }

    fun setEndRegex(context: Context, value: String) {
        sp(context).edit().putString("end_regex", value.trim()).apply()
    }

    fun ttsRate(context: Context): Float =
        sp(context).getFloat("tts_rate", DEFAULT_TTS_RATE).coerceIn(0.5f, 1.5f)

    fun setTtsRate(context: Context, value: Float) {
        sp(context).edit().putFloat("tts_rate", value.coerceIn(0.5f, 1.5f)).apply()
    }

    fun playEndSound(context: Context): Boolean =
        sp(context).getBoolean("play_end_sound", true)

    fun setPlayEndSound(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("play_end_sound", value).apply()
    }

    fun wakeLock(context: Context): Boolean = sp(context).getBoolean("wake_lock", true)

    fun setWakeLock(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("wake_lock", value).apply()
    }

    fun autoStart(context: Context): Boolean = sp(context).getBoolean("auto_start", true)

    fun setAutoStart(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("auto_start", value).apply()
    }

    /** "mic"(MediaRecorder.AudioSource.MIC, 기본) 또는 "voice"(VOICE_RECOGNITION) */
    fun micSource(context: Context): String {
        val v = sp(context).getString("mic_source", DEFAULT_MIC_SOURCE) ?: DEFAULT_MIC_SOURCE
        return if (v == MIC_SOURCE_VOICE) MIC_SOURCE_VOICE else MIC_SOURCE_MIC
    }

    fun setMicSource(context: Context, value: String) {
        val v = if (value == MIC_SOURCE_VOICE) MIC_SOURCE_VOICE else MIC_SOURCE_MIC
        sp(context).edit().putString("mic_source", v).apply()
    }

    fun micSourceLabel(value: String): String =
        if (value == MIC_SOURCE_VOICE) "음성 인식용(VOICE_RECOGNITION)" else "일반 마이크(MIC)"

    /** Vosk 가 들은 말을 [Vosk] 로그로 표시 (기본 ON) */
    fun voskLog(context: Context): Boolean = sp(context).getBoolean("vosk_log", true)

    fun setVoskLog(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("vosk_log", value).apply()
    }

    /** 호출어 전용 모드 (Vosk Grammar — 검색 범위를 호출어로 제한, 기본 ON · v1.2) */
    fun grammarOnly(context: Context): Boolean = sp(context).getBoolean("grammar_only", true)

    fun setGrammarOnly(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("grammar_only", value).apply()
    }

    /** 배경(TV) 대비 상대 데시벨 게이트 (v1.7 · 기본 ON) — 기준 dB 는 v1.8 dbGateDeltaDb() */
    fun dbGateEnabled(context: Context): Boolean = sp(context).getBoolean("db_gate_enabled", true)

    fun setDbGateEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("db_gate_enabled", value).apply()
    }

    /** v1.8: TV 대비 데시벨 게이트 기준(dB) — 2.0~15.0 범위, 0.5dB 단위로 맞춤 (기본 +6.5dB) */
    fun dbGateDeltaDb(context: Context): Float =
        normalizeDbGateDeltaDb(sp(context).getFloat("db_gate_delta_db", DEFAULT_DB_GATE_MIN_DELTA_DB))

    fun setDbGateDeltaDb(context: Context, value: Float) {
        sp(context).edit().putFloat("db_gate_delta_db", normalizeDbGateDeltaDb(value)).apply()
    }

    private fun normalizeDbGateDeltaDb(value: Float): Float {
        val clamped = value.coerceIn(MIN_DB_GATE_DELTA_DB, MAX_DB_GATE_DELTA_DB)
        return Math.round(clamped / DB_GATE_DELTA_STEP) * DB_GATE_DELTA_STEP
    }

    /** 8095 대화 문맥 유지용 세션 ID (설치 후 한 번 만들어 계속 사용) */
    fun sessionId(context: Context): String {
        val s = sp(context)
        val existing = s.getString("session_id", null)
        if (existing != null && existing.isNotBlank()) return existing
        val id = "jini-" + UUID.randomUUID().toString().substring(0, 13)
        s.edit().putString("session_id", id).apply()
        return id
    }

    fun get(context: Context): AppConfig = AppConfig(
        baseUrl = baseUrl(context),
        token = token(context),
        wakeWords = wakeWords(context),
        sensitivity = sensitivity(context),
        cooldownSec = cooldown(context),
        endRegex = endRegex(context),
        ttsRate = ttsRate(context),
        playEndSound = playEndSound(context),
        wakeLock = wakeLock(context),
        autoStart = autoStart(context),
        micSource = micSource(context),
        voskLog = voskLog(context),
        grammarOnly = grammarOnly(context),
        dbGateEnabled = dbGateEnabled(context),
        dbGateDeltaDb = dbGateDeltaDb(context)
    )
}
