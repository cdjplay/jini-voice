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
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject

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

    // v3.6.18-empty-stop: 메인 화면 상단 'GPT 사용' ON/OFF 스위치 — 설정 화면과 같은 8095 /voice/ai/config 를 그대로 쓴다
    private lateinit var swGptMain: SwitchCompat
    private lateinit var tvGptMainState: TextView
    private lateinit var tvGptMainStatus: TextView
    private lateinit var btnGptMainReload: Button
    private var gptBusy = false
    private var gptBypassSupported = false
    private var gptCfg: JSONObject? = null
    private var gptLoaded = false
    private var suppressGptMainToggle = false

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

        // v3.6.18-empty-stop: 메인 상단 GPT 사용 스위치 (설정 화면과 동일한 서버 API·상태 처리)
        swGptMain = findViewById(R.id.swGptMain)
        tvGptMainState = findViewById(R.id.tvGptMainState)
        tvGptMainStatus = findViewById(R.id.tvGptMainStatus)
        btnGptMainReload = findViewById(R.id.btnGptMainReload)
        swGptMain.setOnCheckedChangeListener { _, checked ->
            if (suppressGptMainToggle) return@setOnCheckedChangeListener
            applyGptUse(checked)
        }
        btnGptMainReload.setOnClickListener { loadGptConfigFromServer(auto = false) }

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
        // v3.6.18-empty-stop: 화면을 열 때마다 서버의 GPT 사용 상태를 확인 (설정 화면에서 바꿨으면 여기에도 반영)
        loadGptConfigFromServer(auto = true)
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
            text = "전송(대기)"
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

    // ───────────────────────────── v3.6.18-empty-stop: 메인 상단 GPT 사용 ON/OFF 스위치 (8095 서버) ─────────────────────────────
    // 설정 화면(SettingsActivity)의 GPT 사용 스위치와 같은 JiniClient.fetchGptConfig / saveGptConfig 와
    // GptConfigPolicy.simpleUseOn · simplePatch · compareAfterSave · saveBlockedMessage 를 그대로 쓴다.

    /** 화면 스위치를 서버 상태로 맞춘다 (리스너 재진입 없이) */
    private fun setGptSwitch(on: Boolean) {
        val prev = suppressGptMainToggle
        suppressGptMainToggle = true
        swGptMain.isChecked = on
        suppressGptMainToggle = prev
    }

    /** 서버 설정을 확인하지 못했을 때 — 스위치를 잠그고 '다시 불러오기'를 보여 준다 */
    private fun showGptLoadFailed(message: String) {
        gptLoaded = false
        val on = GptConfigPolicy.simpleUseOn(gptCfg)
        setGptSwitch(on)
        swGptMain.isEnabled = false
        btnGptMainReload.visibility = View.VISIBLE
        btnGptMainReload.isEnabled = !gptBusy
        tvGptMainState.text = GptConfigPolicy.simpleStateText(on)
        tvGptMainStatus.text = message
    }

    /** GET /voice/ai/config 성공 응답을 화면에 반영 */
    private fun applyGptServerObject(obj: JSONObject) {
        gptCfg = obj
        gptLoaded = true
        gptBypassSupported = GptConfigPolicy.bypassSupported(obj)
        val on = GptConfigPolicy.simpleUseOn(obj)
        setGptSwitch(on)
        swGptMain.isEnabled = !gptBusy
        btnGptMainReload.visibility = View.GONE
        tvGptMainState.text = GptConfigPolicy.simpleStateText(on)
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
        swGptMain.isEnabled = false
        btnGptMainReload.isEnabled = false
        if (!gptLoaded) tvGptMainState.text = "GPT: 확인 중…"
        tvGptMainStatus.text = if (auto) "서버 설정을 확인하는 중…" else "서버에서 다시 확인하는 중…"
        Thread {
            val res = JiniClient.fetchGptConfig(baseUrl, token)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                gptBusy = false
                val cfg = res.config
                if (res.ok && cfg != null) {
                    applyGptServerObject(cfg)
                    tvGptMainStatus.text = ""
                } else {
                    showGptLoadFailed("확인 실패 — " + res.message)
                    if (!auto) Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** 스위치를 켜거나 끄면 곧바로 서버에 저장 — ON: 협업+대체 켜짐 / OFF: 협업+대체 꺼짐 */
    private fun applyGptUse(useGpt: Boolean) {
        if (gptBusy) return
        if (GptConfigPolicy.saveBlockedMessage(gptLoaded, gptCfg) != null) {
            setGptSwitch(GptConfigPolicy.simpleUseOn(gptCfg))
            tvGptMainStatus.text = "먼저 다시 불러오기를 눌러 주세요."
            return
        }
        doSaveGptUse(GptConfigPolicy.simplePatch(useGpt, gptBypassSupported), useGpt)
    }

    private fun doSaveGptUse(patch: JSONObject, useGpt: Boolean) {
        if (gptBusy) return
        val baseUrl = AutoUrl.effectiveBaseUrl(this)
        val token = Settings.token(this)
        gptBusy = true
        swGptMain.isEnabled = false
        btnGptMainReload.isEnabled = false
        tvGptMainStatus.text = if (useGpt) "GPT 켜는 중…" else "GPT 끄는 중…"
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
                        val finalCfg = confirm.config
                        applyGptServerObject(finalCfg)
                        val check = GptConfigPolicy.compareAfterSave(patch, saved, finalCfg)
                        tvGptMainStatus.text = if (check.ok) "적용 완료" else check.warningText()
                    } else {
                        applyGptServerObject(saved)
                        gptLoaded = false
                        swGptMain.isEnabled = false
                        btnGptMainReload.visibility = View.VISIBLE
                        btnGptMainReload.isEnabled = true
                        tvGptMainStatus.text = "적용 후 재확인이 안 돼요 — 다시 불러와 주세요"
                    }
                } else {
                    // 실패 — 서버에서 마지막으로 확인한 상태로 스위치를 되돌린다
                    val on = GptConfigPolicy.simpleUseOn(gptCfg)
                    setGptSwitch(on)
                    swGptMain.isEnabled = gptLoaded
                    btnGptMainReload.isEnabled = true
                    tvGptMainState.text = GptConfigPolicy.simpleStateText(on)
                    tvGptMainStatus.text = "실패 — " + res.message.ifBlank { "서버 응답이 없어요" }
                    Toast.makeText(this, "GPT 설정 저장에 실패했어요", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    companion object {
        /** 이 거리(dp) 안에 있으면 '바닥 근처'로 보고 새 로그를 따라 내려간다 */
        private const val LOG_FOLLOW_SLACK_DP = 24
    }
}
