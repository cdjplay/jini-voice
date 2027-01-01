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
    val sherpaLog: Boolean,
    val dbGateEnabled: Boolean,
    val dbGateDeltaDb: Float,
    val wakeMode: String,
    val overlayEnabled: Boolean,
    val detailedDiagnostics: Boolean,
    // v3.5.5-wake114-eco
    val ecoMode: String,
    val wakeSensitivity: String,
    val autoUrlEnabled: Boolean,
    // v3.5.6-chime
    val wakeChime: String,
    val wakeChimeVolume: Int,
    // v3.6.2-online-stt
    val onlineStt: Boolean,
    // v3.6.3-whisper
    val whisperStt: Boolean,
    // v3.6.15-typing-tts
    val typedTts: Boolean
)

/** SharedPreferences 저장소 — 비밀값(토큰)은 이 폰 앱 내부에만 저장된다. */
object Settings {
    private const val PREF_NAME = "jini_voice_settings"

    const val DEFAULT_BASE_URL = "https://myhome8095.duckdns.org"
    // v3.5.7-simple-gpt: 자동 주소 전환 내부·외부 주소 기본값 (비어 있거나 없으면 이 값으로 고정)
    // v3.5.8-unified-url: 설정 화면은 '서버 주소' 하나로 통합 — 내부·외부 주소만 입력받고 자동 전환은 항상 켜짐
    const val DEFAULT_LAN_URL = AutoUrlPolicy.DEFAULT_INTERNAL_URL
    const val DEFAULT_WAN_URL = AutoUrlPolicy.DEFAULT_EXTERNAL_URL
    const val DEFAULT_WAKE_WORDS = "뚱이 대답, 지니야 나와, 둥이 대답, 지니 나와"
    // v3.5.9-bargein-end: 기본 정규식은 그대로 두되, 기본값일 때는 EndCommandMatcher 가 문장부호·자연스러운 변형·STT 오인식까지 판정한다
    const val DEFAULT_END_REGEX = EndCommandMatcher.DEFAULT_END_REGEX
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

    // v3.1-kws: 호출어 대기 엔진 선택 — 기본은 전용 호출어 모드(KeywordSpotter · 약 8.9MB)
    const val WAKE_MODE_KWS = "kws"
    const val WAKE_MODE_ASR = "asr"
    const val DEFAULT_WAKE_MODE = WAKE_MODE_KWS

    // ── v3.5.5-wake114-eco: 1.14 호출부 설정 ──
    /** 배터리 절약 모드 — auto: 자동(배터리 사용 시 · 기본) / on: 항상 켜기 / off: 끄기 */
    const val ECO_MODE_AUTO = StandbyGate.MODE_AUTO
    const val ECO_MODE_ON = StandbyGate.MODE_ON
    const val ECO_MODE_OFF = StandbyGate.MODE_OFF
    const val DEFAULT_ECO_MODE = ECO_MODE_AUTO

    /** 호출 감도 2단 — soft: 작은 목소리(기본 · 2.4/0.080) / standard: 기존(2.0/0.125) */
    const val WAKE_SENS_SOFT = "soft"
    const val WAKE_SENS_STANDARD = "standard"
    const val DEFAULT_WAKE_SENSITIVITY = WAKE_SENS_SOFT

    /** 자동 주소 전환(내부 LAN ↔ 외부 DuckDNS) — v3.5.8부터 항상 켜짐 (설정 스위치 없음 · 예전에 꺼 둔 값이 있어도 항상 자동) */
    const val DEFAULT_AUTO_URL_ENABLED = AutoUrlPolicy.DEFAULT_AUTO_URL_ENABLED

    // ── v3.6.6-chime-2x: 호출 응답음(시작음) 선택 · 볼륨 ──
    /** 호출 응답음 종류 — ding(1번 띵) / dingdong(2번 딩동 · 기본) / dingdongdeng(3번 딩동뎅) / off(4번 끄기) */
    const val WAKE_CHIME_DING = WakeChime.OPTION_DING
    const val WAKE_CHIME_DINGDONG = WakeChime.OPTION_DINGDONG
    const val WAKE_CHIME_DINGDONGDENG = WakeChime.OPTION_DINGDONGDENG
    const val WAKE_CHIME_OFF = WakeChime.OPTION_OFF
    const val DEFAULT_WAKE_CHIME = WakeChime.DEFAULT_OPTION

