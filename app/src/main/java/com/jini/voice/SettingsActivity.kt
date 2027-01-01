package com.jini.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.widget.doAfterTextChanged
import org.json.JSONObject
import java.io.File
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var etToken: EditText
    private lateinit var etWakeWords: EditText
    private lateinit var tvSensitivity: TextView
    private lateinit var sbSensitivity: SeekBar
    private lateinit var tvCooldown: TextView
    private lateinit var sbCooldown: SeekBar
    private lateinit var tvModelStatus: TextView
    private lateinit var pbModel: ProgressBar
    private lateinit var btnModelDownload: Button
    private lateinit var btnModelPickFiles: Button
    private lateinit var etEndRegex: EditText
    private lateinit var tvTtsRate: TextView
    private lateinit var sbTtsRate: SeekBar
    private lateinit var btnTtsSettings: Button
    private lateinit var cbEndSound: CheckBox
    private lateinit var btnPreviewEnd: Button
    private lateinit var tvBatteryStatus: TextView
    private lateinit var btnBattery: Button
    private lateinit var cbWakeLock: CheckBox
    private lateinit var cbAutoStart: CheckBox
    private lateinit var rgMicSource: RadioGroup
    private lateinit var rbMicNormal: RadioButton
    private lateinit var rbMicVoice: RadioButton
    private lateinit var cbSherpaLog: CheckBox
    private lateinit var cbDetailedDiag: CheckBox
    private lateinit var cbDbGate: CheckBox
    private lateinit var tvDbGateDelta: TextView
    private lateinit var sbDbGateDelta: SeekBar
    private lateinit var btnDone: Button

    // v3.1-kws: 호출 방식 (전용 호출어 ↔ 자유 받아쓰기) · 전용 호출어 모델 · 실시간 자막 오버레이
    private lateinit var rgWakeMode: RadioGroup
    private lateinit var rbWakeKws: RadioButton
    private lateinit var rbWakeAsr: RadioButton
    private lateinit var tvKwsModelStatus: TextView
    private lateinit var pbKwsModel: ProgressBar
    private lateinit var btnKwsDownload: Button
    private lateinit var btnKwsPickFiles: Button
    private lateinit var cbOverlay: CheckBox
    private lateinit var tvOverlayPermStatus: TextView
    private lateinit var btnOverlayPerm: Button

    // v3.5.7-simple-gpt: GPT 사용 ON/OFF 한 개 스위치 (8095 서버 · 켜고 끄면 바로 적용)
    private lateinit var swGptUse: SwitchCompat
    private lateinit var tvGptState: TextView
    private lateinit var tvGptStatus: TextView
    private lateinit var btnGptReload: Button

    // v3.5.5-wake114-eco: 1.14 호출부 설정 (호출 감도 2단 · 배터리 절약 · 자동 주소 전환)
    private lateinit var rgWakeSensitivity: RadioGroup
    private lateinit var rbWakeSensSoft: RadioButton
    private lateinit var rbWakeSensStandard: RadioButton
    private lateinit var rgEcoMode: RadioGroup
    private lateinit var rbEcoAuto: RadioButton
    private lateinit var rbEcoOn: RadioButton
    private lateinit var rbEcoOff: RadioButton
    // v3.5.8-unified-url: 자동 주소 전환 스위치 없음(항상 켜짐) — 내부·외부 주소 입력칸 + 현재 사용 상태 줄만 있다
    private lateinit var etInternalUrl: EditText
    private lateinit var etExternalUrl: EditText
    private lateinit var tvAutoUrlStatus: TextView

    // v3.6.6-chime-2x: 호출 응답음 (1번 띵 / 2번 딩동 / 3번 딩동뎅 / 4번 끄기 · 볼륨 20~100 · 미리 듣기)
    private lateinit var rgWakeChime: RadioGroup
    private lateinit var rbChimeDing: RadioButton
    private lateinit var rbChimeDingDong: RadioButton
    private lateinit var rbChimeDingDongDeng: RadioButton
    private lateinit var rbChimeOff: RadioButton
    private lateinit var tvWakeChimeVolume: TextView
    private lateinit var sbWakeChimeVolume: SeekBar
    private lateinit var btnPreviewWakeChime: Button

    // v3.6.2-online-stt: 온라인 음성인식(구글 SpeechRecognizer) 스위치 — Whisper 끌 때·Whisper 실패 시 대체
    private lateinit var swOnlineStt: SwitchCompat
    // v3.6.3-whisper: 고정밀 음성인식(서버 Whisper · 무료 Groq) 스위치 — 기본 켜짐
    private lateinit var swWhisperStt: SwitchCompat
    // v3.6.15-typing-tts: 타이핑 답변 음성으로 읽기 스위치 — 기본 켜짐
    private lateinit var swTypedTts: SwitchCompat
    // v3.6.17-url-loc: 현재 위치 같이 보내기 스위치 — 기본 꺼짐 (켤 때만 위치 권한 요청)
    private lateinit var swShareLocation: SwitchCompat
    private var suppressLocationToggle = false
    private var gptBusy = false
    private var gptBypassSupported = false
    private var gptCfg: JSONObject? = null
    // v3.5.3-safe-fix: 서버 GET 성공으로 불러온 뒤에만 저장 허용 (v3.5.7 그대로 유지)
    private var gptLoaded = false
    private var suppressGptToggle = false

    private var loading = true
    private var modelBusy = false
    private var kwsBusy = false
    private var configDirty = false
    private var previewPlayer: MediaPlayer? = null
    private var lastOverlayPerm: Boolean? = null

    private val modelFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) installFilesFromUris(uris)
    }

    private val kwsFilePicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) installKwsFilesFromUris(uris)
    }

    // v3.6.17-url-loc: '현재 위치 같이 보내기' 를 처음 켤 때만 위치 권한(대략)을 요청한다
    private val locationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        suppressLocationToggle = true
        swShareLocation.isChecked = granted
        suppressLocationToggle = false
        Settings.setShareLocation(this, granted)
        if (!granted) Toast.makeText(this, "위치 권한이 없으면 위치를 보내지 않아요.", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        LogBus.init(this)

        etToken = findViewById(R.id.etToken)
        etWakeWords = findViewById(R.id.etWakeWords)
        tvSensitivity = findViewById(R.id.tvSensitivity)
        sbSensitivity = findViewById(R.id.sbSensitivity)
        tvCooldown = findViewById(R.id.tvCooldown)
        sbCooldown = findViewById(R.id.sbCooldown)
        tvModelStatus = findViewById(R.id.tvModelStatus)
        pbModel = findViewById(R.id.pbModel)
        btnModelDownload = findViewById(R.id.btnModelDownload)
        btnModelPickFiles = findViewById(R.id.btnModelPickFiles)
        etEndRegex = findViewById(R.id.etEndRegex)
        tvTtsRate = findViewById(R.id.tvTtsRate)
        sbTtsRate = findViewById(R.id.sbTtsRate)
        btnTtsSettings = findViewById(R.id.btnTtsSettings)
        cbEndSound = findViewById(R.id.cbEndSound)
        btnPreviewEnd = findViewById(R.id.btnPreviewEnd)
        tvBatteryStatus = findViewById(R.id.tvBatteryStatus)
        btnBattery = findViewById(R.id.btnBattery)
        cbWakeLock = findViewById(R.id.cbWakeLock)
        cbAutoStart = findViewById(R.id.cbAutoStart)
        rgMicSource = findViewById(R.id.rgMicSource)
        rbMicNormal = findViewById(R.id.rbMicNormal)
        rbMicVoice = findViewById(R.id.rbMicVoice)
        cbSherpaLog = findViewById(R.id.cbSherpaLog)
        cbDetailedDiag = findViewById(R.id.cbDetailedDiag)
        cbDbGate = findViewById(R.id.cbDbGate)
        tvDbGateDelta = findViewById(R.id.tvDbGateDelta)
        sbDbGateDelta = findViewById(R.id.sbDbGateDelta)
        btnDone = findViewById(R.id.btnDone)

        rgWakeMode = findViewById(R.id.rgWakeMode)
        rbWakeKws = findViewById(R.id.rbWakeKws)
        rbWakeAsr = findViewById(R.id.rbWakeAsr)
        tvKwsModelStatus = findViewById(R.id.tvKwsModelStatus)
        pbKwsModel = findViewById(R.id.pbKwsModel)
        btnKwsDownload = findViewById(R.id.btnKwsDownload)
        btnKwsPickFiles = findViewById(R.id.btnKwsPickFiles)
        cbOverlay = findViewById(R.id.cbOverlay)
        tvOverlayPermStatus = findViewById(R.id.tvOverlayPermStatus)
        btnOverlayPerm = findViewById(R.id.btnOverlayPerm)

        swGptUse = findViewById(R.id.swGptUse)
        tvGptState = findViewById(R.id.tvGptState)
        tvGptStatus = findViewById(R.id.tvGptStatus)
        btnGptReload = findViewById(R.id.btnGptReload)

        rgWakeSensitivity = findViewById(R.id.rgWakeSensitivity)
        rbWakeSensSoft = findViewById(R.id.rbWakeSensSoft)
        rbWakeSensStandard = findViewById(R.id.rbWakeSensStandard)
        rgEcoMode = findViewById(R.id.rgEcoMode)
        rbEcoAuto = findViewById(R.id.rbEcoAuto)
        rbEcoOn = findViewById(R.id.rbEcoOn)
        rbEcoOff = findViewById(R.id.rbEcoOff)
        etInternalUrl = findViewById(R.id.etInternalUrl)
        etExternalUrl = findViewById(R.id.etExternalUrl)
        tvAutoUrlStatus = findViewById(R.id.tvAutoUrlStatus)

        rgWakeChime = findViewById(R.id.rgWakeChime)
        rbChimeDing = findViewById(R.id.rbChimeDing)
        rbChimeDingDong = findViewById(R.id.rbChimeDingDong)
        rbChimeDingDongDeng = findViewById(R.id.rbChimeDingDongDeng)
        rbChimeOff = findViewById(R.id.rbChimeOff)
        tvWakeChimeVolume = findViewById(R.id.tvWakeChimeVolume)
        sbWakeChimeVolume = findViewById(R.id.sbWakeChimeVolume)
        btnPreviewWakeChime = findViewById(R.id.btnPreviewWakeChime)
        swOnlineStt = findViewById(R.id.swOnlineStt)
        swWhisperStt = findViewById(R.id.swWhisperStt)
        swTypedTts = findViewById(R.id.swTypedTts)
        swShareLocation = findViewById(R.id.swShareLocation)

        loadValues()
        bindListeners()
        loading = false
        // v3.5.7-simple-gpt: 화면을 열면 서버의 GPT 사용 상태를 바로 확인한다(읽기 전용 GET)
        if (Settings.token(this).isNotBlank()) loadGptConfigFromServer(auto = true)
        else showGptLoadFailed("8095 토큰을 입력해 주세요.")
    }

    private fun loadValues() {
        etToken.setText(Settings.token(this))
        etWakeWords.setText(Settings.wakeWordsText(this))

        sbSensitivity.max = 80
        sbSensitivity.progress = Math.round((Settings.sensitivity(this) - 0.1f) * 100f).coerceIn(0, 80)
        sbCooldown.max = 8
        sbCooldown.progress = Math.round((Settings.cooldown(this) - 1.0f) / 0.5f).coerceIn(0, 8)
        etEndRegex.setText(Settings.endRegex(this))
        sbTtsRate.max = 10
        sbTtsRate.progress = Math.round((Settings.ttsRate(this) - 0.5f) / 0.1f).coerceIn(0, 10)

        cbEndSound.isChecked = Settings.playEndSound(this)
        cbWakeLock.isChecked = Settings.wakeLock(this)
        cbAutoStart.isChecked = Settings.autoStart(this)

        // 마이크 입력 방식 (기본: 일반 마이크 MIC)
        val micSource = Settings.micSource(this)
        if (micSource == Settings.MIC_SOURCE_VOICE) rbMicVoice.isChecked = true else rbMicNormal.isChecked = true
        cbSherpaLog.isChecked = Settings.sherpaLog(this)
        cbDetailedDiag.isChecked = Settings.detailedDiagnostics(this)
        cbDbGate.isChecked = Settings.dbGateEnabled(this)

        // v3.1-kws: 호출 방식 · 실시간 자막 오버레이
        if (Settings.wakeMode(this) == Settings.WAKE_MODE_ASR) rbWakeAsr.isChecked = true else rbWakeKws.isChecked = true
        cbOverlay.isChecked = Settings.overlayEnabled(this)
        // v1.8: TV 대비 데시벨 기준 슬라이더 — 2.0dB ~ 15.0dB, 0.5dB 단위 (max=26, value = 2.0f + progress * 0.5f)
        sbDbGateDelta.max = 26
        sbDbGateDelta.progress = Math.round((Settings.dbGateDeltaDb(this) - 2.0f) / 0.5f).coerceIn(0, 26)
        // v3.5.5-wake114-eco: 호출 감도 · 배터리 절약 · 자동 주소 전환
        if (Settings.wakeSensitivity(this) == Settings.WAKE_SENS_STANDARD) rbWakeSensStandard.isChecked = true else rbWakeSensSoft.isChecked = true
        when (Settings.ecoMode(this)) {
            Settings.ECO_MODE_ON -> rbEcoOn.isChecked = true
            Settings.ECO_MODE_OFF -> rbEcoOff.isChecked = true
            else -> rbEcoAuto.isChecked = true
        }
        // v3.5.8-unified-url: 통합 '서버 주소' — 자동 전환은 항상 켜짐(스위치 없음). 예전 base_url 사용자 값은 externalUrl 이 이어받는다
        etInternalUrl.setText(Settings.internalUrl(this))
        etExternalUrl.setText(Settings.externalUrl(this))
        updateAutoUrlStatus()
        // v3.6.6-chime-2x: 호출 응답음 · 볼륨 (20~100 → SeekBar 0~80)
        when (Settings.wakeChime(this)) {
            Settings.WAKE_CHIME_DING -> rbChimeDing.isChecked = true
            Settings.WAKE_CHIME_DINGDONGDENG -> rbChimeDingDongDeng.isChecked = true
            Settings.WAKE_CHIME_OFF -> rbChimeOff.isChecked = true
            else -> rbChimeDingDong.isChecked = true
        }
        sbWakeChimeVolume.max = Settings.WAKE_CHIME_VOLUME_MAX - Settings.WAKE_CHIME_VOLUME_MIN
        sbWakeChimeVolume.progress = (Settings.wakeChimeVolume(this) - Settings.WAKE_CHIME_VOLUME_MIN)
            .coerceIn(0, sbWakeChimeVolume.max)
        // v3.6.2-online-stt: 온라인 음성인식 스위치 (기본 켜짐)
        swOnlineStt.isChecked = Settings.onlineStt(this)
        // v3.6.3-whisper: 고정밀 Whisper 스위치 (기본 켜짐)
        swWhisperStt.isChecked = Settings.whisperStt(this)
        // v3.6.15-typing-tts: 타이핑 답변 음성으로 읽기 (기본 켜짐)
        swTypedTts.isChecked = Settings.typedTts(this)
        // v3.6.17-url-loc: 현재 위치 같이 보내기 (기본 꺼짐 · 권한이 없으면 꺼진 것으로 보인다)
        swShareLocation.isChecked = Settings.shareLocation(this) && ClientLocation.hasPermission(this)
        updateSliderLabels()
    }

    private fun bindListeners() {
        etToken.doAfterTextChanged {
            if (!loading) {
                Settings.setToken(this, it?.toString().orEmpty())
                configDirty = true
            }
        }
        etWakeWords.doAfterTextChanged {
            if (!loading) {
                Settings.setWakeWordsText(this, it?.toString().orEmpty())
                configDirty = true
            }
        }
        etEndRegex.doAfterTextChanged {
            if (!loading) Settings.setEndRegex(this, it?.toString().orEmpty())
        }

        sbSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSliderLabels()
                if (!loading && fromUser) {
                    Settings.setSensitivity(this@SettingsActivity, 0.1f + progress * 0.01f)
                    configDirty = true
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbCooldown.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSliderLabels()
                if (!loading && fromUser) {
                    Settings.setCooldown(this@SettingsActivity, 1.0f + progress * 0.5f)
                    configDirty = true
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        sbTtsRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSliderLabels()
                if (!loading && fromUser) {
                    Settings.setTtsRate(this@SettingsActivity, 0.5f + progress * 0.1f)
                    configDirty = true
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        cbEndSound.setOnCheckedChangeListener { _, checked ->
            if (!loading) Settings.setPlayEndSound(this, checked)
        }
        cbWakeLock.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setWakeLock(this, checked)
                configDirty = true
            }
        }
        cbAutoStart.setOnCheckedChangeListener { _, checked ->
            if (!loading) Settings.setAutoStart(this, checked)
        }

        rgMicSource.setOnCheckedChangeListener { _, checkedId ->
            if (!loading) {
                val value = if (checkedId == R.id.rbMicVoice) Settings.MIC_SOURCE_VOICE else Settings.MIC_SOURCE_MIC
                Settings.setMicSource(this, value)
                configDirty = true // 닫을 때 VoiceService.reload → 호출어 엔진이 새 입력 소스로 다시 시작
            }
        }
        cbSherpaLog.setOnCheckedChangeListener { _, checked ->
            if (!loading) Settings.setSherpaLog(this, checked)
        }
        cbDetailedDiag.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setDetailedDiagnostics(this, checked)
                configDirty = true // 닫을 때 VoiceService.reload → 다음 답변부터 새 토글 적용
            }
        }
        cbDbGate.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setDbGateEnabled(this, checked)
                configDirty = true // 닫을 때 VoiceService.reload → 호출어 엔진이 새 dB 게이트 설정으로 다시 시작
            }
        }

        // v1.8: TV 대비 데시벨 기준 슬라이더 (2.0~15.0dB, 0.5 단위)
        sbDbGateDelta.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSliderLabels()
                if (!loading && fromUser) {
                    Settings.setDbGateDeltaDb(this@SettingsActivity, 2.0f + progress * 0.5f)
                    configDirty = true // 닫을 때 VoiceService.reload → 호출어 엔진이 새 dB 기준으로 다시 시작
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnTtsSettings.setOnClickListener { openTtsSettings() }
        btnBattery.setOnClickListener { openBatteryOptimization() }
        btnPreviewEnd.setOnClickListener { previewEndSound() }
        btnModelDownload.setOnClickListener { confirmDownloadModel() }
        btnModelPickFiles.setOnClickListener { pickModelFiles() }
        btnDone.setOnClickListener { finish() }

        // v3.1-kws: 호출 방식 선택 (전용 호출어 ↔ 자유 받아쓰기)
        rgWakeMode.setOnCheckedChangeListener { _, checkedId ->
            if (!loading) {
                val value = if (checkedId == R.id.rbWakeAsr) Settings.WAKE_MODE_ASR else Settings.WAKE_MODE_KWS
                Settings.setWakeMode(this, value)
                configDirty = true // 닫을 때 VoiceService.reload → 선택한 호출 방식 엔진으로 다시 시작
                updateSliderLabels()
            }
        }

        // v3.1-kws: 실시간 자막 · 음량 오버레이 토글
        cbOverlay.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setOverlayEnabled(this, checked)
                configDirty = true
                if (checked && !hasOverlayPermission()) {
                    AlertDialog.Builder(this)
                        .setTitle("'다른 앱 위에 표시' 권한")
                        .setMessage("화면 위에 자막·음량을 띄우려면 '다른 앱 위에 표시' 권한이 필요해요. 지금 열까요?")
                        .setPositiveButton("권한 설정 열기") { _, _ -> openOverlayPermissionSettings() }
                        .setNegativeButton("나중에", null)
                        .show()
                }
                refreshOverlayPermStatus()
            }
        }
        btnOverlayPerm.setOnClickListener { openOverlayPermissionSettings() }
        btnKwsDownload.setOnClickListener { confirmDownloadKwsModel() }
        btnKwsPickFiles.setOnClickListener { pickKwsFiles() }

        // v3.5.7-simple-gpt: GPT 사용 스위치 하나 — 켜고 끄면 바로 서버에 적용(저장 버튼·확인 창 없음)
        swGptUse.setOnCheckedChangeListener { _, checked ->
            if (loading || suppressGptToggle) return@setOnCheckedChangeListener
            applyGptUse(checked)
        }
        btnGptReload.setOnClickListener { loadGptConfigFromServer() }

        // ── v3.5.5-wake114-eco: 1.14 호출부 설정 ──
        rgWakeSensitivity.setOnCheckedChangeListener { _, checkedId ->
            if (!loading) {
                val value = if (checkedId == R.id.rbWakeSensStandard) Settings.WAKE_SENS_STANDARD else Settings.WAKE_SENS_SOFT
                Settings.setWakeSensitivity(this, value)
                configDirty = true // 닫을 때 VoiceService.reload → 호출어 엔진이 새 감도로 다시 시작
                updateSliderLabels()
            }
        }
        rgEcoMode.setOnCheckedChangeListener { _, checkedId ->
            if (!loading) {
                val value = when (checkedId) {
                    R.id.rbEcoOn -> Settings.ECO_MODE_ON
                    R.id.rbEcoOff -> Settings.ECO_MODE_OFF
                    else -> Settings.ECO_MODE_AUTO
                }
                Settings.setEcoMode(this, value)
                configDirty = true // 닫을 때 VoiceService.reload → 호출어 엔진이 새 절전 설정으로 다시 시작
            }
        }
        // v3.5.8-unified-url: 통합 '서버 주소' 저장 — 내부·외부(빈 값은 기본값) + base_url = external_url 동기화
        etInternalUrl.doAfterTextChanged {
            if (!loading) {
                Settings.saveUnifiedUrlSettings(this, it?.toString().orEmpty(), etExternalUrl.text.toString())
                AutoUrl.reset()
                configDirty = true // 닫을 때 VoiceService.reload → 자동 주소 재확인 시작
                updateAutoUrlStatus()
            }
        }
        etExternalUrl.doAfterTextChanged {
            if (!loading) {
                Settings.saveUnifiedUrlSettings(this, etInternalUrl.text.toString(), it?.toString().orEmpty())
                AutoUrl.reset()
                configDirty = true
                updateAutoUrlStatus()
            }
        }

        // ── v3.6.6-chime-2x · v3.6.7-chime-fix: 호출 응답음 선택 · 볼륨 · 미리 듣기 ──
        rgWakeChime.setOnCheckedChangeListener { _, checkedId ->
            if (!loading) {
                val value = chimeOptionFor(checkedId)
                Settings.setWakeChime(this, value)
                configDirty = true // 닫을 때 VoiceService.reload → 다음 호출부터 새 응답음 적용
                updateSliderLabels()
                // v3.6.7-chime-fix: 라디오를 고르는 즉시 그 소리를 한 번 들려준다 (4번 끄기는 멈춤 · 첫 화면 복원 때는 loading 이라 재생 안 함)
                if (value == Settings.WAKE_CHIME_OFF) WakeChimePlayer.cancel() else playChimePreview(value)
            }
        }
        sbWakeChimeVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSliderLabels()
                if (!loading && fromUser) {
                    Settings.setWakeChimeVolume(this@SettingsActivity, Settings.WAKE_CHIME_VOLUME_MIN + progress)
                    configDirty = true
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        btnPreviewWakeChime.setOnClickListener { previewWakeChime() }

        // v3.6.2-online-stt: 온라인 음성인식 스위치 — 닫을 때 VoiceService.reload → 다음 호출부터 적용
        swOnlineStt.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setOnlineStt(this, checked)
                configDirty = true
            }
        }

        // v3.6.3-whisper: 고정밀 Whisper 스위치 — 닫을 때 VoiceService.reload → 다음 호출부터 적용
        swWhisperStt.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setWhisperStt(this, checked)
                configDirty = true
            }
        }

        // v3.6.15-typing-tts: 타이핑 답변 음성으로 읽기 — 전송할 때마다 Settings 를 새로 읽으므로 바로 적용
        swTypedTts.setOnCheckedChangeListener { _, checked ->
            if (!loading) Settings.setTypedTts(this, checked)
        }

        // v3.6.17-url-loc: 현재 위치 같이 보내기 — 기본 꺼짐 · 켤 때만 위치 권한(대략)을 요청하고, 허용되면 켜짐을 저장
        swShareLocation.setOnCheckedChangeListener { _, checked ->
            if (loading || suppressLocationToggle) return@setOnCheckedChangeListener
            when {
                !checked -> Settings.setShareLocation(this, false)
                ClientLocation.hasPermission(this) -> Settings.setShareLocation(this, true)
                else -> {
                    // 권한이 없으면 스위치를 잠시 되돌리고 권한 창을 띄운다 (허용 결과는 launcher 가 저장)
                    suppressLocationToggle = true
                    swShareLocation.isChecked = false
                    suppressLocationToggle = false
                    locationPermissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
                }
            }
        }
    }

    /** v3.6.7-chime-fix: 라디오 id → 응답음 키 (1번 띵 · 2번 딩동 · 3번 딩동뎅 · 4번 끄기) */
    private fun chimeOptionFor(checkedId: Int): String = when (checkedId) {
        R.id.rbChimeDing -> Settings.WAKE_CHIME_DING
        R.id.rbChimeDingDongDeng -> Settings.WAKE_CHIME_DINGDONGDENG
        R.id.rbChimeOff -> Settings.WAKE_CHIME_OFF
        else -> Settings.WAKE_CHIME_DINGDONG
    }

    /** v3.6.7-chime-fix: 지금 화면에서 실제로 선택된 라디오 버튼의 응답음 (낡은 필드·저장값을 믿지 않는다) */
    private fun currentChimeOption(): String = chimeOptionFor(rgWakeChime.checkedRadioButtonId)

    /** v3.6.7-chime-fix: 지금 볼륨 슬라이더 위치의 볼륨 (20~100) */
    private fun currentChimeVolume(): Int =
        WakeChime.normalizeVolume(Settings.WAKE_CHIME_VOLUME_MIN + sbWakeChimeVolume.progress)

    /**
     * v3.6.6-chime-2x · v3.6.7-chime-fix: 설정 화면에서 호출 응답음을 바로 들어 본다 (지니야 하지 않아도 됨).
     *  - 호출 때와 같은 합성기·같은 재생기(WakeChimePlayer → MediaPlayer WAV)를 쓴다.
     *  - 지금 체크된 라디오 버튼(currentChimeOption)과 지금 슬라이더 볼륨을 그대로 쓴다.
     */
    private fun previewWakeChime() {
        val option = currentChimeOption()
        if (option == Settings.WAKE_CHIME_OFF) {
            WakeChimePlayer.cancel()
            Toast.makeText(this, "호출 응답음이 '4번 끄기'로 되어 있어요", Toast.LENGTH_SHORT).show()
            return
        }
        playChimePreview(option)
    }

    /** v3.6.7-chime-fix: 지금 선택된 응답음을 한 번 재생 — 실패하면 토스트로 알린다 */
    private fun playChimePreview(option: String) {
        if (option == Settings.WAKE_CHIME_OFF) {
            WakeChimePlayer.cancel()
            return
        }
        val volume = currentChimeVolume()
        val requested = runCatching {
            WakeChimePlayer.play(this, option, volume) { err ->
                Toast.makeText(this, "응답음을 재생하지 못했어요 (" + err + ")", Toast.LENGTH_SHORT).show()
            }
        }.getOrDefault(false)
        if (!requested) {
            Toast.makeText(this, "소리를 낼 수 없어요 — 미디어 볼륨을 확인해 주세요", Toast.LENGTH_SHORT).show()
        }
    }

    /** v3.5.8-unified-url: 통합 '서버 주소' 현재 사용 상태 줄 (지금 실제로 쓰는 주소) */
    private fun updateAutoUrlStatus() {
        tvAutoUrlStatus.text = AutoUrl.activeAddressText(this)
    }

    private fun updateSliderLabels() {
        val sens = 0.1f + sbSensitivity.progress * 0.01f
        val wakeSens = if (rbWakeSensStandard.isChecked) Settings.WAKE_SENS_STANDARD else Settings.WAKE_SENS_SOFT
        tvSensitivity.text = "민감도: " + String.format(Locale.US, "%.2f", sens) +
            (if (rbWakeKws.isChecked) {
                if (wakeSens == Settings.WAKE_SENS_STANDARD) "  (전용 호출어 문턱값 " + String.format(Locale.US, "%.3f", KwsModelConfig.thresholdForSensitivity(sens)) + ")"
                else "  (호출 감도: 작은 목소리 · 문턱값 " + String.format(Locale.US, "%.3f", KwsModelConfig.SOFT_THRESHOLD) + " · 가산점 " + String.format(Locale.US, "%.1f", KwsModelConfig.SOFT_KEYWORD_BOOST) + ")"
            } else "")
        tvCooldown.text = "쿨다운: " + String.format(Locale.US, "%.1f", 1.0f + sbCooldown.progress * 0.5f) + "초"
        tvTtsRate.text = "TTS 속도: " + String.format(Locale.US, "%.1f", 0.5f + sbTtsRate.progress * 0.1f) + "배"
        // v1.8: 실시간 라벨 — TV 대비 데시벨 기준: +6.5dB
        tvDbGateDelta.text = "TV 대비 데시벨 기준: +" + String.format(Locale.US, "%.1f", 2.0f + sbDbGateDelta.progress * 0.5f) + "dB"
        // v3.6.6-chime-2x: 호출 응답음 볼륨 라벨 (20~100)
        tvWakeChimeVolume.text = "호출 응답음 볼륨: " + (Settings.WAKE_CHIME_VOLUME_MIN + sbWakeChimeVolume.progress)
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryStatus()
        if (!modelBusy) refreshModelStatus()
        if (!kwsBusy) refreshKwsModelStatus()
        refreshOverlayPermStatus()
        updateAutoUrlStatus()
        val perm = hasOverlayPermission()
        if (lastOverlayPerm == false && perm && Settings.overlayEnabled(this) && AppState.serviceRunning) {
            VoiceService.reload(this) // 권한을 켜고 돌아오면 오버레이를 바로 띄운다
        }
        lastOverlayPerm = perm
    }

    override fun onPause() {
        super.onPause()
        // v3.5.8-unified-url: 내부·외부 주소 기본값 채움 + 예전 '8095 주소'(base_url)를 외부 주소로 동기화
        Settings.syncUnifiedUrl(this)
        if (configDirty) {
            configDirty = false
            if (AppState.serviceRunning) VoiceService.reload(this)
        }
    }

    override fun onDestroy() {
        val p = previewPlayer
        previewPlayer = null
        if (p != null) {
            try {
                p.release()
            } catch (t: Throwable) {
                // 무시
            }
        }
        super.onDestroy()
    }

    // ───────────────────────────── 모델 (v3.0 sherpa-onnx) ─────────────────────────────

    private fun modelReadyLabel(): String =
        "✅ 한국어 모델 준비 완료 (약 126MB)"

    private fun refreshModelStatus() {
        tvModelStatus.text = if (SherpaModelManager.isReady(this)) {
            modelReadyLabel()
        } else {
            val have = SherpaModelManager.installedBytes(this)
            if (have > 0L) {
                "모델 받는 중 (" + (have / (1024 * 1024)) + "MB / 약 126MB) — 누르면 이어서 받아요"
            } else {
                "모델이 아직 없어요 — 아래 다운로드를 눌러 주세요"
            }
        }
        btnModelDownload.text = if (modelBusy) "다운로드 중… (끝날 때까지 기다려 주세요)" else "한국어 모델 다운로드 (약 126MB · Wi-Fi 권장)"
    }

    private fun confirmDownloadModel() {
        if (modelBusy || SherpaModelManager.isDownloading()) {
            Toast.makeText(this, "이미 다운로드 중이에요 — 끝날 때까지 기다려 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        val have = SherpaModelManager.installedBytes(this)
        val resumeNote = if (have > 0L) {
            "\n\n이미 " + (have / (1024 * 1024)) + "MB 받았어요 — 이어서 받아요."
        } else {
            ""
        }
        AlertDialog.Builder(this)
            .setTitle("한국어 모델 다운로드")
            .setMessage("한국어 모델 약 126MB를 받아요 (Wi-Fi 권장)." + resumeNote + "\n\n지금 받을까요?")
            .setPositiveButton("받기") { _, _ -> startModelDownload() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun setModelBusy(busy: Boolean) {
        modelBusy = busy
        btnModelDownload.isEnabled = !busy
        btnModelPickFiles.isEnabled = !busy
        btnModelDownload.text = if (busy) "다운로드 중… (끝날 때까지 기다려 주세요)" else "한국어 모델 다운로드 (약 126MB · Wi-Fi 권장)"
    }

    private fun startModelDownload() {
        if (modelBusy || SherpaModelManager.isDownloading()) return
        setModelBusy(true)
        pbModel.isIndeterminate = false
        pbModel.progress = 0
        tvModelStatus.text = "다운로드 준비 중…"
        Thread {
            try {
                SherpaModelManager.downloadAndInstall(applicationContext) { p ->
                    runOnUiThread {
                        pbModel.progress = p.overallPct
                        val doneMb = p.doneBytes / (1024 * 1024)
                        val totalMb = p.totalBytes / (1024 * 1024)
                        tvModelStatus.text = if (p.skipped) {
                            "이미 받은 파일 건너뜀 (" + p.fileIndex + "/" + p.fileCount + ") · 전체 " + p.overallPct + "%"
                        } else {
                            "다운로드 " + p.fileIndex + "/" + p.fileCount + " · " + p.fileName + " " + p.filePct +
                                "% — 전체 " + p.overallPct + "% (" + doneMb + "MB / " + totalMb + "MB)"
                        }
                    }
                }
                runOnUiThread { onModelInstalled() }
            } catch (t: Throwable) {
                runOnUiThread { onModelFailed(t.message ?: t.javaClass.simpleName) }
            } finally {
                runOnUiThread { setModelBusy(false) }
            }
        }.start()
    }

    private fun pickModelFiles() {
        if (modelBusy) return
        try {
            modelFilePicker.launch(arrayOf("*/*"))
        } catch (t: Throwable) {
            Toast.makeText(this, "파일 선택 화면을 열지 못했어요: " + (t.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun installFilesFromUris(uris: List<Uri>) {
        if (modelBusy) return
        setModelBusy(true)
        pbModel.isIndeterminate = true
        tvModelStatus.text = "선택한 파일 확인 중…"
        Thread {
            try {
                SherpaModelManager.installFromUris(applicationContext, uris) { step ->
                    runOnUiThread { tvModelStatus.text = step }
                }
                runOnUiThread { onModelInstalled() }
            } catch (t: Throwable) {
                runOnUiThread { onModelFailed(t.message ?: t.javaClass.simpleName) }
            } finally {
                runOnUiThread {
                    pbModel.isIndeterminate = false
                    setModelBusy(false)
                }
            }
        }.start()
    }

    private fun onModelInstalled() {
        tvModelStatus.text = modelReadyLabel()
        pbModel.progress = 100
        LogBus.add("모델", "한국어 sherpa-onnx 모델 준비 완료 (" + SherpaModelManager.MODEL_NAME + ")")
        Toast.makeText(this, "모델 준비 완료!", Toast.LENGTH_LONG).show()
        if (AppState.serviceRunning) VoiceService.reload(this)
    }

    private fun onModelFailed(message: String) {
        tvModelStatus.text = "❌ 실패: " + message
        LogBus.add("모델", "설치 실패: " + message)
        Toast.makeText(this, "모델 설치 실패: " + message, Toast.LENGTH_LONG).show()
    }

    // ───────────────────────────── v3.1-kws: 전용 호출어 모델 (약 8.9MB) ─────────────────────────────

    private fun kwsModelReadyLabel(): String =
        "✅ 전용 호출어 모델 준비 완료 (약 8.9MB)"

    private fun refreshKwsModelStatus() {
        tvKwsModelStatus.text = if (KwsModelManager.isReady(this)) {
            kwsModelReadyLabel()
        } else {
            val have = KwsModelManager.installedBytes(this)
            if (have > 0L) {
                "전용 호출어 모델 받는 중 (" + (have / (1024 * 1024)) + "MB / 약 8.9MB)"
            } else {
                "전용 호출어 모델이 아직 없어요 — 아래 다운로드를 눌러 주세요"
            }
        }
        btnKwsDownload.text = if (kwsBusy) "다운로드 중… (끝날 때까지 기다려 주세요)" else "전용 호출어 모델 다운로드 (약 8.9MB · Wi-Fi 권장)"
    }

    private fun confirmDownloadKwsModel() {
        if (kwsBusy || KwsModelManager.isDownloading()) {
            Toast.makeText(this, "이미 다운로드 중이에요 — 끝날 때까지 기다려 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        val have = KwsModelManager.installedBytes(this)
        val resumeNote = if (have > 0L) {
            "\n\n이미 " + (have / (1024 * 1024)) + "MB 받았어요 — 이어서 받아요."
        } else {
            ""
        }
        AlertDialog.Builder(this)
            .setTitle("전용 호출어 모델 다운로드")
            .setMessage("전용 호출어 모델 약 8.9MB를 받아요 (Wi-Fi 권장)." + resumeNote + "\n\n지금 받을까요?")
            .setPositiveButton("받기") { _, _ -> startKwsDownload() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun setKwsBusy(busy: Boolean) {
        kwsBusy = busy
        btnKwsDownload.isEnabled = !busy
        btnKwsPickFiles.isEnabled = !busy
        btnKwsDownload.text = if (busy) "다운로드 중… (끝날 때까지 기다려 주세요)" else "전용 호출어 모델 다운로드 (약 8.9MB · Wi-Fi 권장)"
    }

    private fun startKwsDownload() {
        if (kwsBusy || KwsModelManager.isDownloading()) return
        setKwsBusy(true)
        pbKwsModel.isIndeterminate = false
        pbKwsModel.progress = 0
        tvKwsModelStatus.text = "다운로드 준비 중…"
        Thread {
            try {
                KwsModelManager.downloadAndInstall(applicationContext) { p ->
                    runOnUiThread {
                        pbKwsModel.progress = p.overallPct
                        val doneKb = p.doneBytes / 1024
                        val totalKb = p.totalBytes / 1024
                        tvKwsModelStatus.text = if (p.skipped) {
                            "이미 받은 파일 건너뜀 (" + p.fileIndex + "/" + p.fileCount + ") · 전체 " + p.overallPct + "%"
                        } else {
                            "다운로드 " + p.fileIndex + "/" + p.fileCount + " · " + p.fileName + " " + p.filePct +
                                "% — 전체 " + p.overallPct + "% (" + doneKb + "KB / " + totalKb + "KB)"
                        }
                    }
                }
                runOnUiThread { onKwsModelInstalled() }
            } catch (t: Throwable) {
                runOnUiThread { onKwsModelFailed(t.message ?: t.javaClass.simpleName) }
            } finally {
                runOnUiThread { setKwsBusy(false) }
            }
        }.start()
    }

    private fun pickKwsFiles() {
        if (kwsBusy) return
        try {
            kwsFilePicker.launch(arrayOf("*/*"))
        } catch (t: Throwable) {
            Toast.makeText(this, "파일 선택 화면을 열지 못했어요: " + (t.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun installKwsFilesFromUris(uris: List<Uri>) {
        if (kwsBusy) return
        setKwsBusy(true)
        pbKwsModel.isIndeterminate = true
        tvKwsModelStatus.text = "선택한 파일 확인 중…"
        Thread {
            try {
                KwsModelManager.installFromUris(applicationContext, uris) { step ->
                    runOnUiThread { tvKwsModelStatus.text = step }
                }
                runOnUiThread { onKwsModelInstalled() }
            } catch (t: Throwable) {
                runOnUiThread { onKwsModelFailed(t.message ?: t.javaClass.simpleName) }
            } finally {
                runOnUiThread {
                    pbKwsModel.isIndeterminate = false
                    setKwsBusy(false)
                }
            }
        }.start()
    }

    private fun onKwsModelInstalled() {
        tvKwsModelStatus.text = kwsModelReadyLabel()
        pbKwsModel.progress = 100
        LogBus.add("모델", "전용 호출어 모델 준비 완료 (" + KwsModelConfig.MODEL_NAME + " · 약 8.9MB)")
        Toast.makeText(this, "전용 호출어 모델 준비 완료!", Toast.LENGTH_LONG).show()
        if (AppState.serviceRunning) VoiceService.reload(this)
    }

    private fun onKwsModelFailed(message: String) {
        tvKwsModelStatus.text = "❌ 실패: " + message
        LogBus.add("모델", "전용 호출어 모델 설치 실패: " + message)
        Toast.makeText(this, "전용 호출어 모델 설치 실패: " + message, Toast.LENGTH_LONG).show()
    }

    // ───────────────────────────── v3.1-kws: 실시간 자막 오버레이 권한 ─────────────────────────────

    private fun hasOverlayPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            AndroidSettings.canDrawOverlays(this)
        } catch (t: Throwable) {
            false
        }
    }

    private fun refreshOverlayPermStatus() {
        val enabled = Settings.overlayEnabled(this)
        val perm = hasOverlayPermission()
        tvOverlayPermStatus.text = when {
            !enabled -> "자막 오버레이: 꺼짐"
            perm -> "자막 오버레이: 켜짐 ✅"
            else -> "자막 오버레이: 권한 필요 — 아래 버튼을 눌러 주세요"
        }
        btnOverlayPerm.isEnabled = !perm
        btnOverlayPerm.text = if (perm) "오버레이 권한 허용됨 ✅" else "오버레이 권한 허용"
    }

    private fun openOverlayPermissionSettings() {
        if (hasOverlayPermission()) {
            Toast.makeText(this, "이미 '다른 앱 위에 표시' 권한이 있어요.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(
                Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName))
            )
        } catch (t: Throwable) {
            try {
                startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (t2: Throwable) {
                Toast.makeText(
                    this,
                    "설정에서 '다른 앱 위에 표시'를 허용해 주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ───────────────────────────── v3.5.7-simple-gpt: GPT 사용 ON/OFF 한 개 스위치 (8095 서버) ─────────────────────────────

    /** 화면 스위치를 다이얼로그·저장 이벤트 없이 서버 상태로 맞춘다 */
    private fun setGptSwitch(on: Boolean) {
        val prev = suppressGptToggle
        suppressGptToggle = true
        swGptUse.isChecked = on
        suppressGptToggle = prev
    }

    /** 서버 설정을 확인하지 못했을 때 — 스위치를 잠그고 '다시 불러오기'를 보여 준다 */
    private fun showGptLoadFailed(message: String) {
        gptLoaded = false
        val on = GptConfigPolicy.simpleUseOn(gptCfg)
        setGptSwitch(on)
        swGptUse.isEnabled = false
        btnGptReload.visibility = View.VISIBLE
        btnGptReload.isEnabled = !gptBusy
        tvGptState.text = GptConfigPolicy.simpleStateText(on)
        tvGptStatus.text = message
    }

    /** GET /voice/ai/config 성공 응답을 화면에 반영 — 자동 협업(유효값) 또는 대체 기능이 true 면 ON */
    private fun applyGptServerObject(obj: JSONObject) {
        gptCfg = obj
        gptLoaded = true
        // 구버전 서버에 gpt_limits_bypass 필드가 없으면 그 키는 보내지 않는다(크래시·unknown_field 금지)
        gptBypassSupported = GptConfigPolicy.bypassSupported(obj)
        val on = GptConfigPolicy.simpleUseOn(obj)
        setGptSwitch(on)
        swGptUse.isEnabled = !gptBusy
        btnGptReload.visibility = View.GONE
        tvGptState.text = GptConfigPolicy.simpleStateText(on)
    }

    private fun loadGptConfigFromServer(auto: Boolean = false) {
        if (gptBusy) return
        val baseUrl = AutoUrl.effectiveBaseUrl(this)
        val token = Settings.token(this)
        if (token.isBlank()) {
            showGptLoadFailed("8095 토큰을 입력해 주세요.")
            return
        }
        gptBusy = true
        swGptUse.isEnabled = false
        btnGptReload.isEnabled = false
        if (!gptLoaded) tvGptState.text = "GPT: 확인 중…"
        tvGptStatus.text = if (auto) "서버 설정을 확인하는 중…" else "서버에서 다시 확인하는 중…"
        Thread {
            val res = JiniClient.fetchGptConfig(baseUrl, token)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                gptBusy = false
                val cfg = res.config
                if (res.ok && cfg != null) {
                    applyGptServerObject(cfg)
                    tvGptStatus.text = ""
                } else {
                    showGptLoadFailed("확인 실패 — " + res.message)
                    if (!auto) Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** 스위치를 켜거나 끄면 곧바로 PATCH — ON: 협업+대체 켜짐 / OFF: 협업+대체 꺼짐 (보완 제안·제한 해제는 항상 false) */
    private fun applyGptUse(useGpt: Boolean) {
        if (gptBusy) return
        // v3.5.3-safe-fix [P0-1]: 서버 GET 성공으로 불러오기 전에는 이전 화면값으로 저장하지 않는다
        val blocked = GptConfigPolicy.saveBlockedMessage(gptLoaded, gptCfg)
        if (blocked != null) {
            setGptSwitch(GptConfigPolicy.simpleUseOn(gptCfg))
            tvGptStatus.text = "먼저 다시 불러오기를 눌러 주세요."
            return
        }
        val patch = GptConfigPolicy.simplePatch(useGpt, gptBypassSupported)
        doSaveGptUse(patch, useGpt)
    }

    private fun doSaveGptUse(patch: JSONObject, useGpt: Boolean) {
        if (gptBusy) return
        val baseUrl = AutoUrl.effectiveBaseUrl(this)
        val token = Settings.token(this)
        gptBusy = true
        swGptUse.isEnabled = false
        btnGptReload.isEnabled = false
        tvGptStatus.text = if (useGpt) "GPT 켜는 중…" else "GPT 끄는 중…"
        Thread {
            val res = JiniClient.saveGptConfig(baseUrl, token, patch)
            // 저장 성공 후 반드시 GET /voice/ai/config 를 다시 호출해 실제 적용값을 확인한다
            val confirm = if (res.ok) JiniClient.fetchGptConfig(baseUrl, token) else null
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                gptBusy = false
                val saved = res.config
                if (res.ok && saved != null) {
                    if (confirm != null && confirm.ok && confirm.config != null) {
                        val finalCfg = confirm.config!!
                        applyGptServerObject(finalCfg)
                        // 요청(patch) · 저장 응답(saved) · 재조회 GET 유효값을 비교 — 환경변수 우선 등으로 다르면 경고
                        val check = GptConfigPolicy.compareAfterSave(patch, saved, finalCfg)
                        if (check.ok) {
                            tvGptStatus.text = "적용 완료"
                        } else {
                            tvGptStatus.text = check.warningText()
                        }
                    } else {
                        // v3.5.4-safety-guard [P1]: 저장 후 재조회 실패 → 불확실한 상태로 추가 저장하지 않도록 잠그고 재확인 유도
                        applyGptServerObject(saved)
                        gptLoaded = false
                        swGptUse.isEnabled = false
                        btnGptReload.visibility = View.VISIBLE
                        btnGptReload.isEnabled = true
                        tvGptStatus.text = "적용 후 재확인이 안 돼요 — 다시 불러와 주세요"
                    }
                } else {
                    // 실패 — 서버에서 마지막으로 확인한 상태로 스위치를 되돌린다
                    val on = GptConfigPolicy.simpleUseOn(gptCfg)
                    setGptSwitch(on)
                    swGptUse.isEnabled = gptLoaded
                    btnGptReload.isEnabled = true
                    tvGptState.text = GptConfigPolicy.simpleStateText(on)
                    tvGptStatus.text = "실패 — " + res.message.ifBlank { "서버 응답이 없어요" }
                    Toast.makeText(this, "GPT 설정 저장에 실패했어요", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    // ───────────────────────────── 기타 설정 화면 열기 ─────────────────────────────

    private fun refreshBatteryStatus() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val ignored = pm.isIgnoringBatteryOptimizations(packageName)
            tvBatteryStatus.text = if (ignored) {
                "배터리 제한 없음: 켜짐 ✅"
            } else {
                "배터리 제한 없음: 아직 설정 안 됨 — 아래 버튼을 눌러 주세요"
            }
        } catch (t: Throwable) {
            tvBatteryStatus.text = "배터리 상태를 확인하지 못했어요"
        }
    }

    private fun openBatteryOptimization() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "이미 배터리 제한 없음으로 설정돼 있어요.", Toast.LENGTH_SHORT).show()
                return
            }
        } catch (t: Throwable) {
            // 무시하고 설정 화면으로 진행
        }
        try {
            startActivity(
                Intent(
                    AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + packageName)
                )
            )
        } catch (t: Throwable) {
            try {
                startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (t2: Throwable) {
                Toast.makeText(
                    this,
                    "설정 → 배터리에서 '제한 없음'을 골라 주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openTtsSettings() {
        val tries = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(AndroidSettings.ACTION_SETTINGS)
        )
        for (intent in tries) {
            try {
                startActivity(intent)
                return
            } catch (t: Throwable) {
                // 다음 후보 시도
            }
        }
        Toast.makeText(
            this,
            "설정에서 '텍스트 음성 변환'을 찾아 주세요.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun previewEndSound() {
        val p = previewPlayer
        previewPlayer = null
        if (p != null) {
            try {
                p.release()
            } catch (t: Throwable) {
                // 무시
            }
        }
        val mp: MediaPlayer? = try {
            MediaPlayer.create(this, R.raw.lamp_end)
        } catch (t: Throwable) {
            null
        }
        if (mp == null) {
            Toast.makeText(this, "종료음을 재생하지 못했어요.", Toast.LENGTH_SHORT).show()
            return
        }
        previewPlayer = mp
        mp.setOnCompletionListener {
            try {
                mp.release()
            } catch (t: Throwable) {
                // 무시
            }
            if (previewPlayer === mp) previewPlayer = null
        }
        try {
            mp.start()
        } catch (t: Throwable) {
            Toast.makeText(this, "종료음을 재생하지 못했어요.", Toast.LENGTH_SHORT).show()
        }
    }
}
