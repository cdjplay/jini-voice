package com.jini.voice

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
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
import androidx.core.widget.doAfterTextChanged
import java.io.File
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var etBaseUrl: EditText
    private lateinit var etToken: EditText
    private lateinit var etWakeWords: EditText
    private lateinit var cbGrammarOnly: CheckBox
    private lateinit var tvSensitivity: TextView
    private lateinit var sbSensitivity: SeekBar
    private lateinit var tvCooldown: TextView
    private lateinit var sbCooldown: SeekBar
    private lateinit var tvModelStatus: TextView
    private lateinit var pbModel: ProgressBar
    private lateinit var btnModelDownload: Button
    private lateinit var btnModelPickZip: Button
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
    private lateinit var cbVoskLog: CheckBox
    private lateinit var cbDbGate: CheckBox
    private lateinit var tvDbGateDelta: TextView
    private lateinit var sbDbGateDelta: SeekBar
    private lateinit var btnDone: Button

    private var loading = true
    private var modelBusy = false
    private var configDirty = false
    private var previewPlayer: MediaPlayer? = null

    private val zipPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) installZipFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        LogBus.init(this)

        etBaseUrl = findViewById(R.id.etBaseUrl)
        etToken = findViewById(R.id.etToken)
        etWakeWords = findViewById(R.id.etWakeWords)
        cbGrammarOnly = findViewById(R.id.cbGrammarOnly)
        tvSensitivity = findViewById(R.id.tvSensitivity)
        sbSensitivity = findViewById(R.id.sbSensitivity)
        tvCooldown = findViewById(R.id.tvCooldown)
        sbCooldown = findViewById(R.id.sbCooldown)
        tvModelStatus = findViewById(R.id.tvModelStatus)
        pbModel = findViewById(R.id.pbModel)
        btnModelDownload = findViewById(R.id.btnModelDownload)
        btnModelPickZip = findViewById(R.id.btnModelPickZip)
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
        cbVoskLog = findViewById(R.id.cbVoskLog)
        cbDbGate = findViewById(R.id.cbDbGate)
        tvDbGateDelta = findViewById(R.id.tvDbGateDelta)
        sbDbGateDelta = findViewById(R.id.sbDbGateDelta)
        btnDone = findViewById(R.id.btnDone)

        loadValues()
        bindListeners()
        loading = false
    }

    private fun loadValues() {
        etBaseUrl.setText(Settings.baseUrl(this))
        etToken.setText(Settings.token(this))
        etWakeWords.setText(Settings.wakeWordsText(this))
        cbGrammarOnly.isChecked = Settings.grammarOnly(this)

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
        cbVoskLog.isChecked = Settings.voskLog(this)
        cbDbGate.isChecked = Settings.dbGateEnabled(this)
        // v1.8: TV 대비 데시벨 기준 슬라이더 — 2.0dB ~ 15.0dB, 0.5dB 단위 (max=26, value = 2.0f + progress * 0.5f)
        sbDbGateDelta.max = 26
        sbDbGateDelta.progress = Math.round((Settings.dbGateDeltaDb(this) - 2.0f) / 0.5f).coerceIn(0, 26)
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
        cbGrammarOnly.setOnCheckedChangeListener { _, checked ->
            if (!loading) {
                Settings.setGrammarOnly(this, checked)
                configDirty = true // 닫을 때 VoiceService.reload → 호출어 엔진이 Grammar/일반 모드로 다시 시작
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
        cbVoskLog.setOnCheckedChangeListener { _, checked ->
            if (!loading) Settings.setVoskLog(this, checked)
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
        btnModelPickZip.setOnClickListener { pickZip() }
        btnDone.setOnClickListener { finish() }
    }

    private fun updateSliderLabels() {
        tvSensitivity.text = "민감도: " + String.format(Locale.US, "%.2f", 0.1f + sbSensitivity.progress * 0.01f)
        tvCooldown.text = "쿨다운: " + String.format(Locale.US, "%.1f", 1.0f + sbCooldown.progress * 0.5f) + "초"
        tvTtsRate.text = "TTS 속도: " + String.format(Locale.US, "%.1f", 0.5f + sbTtsRate.progress * 0.1f) + "배"
        // v1.8: 실시간 라벨 — TV 대비 데시벨 기준: +6.5dB
        tvDbGateDelta.text = "TV 대비 데시벨 기준: +" + String.format(Locale.US, "%.1f", 2.0f + sbDbGateDelta.progress * 0.5f) + "dB"
    }

    override fun onResume() {
        super.onResume()
        refreshBatteryStatus()
        if (!modelBusy) refreshModelStatus()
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

    // ───────────────────────────── 모델 ─────────────────────────────

    private fun refreshModelStatus() {
        tvModelStatus.text = if (ModelManager.isReady(this)) {
            "✅ 한국어 모델 준비 완료 (vosk-model-small-ko-0.22)"
        } else {
            "모델이 아직 없어요 — '한국어 모델 받기'를 눌러 주세요 (약 83MB, 1회)"
        }
    }

    private fun confirmDownloadModel() {
        if (modelBusy || ModelManager.isDownloading()) {
            Toast.makeText(this, "이미 다운로드 중이에요 — 끝날 때까지 기다려 주세요.", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("한국어 모델 받기")
            .setMessage(
                "공식 서버(alphacephei.com)에서 약 83MB를 내려받아 압축을 풉니다.\n" +
                    "압축을 풀면 약 250MB의 저장 공간을 사용해요. Wi-Fi에서 받는 걸 권장합니다.\n\n지금 받을까요?"
            )
            .setPositiveButton("받기") { _, _ -> startModelDownload() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun setModelBusy(busy: Boolean) {
        modelBusy = busy
        btnModelDownload.isEnabled = !busy
        btnModelPickZip.isEnabled = !busy
        btnModelDownload.text = if (busy) "다운로드 중… (끝날 때까지 기다려 주세요)" else "한국어 모델 받기 (약 83MB · Wi-Fi 권장)"
    }

    private fun startModelDownload() {
        if (modelBusy || ModelManager.isDownloading()) return
        setModelBusy(true)
        pbModel.isIndeterminate = false
        pbModel.progress = 0
        tvModelStatus.text = "다운로드 준비 중…"
        Thread {
            try {
                ModelManager.downloadAndInstall(applicationContext) { pct, done ->
                    runOnUiThread {
                        if (pct >= 0) pbModel.progress = pct
                        val mb = done / (1024 * 1024)
                        tvModelStatus.text = when {
                            pct >= 100 -> "다운로드 완료 — 압축을 푸는 중… (잠시만요)"
                            pct >= 0 -> "다운로드 " + pct + "% (" + mb + "MB / 83MB)"
                            else -> "다운로드 중… (" + mb + "MB)"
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

    private fun pickZip() {
        if (modelBusy) return
        try {
            zipPicker.launch(arrayOf("*/*"))
        } catch (t: Throwable) {
            Toast.makeText(this, "파일 선택 화면을 열지 못했어요: " + (t.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun installZipFromUri(uri: Uri) {
        if (modelBusy) return
        setModelBusy(true)
        pbModel.isIndeterminate = true
        tvModelStatus.text = "선택한 ZIP 복사 중…"
        Thread {
            val tmp = File(cacheDir, "vosk_upload.zip")
            try {
                val input = contentResolver.openInputStream(uri)
                    ?: throw RuntimeException("선택한 파일을 열 수 없어요")
                input.use { ins ->
                    tmp.outputStream().use { out ->
                        ins.copyTo(out, 64 * 1024)
                    }
                }
                ModelManager.installFromZip(applicationContext, tmp) { step ->
                    runOnUiThread { tvModelStatus.text = step }
                }
                tmp.delete()
                runOnUiThread { onModelInstalled() }
            } catch (t: Throwable) {
                tmp.delete()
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
        tvModelStatus.text = "✅ 한국어 모델 준비 완료 (vosk-model-small-ko-0.22)"
        pbModel.progress = 100
        LogBus.add("모델", "한국어 Vosk 모델 준비 완료")
        Toast.makeText(this, "모델 준비 완료! 이제 호출어로 부를 수 있어요.", Toast.LENGTH_LONG).show()
        if (AppState.serviceRunning) VoiceService.reload(this)
    }

    private fun onModelFailed(message: String) {
        tvModelStatus.text = "❌ 실패: " + message + " — 다시 시도하거나 ZIP 직접 선택을 눌러 주세요"
        LogBus.add("모델", "설치 실패: " + message)
        Toast.makeText(this, "모델 설치 실패: " + message, Toast.LENGTH_LONG).show()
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
                    "설정 → 배터리 → 백그라운드 사용 제한에서 '지니 음성비서'를 예외로 추가해 주세요.",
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