    /** 호출 응답음 볼륨 — 20~100, 기본 100 (저장된 80 도 구동 1.08 로 바로 크게 울린다) */
    const val WAKE_CHIME_VOLUME_MIN = WakeChime.VOLUME_MIN
    const val WAKE_CHIME_VOLUME_MAX = WakeChime.VOLUME_MAX
    const val DEFAULT_WAKE_CHIME_VOLUME = WakeChime.DEFAULT_VOLUME

    // ── v3.5.9-bargein-end: 답변 낭독 중 "지니야" 로 말을 끊는 바지인 (기본 켜짐 · 설정 화면 스위치 없음) ──
    const val DEFAULT_BARGE_IN_ENABLED = BargeInPolicy.DEFAULT_ENABLED

    // ── v3.6.2-online-stt: 온라인 음성인식(구글 SpeechRecognizer) — 기본 ON · OFF 면 1.14 오프라인 모델로 명령 캡처 ──
    const val DEFAULT_ONLINE_STT = OnlineSttPolicy.DEFAULT_ONLINE_STT

    // ── v3.6.3-whisper: 고정밀 음성인식(서버 Whisper · 무료 Groq) ──
    // v3.6.24-google-stt-default: 기본을 구글 온라인 STT 로 (Whisper 는 설정에서 켜는 선택 · 실패 시 구글 SpeechRecognizer → 오프라인 1.14)
    const val DEFAULT_WHISPER_STT = WhisperSttClient.DEFAULT_WHISPER_STT

    // ── v3.6.15-typing-tts: 타이핑 답변 음성으로 읽기 — 기본 ON · OFF 면 화면에만 표시 ──
    const val DEFAULT_TYPED_TTS = true

    // ── v3.6.17-url-loc: 현재 위치 같이 보내기 — 기본 OFF (켰을 때만 위치 권한 요청 · /voice 에 client_lat/lon 선택 첨부) ──
    const val DEFAULT_SHARE_LOCATION = false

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
        sp(context).getBoolean("play_end_sound", false)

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

    /**
     * v3.1-kws: 호출어 대기 엔진 모드
     *  - "kws" (기본): 전용 호출어 모드 — KeywordSpotter · kairess/ko-kws-zipformer-tiny · 약 8.9MB
     *  - "asr"       : 자유 받아쓰기 모드 — OnlineRecognizer · streaming-zipformer-korean · 약 132MB (v3.0)
     */
    fun wakeMode(context: Context): String {
        val v = sp(context).getString("wake_mode", DEFAULT_WAKE_MODE) ?: DEFAULT_WAKE_MODE
        return if (v == WAKE_MODE_ASR) WAKE_MODE_ASR else WAKE_MODE_KWS
    }

    fun setWakeMode(context: Context, value: String) {
        val v = if (value == WAKE_MODE_ASR) WAKE_MODE_ASR else WAKE_MODE_KWS
        sp(context).edit().putString("wake_mode", v).apply()
    }

    fun wakeModeLabel(value: String): String =
        if (value == WAKE_MODE_ASR) "자유 받아쓰기 (OnlineRecognizer · 약 132MB)" else "전용 호출어 (KeywordSpotter · 약 8.9MB)"

    /** v3.1-kws: 실시간 자막·음량(RMS/dB) 오버레이 (기본 켜짐 · '다른 앱 위에 표시' 권한이 없으면 표시만 생략) */
    fun overlayEnabled(context: Context): Boolean = sp(context).getBoolean("overlay_enabled", true)

