package com.jini.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusBadge: TextView
    private lateinit var statusDetail: TextView
    private lateinit var btnStartStop: Button
    private lateinit var btnTalkNow: Button
    private lateinit var btnSettings: Button
    private lateinit var btnClearLog: Button
    private lateinit var configSummary: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView

    private var pendingAfterPermission: String? = null

    private val stateListener: () -> Unit = { renderState() }
    private val logListener: () -> Unit = { renderLog() }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasMicPermission()) {
            val action = pendingAfterPermission
            pendingAfterPermission = null
            if (action == "talk") startTalkNow() else startServiceNow()
        } else {
            Toast.makeText(this, "마이크 권한을 허용해야 동작해요.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        LogBus.init(this)

        statusBadge = findViewById(R.id.statusBadge)
        statusDetail = findViewById(R.id.statusDetail)
        btnStartStop = findViewById(R.id.btnStartStop)
        btnTalkNow = findViewById(R.id.btnTalkNow)
        btnSettings = findViewById(R.id.btnSettings)
        btnClearLog = findViewById(R.id.btnClearLog)
        configSummary = findViewById(R.id.configSummary)
        logView = findViewById(R.id.logView)
        logScroll = findViewById(R.id.logScroll)

        btnStartStop.setOnClickListener {
            if (AppState.serviceRunning) {
                VoiceService.stop(this)
            } else {
                requestMicThen("start")
            }
        }
        btnTalkNow.setOnClickListener { requestMicThen("talk") }
        btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        btnClearLog.setOnClickListener { LogBus.clear() }

        renderState()
        renderLog()
    }

    override fun onStart() {
        super.onStart()
        AppState.addListener(stateListener)
        LogBus.addListener(logListener)
        renderState()
        renderLog()
    }

    override fun onResume() {
        super.onResume()
        renderState()
    }

    override fun onStop() {
        AppState.removeListener(stateListener)
        LogBus.removeListener(logListener)
        super.onStop()
    }

    // ───────────────────────────── 권한 ─────────────────────────────

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun requestMicThen(action: String) {
        if (hasMicPermission()) {
            if (action == "talk") startTalkNow() else startServiceNow()
            return
        }
        pendingAfterPermission = action
        permissionLauncher.launch(requiredPermissions())
    }

    private fun startServiceNow() {
        try {
            VoiceService.start(this)
        } catch (t: Throwable) {
            LogBus.add("서비스", "시작 실패: " + t.javaClass.simpleName + " " + (t.message ?: ""))
            Toast.makeText(this, "시작하지 못했어요: " + (t.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    private fun startTalkNow() {
        try {
            VoiceService.talkNow(this)
        } catch (t: Throwable) {
            LogBus.add("서비스", "지금 바로 말하기 실패: " + t.javaClass.simpleName + " " + (t.message ?: ""))
            Toast.makeText(this, "시작하지 못했어요: " + (t.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    // ───────────────────────────── 화면 갱신 ─────────────────────────────

    private fun renderState() {
        val p = AppState.phase
        statusBadge.text = p.badge
        statusBadge.backgroundTintList = ColorStateList.valueOf(badgeColor(p))
        statusDetail.text = AppState.statusText
        btnStartStop.text = if (AppState.serviceRunning) "정지" else "시작"
        renderConfigSummary()
    }

    private fun badgeColor(p: VoicePhase): Int = when (p) {
        VoicePhase.STOPPED -> ContextCompat.getColor(this, R.color.badge_idle)
        VoicePhase.IDLE -> ContextCompat.getColor(this, R.color.badge_idle)
        VoicePhase.WAKEWORD -> ContextCompat.getColor(this, R.color.badge_listening)
        VoicePhase.RECOGNIZING -> ContextCompat.getColor(this, R.color.badge_listening)
        VoicePhase.THINKING -> ContextCompat.getColor(this, R.color.badge_answering)
        VoicePhase.SPEAKING -> ContextCompat.getColor(this, R.color.badge_answering)
        VoicePhase.END_SOUND -> ContextCompat.getColor(this, R.color.badge_idle)
        VoicePhase.PAUSED -> ContextCompat.getColor(this, R.color.badge_paused)
        VoicePhase.ERROR -> ContextCompat.getColor(this, R.color.badge_error)
    }

    private fun renderConfigSummary() {
        val cfg = Settings.get(this)
        val model = if (ModelManager.isReady(this)) "준비됨" else "없음 (설정에서 '한국어 모델 받기')"
        val token = if (cfg.token.isBlank()) "없음" else "설정됨"
        val words = if (cfg.wakeWords.isEmpty()) "없음" else cfg.wakeWords.joinToString(", ")
        configSummary.text = "8095: " + cfg.baseUrl +
            "\n토큰: " + token +
            "\n호출어: " + words +
            "\n호출어 모드: " + (if (cfg.grammarOnly) "전용(Grammar)" else "일반(오픈 어휘)") +
            "\n모델: " + model
    }

    private fun renderLog() {
        val lines = LogBus.snapshot()
        logView.text = if (lines.isEmpty()) "로그가 아직 없어요." else lines.joinToString("\n")
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }
}
