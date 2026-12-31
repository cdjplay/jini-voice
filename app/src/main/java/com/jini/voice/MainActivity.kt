package com.jini.voice

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.view.MotionEvent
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
    private lateinit var btnCopyLog: Button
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

    private lateinit var media: MediaPanel

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        media.receive(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        media = MediaPanel(this)
        val typed = findViewById<android.widget.EditText>(R.id.typedQuestion)
        findViewById<Button>(R.id.sendTyped).setOnClickListener {
            val problem = TypedQuestion.send(applicationContext, typed.text.toString())
            if (problem != null) {
                Toast.makeText(this, problem, Toast.LENGTH_SHORT).show()
            } else {
                typed.text.clear()
                typed.clearFocus()
                val keyboard = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                keyboard.hideSoftInputFromWindow(typed.windowToken, 0)
                renderState()
            }
        }
        findViewById<Button>(R.id.btnCapture).setOnClickListener { shareScreen() }
        findViewById<Button>(R.id.btnDoc).setOnClickListener { media.choose(2) }
        findViewById<Button>(R.id.btnPhoto).setOnClickListener { media.choose(0) }
        findViewById<Button>(R.id.btnDetails).setOnClickListener {
            val details=findViewById<View>(R.id.detailsPanel)
            val show = details.visibility != View.VISIBLE
            details.visibility = if (show) View.VISIBLE else View.GONE
            (it as Button).text = if (show) "접기" else "상세"
        }
        findViewById<Button>(R.id.btnMedia).setOnClickListener { media.open() }
        LogBus.init(this)

        statusBadge = findViewById(R.id.statusBadge)
        statusDetail = findViewById(R.id.statusDetail)
        btnStartStop = findViewById(R.id.btnStartStop)
        btnTalkNow = findViewById(R.id.btnTalkNow)
        btnSettings = findViewById(R.id.btnSettings)
        btnCopyLog = findViewById(R.id.btnCopyLog)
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
        findViewById<Button>(R.id.btnSchedule).setOnClickListener { SchedulePanel(this).open() }
        btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        btnClearLog.setOnClickListener {
            LogBus.clear()
            AppState.lastReply = ""
            AppState.answerQuestion = ""
            renderState()
        }
        findViewById<Button>(R.id.answerShare).setOnClickListener {
            val report=AppState.answerQuestion+"\n\n"+AppState.lastReply
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type="text/plain"
                putExtra(Intent.EXTRA_TEXT,report)
            },"지니 답변 공유"))
        }
        findViewById<Button>(R.id.answerClose).setOnClickListener {
            AppState.lastReply=""
            AppState.answerQuestion=""
            renderState()
        }
        btnCopyLog.setOnClickListener { copyLogToClipboard() }

        // v1.8: 로그 ScrollView 위에서 손가락을 움직이는 동안 바깥 ScrollView 가 터치를 가로채지 않게 해
        //       중첩 스크롤 충돌(로그가 안 내려가던 문제)을 막는다.
        logScroll.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }

        renderState()
        renderLog()
        // v3.5.5-wake114-eco: 자동 주소 전환(켜져 있을 때만) — 앱 시작 때 한 번 내부 /health 확인
        AutoUrl.refreshAsync(applicationContext, "앱 시작")
        if (savedInstanceState==null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            media.receive(intent)
        }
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
        val busy = TypedQuestion.busy
        // v3.6.16-typing-priority: 답변을 기다리거나 낭독 중이어도 새 글자 질문을 보내면 이전 것을 중단하고 우선 처리한다
        findViewById<Button>(R.id.sendTyped).apply {
            isEnabled = true
            text = "전송"
        }
        btnTalkNow.isEnabled = !busy
        val panel=findViewById<View>(R.id.answerCard)
        val reply=AppState.lastReply
        panel.visibility=if(reply.isBlank()) View.GONE else View.VISIBLE
        val report=findViewById<TextView>(R.id.answerText)
        if(report.text.toString()!=reply) report.text=reply
        findViewById<TextView>(R.id.answerQuestion).text=AppState.answerQuestion
        val p = AppState.phase
        statusBadge.text = p.badge
        statusBadge.backgroundTintList = ColorStateList.valueOf(badgeColor(p))
        statusDetail.text = AppState.statusText
        btnStartStop.text = if (AppState.serviceRunning) "대기 중지" else "대기 시작"
        renderConfigSummary()
    }

    private fun badgeColor(p: VoicePhase): Int = when (p) {
        VoicePhase.STOPPED -> ContextCompat.getColor(this, R.color.badge_idle)
        VoicePhase.PREPARING, VoicePhase.IDLE -> ContextCompat.getColor(this, R.color.badge_idle)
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
        val kwsMode = cfg.wakeMode == Settings.WAKE_MODE_KWS
        val model = if (kwsMode) {
            if (KwsModelManager.isReady(this)) "준비됨" else "없음 (설정에서 '전용 호출어 모델 다운로드' · 약 8.9MB)"
        } else {
            if (SherpaModelManager.isReady(this)) "준비됨" else "없음 (설정에서 '한국어 모델 다운로드' · 약 132MB)"
        }
        val overlayPerm = try {
            AndroidSettings.canDrawOverlays(this)
        } catch (t: Throwable) {
            false
        }
        val overlay = when {
            !cfg.overlayEnabled -> "꺼짐"
            overlayPerm -> "켜짐"
            else -> "켜짐 (권한 필요 — 설정에서 허용)"
        }
        val token = if (cfg.token.isBlank()) "없음" else "설정됨"
        val words = if (cfg.wakeWords.isEmpty()) "없음" else cfg.wakeWords.joinToString(", ")
        val autoUrl = if (cfg.autoUrlEnabled) "자동 전환 · " + AutoUrl.describe(this) else "꺼짐"
        configSummary.text = "8095: " + cfg.baseUrl +
            "\n자동 주소 전환: " + autoUrl +
            "\n토큰: " + token +
            "\n호출어: " + words +
            "\n호출 방식: " + (if (kwsMode) "전용 호출어 (KeywordSpotter · 약 8.9MB · v3.1-kws)" else "자유 받아쓰기 (OnlineRecognizer · 약 132MB)") +
            "\n엔진: " + (if (kwsMode) "sherpa-onnx KeywordSpotter (ko-kws-zipformer-tiny int8)" else "sherpa-onnx streaming-zipformer-korean (int8)") +
            "\n호출 감도: " + KwsModelConfig.wakeSensitivityLabel(cfg.wakeSensitivity) +
            " · 배터리 절약: " + Settings.ecoModeLabel(cfg.ecoMode) +
            "\n모델: " + model +
            "\n실시간 자막 오버레이: " + overlay
    }

    /** v1.8: 최근 로그 전체(최대 500줄)를 클립보드로 복사 + 줄 수 토스트 */
    private fun copyLogToClipboard() {
        val text = LogBus.getAllText()
        if (text.isEmpty()) {
            Toast.makeText(this, "복사할 로그가 없어요.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("지니 로그", text))
            val count = LogBus.snapshot().size
            Toast.makeText(this, "로그를 복사했어요. (" + count + "줄)", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "로그를 복사하지 못했어요: " + (t.message ?: t.javaClass.simpleName), Toast.LENGTH_LONG).show()
        }
    }

    /** v1.8: 로그 스크롤이 바닥 근처(24dp 이내)인지 — 위로 올려 읽는 중이면 새 로그가 와도 그 자리를 유지한다 */
    private fun isLogNearBottom(): Boolean {
        val child = logScroll.getChildAt(0) ?: return true
        val maxScroll = (child.measuredHeight + logScroll.paddingTop + logScroll.paddingBottom - logScroll.height).coerceAtLeast(0)
        val slack = (LOG_FOLLOW_SLACK_DP * resources.displayMetrics.density).toInt()
        return maxScroll - logScroll.scrollY <= slack
    }

    private fun renderLog() {
        val lines = LogBus.snapshot()
        // v1.8: 텍스트를 바꾸기 전(이전 레이아웃 기준)에 바닥 근처였는지 판단한다
        val followBottom = isLogNearBottom()
        logView.text = if (lines.isEmpty()) "로그가 아직 없어요." else lines.joinToString("\n")
        if (followBottom) {
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    companion object {
        /** 이 거리(dp) 안에 있으면 '바닥 근처'로 보고 새 로그를 따라 내려간다 */
        private const val LOG_FOLLOW_SLACK_DP = 24
    }
}