    fun setOverlayEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("overlay_enabled", value).apply()
    }

    /** v3.5.2: 상세 진단 로그 (STT 원문·검색·AI별 응답시간·GPT 상태·G1 사용량·버전 · 기본 ON) */
    fun detailedDiagnostics(context: Context): Boolean = sp(context).getBoolean("detailed_diagnostics", true)

    fun setDetailedDiagnostics(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("detailed_diagnostics", value).apply()
    }

    /** v3.0: Sherpa 가 들은 문장을 [Sherpa] 로그로 표시 (기본 ON — v2.x 의 'Vosk 들은 말 로그' 설정값을 그대로 이어받음) */
    fun sherpaLog(context: Context): Boolean {
        val s = sp(context)
        if (s.contains("sherpa_log")) return s.getBoolean("sherpa_log", true)
        return s.getBoolean("vosk_log", true)
    }

    fun setSherpaLog(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("sherpa_log", value).apply()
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

    /** v3.5.5-wake114-eco: 배터리 절약 모드 설정값 ("auto" · "on" · "off") */
    fun ecoMode(context: Context): String {
        val v = sp(context).getString("eco_mode", DEFAULT_ECO_MODE) ?: DEFAULT_ECO_MODE
        return if (v == ECO_MODE_ON || v == ECO_MODE_OFF) v else ECO_MODE_AUTO
    }

    fun setEcoMode(context: Context, value: String) {
        val v = if (value == ECO_MODE_ON || value == ECO_MODE_OFF) value else ECO_MODE_AUTO
        sp(context).edit().putString("eco_mode", v).apply()
    }

    fun ecoModeLabel(value: String): String = when (value) {
        ECO_MODE_ON -> "항상 켜기"
        ECO_MODE_OFF -> "끄기"
        else -> "자동 (배터리 사용 시)"
    }

    /** 지금 전원 상태에서 절전(eco)이 동작해야 하는가 — 1.14 StandbyGate.eco 와 같은 결과 (on = 항상) */
    fun ecoActive(mode: String, plugged: Boolean): Boolean = StandbyGate.ecoActive(mode, plugged)

    /** v3.5.5-wake114-eco: 호출 감도 2단 ("soft" 작은 목소리 · "standard" 기존) */
    fun wakeSensitivity(context: Context): String {
        val v = sp(context).getString("wake_sensitivity", DEFAULT_WAKE_SENSITIVITY) ?: DEFAULT_WAKE_SENSITIVITY
        return if (v == WAKE_SENS_STANDARD) WAKE_SENS_STANDARD else WAKE_SENS_SOFT
    }

    fun setWakeSensitivity(context: Context, value: String) {
        val v = if (value == WAKE_SENS_STANDARD) WAKE_SENS_STANDARD else WAKE_SENS_SOFT
        sp(context).edit().putString("wake_sensitivity", v).apply()
    }

    /** v3.5.8-unified-url: 자동 주소 전환은 항상 켜짐 (스위치 없음) — 폰 구분 없이 집 Wi-Fi면 내부, 밖이면 외부 주소 */
    fun autoUrlEnabled(context: Context): Boolean = true

    /** v3.5.8-unified-url: 호환용 — 예전 설정값이 남아 있어도 항상 켜짐으로 저장한다 */
    fun setAutoUrlEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("auto_url_enabled", true).apply()
    }

    /** 내부 주소 (집 Wi-Fi 안 LAN 주소 · v3.5.7 기본값 http://192.168.75.130:8095 — 비어 있으면 기본값) */
    fun internalUrl(context: Context): String =
        AutoUrlPolicy.internalUrlOrDefault(sp(context).getString("internal_url", null))

    fun setInternalUrl(context: Context, value: String) {
        sp(context).edit().putString("internal_url", value.trim()).apply()
    }

    /**
     * 외부 주소 (밖 DuckDNS/HTTPS 주소 · v3.5.7 기본값 https://myhome8095.duckdns.org).
     * v3.5.8-unified-url: 외부 주소가 비어 있으면 예전 '8095 주소'(base_url)를 사용자가 바꿔 둔 경우 그 값을 이어받고,
     * 아니면 기본 외부 주소를 쓴다.
     * v3.6.17-url-loc: 저장된 외부 주소가 사설 LAN 주소(예전 버그로 내부 주소가 복사된 상태)면 여기서 바로 기본 외부 주소로 복구한다.
     */
    fun externalUrl(context: Context): String {
        val s = sp(context)
        return AutoUrlPolicy.resolveExternalUrl(s.getString("external_url", null), s.getString("base_url", null))
    }

    fun setExternalUrl(context: Context, value: String) {
        // v3.6.17-url-loc: 사설 LAN 주소는 외부 주소로 저장하지 않는다(기본 외부 주소로 복구)
        val ext = AutoUrlPolicy.resolveExternalUrl(value, null)
        // v3.5.8-unified-url: 예전 '8095 주소'(base_url)도 외부 주소로 맞춘다
        sp(context).edit().putString("external_url", ext).putString("base_url", ext).apply()
    }

    /**
     * v3.5.8-unified-url: 통합 '서버 주소' 저장 — 내부·외부(빈 값은 기본값)를 저장하고
     * 예전 '8095 주소'(base_url)를 외부 주소로 맞춘다(auto_url_enabled 도 항상 true).
     * v3.6.17-url-loc: 외부 칸에 사설 LAN 주소가 들어오면 기본 외부 주소로 복구해 저장한다.
     */
    fun saveUnifiedUrlSettings(context: Context, internalUrl: String, externalUrl: String) {
        val internal = AutoUrlPolicy.internalUrlOrDefault(internalUrl)
        val external = AutoUrlPolicy.resolveExternalUrl(externalUrl, null)
        sp(context).edit()
            .putString("internal_url", internal)
            .putString("external_url", external)
            .putString("base_url", external)
            .putBoolean("auto_url_enabled", true)
            .apply()
    }

    /**
     * v3.5.8-unified-url: 지금 저장된 값 기준으로 기본값 채움 + base_url = external_url 동기화.
     * 업그레이드 때 예전 base_url 사용자 값은 externalUrl(context) 이 이미 이어받은 뒤 저장된다.
     * v3.6.17-url-loc: 저장된 external_url 이 사설 LAN 주소면 externalUrl(context) 이 기본 외부 주소로 복구하므로
     * 여기서 그 복구값이 그대로 저장된다(예전 버그 자동 치유).
     */
    fun syncUnifiedUrl(context: Context) {
        val internal = internalUrl(context)
        val external = externalUrl(context)
        sp(context).edit()
            .putString("internal_url", internal)
            .putString("external_url", external)
            .putString("base_url", external)
            .putBoolean("auto_url_enabled", true)
            .apply()
    }

    /** v3.5.9-bargein-end: 답변 낭독 중 호출어("지니야")로 말을 끊는 바지인 — 기본 켜짐 */
    fun bargeInEnabled(context: Context): Boolean =
        sp(context).getBoolean("barge_in_enabled", DEFAULT_BARGE_IN_ENABLED)

    fun setBargeInEnabled(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("barge_in_enabled", value).apply()
    }

    /**
     * v3.6.6-chime-2x: 호출 응답음 종류 (dingdong 기본 · ding · dingdongdeng · off) — 잘못된 값은 dingdong 으로 정리.
     * 예전 저장값("beep" → "ding" · "tingting" → "dingdong")은 읽을 때 새 키로 1회 이전해 저장한다.
     */
    fun wakeChime(context: Context): String {
        val prefs = sp(context)
        val raw = prefs.getString("wake_chime", DEFAULT_WAKE_CHIME)
        val normalized = WakeChime.normalizeOption(raw)
        if (normalized != raw) prefs.edit().putString("wake_chime", normalized).apply()
        return normalized
    }

    fun setWakeChime(context: Context, value: String) {
        sp(context).edit().putString("wake_chime", WakeChime.normalizeOption(value)).apply()
    }

    /** v3.6.6-chime-2x: 호출 응답음 볼륨 (20~100 · 기본 100) */
    fun wakeChimeVolume(context: Context): Int =
        WakeChime.normalizeVolume(sp(context).getInt("wake_chime_volume", DEFAULT_WAKE_CHIME_VOLUME))

    fun setWakeChimeVolume(context: Context, value: Int) {
        sp(context).edit().putInt("wake_chime_volume", WakeChime.normalizeVolume(value)).apply()
    }

    /** 호출 응답음 이름 (설정 화면 · 로그) — "1번 띵" · "2번 딩동" · "3번 딩동뎅" · "4번 끄기" */
    fun wakeChimeLabel(value: String): String = WakeChime.label(value)

    /**
     * v3.6.2-online-stt: 본문·명령 인식을 온라인 SpeechRecognizer(구글 한국어 STT)로 받을지 — 기본 켜짐(true).
     *  - true  : 호출어("지니야")는 1.14 KWS 로 잡고, 명령은 SpeechRecognizer(온라인)로 받는다.
     *  - false : 1.14 오프라인 모델(약 126MB) QuietCommand·CommandEnd 캡처 (v3.6.1 그대로).
     */
    fun onlineStt(context: Context): Boolean =
        sp(context).getBoolean("online_stt", DEFAULT_ONLINE_STT)

    fun setOnlineStt(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("online_stt", value).apply()
    }

    /**
     * v3.6.3-whisper: 본문·명령 인식을 고정밀 Whisper(서버 /voice/stt · 무료 Groq)로 받을지
     *  - true  : 깨어난 뒤 본문을 16kHz 원음으로 녹음 → Whisper 업로드. 실패하면 구글 SpeechRecognizer 로 대체.
     *  - false : v3.6.2 그대로 — onlineStt 가 켜져 있으면 구글 SpeechRecognizer, 끄면 1.14 오프라인 캡처.
     * v3.6.24-google-stt-default: 기본 꺼짐(false) — 구글 온라인 STT 우선, Whisper 는 설정에서 켜는 선택.
     */
    fun whisperStt(context: Context): Boolean =
        sp(context).getBoolean("whisper_stt", DEFAULT_WHISPER_STT)

    fun setWhisperStt(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("whisper_stt", value).apply()
        // v3.6.22-whisper-cooldown: 설정에서 Whisper 를 다시 켜면(끄기 → 켜기) 429 쿨다운을 지워 바로 다시 시도하게 한다
        // v3.6.23-stt-timeout-cooldown: 시간 초과·연결 실패 연속 카운터도 함께 지운다 (끄기 → 켜기 = 수동 재시도)
        if (value) {
            clearWhisperCooldown(context)
            setWhisperNetFailStreak(context, 0)
        }
    }

    // ── v3.6.24-google-stt-default: 구글 STT 기본 우선 — v3.6.23 덮어설치 기기 1회 마이그레이션 ──
    /** 1회 마이그레이션 완료 플래그 — 한 번 전환한 뒤에는 사용자가 다시 켠 Whisper 를 덮어쓰지 않는다 */
    const val MIGRATION_WHISPER_OFF_FLAG = "whisper_default_off_v3624"

    /**
     * v3.6.24-google-stt-default: 업그레이드(또는 새 설치) 첫 시작 때 딱 한 번만 —
     * v3.6.23 에서 덮어설치해 `whisper_stt=true` 가 저장된 기기도 구글 STT 기본
     * (`whisper_stt=false` · `online_stt=true`)으로 바꾼다.
     * 플래그([MIGRATION_WHISPER_OFF_FLAG])를 같은 저장에 남기므로 이후 시작에서는 다시 실행되지 않고,
     * 사용자가 설정에서 Whisper 를 다시 켜면 그 값이 그대로 유지된다.
     * @return 이번 호출에서 전환을 수행했으면 true, 이미 했으면 false
     */
    fun migrateWhisperDefaultOffOnce(context: Context): Boolean {
        val prefs = sp(context)
        if (prefs.getBoolean(MIGRATION_WHISPER_OFF_FLAG, false)) return false
        prefs.edit()
            .putBoolean("whisper_stt", false)
            .putBoolean("online_stt", true)
            .putBoolean(MIGRATION_WHISPER_OFF_FLAG, true)
            .apply()
        return true
    }

    // ── v3.6.22-whisper-cooldown: Whisper 429(rate_limited) 쿨다운 종료 시각 (벽시계 epoch ms · 없으면 0) ──
    /**
     * Whisper 429 쿨다운이 끝나는 시각(벽시계 ms). 없거나 0이면 쿨다운 아님.
     * 문자열로 저장한다(없음·깨진 값·음수는 0으로 읽는다). 빠른 서비스 재시작에도 다시 429 를 받지 않게 남긴다.
     * 만료·비정상 미래 값(30분 초과) 판정은 [WhisperCooldownPolicy.remainingMs] 가 한다.
     */
    fun whisperCooldownUntil(context: Context): Long =
        (sp(context).getString(WhisperCooldownPolicy.PREF_KEY, "") ?: "").trim().toLongOrNull()?.coerceAtLeast(0L)
            ?: WhisperCooldownPolicy.DEFAULT_UNTIL_MS

    fun setWhisperCooldownUntil(context: Context, untilMs: Long, reason: String = WhisperCooldownPolicy.REASON_RATE_LIMIT) {
        if (untilMs <= 0L) clearWhisperCooldown(context)
        else sp(context).edit()
            .putString(WhisperCooldownPolicy.PREF_KEY, untilMs.toString())
            .putString(WhisperCooldownPolicy.REASON_PREF_KEY, reason)
            .apply()
    }

    fun clearWhisperCooldown(context: Context) {
        sp(context).edit()
            .remove(WhisperCooldownPolicy.PREF_KEY)
            .remove(WhisperCooldownPolicy.REASON_PREF_KEY)
            .apply()
    }

    // ── v3.6.23-stt-timeout-cooldown: 시간 초과·연결 실패 연속 횟수 + 쿨다운 사유 (SharedPreferences 유지) ──
    /**
     * Whisper 시간 초과·연결 실패가 연속으로 몇 번 났는지. 없음·깨진 값·음수 → 0.
     * 쿨다운을 건 뒤에도 [WhisperCooldownPolicy.NETWORK_FAILURE_THRESHOLD] 로 남아, 성공하거나 설정을 OFF→ON 하기 전에는
     * 한 번만 더 실패해도 다시 3분 쿨다운이 걸린다.
     */
    fun whisperNetFailStreak(context: Context): Int =
        (sp(context).getString(WhisperCooldownPolicy.NET_PREF_KEY, "") ?: "").trim().toIntOrNull()?.coerceAtLeast(0) ?: 0

    fun setWhisperNetFailStreak(context: Context, streak: Int) {
        if (streak <= 0) sp(context).edit().remove(WhisperCooldownPolicy.NET_PREF_KEY).apply()
        else sp(context).edit().putString(WhisperCooldownPolicy.NET_PREF_KEY, streak.toString()).apply()
    }

    /** 걸려 있는 쿨다운의 사유 ([WhisperCooldownPolicy.REASON_RATE_LIMIT] · REASON_NETWORK · 없으면 "") */
    fun whisperCooldownReason(context: Context): String =
        (sp(context).getString(WhisperCooldownPolicy.REASON_PREF_KEY, "") ?: "").trim()

    /**
     * v3.6.15-typing-tts: 타이핑 답변을 TTS 로 읽어 줄지 — 기본 켜짐(true).
     *  - true  : 답변을 화면에 표시하고 기존 Speaker 로 낭독한 뒤 busy·media 를 푼다.
     *  - false : 화면에만 표시 (TTS 호출 없음).
     */
    fun typedTts(context: Context): Boolean =
        sp(context).getBoolean("typed_tts", DEFAULT_TYPED_TTS)

    fun setTypedTts(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("typed_tts", value).apply()
    }

    /**
     * v3.6.17-url-loc: 현재 위치 같이 보내기 — 기본 꺼짐(false).
     *  - true  : /voice 요청에 마지막으로 알려진 위치(client_lat·client_lon · 소수 3자리)를 함께 보낸다(권한 있을 때만).
     *  - false : 위치를 보내지 않는다(client_net 만 항상 보냄).
     */
    fun shareLocation(context: Context): Boolean =
        sp(context).getBoolean("share_location", DEFAULT_SHARE_LOCATION)

    fun setShareLocation(context: Context, value: Boolean) {
        sp(context).edit().putBoolean("share_location", value).apply()
    }

    fun get(context: Context): AppConfig = AppConfig(
        baseUrl = AutoUrl.effectiveBaseUrl(context),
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
        sherpaLog = sherpaLog(context),
        dbGateEnabled = dbGateEnabled(context),
        dbGateDeltaDb = dbGateDeltaDb(context),
        wakeMode = wakeMode(context),
        overlayEnabled = overlayEnabled(context),
        detailedDiagnostics = detailedDiagnostics(context),
        ecoMode = ecoMode(context),
        wakeSensitivity = wakeSensitivity(context),
        autoUrlEnabled = autoUrlEnabled(context),
        wakeChime = wakeChime(context),
        wakeChimeVolume = wakeChimeVolume(context),
        onlineStt = onlineStt(context),
        whisperStt = whisperStt(context),
        typedTts = typedTts(context)
    )
}
