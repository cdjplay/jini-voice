package com.jini.voice

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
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

    private lateinit var etBaseUrl: EditText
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

    // R11-HOTFIX6: 8095 GPT 스위치 설정 (스위치 3개 · 상한 3개 · 불러오기/프리셋/저장)
    private lateinit var swGptCollab: SwitchCompat
    private lateinit var swGptFallback: SwitchCompat
    private lateinit var swGptSuggest: SwitchCompat
    private lateinit var etGptDailyLimit: EditText
    private lateinit var etGptHourlyLimit: EditText
    private lateinit var etGptInputMax: EditText
    private lateinit var btnGptLoad: Button
    private lateinit var btnGptPresetSafe: Button
    private lateinit var btnGptPresetOff: Button
    private lateinit var btnGptSave: Button
    private lateinit var tvGptStatus: TextView
    // v3.5.2: 최종 적용값 · 상속 여부 · 환경변수 우선 · OpenAI 상태 · 제한 해제(gpt_limits_bypass)
    private lateinit var tvGptEffective: TextView
    private lateinit var tvGptInherit: TextView
    private lateinit var tvGptEnv: TextView
    private lateinit var tvGptOpenAi: TextView
    private lateinit var swGptBypass: SwitchCompat
    private lateinit var tvGptBypassState: TextView

    // v3.5.5-wake114-eco: 1.14 호출부 설정 (호출 감도 2단 · 배터리 절약 · 자동 주소 전환)
    private lateinit var rgWakeSensitivity: RadioGroup
    private lateinit var rbWakeSensSoft: RadioButton
    private lateinit var rbWakeSensStandard: RadioButton
    private lateinit var rgEcoMode: RadioGroup
    private lateinit var rbEcoAuto: RadioButton
    private lateinit var rbEcoOn: RadioButton
    private lateinit var rbEcoOff: RadioButton
    private lateinit var swAutoUrl: SwitchCompat
    private lateinit var etInternalUrl: EditText
    private lateinit var etExternalUrl: EditText
    private lateinit var tvAutoUrlStatus: TextView

    // v3.5.6-chime: 호출 응답음 (딩동/띵띵/기존 단음/끄기 · 볼륨 20~100 · 미리 듣기)
    private lateinit var rgWakeChime: RadioGroup
    private lateinit var rbChimeDingDong: RadioButton
    private lateinit var rbChimeTingTing: RadioButton
    private lateinit var rbChimeBeep: RadioButton
    private lateinit var rbChimeOff: RadioButton
    private lateinit var tvWakeChimeVolume: TextView
    private lateinit var sbWakeChimeVolume: SeekBar
    private lateinit var btnPreviewWakeChime: Button
    private var gptBusy = false
    private var gptBypassSupported = false
    private var gptCfg: JSONObject? = null
    // v3.5.3-safe-fix: 서버 GET 성공으로 불러온 뒤에만 저장 허용 · 추천 안전 세팅 적용 여부
    private var gptLoaded = false
    private var gptPresetSafeApplied = false
    private var suppressGptDialogs = false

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        LogBus.init(this)

        etBaseUrl = findViewById(R.id.etBaseUrl)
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

        swGptCollab = findViewById(R.id.swGptCollab)
        swGptFallback = findViewById(R.id.swGptFallback)
        swGptSuggest = findViewById(R.id.swGptSuggest)
        etGptDailyLimit = findViewById(R.id.etGptDailyLimit)
        etGptHourlyLimit = findViewById(R.id.etGptHourlyLimit)
        etGptInputMax = findViewById(R.id.etGptInputMax)
        btnGptLoad = findViewById(R.id.btnGptLoad)
        btnGptPresetSafe = findViewById(R.id.btnGptPresetSafe)
        btnGptPresetOff = findViewById(R.id.btnGptPresetOff)
        btnGptSave = findViewById(R.id.btnGptSave)
        tvGptStatus = findViewById(R.id.tvGptStatus)
        tvGptEffective = findViewById(R.id.tvGptEffective)
        tvGptInherit = findViewById(R.id.tvGptInherit)
        tvGptEnv = findViewById(R.id.tvGptEnv)
        tvGptOpenAi = findViewById(R.id.tvGptOpenAi)
        swGptBypass = findViewById(R.id.swGptBypass)
        tvGptBypassState = findViewById(R.id.tvGptBypassState)

        rgWakeSensitivity = findViewById(R.id.rgWakeSensitivity)
        rbWakeSensSoft = findViewById(R.id.rbWakeSensSoft)
        rbWakeSensStandard = findViewById(R.id.rbWakeSensStandard)
        rgEcoMode = findViewById(R.id.rgEcoMode)
        rbEcoAuto = findViewById(R.id.rbEcoAuto)
        rbEcoOn = findViewById(R.id.rbEcoOn)
        rbEcoOff = findViewById(R.id.rbEcoOff)
        swAutoUrl = findViewById(R.id.swAutoUrl)
        etInternalUrl = findViewById(R.id.etInternalUrl)
        etExternalUrl = findViewById(R.id.etExternalUrl)
        tvAutoUrlStatus = findViewById(R.id.tvAutoUrlStatus)

        rgWakeChime = findViewById(R.id.rgWakeChime)
        rbChimeDingDong = findViewById(R.id.rbChimeDingDong)
        rbChimeTingTing = findViewById(R.id.rbChimeTingTing)
        rbChimeBeep = findViewById(R.id.rbChimeBeep)
        rbChimeOff = findViewById(R.id.rbChimeOff)
        tvWakeChimeVolume = findViewById(R.id.tvWakeChimeVolume)
        sbWakeChimeVolume = findViewById(R.id.sbWakeChimeVolume)
        btnPreviewWakeChime = findViewById(R.id.btnPreviewWakeChime)

        loadValues()
        bindListeners()
        loading = false
        // v3.5.2: 화면을 열면 서버의 실제 적용값·상속 여부를 바로 확인한다(읽기 전용 GET)
        if (Settings.token(this).isNotBlank()) loadGptConfigFromServer(auto = true)
    }

    private fun loadValues() {
        etBaseUrl.setText(Settings.baseUrl(this))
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
        swAutoUrl.isChecked = Settings.autoUrlEnabled(this)
        etInternalUrl.setText(Settings.internalUrl(this))
        etExternalUrl.setText(Settings.externalUrl(this))
        updateAutoUrlStatus()
        // v3.5.6-chime: 호출 응답음 · 볼륨 (20~100 → SeekBar 0~80)
        when (Settings.wakeChime(this)) {
            Settings.WAKE_CHIME_TINGTING -> rbChimeTingTing.isChecked = true
            Settings.WAKE_CHIME_BEEP -> rbChimeBeep.isChecked = true
            Settings.WAKE_CHIME_OFF -> rbChimeOff.isChecked = true
            else -> rbChimeDingDong.isChecked = true
        }
        sbWakeChimeVolume.max = Settings.WAKE_CHIME_VOLUME_MAX - Settings.WAKE_CHIME_VOLUME_MIN
        sbWakeChimeVolume.progress = (Settings.wakeChimeVolume(this) - Settings.WAKE_CHIME_VOLUME_MIN)
            .coerceIn(0, sbWakeChimeVolume.max)
        updateSliderLabels()
    }

    private fun bindListeners() {
        etBaseUrl.doAfterTextChanged {
            if (!loading) {
                Settings.setBaseUrl(this, it?.toString().orEmpty())
                configDirty = true
            }
        }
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
                        .setMessage(
                            "실시간 자막·음량(RMS/dB) 오버레이를 띄우려면 '다른 앱 위에 표시' 권한이 필요해요.\n" +
                                "권한이 없어도 앱은 그대로 동작하고 오버레이만 표시되지 않아요.\n\n지금 권한 설정 화면을 열까요?"
                        )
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

        // R11-HOTFIX6: 8095 GPT 스위치 설정 버튼
        btnGptLoad.setOnClickListener { loadGptConfigFromServer() }
        btnGptPresetSafe.setOnClickListener { onGptPresetSafeClicked() }
        btnGptPresetOff.setOnClickListener {
            val p = GptConfigPolicy.OFF_PRESET
            // v3.5.3-safe-fix: 제한 해제를 명시적으로 OFF 로 초기화한다
            gptPresetSafeApplied = false
            applyGptUi(p.collab, p.fallback, p.suggest, p.daily, p.hourly, p.inputMax, p.bypass)
            updateGptBypassStateText()
            tvGptStatus.text = "전부 끄기(무료 전용)를 채웠어요 · 저장하기를 눌러 서버에 적용하세요"
        }
        btnGptSave.setOnClickListener { saveGptConfigToServer() }

        // v3.5.2: GPT 자동 협업 OFF→ON 확인 창 (취소 시 OFF 복귀)
        swGptCollab.setOnCheckedChangeListener { _, checked ->
            if (loading || suppressGptDialogs) return@setOnCheckedChangeListener
            gptPresetSafeApplied = false
            if (checked) {
                AlertDialog.Builder(this)
                    .setTitle("GPT 자동 협업 켜기")
                    .setMessage("자동 협업을 켜면 별도 승인 없이 설정 상한 안에서 유료 GPT가 호출될 수 있어요. 켤까요?")
                    .setPositiveButton("켜기") { _, _ ->
                        tvGptStatus.text = "자동 협업을 켰어요 — '저장하기'를 눌러 서버에 적용하세요"
                    }
                    .setNegativeButton("취소") { _, _ -> revertSwitch(swGptCollab, false) }
                    .setOnCancelListener { revertSwitch(swGptCollab, false) }
                    .show()
            }
        }

        // v3.5.2: GPT 일일/시간당 제한 해제 OFF→ON 확인 창 (취소 시 OFF 복귀, 구버전 서버는 미지원)
        swGptBypass.setOnCheckedChangeListener { _, checked ->
            if (loading || suppressGptDialogs) return@setOnCheckedChangeListener
            if (!gptBypassSupported) {
                revertSwitch(swGptBypass, false)
                tvGptBypassState.text = VoiceDiagnostic.gptBypassStateText(false, false, 0, 0)
                return@setOnCheckedChangeListener
            }
            if (checked) {
                AlertDialog.Builder(this)
                    .setTitle("GPT 제한 해제")
                    .setMessage("일일·시간당 GPT 호출 제한을 해제할까요? 과금이 늘 수 있어요.")
                    .setPositiveButton("해제") { _, _ ->
                        updateGptBypassStateText()
                        tvGptStatus.text = "제한 해제를 켰어요 — '저장하기'를 눌러 서버에 적용하세요"
                    }
                    .setNegativeButton("취소") { _, _ ->
                        revertSwitch(swGptBypass, false)
                        updateGptBypassStateText()
                    }
                    .setOnCancelListener {
                        revertSwitch(swGptBypass, false)
                        updateGptBypassStateText()
                    }
                    .show()
            } else {
                updateGptBypassStateText()
            }
        }
        etGptDailyLimit.doAfterTextChanged { if (!loading) updateGptBypassStateText() }
        etGptHourlyLimit.doAfterTextChanged { if (!loading) updateGptBypassStateText() }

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
        swAutoUrl.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setAutoUrlEnabled(this, checked)
                AutoUrl.reset()
                configDirty = true // 닫을 때 VoiceService.reload → 자동 주소 재확인 시작
                updateAutoUrlStatus()
            }
        }
        etInternalUrl.doAfterTextChanged {
            if (!loading) {
                Settings.setInternalUrl(this, it?.toString().orEmpty())
                AutoUrl.reset()
                configDirty = true
            }
        }
        etExternalUrl.doAfterTextChanged {
            if (!loading) {
                Settings.setExternalUrl(this, it?.toString().orEmpty())
                AutoUrl.reset()
                configDirty = true
            }
        }

        // ── v3.5.6-chime: 호출 응답음 선택 · 볼륨 · 미리 듣기 ──
        rgWakeChime.setOnCheckedChangeListener { _, checkedId ->
            if (!loading) {
                val value = when (checkedId) {
                    R.id.rbChimeTingTing -> Settings.WAKE_CHIME_TINGTING
                    R.id.rbChimeBeep -> Settings.WAKE_CHIME_BEEP
                    R.id.rbChimeOff -> Settings.WAKE_CHIME_OFF
                    else -> Settings.WAKE_CHIME_DINGDONG
                }
                Settings.setWakeChime(this, value)
                configDirty = true // 닫을 때 VoiceService.reload → 다음 호출부터 새 응답음 적용
                updateSliderLabels()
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
    }

    /** v3.5.6-chime: 설정 화면에서 호출 응답음을 바로 들어 본다 (지니야 하지 않아도 됨) */
    private fun previewWakeChime() {
        val option = Settings.wakeChime(this)
        if (option == Settings.WAKE_CHIME_OFF) {
            Toast.makeText(this, "호출 응답음이 '끄기'로 되어 있어요", Toast.LENGTH_SHORT).show()
            return
        }
        val played = runCatching { WakeChimePlayer.play(option, Settings.wakeChimeVolume(this)) }.getOrDefault(false)
        if (!played) {
            Toast.makeText(this, "소리를 낼 수 없어요 — 미디어 볼륨을 확인해 주세요", Toast.LENGTH_SHORT).show()
        }
    }

    /** v3.5.5-wake114-eco: 자동 주소 전환 현재 상태 문구 */
    private fun updateAutoUrlStatus() {
        tvAutoUrlStatus.text = "자동 주소 전환: " + AutoUrl.describe(this)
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
        // v3.5.6-chime: 호출 응답음 볼륨 라벨 (20~100)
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
        "✅ 한국어 모델 준비 완료 (" + SherpaModelManager.MODEL_NAME + " int8 · 약 126MB)"

    private fun refreshModelStatus() {
        tvModelStatus.text = if (SherpaModelManager.isReady(this)) {
            modelReadyLabel()
        } else {
            val have = SherpaModelManager.installedBytes(this)
            if (have > 0L) {
                "모델이 아직 덜 받아졌어요 — 지금까지 " + (have / (1024 * 1024)) +
                    "MB / 약 126MB · '한국어 모델 다운로드'를 누르면 이어서 받아요"
            } else {
                "모델이 아직 없어요 — '한국어 모델 다운로드'를 눌러 주세요 (약 126MB, 1회)"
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
            "\n\n지금까지 " + (have / (1024 * 1024)) + "MB 를 이미 받아 두었어요 — 그곳부터 이어서 받습니다."
        } else {
            ""
        }
        AlertDialog.Builder(this)
            .setTitle("한국어 모델 다운로드")
            .setMessage(
                "Hugging Face 에서 sherpa-onnx 한국어 스트리밍 모델(int8) 파일 4개를 순차 다운로드합니다 (총 약 126MB).\n" +
                    "압축을 풀지 않아 바로 쓸 수 있고, Wi-Fi에서 받는 걸 권장합니다." + resumeNote +
                    "\n\n지금 받을까요?"
            )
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
        Toast.makeText(this, "모델 준비 완료! 이제 호출어로 부를 수 있어요.", Toast.LENGTH_LONG).show()
        if (AppState.serviceRunning) VoiceService.reload(this)
    }

    private fun onModelFailed(message: String) {
        tvModelStatus.text = "❌ 실패: " + message + " — 다시 시도하거나 '모델 파일 직접 선택'을 눌러 주세요"
        LogBus.add("모델", "설치 실패: " + message)
        Toast.makeText(this, "모델 설치 실패: " + message, Toast.LENGTH_LONG).show()
    }

    // ───────────────────────────── v3.1-kws: 전용 호출어 모델 (약 8.9MB) ─────────────────────────────

    private fun kwsModelReadyLabel(): String =
        "✅ 전용 호출어 모델 준비 완료 (" + KwsModelConfig.MODEL_NAME + " int8 · 약 8.9MB)"

    private fun refreshKwsModelStatus() {
        tvKwsModelStatus.text = if (KwsModelManager.isReady(this)) {
            kwsModelReadyLabel()
        } else {
            val have = KwsModelManager.installedBytes(this)
            if (have > 0L) {
                "전용 호출어 모델이 아직 덜 받아졌어요 — 지금까지 " + (have / (1024 * 1024)) +
                    "MB / 약 8.9MB · '전용 호출어 모델 다운로드'를 누르면 이어서 받아요"
            } else {
                "전용 호출어 모델이 아직 없어요 — '전용 호출어 모델 다운로드'를 눌러 주세요 (약 8.9MB, 1회)"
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
            "\n\n지금까지 " + (have / (1024 * 1024)) + "MB 를 이미 받아 두었어요 — 그곳부터 이어서 받습니다."
        } else {
            ""
        }
        AlertDialog.Builder(this)
            .setTitle("전용 호출어 모델 다운로드")
            .setMessage(
                "Hugging Face 에서 kairess/ko-kws-zipformer-tiny(키워드 검출 전용 한국어 모델) int8 파일 4개를 순차 다운로드합니다 (총 약 8.9MB).\n" +
                    "파일마다 크기와 SHA-256 해시를 검증하고, 내장된 bpe.model 로 설정의 호출어 keywords.txt를 자동으로 만들어요.\n" +
                    "자유 받아쓰기 모델(약 132MB)과 폴더가 달라 서로 지워지지 않아요." + resumeNote +
                    "\n\n지금 받을까요?"
            )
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
        Toast.makeText(this, "전용 호출어 모델 준비 완료! 이제 설정의 호출어로 부를 수 있어요.", Toast.LENGTH_LONG).show()
        if (AppState.serviceRunning) VoiceService.reload(this)
    }

    private fun onKwsModelFailed(message: String) {
        tvKwsModelStatus.text = "❌ 실패: " + message + " — 다시 시도하거나 '전용 호출어 모델 파일 직접 선택'을 눌러 주세요"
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
            !enabled -> "실시간 자막 오버레이: 꺼짐"
            perm -> "실시간 자막 오버레이: 켜짐 · '다른 앱 위에 표시' 권한 있음 ✅"
            else -> "실시간 자막 오버레이: 켜짐 · '다른 앱 위에 표시' 권한 없음 — 아래 버튼으로 허용해 주세요 (권한 전까지는 표시되지 않고 앱은 그대로 동작해요)"
        }
        btnOverlayPerm.isEnabled = !perm
        btnOverlayPerm.text = if (perm) "오버레이 권한 허용됨 ✅" else "오버레이 권한 허용 (설정 열기)"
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
                    "설정 → 앱 → 지니 AI → 다른 앱 위에 표시에서 허용해 주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ───────────────────────────── R11-HOTFIX6: 8095 GPT 스위치 설정 ─────────────────────────────

    private fun revertSwitch(sw: SwitchCompat, value: Boolean) {
        val prev = suppressGptDialogs
        suppressGptDialogs = true
        sw.isChecked = value
        suppressGptDialogs = prev
    }

    private fun applyGptUi(
        collab: Boolean,
        fallback: Boolean,
        suggest: Boolean,
        daily: Int,
        hourly: Int,
        inputMax: Int,
        bypass: Boolean? = null
    ) {
        // 서버값·프리셋을 화면에 채울 때는 확인 다이얼로그를 띄우지 않는다
        val prevSuppress = suppressGptDialogs
        suppressGptDialogs = true
        swGptCollab.isChecked = collab
        swGptFallback.isChecked = fallback
        swGptSuggest.isChecked = suggest
        // v3.5.3-safe-fix [P0-1]: 제한 해제는 명시 인자로만 채운다(프리셋은 항상 false, 구버전은 항상 false)
        if (bypass != null) swGptBypass.isChecked = gptBypassSupported && bypass
        etGptDailyLimit.setText(daily.toString())
        etGptHourlyLimit.setText(hourly.toString())
        etGptInputMax.setText(inputMax.toString())
        suppressGptDialogs = prevSuppress
    }

    // v3.5.3-safe-fix [P0-1]: 추천 안전 세팅 — 자동 협업 OFF→ON 이면 반드시 유료 자동 협업 확인을 거치고,
    // 취소하면 기존 값을 그대로 둔다. 확인되면 제한 해제를 강제로 OFF 로 채운다.
    private fun onGptPresetSafeClicked() {
        if (!swGptCollab.isChecked) {
            AlertDialog.Builder(this)
                .setTitle("추천 안전 세팅 · GPT 자동 협업 켜기")
                .setMessage(
                    "추천 안전 세팅은 GPT 자동 협업을 켜요.\n" +
                        "자동 협업을 켜면 별도 승인 없이 설정 상한 안에서 유료 GPT가 호출될 수 있어요.\n\n" +
                        "· 자동 협업: 켜짐\n" +
                        "· 대체 기능 / 보완 제안: 꺼짐\n" +
                        "· 제한 해제: 꺼짐 (추천 세팅은 항상 해제를 끔)\n" +
                        "· 시간당 2회 · 일일 5회 · 입력 1500자\n\n" +
                        "이대로 채울까요? (서버에는 '저장하기'를 눌러야 적용돼요)"
                )
                .setPositiveButton("켜고 채우기") { _, _ -> applyGptSafePreset() }
                .setNegativeButton("취소", null)
                .show()
        } else {
            applyGptSafePreset()
        }
    }

    private fun applyGptSafePreset() {
        val p = GptConfigPolicy.SAFE_PRESET
        gptPresetSafeApplied = true
        applyGptUi(p.collab, p.fallback, p.suggest, p.daily, p.hourly, p.inputMax, p.bypass)
        updateGptBypassStateText()
        tvGptStatus.text = "추천 안전 세팅을 채웠어요(제한 해제 끔) · 저장하기를 눌러 서버에 적용하세요"
    }

    private fun updateGptBypassStateText() {
        val hourly = etGptHourlyLimit.text.toString().trim().toIntOrNull()
            ?: gptCfg?.optInt("gpt_hourly_limit", 2) ?: 2
        val daily = etGptDailyLimit.text.toString().trim().toIntOrNull()
            ?: gptCfg?.optInt("gpt_daily_limit", 5) ?: 5
        tvGptBypassState.text = VoiceDiagnostic.gptBypassStateText(
            swGptBypass.isChecked && gptBypassSupported, gptBypassSupported, hourly, daily
        )
    }

    private fun applyGptServerObject(obj: JSONObject) {
        gptCfg = obj
        gptLoaded = true
        gptPresetSafeApplied = false
        // 구버전 서버에 gpt_limits_bypass 필드가 없으면 OFF · 미지원으로 표시(크래시 금지)
        gptBypassSupported = GptConfigPolicy.bypassSupported(obj)
        val bypass = if (gptBypassSupported) obj.optBoolean(GptConfigPolicy.KEY_BYPASS, false) else false
        val collab = GptConfigPolicy.serverCollabEffective(obj) ?: false
        applyGptUi(
            collab,
            obj.optBoolean(GptConfigPolicy.KEY_FALLBACK, false),
            obj.optBoolean(GptConfigPolicy.KEY_SUGGEST, false),
            obj.optInt(GptConfigPolicy.KEY_DAILY, 5),
            obj.optInt(GptConfigPolicy.KEY_HOURLY, 2),
            obj.optInt(GptConfigPolicy.KEY_INPUT_MAX, 1500),
            bypass
        )
        swGptBypass.isEnabled = !gptBusy && gptBypassSupported
        tvGptEffective.text = VoiceDiagnostic.gptEffectiveSummary(obj)
        tvGptInherit.text = VoiceDiagnostic.gptInheritanceSummary(obj)
        tvGptEnv.text = VoiceDiagnostic.gptEnvSummary(obj)
        updateGptBypassStateText()
    }

    private fun applyAiStatusObject(obj: JSONObject?) {
        tvGptOpenAi.text = VoiceDiagnostic.openAiStatusSummary(obj)
    }

    private fun gptUpdatedSuffix(obj: JSONObject?): String {
        val at = obj?.optString("updated_at", "").orEmpty().trim()
        if (at.isEmpty()) return ""
        return " · " + at.replace("T", " ").take(16)
    }

    private fun gptEffectiveOnOff(obj: JSONObject): String {
        val effective = if (obj.has("gpt_collab_enabled_effective") && !obj.isNull("gpt_collab_enabled_effective"))
            obj.optBoolean("gpt_collab_enabled_effective", false)
        else obj.optBoolean("gpt_collab_enabled", false)
        return VoiceDiagnostic.onOff(effective)
    }

    private fun setGptBusy(busy: Boolean) {
        gptBusy = busy
        btnGptLoad.isEnabled = !busy
        btnGptSave.isEnabled = !busy
        btnGptPresetSafe.isEnabled = !busy
        btnGptPresetOff.isEnabled = !busy
        swGptCollab.isEnabled = !busy
        swGptFallback.isEnabled = !busy
        swGptSuggest.isEnabled = !busy
        swGptBypass.isEnabled = !busy && gptBypassSupported
        etGptDailyLimit.isEnabled = !busy
        etGptHourlyLimit.isEnabled = !busy
        etGptInputMax.isEnabled = !busy
    }

    private fun loadGptConfigFromServer(auto: Boolean = false) {
        if (gptBusy) return
        val baseUrl = AutoUrl.effectiveBaseUrl(this)
        val token = Settings.token(this)
        setGptBusy(true)
        tvGptStatus.text = if (auto) "8095 서버 설정을 확인하는 중…" else "8095에서 GPT 설정을 불러오는 중…"
        Thread {
            val res = JiniClient.fetchGptConfig(baseUrl, token)
            val st = JiniClient.fetchAiStatus(baseUrl, token)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setGptBusy(false)
                applyAiStatusObject(if (st.ok) st.config else null)
                val cfg = res.config
                if (res.ok && cfg != null) {
                    applyGptServerObject(cfg)
                    tvGptStatus.text = "서버에서 불러왔어요" + gptUpdatedSuffix(cfg) +
                        " · 자동 협업 최종값: " + gptEffectiveOnOff(cfg)
                } else {
                    // v3.5.3-safe-fix [P0-1]: 조회 실패 시 이전 화면값으로 저장하지 못하게 막는다
                    gptLoaded = false
                    tvGptStatus.text = "불러오기 실패 — " + res.message + " · 저장하려면 먼저 서버에서 불러와 주세요"
                    if (!auto) Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun saveGptConfigToServer() {
        if (gptBusy) return
        // v3.5.3-safe-fix [P0-1]: 서버 GET 조회가 실패했거나 성공적으로 불러온 적이 없으면 이전 화면값 저장 금지
        val blocked = GptConfigPolicy.saveBlockedMessage(gptLoaded, gptCfg)
        if (blocked != null) {
            tvGptStatus.text = blocked
            Toast.makeText(this, blocked, Toast.LENGTH_LONG).show()
            return
        }
        val server = gptCfg!!
        val daily = etGptDailyLimit.text.toString().trim().toIntOrNull()
        val hourly = etGptHourlyLimit.text.toString().trim().toIntOrNull()
        val inputMax = etGptInputMax.text.toString().trim().toIntOrNull()
        if (daily == null || daily !in 0..100) {
            val m = "하루 상한은 0~100 사이 숫자로 입력해 주세요."
            tvGptStatus.text = m
            Toast.makeText(this, m, Toast.LENGTH_LONG).show()
            return
        }
        if (hourly == null || hourly !in 0..20) {
            val m = "시간당 상한은 0~20 사이 숫자로 입력해 주세요."
            tvGptStatus.text = m
            Toast.makeText(this, m, Toast.LENGTH_LONG).show()
            return
        }
        if (inputMax == null || inputMax !in 200..4000) {
            val m = "입력 제한은 200~4000 사이 숫자로 입력해 주세요."
            tvGptStatus.text = m
            Toast.makeText(this, m, Toast.LENGTH_LONG).show()
            return
        }
        val ui = GptConfigPolicy.UiState(
            collab = swGptCollab.isChecked,
            fallback = swGptFallback.isChecked,
            suggest = swGptSuggest.isChecked,
            daily = daily,
            hourly = hourly,
            inputMax = inputMax,
            bypass = gptBypassSupported && swGptBypass.isChecked
        )
        // v3.5.3-safe-fix [P0-2]: 실제로 바꾼 키만 부분 PATCH — 상속 중 자동 협업은 건드리지 않았으면 생략
        // (구버전 서버는 bypassSupported=false 라 gpt_limits_bypass 를 보내지 않는다)
        val patch = GptConfigPolicy.buildPatch(
            server, ui, gptBypassSupported, explicitCollab = gptPresetSafeApplied && ui.collab
        )
        if (patch.length() == 0) {
            tvGptStatus.text = GptConfigPolicy.NOTHING_CHANGED
            Toast.makeText(this, GptConfigPolicy.NOTHING_CHANGED, Toast.LENGTH_SHORT).show()
            return
        }
        // v3.5.4-safety-guard [P1]: patch 적용 후 예상 최종값 기준 — 상속 상태에서 fallback_to_gpt=false→true 만
        // 바꿔도 서버 상속 정책으로 자동 협업이 ON 되므로 유료 최종 확인 다이얼로그를 반드시 띄운다.
        if (GptConfigPolicy.isPaidSave(server, ui, patch, gptBypassSupported)) {
            // v3.5.3-safe-fix [P0-1]: 유료 설정 상태 저장이면 최종 확인 (취소 시 저장 중단)
            AlertDialog.Builder(this)
                .setTitle("유료 GPT 설정 최종 확인")
                .setMessage(
                    GptConfigPolicy.finalConfirmSummary(server, ui, patch, gptBypassSupported) +
                        "\n\n이 값으로 8095 서버에 저장할까요?"
                )
                .setPositiveButton("저장") { _, _ -> doSaveGptConfig(patch) }
                .setNegativeButton("취소") { _, _ ->
                    tvGptStatus.text = "저장을 취소했어요 — 서버에는 아무것도 적용되지 않았습니다."
                }
                .show()
        } else {
            doSaveGptConfig(patch)
        }
    }

    private fun doSaveGptConfig(patch: JSONObject) {
        if (gptBusy) return
        val baseUrl = AutoUrl.effectiveBaseUrl(this)
        val token = Settings.token(this)
        setGptBusy(true)
        tvGptStatus.text = "8095에 저장하는 중…"
        Thread {
            val res = JiniClient.saveGptConfig(baseUrl, token, patch)
            // v3.5.2: 저장 성공 후 반드시 GET /voice/ai/config 를 다시 호출해 실제 적용값을 확인한다
            val confirm = if (res.ok) JiniClient.fetchGptConfig(baseUrl, token) else null
            val st = JiniClient.fetchAiStatus(baseUrl, token)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setGptBusy(false)
                applyAiStatusObject(if (st.ok) st.config else null)
                val saved = res.config
                if (res.ok && saved != null) {
                    if (confirm != null && confirm.ok && confirm.config != null) {
                        val finalCfg = confirm.config!!
                        applyGptServerObject(finalCfg)
                        // v3.5.3-safe-fix [P0-1]: 요청(patch) · 저장 응답(saved) · 최종 재조회 GET 유효값을 비교.
                        // 환경변수 우선 등으로 실제 적용값이 다르면 "적용 확인됨" 성공 문구 대신 경고를 표시한다.
                        val check = GptConfigPolicy.compareAfterSave(patch, saved, finalCfg)
                        if (check.ok) {
                            val bypassTxt = if (gptBypassSupported)
                                " · 제한 해제: " + VoiceDiagnostic.onOff(finalCfg.optBoolean(GptConfigPolicy.KEY_BYPASS, false))
                            else ""
                            tvGptStatus.text = "저장 완료 — 서버 재조회로 적용 확인됨" + gptUpdatedSuffix(finalCfg) +
                                " · 자동 협업 최종값: " + gptEffectiveOnOff(finalCfg) + bypassTxt
                            Toast.makeText(this, "저장 완료", Toast.LENGTH_SHORT).show()
                        } else {
                            tvGptStatus.text = check.warningText() + gptUpdatedSuffix(finalCfg)
                            Toast.makeText(this, GptConfigPolicy.WARN_MISMATCH, Toast.LENGTH_LONG).show()
                        }
                    } else {
                        // v3.5.4-safety-guard [P1]: 저장은 성공했지만 저장 후 재조회 GET 이 실패하면
                        // 불확실한 상태값으로 다음 저장이 진행되지 않도록 gptLoaded=false 로 내려 재조회 전 추가 저장을 막는다.
                        applyGptServerObject(saved)
                        gptLoaded = false
                        val savedCheck = GptConfigPolicy.compareAfterSave(patch, saved, saved)
                        val why = confirm?.message?.ifBlank { null } ?: "응답 없음"
                        val refetchWarn = GptConfigPolicy.POST_SAVE_REFETCH_FAILED
                        tvGptStatus.text = if (savedCheck.ok)
                            refetchWarn + " (재조회 실패 — " + why + ")"
                        else
                            savedCheck.warningText() + " · " + refetchWarn + " (재조회 실패 — " + why + ")"
                        Toast.makeText(this, refetchWarn, Toast.LENGTH_LONG).show()
                    }
                } else {
                    tvGptStatus.text = "저장 실패 — " + res.message.ifBlank { "서버 응답에 설정 값이 없어요" }
                    Toast.makeText(this, res.message.ifBlank { "저장에 실패했어요" }, Toast.LENGTH_LONG).show()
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
                    "설정 → 배터리 → 백그라운드 사용 제한에서 '지니 AI'를 예외로 추가해 주세요.",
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
            "TTS 설정 화면을 열지 못했어요. 설정에서 '텍스트 음성 변환'을 찾아 주세요.",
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
