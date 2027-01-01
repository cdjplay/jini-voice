package com.jini.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * AI음성비서 상시 대기 서비스
 *
 * 흐름: Sherpa 호출어 대기 → 감지 → SpeechRecognizer(ko-KR) 준비 확인 → 시작음
 *      → 8095 POST /voice → TTS 답변 → 다시 SpeechRecognizer (연속 대화)
 *      → 종료어/무음 초과 → 종료음(lamp_end.mp3) → Sherpa 호출어 대기
 */
class VoiceService : Service() {

    companion object {
        // Activity callbacks and all wake state transitions run on the main thread.
        private var currentService: VoiceService? = null
        private var mediaOwner: Any? = null
        fun holdMedia(owner: Any): Boolean {
            val v=currentService
            if(mediaOwner!=null || v?.conversation==true) return false
            mediaOwner=owner
            v?.stopWakeForIdle()
            return true
        }
        fun releaseMedia(owner: Any) {
            if(mediaOwner!==owner) return
            mediaOwner=null
            currentService?.let { v ->
                if(v.running && !v.paused && !v.conversation && v.bootDelayRunnable==null) v.startWakeOrIdle()
            }
        }
        /**
         * v3.6.15-typing-tts: 타이핑 답변 낭독 — 실행 중인 서비스의 Speaker 를 그대로 빌려 쓴다 (메인 스레드에서만 호출).
         * 서비스가 없으면 false 를 돌려주고, 호출자(TypedQuestion)가 같은 Speaker 클래스로 대신 읽는다.
         */
        fun speakTyped(text: String, rate: Float, onDone: () -> Unit): Boolean {
            val v = currentService ?: return false
            val sp = v.speaker ?: return false
            sp.speak(text, rate, onDone)
            return true
        }
        /**
         * v3.6.16-typing-priority: 글자 질문 전송 시 진행 중인 음성 대화(듣기·생각·말하기·바지인·Whisper·온라인 STT)를
         * 즉시 중단하고 글자 질문이 미디어를 우선 확보한다 (메인 스레드에서만 호출).
         *  - 첨부 처리 등 다른 소유자가 미디어를 쥐고 있으면 아무것도 바꾸지 않고 false.
         *  - 이전 글자 질문(낭독 중)이 쥔 점유는 그대로 이어받아 중간에 호출어 대기가 끼어들지 않는다.
         */
        fun preemptForTypedQuestion(owner: Any): Boolean {
            if (!TypedPriorityPolicy.canTakeOverMedia(mediaOwner, owner)) return false
            val v = currentService
            if (mediaOwner !== owner) mediaOwner = owner
            v?.preemptVoiceForTyped()
            v?.stopWakeForIdle()
            return true
        }
        /**
         * v3.6.18-empty-stop: 빈 입력으로 전송을 누르면 진행 중인 읽기·말하기·듣기·대화를 모두 즉시 중단하고
         * 글자 질문이 쥔 미디어를 정확히 1회 놓아 호출어 대기로 복귀한다 (메인 스레드에서만 호출).
         *  - 첨부 처리 등 다른 소유자가 미디어를 쥐고 있으면 그 점유는 건드리지 않는다.
         *  - 반환 true = 서비스가 상태(호출어 대기 복귀·짧은 안내)까지 처리했다. false = 서비스 없음(호출자가 상태 문구를 정한다).
         */
        fun stopAllForEmptySend(owner: Any): Boolean {
            val v = currentService
            if (mediaOwner === owner) mediaOwner = null
            if (v == null) return false
            v.stopAllForEmptySendInternal()
            return true
        }
        const val ACTION_START = "com.jini.voice.action.START"
        const val ACTION_STOP = "com.jini.voice.action.STOP"
        const val ACTION_TALK_NOW = "com.jini.voice.action.TALK_NOW"
        const val ACTION_TOGGLE_PAUSE = "com.jini.voice.action.TOGGLE_PAUSE"
        const val ACTION_RELOAD = "com.jini.voice.action.RELOAD"

        /** v1.5: 부팅 직후 마이크 안정화를 위해 호출어 대기(마이크 열기)를 미룰 시간(ms) */
        const val EXTRA_BOOT_DELAY_MS = "com.jini.voice.extra.BOOT_DELAY_MS"

        const val CHANNEL_ID = "jini_voice_status"
        const val NOTIF_ID = 1001

        private const val MAX_SILENCE_RETRIES = 2
        /** v3.6.0-wake-guard: 본문 중 호출어 단독("지니야?" · 오인식 "기미야?")으로 다시 듣기를 반복할 수 있는 최대 횟수 (무음 재시도와 같은 2) */
        private const val MAX_WAKE_RETRIES = 2
        /** v3.6.1-capture-fix: 잘린 1글자·군말 조각("아" · "음" · "ㅇ")으로 다시 듣기를 반복할 수 있는 최대 횟수 */
        private const val MAX_FRAGMENT_RETRIES = 2
        /** v3.6.1-capture-fix: 잘린 조각일 때의 짧은 안내 */
        private const val FRAGMENT_PROMPT = "잘 못 들었어요, 다시 말씀해 주세요."
        /** v3.6.1-capture-fix: 이만큼(ms) 이상 소리가 있었는데 1글자면 잘린 파편으로 본다 */
        private const val FRAGMENT_MIN_SIGNAL_MS = 600
        /** v3.6.2-online-stt: TTS 안내가 끝난 뒤 마이크를 열기까지 여유 (ms) — OnlineSttPolicy.MIC_GUARD_MS 와 같다 */
        private const val ONLINE_MIC_GUARD_MS = 120L
        /**
         * v3.6.4-whisper-fix: Whisper 경로의 TTS·안내 뒤 여유 (ms) — OnlineSttPolicy.WHISPER_MIC_GUARD_MS 와 같다 (TTS 꼬리 차단).
         * v3.6.21-fast-listen: 호출 응답음 뒤에는 이 값을 쓰지 않는다 — FastListenPolicy 가 실제 재생 완료 + 60ms 로 계산한다.
         */
        private const val WHISPER_MIC_GUARD_MS = 220L
        /** v3.6.2-online-stt: 온라인 SpeechRecognizer 무응답 감시 (ms) — 이 안에 아무 콜백이 없으면 다시 듣는다 (OnlineSttPolicy.RECOG_TIMEOUT_MS 와 같다) */
        private const val ONLINE_RECOG_TIMEOUT_MS = 15000L
        /** v3.6.3-whisper: Whisper 업로드 응답 제한 (ms) — WhisperSttClient.DEFAULT_TIMEOUT_MS 와 같다 */
        private const val WHISPER_TIMEOUT_MS = 12000
        /** v3.6.3-whisper: 녹음 읽기 프레임 (0.1초 = 1,600샘플) */
        private const val WHISPER_FRAME_SAMPLES = 1600
        /** v3.6.21-fast-listen: 응답음이 우는 동안 버리는 워밍업 읽기 프레임 (20ms = 320샘플) — 게이트 경계를 촘촘하게 */
        private const val WHISPER_WARMUP_FRAME_SAMPLES = 320
        private const val WATCHDOG_MS = 30000L
        private const val THINKING_TIMEOUT_MS = 70000L
        private const val END_SOUND_TIMEOUT_MS = 12000L
        private const val BACKOFF_MIN_MS = 2000L
        private const val BACKOFF_MAX_MS = 120000L
        private const val WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        fun start(context: Context, bootDelayMs: Long = 0L) {
            val i = Intent(context.applicationContext, VoiceService::class.java).setAction(ACTION_START)
            if (bootDelayMs > 0L) i.putExtra(EXTRA_BOOT_DELAY_MS, bootDelayMs)
            ContextCompat.startForegroundService(context.applicationContext, i)
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            val i = Intent(app, VoiceService::class.java).setAction(ACTION_STOP)
            try {
                app.startService(i)
            } catch (t: Throwable) {
                app.stopService(Intent(app, VoiceService::class.java))
            }
        }

        fun talkNow(context: Context) {
            val i = Intent(context.applicationContext, VoiceService::class.java).setAction(ACTION_TALK_NOW)
            ContextCompat.startForegroundService(context.applicationContext, i)
        }

        /** 서비스가 켜져 있을 때만 호출 (설정 변경 반영) */
        fun reload(context: Context) {
            val app = context.applicationContext
            val i = Intent(app, VoiceService::class.java).setAction(ACTION_RELOAD)
            try {
                app.startService(i)
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var speaker: Speaker? = null

    /** v3.1-kws: 모드에 따라 [SherpaKwsWakeEngine] 또는 [SherpaWakeEngine] 을 쓴다 */
    private var wakeEngine: WakeEngine? = null
    private var wakeEngineMode: String = ""
    private var liveOverlay: LiveMicOverlay? = null
    private var recognizer: SpeechRecognizer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var executor: ExecutorService? = null

    private var foregroundStarted = false
    private var running = false
    private var paused = false
    private var conversation = false
    private var listeningActive = false
    /** v3.5.5-wake114-eco: 현재 대화가 엔진 1.14 호출부(LeadIn·QuietCommand·CommandEnd) 캡처로 진행 중인가 */
    private var captureConversation = false
    private var lastCaptureInfoAt = 0L
    /** v3.5.5-wake114-eco: 자동 주소 전환 — 네트워크 변경 때만 내부 /health 재확인 */
    private var autoUrlNetworkCallback: ConnectivityManager.NetworkCallback? = null

    /** v3.5.9-bargein-end: 답변 낭독(SPEAKING) 중 "지니야" 로 말을 끊는 바지인 감시기 */
    private var bargeIn: BargeInListener? = null
    private var bargeInUnavailableLogged = false

    // ── v3.6.25-local-notify / v3.6.26-notify-ack: 8095 알림 대기열 폴러 · 낭독 대기열 · 읽음 확인(ACK) ──
    /** 서비스 실행 중 백그라운드에서 7초마다 /voice/notify/poll 을 확인하는 폴러 (onDestroy 에서 중지 · 누수 0) */
    private var notifyPoller: LocalNotifyPoller? = null
    /** 대화·녹음·STT·응답 중에 받은 알림은 여기 보관했다가 호출어 대기(idle)로 돌아오면 순서대로 낭독한다 (메인 스레드 전용) */
    private val pendingNotifyAlerts = LocalNotifyQueue()
    /** 지금 서버 알림을 낭독 중인가 (메인 스레드 전용) */
    private var notifyAnnouncing = false
    /** v3.6.26-notify-ack: 지금 낭독 중인 알림 (played · failed ACK 에 attempt 를 함께 싣기 위해 보관, 메인 스레드 전용) */
    private var notifyCurrentAlert: LocalNotifyAlert? = null
    private var notifyGen = 0
    private var notifyDoneRunnable: Runnable? = null
    /** v3.6.2-online-stt: 온라인 인식 네트워크 오류 → 오프라인 1.14 캡처로 넘기는 중 (엔진의 강제 호출을 한 번만 받는다) */
    private var offlineFallbackArmed = false

    // ── v3.6.3-whisper: 고정밀 Whisper 명령 녹음 ──
    /**
     * v3.6.8-context-vad: Whisper 힌트 문맥 보호 상태 — 마지막 '정상' 대화/검색 힌트만 보관한다
     * (검색 실패·통신 오류·잘린 인식·세션 리셋은 덮어쓰지 않고, 대화 종료·새 대화에서 초기화).
     * 메인 스레드에서만 갱신한다.
     */
    private val hintState = WhisperHintState()
    /** 녹음 스레드가 읽는 현재 힌트 (≤160자 · 메인 스레드에서만 갱신) */
    @Volatile
    private var whisperHint: String = ""
    /** 이번 대화에서 Whisper 가 실패해 구글 SpeechRecognizer 로 대체했는지 (같은 대화의 다음 듣기도 구글) */
    private var whisperFallbackInTurn = false
    // v3.6.22-whisper-cooldown: 429(rate_limited) 쿨다운 종료 시각은 Settings.whisperCooldownUntil 에 저장한다
    // (서비스만 메모리에 두지 않고 SharedPreferences 에 남겨, 빠르게 재시작해도 다시 429 를 받지 않는다).
    /** Whisper 녹음 세대 — stop/재시작할 때마다 올라가서 이전 녹음 스레드를 취소한다 */
    private var whisperGen = 0
    private var whisperThread: Thread? = null
    @Volatile
    private var whisperRecord: AudioRecord? = null
    /** v3.6.21-fast-listen: 이번 턴의 Whisper 첫 듣기 게이트 — 응답음 실제 재생 끝 + 꼬리 여유까지 들어오는 PCM 을 버린다 */
    @Volatile
    private var fastListenGate: FastListenGate? = null
    /** v3.6.21-fast-listen: 게이트가 아직 안 열렸을 때 녹음 준비 실패·DEAD_OBJECT 처리를 게이트가 열린 뒤로 미뤄 둔다 (메인 스레드 전용) */
    private var pendingAfterGateGen = -1
    private var pendingAfterGateAction: (() -> Unit)? = null

    /** v3.6.11: 서비스 전체(호출어 대기 · Whisper · 바지인 · 구글 인식)가 공유하는 마이크 소유권 게이트 — 동시 점유 0 · 세대 분리 */
    private val micOwnership = MicOwnership()
    /** v3.6.12 (P1-3): 엔진 자동 재시작을 넘어 공유하는 재생성 예산 — 10분 시간창 안 전체 재생성 상한 (10회) */
    private val micBudget = MicRecreateBudget()
    /** v3.6.12 (P2-5): 700ms 호출 수락 대기 만료 뒤 늦게 실행되는 수락 요청을 무효화하는 세대 게이트 */
    private val acceptGate = AcceptGenerationGate()
    /** v3.6.11: 대화 종료 직후 호출 대기로 돌아가는 중인가 — KWS 입력 0 첫 재연결 간격 1/2/4초 단축용 */
    private var returnFromConversation = false
    /** v3.6.11: API 29+ 시스템 녹음 상태 콜백 (다른 앱 점유 · 내 무음 여부 진단) */
    private var micCallback: Any? = null

    private var turnGen = 0
    private var requestSeq = 0
    private var silenceRetries = 0
    /** v3.6.0-wake-guard: 본문 중 호출어 단독(또는 오인식)이 연달아 들린 횟수 — AI로 보내지 않고 다시 듣기 */
    private var wakeRetries = 0
    /** v3.6.1-capture-fix: 잘린 1글자·군말 조각이 연달아 들린 횟수 — AI로 보내지 않고 다시 듣기 */
    private var fragmentRetries = 0
    private var lastWakeAt = 0L
    private var backoffMs = BACKOFF_MIN_MS

    private var phase: VoicePhase = VoicePhase.STOPPED
    private lateinit var config: AppConfig

    private var wakeRetryRunnable: Runnable? = null
    private var bootDelayRunnable: Runnable? = null
    private var recognitionTimeout: Runnable? = null
    private var thinkingStartedAt = 0L
    private var endSoundStartedAt = 0L

    /** v3.1-kws: 대화 중 SpeechRecognizer 음량(오버레이 표시용) */
    private var lastRmsLevel = 0f
    private var lastDbLevel = 0f

    // ───────────────────────────── 생명주기 ─────────────────────────────

    override fun onCreate() {
        super.onCreate()
        currentService=this
        LogBus.init(this)
        // v3.6.24-google-stt-default: 앱 화면을 열지 않고 서비스만 시작(부팅 후 자동 시작)된 경우에도 1회 마이그레이션을 실행한다
        if (Settings.migrateWhisperDefaultOffOnce(this)) {
            LogBus.add("설정", "음성인식 기본값을 구글 STT로 전환했어요 (Whisper는 설정에서 켤 수 있어요)")
        }
        createNotificationChannel()
        speaker = Speaker(this)
        executor = Executors.newSingleThreadExecutor()
        config = Settings.get(this)
        liveOverlay = LiveMicOverlay(applicationContext)
        LogBus.add("서비스", "서비스 준비 완료")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_START -> handleStart(talkNow = false, bootDelayMs = intent?.getLongExtra(EXTRA_BOOT_DELAY_MS, 0L) ?: 0L)
            ACTION_TALK_NOW -> handleStart(talkNow = true)
            ACTION_STOP -> stopEverything()
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_RELOAD -> reloadConfig()
            else -> handleStart(talkNow = false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if(currentService===this) currentService=null
        turnGen++
        applyHintDecision(hintState.reset("서비스 종료"))
        running = false
        // v3.6.25-local-notify / v3.6.26-notify-ack: 진행 중 낭독은 failed(cancelled) ACK 를 먼저 보내고 폴러 중지 · 대기열 정리 (누수 0)
        cancelNotifyAnnouncement(LocalNotifyPoller.ACK_REASON_CANCELLED)
        pendingNotifyAlerts.clear()
        stopNotifyPolling()
        foregroundStarted = false
        captureConversation = false
        unregisterMicCallback()
        stopBargeIn()
        unregisterAutoUrlNetworkCallback()
        main.removeCallbacksAndMessages(null)
        try {
            wakeEngine?.release()
        } catch (t: Throwable) {
            // 무시
        }
        wakeEngine = null
        wakeEngineMode = ""
        try {
            liveOverlay?.hide()
        } catch (t: Throwable) {
            // 무시
        }
        LiveTranscriptBus.clear()
        destroyRecognizer()
        try {
            speaker?.shutdown()
        } catch (t: Throwable) {
            // 무시
        }
        releaseWakeLock()
        try {
            executor?.shutdownNow()
        } catch (t: Throwable) {
            // 무시
        }
        AppState.serviceRunning = false
        AppState.update(VoicePhase.STOPPED, "꺼져 있음")
        super.onDestroy()
    }

    // ───────────────────────────── 시작/정지/일시중지 ─────────────────────────────

    private fun handleStart(talkNow: Boolean, bootDelayMs: Long = 0L) {
        config = Settings.get(this)
        if (!running) {
            val notif = buildNotification("준비 중…", VoicePhase.IDLE)
            try {
                startForegroundCompat(notif)
            } catch (t: Throwable) {
                LogBus.add("서비스", "포그라운드 시작 실패: " + t.javaClass.simpleName + " " + (t.message ?: ""))
                AppState.update(VoicePhase.ERROR, "알림 권한과 배터리 설정을 확인해 주세요")
                stopSelf()
                return
            }
            running = true
            paused = false
            foregroundStarted = true
            AppState.serviceRunning = true
            acquireWakeLockIfNeeded()
            main.removeCallbacks(watchdog)
            main.postDelayed(watchdog, WATCHDOG_MS)
            LogBus.add("서비스", "AI음성비서 시작" + (if (talkNow) " (지금 바로 말하기)" else ""))
            // v3.6.11: API 29+ 시스템 녹음 상태 콜백 — 다른 앱 점유 · 내 무음(isClientSilenced)을 진단 로그로 남긴다
            registerMicCallback()
            // v3.5.5-wake114-eco: 자동 주소 전환(켜져 있을 때만) — 서비스 시작 때 한 번 확인 + 네트워크 변경 감시
            AutoUrl.refreshAsync(applicationContext, "서비스 시작")
            syncAutoUrlNetworkCallback()
            // v3.6.25-local-notify: 8095 HOTFIX9.5 알림 대기열 폴링 시작 (7초 간격 · 백그라운드 데몬)
            startNotifyPolling()
        }
        if (talkNow) {
            cancelBootDelay()
            paused = false
            beginConversation()
        } else if (bootDelayMs > 0L) {
            // v1.5: 부팅 직후 — 포그라운드는 지금 띄우고, 마이크는 bootDelayMs 뒤에 연다
            paused = false
            scheduleBootDelayedStart(bootDelayMs)
        } else if (paused) {
            cancelBootDelay()
            paused = false
            LogBus.add("서비스", "다시 듣기 시작")
            startWakeOrIdle()
        } else if (!conversation && phase != VoicePhase.WAKEWORD) {
            startWakeOrIdle()
        } else {
            updateNotification()
        }
    }

    // ───────────────────────────── v1.5 부팅 후 마이크 안정화 대기 ─────────────────────────────

    private fun cancelBootDelay() {
        bootDelayRunnable?.let { main.removeCallbacks(it) }
        bootDelayRunnable = null
    }

    private fun scheduleBootDelayedStart(delayMs: Long) {
        cancelBootDelay()
        cancelWakeRetry()
        main.removeCallbacks(wakeStableCheck)
        hideOverlay()
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
        val secs = delayMs / 1000L
        setPhase(VoicePhase.IDLE, "부팅 후 마이크 안정화 대기 중… " + secs + "초 뒤 호출어 대기를 시작합니다")
        LogBus.add("서비스", "부팅 후 마이크 안정화를 위해 " + secs + "초 뒤에 호출어 대기를 시작합니다")
        val r = Runnable {
            bootDelayRunnable = null
            if (running && !paused && !conversation) {
                LogBus.add("서비스", "부팅 안정화 대기 끝 — 호출어 대기 시작")
                startWakeOrIdle()
            }
        }
        bootDelayRunnable = r
        main.postDelayed(r, delayMs)
    }

    private fun stopEverything() {
        LogBus.add("서비스", "정지")
        cancelBootDelay()
        turnGen++
        applyHintDecision(hintState.reset("정지"))
        running = false
        paused = false
        conversation = false
        captureConversation = false
        listeningActive = false
        stopBargeIn()
        cancelRecognitionTimeout()
        cancelWakeRetry()
        main.removeCallbacks(watchdog)
        hideOverlay()
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
        destroyRecognizer()
        cancelNotifyAnnouncement(LocalNotifyPoller.ACK_REASON_CANCELLED)
        pendingNotifyAlerts.clear()
        stopNotifyPolling()
        speaker?.stopSpeaking()
        speaker?.stopEndSound()
        releaseWakeLock()
        AppState.serviceRunning = false
        setPhase(VoicePhase.STOPPED, "꺼져 있음")
        stopForegroundCompat()
        stopSelf()
    }

    private fun togglePause() {
        if (!running) return
        cancelBootDelay()
        if (!paused) {
            paused = true
            turnGen++
            applyHintDecision(hintState.reset("일시 중지"))
            conversation = false
            captureConversation = false
            listeningActive = false
            stopBargeIn()
            cancelRecognitionTimeout()
            cancelWakeRetry()
            hideOverlay()
            try {
                wakeEngine?.stop()
            } catch (t: Throwable) {
                // 무시
            }
            destroyRecognizer()
            cancelNotifyAnnouncement(LocalNotifyPoller.ACK_REASON_CANCELLED)
            speaker?.stopSpeaking()
            speaker?.stopEndSound()
            LogBus.add("서비스", "일시 중지")
            setPhase(VoicePhase.PAUSED, "일시 중지됨 — 알림의 '다시 듣기'를 누르면 재개")
        } else {
            paused = false
            LogBus.add("서비스", "다시 듣기 시작")
            startWakeOrIdle()
        }
    }

    private fun reloadConfig() {
        config = Settings.get(this)
        LogBus.add("서비스", "설정을 다시 불러왔어요")
        // v3.5.5-wake114-eco: 자동 주소 전환 설정이 바뀌었으면 다시 확인·감시 갱신
        AutoUrl.refreshAsync(applicationContext, "설정 변경")
        syncAutoUrlNetworkCallback()
        if (!running) return
        if (Settings.wakeLock(this)) acquireWakeLockIfNeeded() else releaseWakeLock()
        if (paused || conversation) return
        // v3.1-kws: 호출 방식(전용 호출어 ↔ 자유 받아쓰기)이 바뀌면 엔진을 새로 만든다
        if (wakeEngine != null && wakeEngineMode != config.wakeMode) {
            try {
                wakeEngine?.release()
            } catch (t: Throwable) {
                // 무시
            }
            wakeEngine = null
            wakeEngineMode = ""
        }
        cancelBootDelay()
        cancelWakeRetry()
        backoffMs = BACKOFF_MIN_MS
        startWakeOrIdle()
    }

    // ───────────────────────────── v3.1-kws 엔진 · 오버레이 공통 ─────────────────────────────

    private fun isWakeModelReady(cfg: AppConfig): Boolean =
        if (cfg.wakeMode == Settings.WAKE_MODE_KWS) KwsModelManager.isReady(this) else SherpaModelManager.isReady(this)

    /** 현재 설정 모드에 맞는 호출어 엔진을 반환한다 (모드가 바뀌면 이전 엔진은 모델까지 해제). */
    private fun ensureWakeEngine(mode: String): WakeEngine {
        val existing = wakeEngine
        if (existing != null && wakeEngineMode == mode) return existing
        try {
            existing?.release()
        } catch (t: Throwable) {
            // 무시
        }
        wakeEngine = null
        val onText: (String, Boolean, Int) -> Unit = { text, isFinal, score ->
            main.post { handleWakeText(text, isFinal, score) }
        }
        val onError: (String) -> Unit = { message ->
            main.post { handleWakeError(message) }
        }
        val created: WakeEngine = if (mode == Settings.WAKE_MODE_KWS) {
            SherpaKwsWakeEngine(applicationContext, onText, onError, micOwnership, micBudget).also { it.captureHost = captureHost }
        } else {
            SherpaWakeEngine(applicationContext, onText, onError, micOwnership, micBudget)
        }
        wakeEngine = created
        wakeEngineMode = mode
        return created
    }

    private fun showOverlayIfNeeded() {
        try {
            if (!Settings.overlayEnabled(this)) {
                liveOverlay?.hide()
                return
            }
            val ov = liveOverlay ?: LiveMicOverlay(applicationContext).also { liveOverlay = it }
            if (ov.canShow()) ov.show() else ov.hide()
        } catch (t: Throwable) {
            // 오버레이 실패는 호출어 동작을 막지 않는다
        }
    }

    private fun hideOverlay() {
        try {
            liveOverlay?.hide()
        } catch (t: Throwable) {
            // 무시
        }
    }

    // ───────────────────────────── 호출어 대기 ─────────────────────────────

    private fun stopWakeForIdle() {
        cancelWakeRetry()
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
    }

    private fun startWakeOrIdle() {
        if(mediaOwner!=null) return
        if (!running) return
        cancelBootDelay()
        if (paused) {
            setPhase(VoicePhase.PAUSED, "일시 중지됨 — 알림의 '다시 듣기'를 누르면 재개")
            return
        }
        // v3.6.25-local-notify / v3.6.26-notify-ack: 호출어 대기(idle)로 돌아오면 보관해 둔 서버 알림을 먼저 지니 목소리로 낭독한다
        if (notifyAnnouncing) return
        var pendingAlert = pendingNotifyAlerts.takeIfIdle(true)
        while (pendingAlert != null &&
            (pendingAlert.text.isBlank() || notifyPoller?.isPlayed(pendingAlert.id) == true)
        ) pendingAlert = pendingNotifyAlerts.takeIfIdle(true)
        if (pendingAlert != null) {
            announceNotify(pendingAlert)
            return
        }
        config = Settings.get(this)
        if (!isWakeModelReady(config)) {
            stopWakeForIdle()
            hideOverlay()
            if (config.wakeMode == Settings.WAKE_MODE_KWS) {
                setPhase(VoicePhase.IDLE, "전용 호출어 모델 없음 — 설정에서 '전용 호출어 모델 다운로드'를 눌러 주세요 (약 8.9MB · '지금 바로 말하기'는 바로 가능)")
                LogBus.add("서비스", "전용 호출어 모델(ko-kws-zipformer-tiny 약 8.9MB)이 아직 없어요. 설정 → '전용 호출어 모델 다운로드'를 눌러 주세요.")
            } else {
                setPhase(VoicePhase.IDLE, "모델 없음 — 설정에서 '한국어 모델 다운로드'를 눌러 주세요 (약 132MB · '지금 바로 말하기'는 바로 가능)")
                LogBus.add("서비스", "sherpa-onnx 한국어 모델이 아직 없어요. 설정 → '한국어 모델 다운로드'(약 132MB)를 눌러 주세요.")
            }
            return
        }
        if (config.wakeWords.isEmpty()) {
            stopWakeForIdle()
            hideOverlay()
            setPhase(VoicePhase.IDLE, "호출어가 비어 있어요 — 설정에서 호출어를 입력해 주세요")
            LogBus.add("서비스", "호출어 목록이 비어 있어요. 설정에서 호출어를 입력해 주세요.")
            return
        }
        startWakeEngine()
    }

    private fun startWakeEngine() {
        if(mediaOwner!=null) return
        if (!running || paused || conversation) return
        // v3.6.25-local-notify: 알림을 낭독하는 동안에는 호출어 마이크를 열지 않는다 (자기 TTS 오인 방지)
        if (notifyAnnouncing) return
        val cfg = Settings.get(this)
        config = cfg
        if (!isWakeModelReady(cfg) || cfg.wakeWords.isEmpty()) {
            startWakeOrIdle()
            return
        }
        cancelBootDelay()
        cancelWakeRetry()
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
        val engine = ensureWakeEngine(cfg.wakeMode)
        // v3.6.11: 대화 종료 직후 복귀이면 KWS 입력 0 첫 재연결 대기를 1/2/4초로 단축한다
        if (engine is SherpaKwsWakeEngine) engine.setAfterConversation(returnFromConversation)
        returnFromConversation = false
        val kwsMode = cfg.wakeMode == Settings.WAKE_MODE_KWS
        setPhase(
            VoicePhase.WAKEWORD,
            "호출어를 기다리는 중… (" + cfg.wakeWords.joinToString(", ") + ") · " +
                (if (kwsMode) "전용 호출어 모드" else "자유 받아쓰기 모드")
        )
        showOverlayIfNeeded()
        engine.start()
        LogBus.add(
            "호출어",
            "호출어 대기 시작 — 호출어 " + cfg.wakeWords.size + "개, 민감도 " + fmt(cfg.sensitivity, 2) +
                ", 쿨다운 " + fmt(cfg.cooldownSec, 1) + "초, 마이크 " + Settings.micSourceLabel(cfg.micSource) +
                ", 엔진 " + (if (kwsMode) {
                    "sherpa-onnx KeywordSpotter(ko-kws-zipformer-tiny int8 · 약 8.9MB · 전용 호출어 모드)"
                } else {
                    "sherpa-onnx OnlineRecognizer(streaming-zipformer-korean int8 · 약 132MB · 자유 받아쓰기 모드)"
                })
        )
        main.removeCallbacks(wakeStableCheck)
        main.postDelayed(wakeStableCheck, 10000L)
    }

    // ───────────────────────────── v3.6.25-local-notify / v3.6.26-notify-ack: 8095 알림 수신·낭독·읽음 확인 ─────────────────────────────

    /** 서비스 실행 중 백그라운드 폴러 시작 (handleStart 의 running=true 직후 · 이미 있으면 아무 일도 하지 않음) */
    private fun startNotifyPolling() {
        if (notifyPoller != null) return
        val poller = LocalNotifyPoller(
            baseUrlProvider = { AutoUrl.effectiveBaseUrl(applicationContext) },
            tokenProvider = { Settings.token(applicationContext) },
            onAlert = { alert -> main.post { handleNotifyAlert(alert) } },
            onLog = { message -> LogBus.add("알림", message) }
        )
        notifyPoller = poller
        try {
            poller.start()
        } catch (t: Throwable) {
            notifyPoller = null
        }
    }

    /** 폴러 중지 — stopEverything · onDestroy 에서 호출 (누수 0) */
    private fun stopNotifyPolling() {
        val p = notifyPoller
        notifyPoller = null
        try {
            p?.stop()
        } catch (t: Throwable) {
            // 무시
        }
    }

    /** 지금 바로 낭독을 시작해도 되는 호출어 대기(idle) 상태인가 */
    private fun isNotifyIdleNow(): Boolean =
        running && !paused && !conversation && mediaOwner == null && !notifyAnnouncing &&
            (phase == VoicePhase.WAKEWORD || phase == VoicePhase.IDLE)

    /**
     * 폴러 → 메인: 새 알림을 대기열에 넣고, 호출어 대기(idle)이며 대화·마이크 사용 중이 아니면 바로 낭독한다.
     *  - 대화·녹음·STT·응답·다른 낭독 중에는 끼어들지 않고 deferred(busy_conversation) ACK 를 보낸다.
     *  - 서버 재전송으로 같은 id 의 attempt 가 올라오면(아직 played 전) 새로 넣지 않고 대기 항목/현재 낭독의 attempt 만 갱신한다.
     */
    private fun handleNotifyAlert(alert: LocalNotifyAlert) {
        val poller = notifyPoller
        if (poller?.isPlayed(alert.id) == true) return
        if (notifyAnnouncing) {
            val cur = notifyCurrentAlert
            if (cur != null && cur.id == alert.id) {
                if (alert.attempt > cur.attempt) notifyCurrentAlert = alert
                return
            }
        }
        pendingNotifyAlerts.offer(alert)
        if (isNotifyIdleNow()) {
            startWakeOrIdle()
        } else {
            poller?.ackDeferred(alert, LocalNotifyPoller.ACK_REASON_BUSY)
        }
    }

    /**
     * 진행 중인 알림 낭독 예약을 취소한다 (낭독을 멈추는 호출자는 speaker.stopSpeaking 도 함께 한다).
     *  - v3.6.26-notify-ack: 낭독이 끝나기 전에 취소됐고 사유(reason)가 있으면 failed ACK 를 보낸다 — 서버가 attempt 를 올려 재전송한다.
     */
    private fun cancelNotifyAnnouncement(reason: String? = null) {
        val wasActive = notifyAnnouncing
        val cur = notifyCurrentAlert
        notifyGen++
        notifyAnnouncing = false
        notifyCurrentAlert = null
        notifyDoneRunnable?.let { main.removeCallbacks(it) }
        notifyDoneRunnable = null
        if (wasActive && cur != null && reason != null) {
            notifyPoller?.ackFailed(cur, reason)
        }
    }

    /**
     * 서버 알림 1건을 지니 목소리(TTS)로 낭독한다 (메인 스레드 · 호출어 대기 idle 일 때만).
     *  - 호출어(KWS) 엔진을 먼저 내려 마이크가 자기 TTS 를 호출어로 오인하지 않게 한다 (기존 speak·에코 보호 경로).
     *  - v3.6.26-notify-ack: 시작 시 speaking · 실제 재생 완료 시 played · 실패/중단 시 failed ACK 를 보낸다.
     *  - 낭독 완료 + 꼬리 여유(postCueGuardMs) 뒤 startWakeOrIdle 로 돌아가 호출어 대기를 다시 연다 (대기 알림이 더 있으면 다음 낭독).
     */
    private fun announceNotify(alert: LocalNotifyAlert) {
        val text = alert.text.trim()
        val cfg = Settings.get(this)
        config = cfg
        stopWakeForIdle()
        hideOverlay()
        cancelNotifyAnnouncement()
        val sp = speaker
        val poller = notifyPoller
        if (sp == null) {
            // TTS 엔진 객체가 없으면 재생 자체가 불가 — failed ACK 후 다음 알림/호출어 대기로
            poller?.ackFailed(alert, LocalNotifyPoller.ACK_REASON_NO_SPEAKER)
            if (running && !paused && !conversation && mediaOwner == null) startWakeOrIdle()
            return
        }
        notifyGen++
        val gen = notifyGen
        notifyAnnouncing = true
        notifyCurrentAlert = alert
        LogBus.add("알림", LocalNotifyPoller.announceLog(alert))
        setPhase(VoicePhase.SPEAKING, LocalNotifyPoller.announceStatus(text))
        // v3.6.26-notify-ack: 재생 시작 speaking ACK (선택 · 서버 재전송 유예 30초)
        poller?.ackSpeaking(alert)
        val done = Runnable {
            notifyDoneRunnable = null
            if (gen != notifyGen || !notifyAnnouncing) return@Runnable
            notifyAnnouncing = false
            notifyCurrentAlert = null
            if (!running || paused || conversation || mediaOwner != null) return@Runnable
            startWakeOrIdle()
        }
        sp.speakResult(text, cfg.ttsRate) { ok, reason ->
            if (gen != notifyGen || !notifyAnnouncing) return@speakResult
            val cur = notifyCurrentAlert ?: alert
            if (ok) {
                // 실제 재생 완료 — played ACK + 완료 집합 기록 + lastAckedId/lastSeenId 전진
                poller?.ackPlayed(cur)
            } else {
                // TTS 실패 · 오류 · 타임아웃 — failed(reason) ACK → 서버가 attempt 를 올려 재전송
                poller?.ackFailed(cur, reason)
            }
            notifyDoneRunnable?.let { main.removeCallbacks(it) }
            notifyDoneRunnable = done
            main.postDelayed(done, postCueGuardMs())
        }
    }

    private val wakeStableCheck = Runnable {
        if (running && !paused && !conversation && phase == VoicePhase.WAKEWORD) {
            backoffMs = BACKOFF_MIN_MS
        }
    }

    private fun handleWakeText(text: String, isFinal: Boolean, score: Int) {
        if(mediaOwner!=null) return
        if (!running || paused || conversation || phase != VoicePhase.WAKEWORD) return
        val cfg = config
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeAt < (cfg.cooldownSec * 1000f).toLong()) return
        // v3.0: SherpaWakeEngine 이 실시간 전사에서 호출어를 확인한 순간에만 onText 를 올려보낸다
        // (엔진이 이미 WakeMatcher 로 검증했으므로 여기서 다시 거르지 않고 대화를 시작한다)
        if (WakeMatcher.normalize(text).isEmpty()) return
        commandAmbient = (wakeEngine as? SherpaKwsWakeEngine)?.lastCommandAmbient ?: -1.0
        lastWakeAt = now
        LogBus.add("호출어", "감지! \"" + text + "\" (일치도 " + score + "%) → 대화 시작")
        beginConversation()
    }

    private fun handleWakeError(message: String) {
        if(mediaOwner!=null) return
        if (conversation) {
            // v3.5.5-wake114-eco: 1.14 캡처 대화 중 엔진 오류 → 대화를 정리하고 호출 대기로 복구
            if (captureConversation) {
                LogBus.add("호출어", "오류: " + message)
                captureConversation = false
                conversation = false
                listeningActive = false
                stopBargeIn()
                cancelRecognitionTimeout()
                try {
                    wakeEngine?.stop()
                } catch (t: Throwable) {
                    // 무시
                }
                if (running && !paused) scheduleWakeRetry()
            }
            return
        }
        if (!running) return
        LogBus.add("호출어", "오류: " + message)
        hideOverlay()
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
        if (paused) return
        // v3.1-kws: 호출어를 모델 어휘로 바꾸지 못한 경우는 설정을 고치도록 그대로 알린다
        if (message.contains("호출어를")) {
            setPhase(VoicePhase.IDLE, message)
            return
        }
        val lower = message.lowercase(Locale.US)
        if (lower.contains("model") || message.contains("모델")) {
            if (config.wakeMode == Settings.WAKE_MODE_KWS) {
                setPhase(VoicePhase.IDLE, "전용 호출어 모델을 읽지 못했어요 — 설정에서 '전용 호출어 모델 다운로드'를 다시 눌러 주세요")
            } else {
                setPhase(VoicePhase.IDLE, "모델을 읽지 못했어요 — 설정에서 '한국어 모델 다운로드'를 다시 눌러 주세요")
            }
            return
        }
        scheduleWakeRetry()
    }

    private fun scheduleWakeRetry() {
        cancelWakeRetry()
        if (!running || paused || conversation) return
        val delay = backoffMs
        backoffMs = Math.min(BACKOFF_MAX_MS, backoffMs * 2)
        setPhase(VoicePhase.ERROR, "호출어 엔진 오류 — " + fmt(delay / 1000f, 0) + "초 뒤 자동 재시작")
        val r = Runnable {
            wakeRetryRunnable = null
            if (running && !paused && !conversation) startWakeOrIdle()
        }
        wakeRetryRunnable = r
        main.postDelayed(r, delay)
        LogBus.add("호출어", (delay / 1000L).toString() + "초 뒤 자동 재시작 예약")
    }

    private fun cancelWakeRetry() {
        wakeRetryRunnable?.let { main.removeCallbacks(it) }
        wakeRetryRunnable = null
    }

    // ───────────────────────────── 대화 루프 ─────────────────────────────

    private fun isTurnActive(gen: Int): Boolean = running && !paused && conversation && gen == turnGen

    /**
     * v3.6.16-typing-priority: 글자 질문이 시작될 때 진행 중인 음성 대화를 즉시 중단한다 (메인 스레드).
     * 세대(turnGen·requestSeq·whisperGen)를 모두 올려 늦게 도착한 음성 응답·Whisper 결과·TTS 완료 콜백·
     * 지연 듣기를 무효화하고, 마이크(Whisper·구글 인식·바지인)와 낭독·종료음을 정리한다.
     * Whisper 녹음 스레드는 자기 세대 소유권을 finally 에서 스스로 반납한다(강제 해제·중복 해제 없음).
     */
    private fun preemptVoiceForTyped() {
        val wasConversation = conversation
        val inv = TypedPriorityPolicy.invalidate(turnGen, requestSeq, whisperGen)
        turnGen = inv.turnGen
        requestSeq = inv.requestSeq
        whisperGen = inv.whisperGen
        conversation = false
        captureConversation = false
        listeningActive = false
        offlineFallbackArmed = false
        silenceRetries = 0
        wakeRetries = 0
        fragmentRetries = 0
        applyHintDecision(hintState.reset("글자 질문 우선"))
        stopBargeIn()
        cancelRecognitionTimeout()
        cancelWakeRetry()
        main.removeCallbacks(wakeStableCheck)
        destroyRecognizer()
        cancelNotifyAnnouncement(LocalNotifyPoller.ACK_REASON_INTERRUPTED)
        try {
            speaker?.stopSpeaking()
        } catch (t: Throwable) {
            // 무시
        }
        try {
            speaker?.stopEndSound()
        } catch (t: Throwable) {
            // 무시
        }
        hideOverlay()
        LiveTranscriptBus.clear()
        if (running) setPhase(VoicePhase.IDLE, "글자 질문 처리 중…")
        if (wasConversation) LogBus.add("대화", "글자 질문 우선 — 진행 중인 음성 대화를 중단합니다")
    }

    /**
     * v3.6.18-empty-stop: 빈 입력 전송 중단 (메인 스레드).
     *  - 글자 낭독(서비스 Speaker) · 음성 대화/낭독/듣기 · 바지인 · Whisper 녹음 · 구글 SpeechRecognizer ·
     *    호출 응답음 · 종료음 · 오버레이를 모두 멈추고, 세대(turnGen·requestSeq·whisperGen)를 올려
     *    늦게 도착하는 음성 응답 · Whisper 결과 · TTS 완료 콜백 · 지연 듣기가 아무 일도 하지 못하게 한다.
     *  - 글자 질문이 쥔 미디어는 companion 이 이미 1회 놓았다(다른 소유자는 그대로 둠).
     *  - 서비스가 살아 있고 미디어가 비었으면 호출어 대기로 깨끗이 복귀하고 짧은 상태 문구를 남긴다.
     */
    private fun stopAllForEmptySendInternal() {
        val inv = TypedPriorityPolicy.invalidate(turnGen, requestSeq, whisperGen)
        turnGen = inv.turnGen
        requestSeq = inv.requestSeq
        whisperGen = inv.whisperGen
        conversation = false
        captureConversation = false
        listeningActive = false
        offlineFallbackArmed = false
        silenceRetries = 0
        wakeRetries = 0
        fragmentRetries = 0
        applyHintDecision(hintState.reset("빈 전송 중단"))
        stopBargeIn()
        cancelRecognitionTimeout()
        cancelWakeRetry()
        main.removeCallbacks(wakeStableCheck)
        destroyRecognizer()
        cancelNotifyAnnouncement(LocalNotifyPoller.ACK_REASON_INTERRUPTED)
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
        try {
            speaker?.stopSpeaking()
        } catch (t: Throwable) {
            // 무시
        }
        try {
            speaker?.stopEndSound()
        } catch (t: Throwable) {
            // 무시
        }
        hideOverlay()
        LiveTranscriptBus.clear()
        if (!running) return
        if (paused) {
            setPhase(VoicePhase.PAUSED, "일시 중지됨 — 알림의 '다시 듣기'를 누르면 재개")
            return
        }
        if (mediaOwner != null) {
            // 다른 기능(첨부 처리 등)이 미디어를 쥐고 있으면 호출어 대기는 그 기능이 끝난 뒤 시작된다
            setPhase(VoicePhase.IDLE, TypedPriorityPolicy.EMPTY_STOP_STATUS_WAIT_MEDIA)
            return
        }
        startWakeOrIdle()
        if (phase == VoicePhase.WAKEWORD) {
            setPhase(VoicePhase.WAKEWORD, TypedPriorityPolicy.EMPTY_STOP_STATUS)
        }
    }

    private fun beginConversation() {
        if(mediaOwner!=null) return
        if (!running) return
        cancelBootDelay()
        config = Settings.get(this)
        // v3.6.8-context-vad: 새 대화(새 세션) — 이전 검색 힌트를 물려받지 않게 초기화
        applyHintDecision(hintState.reset("새 대화 시작"))
        turnGen++
        val gen = turnGen
        conversation = true
        captureConversation = false
        listeningActive = false
        silenceRetries = 0
        wakeRetries = 0
        fragmentRetries = 0
        // v3.6.3-whisper: 새 대화에서는 다시 Whisper 부터 시도한다
        whisperFallbackInTurn = false
        stopBargeIn()
        cancelRecognitionTimeout()
        cancelWakeRetry()
        main.removeCallbacks(wakeStableCheck)
        try {
            wakeEngine?.stop()
        } catch (t: Throwable) {
            // 무시
        }
        // v3.1-kws: '지금 바로 말하기'로 시작한 경우에도 오버레이를 준비한다
        showOverlayIfNeeded()
        destroyRecognizer()
        cancelNotifyAnnouncement(LocalNotifyPoller.ACK_REASON_INTERRUPTED)
        speaker?.stopSpeaking()
        speaker?.stopEndSound()
        // v3.6.21-fast-listen: 호출 응답음이 실제로 끝나면 최소 꼬리 여유만 두고 바로 듣는다 (Whisper 는 우는 동안 마이크 미리 열기)
        startCueThenSpeechListen(gen)
    }

    /**
     * v3.6.21-fast-listen: 첫 듣기 — 호출 응답음이 실제로 끝나면 최소 꼬리 여유만 두고 바로 듣는다.
     *  - Whisper 경로: 응답음이 우는 동안 마이크·AudioRecord 를 미리 열고 실제 재생 완료 + 60ms 부터 PCM 을 모은다.
     *  - 구글 STT 경로: 실제 재생 완료 + 100ms 뒤 시작. 응답음 끄기·재생 실패면 즉시.
     */
    private fun startCueThenSpeechListen(gen: Int) {
        if (!isTurnActive(gen)) return
        playChimeThenListen(gen, "듣기 준비 중…", "문장을 듣고 있어요")
    }

    /**
     * v3.6.4-whisper-fix: 이번 듣기가 Whisper 경로인가 (설정 켜짐 + 이번 대화에서 구글로 대체되지 않았을 때)
     * v3.6.22-whisper-cooldown: 429(rate_limited) 쿨다운 중이면 false — 첫 듣기부터 응답음 뒤 구글 STT 로 바로 듣는다.
     *   쿨다운이 끝나면(만료) 다음 듣기부터 자동으로 Whisper 를 다시 시도한다.
     */
    private fun usesWhisperCapture(): Boolean =
        WhisperCooldownPolicy.usesWhisper(
            Settings.whisperStt(this),
            whisperFallbackInTurn,
            Settings.whisperCooldownUntil(this),
            System.currentTimeMillis()
        )

    /** v3.6.22-whisper-cooldown: 지금 Whisper 429 쿨다운 중인가 (만료·비정상 값은 정책이 0으로 본다) */
    private fun whisperCooldownLeftMs(): Long =
        WhisperCooldownPolicy.remainingMs(Settings.whisperCooldownUntil(this), System.currentTimeMillis())

    /** v3.6.4-whisper-fix: TTS 안내 뒤 마이크를 다시 열기까지 여유 — Whisper 경로면 220ms */
    private fun postCueGuardMs(): Long = if (usesWhisperCapture()) WHISPER_MIC_GUARD_MS else ONLINE_MIC_GUARD_MS

    /** v3.6.21-fast-listen: 호출 응답음 1회 재생 → 듣기 전환 상태 (메인 스레드 전용 · 완료 처리는 정확히 한 번) */
    private class ChimeListenToken(
        val gen: Int,
        val whisperPath: Boolean,
        val gate: FastListenGate?,
        val preparingStatus: String,
        val listeningStatus: String
    ) {
        var done = false
    }

    /**
     * v3.6.21-fast-listen: 호출 응답음을 틀고 실제 재생이 끝난 뒤 최소 꼬리 여유만 두고 듣기 시작한다.
     *  - Whisper 경로: 응답음이 우는 동안 Whisper 녹음기(마이크 소유권·AudioRecord·NoiseSuppressor)를 미리 열어 두고,
     *    재생 완료 콜백 시각 + [FastListenPolicy.WHISPER_CHIME_TAIL_GUARD_MS](60ms) 부터 PCM 을 모은다.
     *    (그 전까지 들어오는 응답음 꼬리 프레임은 VAD·발화 근거·Whisper 입력 어디에도 넣지 않고 버린다.)
     *  - 구글 SpeechRecognizer 경로: 완료 콜백 시각 + [FastListenPolicy.GOOGLE_CHIME_TAIL_GUARD_MS](100ms) 뒤 시작.
     *  - 응답음 4번 끄기 · 재생 요청 실패: 기다리지 않고 즉시(0ms) 듣는다.
     *  - 재생이 늦게 시작되거나 완료 콜백이 오지 않아도 실제 재생 시작 + WAV 길이 기준으로 연다
     *    (WakeChimePlayer 의 시작 시간 초과·완료 대체 + 여기 최종 안전 마감).
     * @param preparingStatus 응답음이 울리는 동안 보여 줄 상태 문구
     * @param listeningStatus 게이트가 열려 실제 듣기 시작할 때 보여 줄 상태 문구
     */
    private fun playChimeThenListen(gen: Int, preparingStatus: String, listeningStatus: String): Boolean {
        if (!isTurnActive(gen)) return false
        val cfg = config
        val chime = WakeChime.normalizeOption(cfg.wakeChime)
        val chimeVolume = WakeChime.normalizeVolume(cfg.wakeChimeVolume)
        val whisperPath = usesWhisperCapture()
        // v3.6.22-whisper-cooldown: 429 쿨다운 때문에 Whisper 를 건너뛰는 첫 듣기 — 한 줄로 남긴다
        //  (이번 대화의 구글 대체(whisperFallbackInTurn)는 쿨다운이 아니라 이번 대화 사정이므로 로그를 남기지 않는다)
        if (!whisperPath && Settings.whisperStt(this) && !whisperFallbackInTurn) {
            val leftMs = whisperCooldownLeftMs()
            if (leftMs > 0L) LogBus.add("인식", WhisperCooldownPolicy.skipLog(leftMs, Settings.whisperCooldownReason(this)))
        }
        // v3.6.22-whisper-cooldown: 쿨다운이 끝났으면(또는 비정상 값이면) 저장된 종료 시각을 지운다 — 다음 429 때 새로 기록
        if (whisperPath && Settings.whisperCooldownUntil(this) != 0L) Settings.clearWhisperCooldown(this)
        val gate = if (whisperPath) FastListenGate() else null
        val token = ChimeListenToken(gen, whisperPath, gate, preparingStatus, listeningStatus)
        fastListenGate = gate
        pendingAfterGateGen = -1
        pendingAfterGateAction = null
        val played = runCatching {
            WakeChimePlayer.play(this, chime, chimeVolume, onComplete = { onChimeComplete(token, false) })
        }.getOrDefault(false)
        if (whisperPath) {
            // 응답음이 우는 동안 녹음기를 미리 연다 — 게이트가 열릴 때까지 들어오는 PCM 은 버리기만 한다
            launchWhisperCapture(gen, gate)
        }
        setPhase(VoicePhase.PREPARING, preparingStatus)
        LiveTranscriptBus.updatePartial(preparingStatus, lastRmsLevel, lastDbLevel)
        if (played) {
            if (whisperPath) {
                LogBus.add(
                    "인식",
                    "Whisper 빠른 듣기 준비 — 응답음=" + WakeChime.label(chime) + " · " + WakeChime.durationMs(chime) +
                        "ms · 볼륨=" + chimeVolume + " · 응답음이 우는 동안 마이크를 미리 열고 실제 재생 끝 + " +
                        FastListenPolicy.WHISPER_CHIME_TAIL_GUARD_MS + "ms 뒤부터 녹음합니다"
                )
            } else {
                LogBus.add(
                    "인식",
                    "온라인 음성인식 준비 — 응답음=" + WakeChime.label(chime) + " · " + WakeChime.durationMs(chime) +
                        "ms · 볼륨=" + chimeVolume + " · 실제 재생 끝 + " +
                        FastListenPolicy.GOOGLE_CHIME_TAIL_GUARD_MS + "ms 뒤에 마이크를 엽니다"
                )
            }
            // 최종 안전 마감 — WakeChimePlayer 의 완료·실패·시작 감시가 모두 오지 않아도 듣기를 시작한다
            main.postDelayed({ onChimeComplete(token, false) }, FastListenPolicy.hardBackstopDelayMs(whisperPath, chime))
            return true
        }
        // 4번 끄기 · 재생 요청 실패 — 응답음이 없으니 기다리지 않고 바로 듣는다 (게이트는 지금 열린다)
        onChimeComplete(token, true)
        return false
    }

    /** v3.6.21-fast-listen: 응답음이 실제로 끝났을 때(또는 재생되지 않았을 때) 정확히 한 번 — 게이트 열기 · 구글 인식 시작 */
    private fun onChimeComplete(token: ChimeListenToken, immediate: Boolean) {
        if (token.done) return
        token.done = true
        val gen = token.gen
        if (!isTurnActive(gen)) return
        val now = SystemClock.elapsedRealtime()
        if (token.whisperPath) {
            val gate = token.gate ?: return
            // 게이트가 열리는 시각: 실제 재생 완료 + 꼬리 여유. 응답음이 없었으면 지금(0ms).
            val openAt = if (immediate) now else FastListenPolicy.listenAtFromCompletion(true, now)
            gate.openAt(openAt)
            val delayToOpen = Math.max(0L, openAt - now)
            LogBus.add(
                "인식",
                if (immediate) "응답음 없음 → 바로 듣기 (Whisper 마이크 미리 열림)"
                else "응답음 실제 재생 끝 → " + FastListenPolicy.WHISPER_CHIME_TAIL_GUARD_MS +
                    "ms 꼬리 여유 뒤부터 녹음 (Whisper 마이크 미리 열림)"
            )
            // 게이트가 열리면 '듣는 중' 상태로 바꾼다 (그 전에는 '준비 중')
            main.postDelayed({
                if (isTurnActive(gen) && listeningActive && phase == VoicePhase.PREPARING) {
                    setPhase(VoicePhase.RECOGNIZING, token.listeningStatus)
                    LiveTranscriptBus.updatePartial("듣는 중…", lastRmsLevel, lastDbLevel)
                }
            }, delayToOpen)
            // 워밍업 중 준비 실패·DEAD_OBJECT 로 미뤄 둔 처리가 있으면 게이트가 열린 뒤 실행한다
            if (pendingAfterGateGen == gen) {
                val act = pendingAfterGateAction
                pendingAfterGateGen = -1
                pendingAfterGateAction = null
                if (act != null) main.postDelayed({ if (isTurnActive(gen)) act() }, delayToOpen)
            }
        } else {
            LogBus.add(
                "인식",
                if (immediate) "응답음 없음 → 바로 온라인 듣기"
                else "응답음 실제 재생 끝 → " + FastListenPolicy.GOOGLE_CHIME_TAIL_GUARD_MS + "ms 뒤 온라인 듣기 시작"
            )
            if (immediate) {
                if (!listeningActive) startListening(gen)
            } else {
                main.postDelayed({
                    if (isTurnActive(gen) && !listeningActive) startListening(gen)
                }, FastListenPolicy.GOOGLE_CHIME_TAIL_GUARD_MS)
            }
        }
    }

    private var listenStart = 0L
    private var commandAmbient = -1.0

    private fun releaseCue() {
        // v3.6.7-chime-fix: 호출 응답음 재생기 정리 (재생 중이면 멈추고 MediaPlayer 해제 · v3.6.7: 재생 전 WAV 캐시 파일은 남긴다)
        runCatching { WakeChimePlayer.cancel() }
    }

    private fun startListening(gen: Int) {
        if (!isTurnActive(gen)) return
        if (listeningActive) return
        // v3.5.5-wake114-eco: 1.14 호출부 캡처 대화 — 다음 문장도 엔진이 안내 없이 바로 받는다
        if (captureConversation) {
            val eng = wakeEngine as? SherpaKwsWakeEngine
            if (eng != null && eng.captureNext()) {
                listeningActive = true
                setPhase(VoicePhase.RECOGNIZING, "문장을 듣고 있어요")
                showOverlayIfNeeded()
                LogBus.add("인식", "다음 문장 캡처 요청 (1.14 QuietCommand)")
            } else {
                LogBus.add("인식", "명령 캡처 엔진이 응답하지 않아 대화를 끝낼게요")
                finishConversation("명령 캡처 엔진 응답 없음", gen)
            }
            return
        }
        // v3.6.3-whisper: 고정밀 Whisper(서버 /voice/stt) — 설정 켜짐 + 이번 대화에서 실패해 대체되지 않았을 때
        if (usesWhisperCapture()) {
            startWhisperCapture(gen)
            return
        }
        startSpeechRecognizer(gen)
    }

    // ───────────────────────────── v3.6.3-whisper: 16kHz 원음 녹음 → POST /voice/stt ─────────────────────────────

    /** v3.6.11: Whisper 녹음 스레드가 마이크 소유권을 기다리는 최대 시간 (작업 스레드만 대기 · 메인 스레드 차단 금지) */
    private val WHISPER_ACQUIRE_WAIT_MS = 2500L

    /**
     * v3.6.3-whisper: 고정밀 Whisper 용 명령 녹음 시작 (시작음·응답음 + 120ms 여유 뒤 startListening 에서 들어온다).
     *  - 1.14 셔파 오프라인 디코드는 건너뛰고 원음 PCM16 만 모은다.
     *  - 이미 고쳐 둔 CommandEnd 무음 판정(조용한 방 발화 문턱 · 말 끝 2.0초)을 그대로 빌려 쓴다.
     *  - v3.6.11: AudioRecord 소유권은 이 녹음 스레드가 [micOwnership] 게이트로만 얻는다 (동시 점유 0 · 세대 분리).
     */
    private fun startWhisperCapture(gen: Int) {
        if (!isTurnActive(gen)) return
        destroyRecognizer()
        fastListenGate = null
        pendingAfterGateGen = -1
        pendingAfterGateAction = null
        launchWhisperCapture(gen, null)
    }

    /**
     * v3.6.21-fast-listen: Whisper 녹음 스레드를 띄운다. [gate] 가 있으면 응답음이 우는 동안 마이크만 미리 열어 두고,
     * 게이트가 열린 시각부터 PCM 을 모은다 (그 전 프레임은 응답음 꼬리로 보고 버린다).
     *  - gate == null: 응답음·TTS 뒤의 평소 듣기 — 바로 녹음을 모은다 (v3.6.20 그대로).
     */
    private fun launchWhisperCapture(gen: Int, gate: FastListenGate?) {
        if (!isTurnActive(gen)) return
        // 새 녹음 세대 — 이전 녹음 스레드가 남아 있어도 이 세대가 아니면 스스로 멈춘다
        whisperGen++
        val myWhisper = whisperGen
        listenStart = SystemClock.elapsedRealtime()
        listeningActive = true
        showOverlayIfNeeded()
        if (gate == null) {
            setPhase(VoicePhase.RECOGNIZING, "문장을 듣고 있어요")
            LiveTranscriptBus.updatePartial("듣는 중…", lastRmsLevel, lastDbLevel)
        }
        val ambient = if (commandAmbient > 0.0) commandAmbient else 0.0
        val t = Thread { runWhisperCapture(gen, myWhisper, ambient, gate) }
        t.name = "jini-whisper-record"
        whisperThread = t
        t.start()
    }

    /** 이 녹음 세대가 아직 이 대화의 현재 듣기인가 (메인·녹음 스레드 모두에서 읽는다) */
    private fun isWhisperActive(gen: Int, myWhisper: Int): Boolean =
        running && !paused && conversation && gen == turnGen && myWhisper == whisperGen

    /**
     * Whisper 녹음 취소 — read 를 깨우고 녹음 스레드는 스스로 AudioRecord.stop/release + 소유권 해제를 한다 (메인 스레드).
     * v3.6.11: 메인 스레드에서 join 으로 기다리지 않는다 — 다음 경로(구글 인식 등)는 소유권 게이트로 순서를 지킨다.
     */
    private fun stopWhisperCapture() {
        whisperGen++
        val ar = whisperRecord
        if (ar != null) {
            try {
                if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) ar.stop()
            } catch (t: Throwable) {
                // 무시
            }
        }
        whisperThread = null
    }

    /**
     * 녹음 스레드 — AudioRecord 16kHz 모노 PCM16 → CommandEnd 종료 판정 → (즉시 마이크 해제) → 무음 다듬기 → WAV → Whisper 업로드.
     * v3.6.11: 원음이 메모리(pcm)에 확보되면 네트워크 업로드(최대 12초) 전에 AudioRecord 를 release 하고 소유권을 놓는다.
     */
    private fun runWhisperCapture(gen: Int, myWhisper: Int, ambient: Double, gate: FastListenGate?) {
        val pcm = ShortArray(WhisperSttClient.MAX_SAMPLES)
        var total = 0
        var reason = ""
        var activeMs = 0
        var voicedFrames = 0
        var frames = 0
        var deadObject = false
        try {
            // ── 1단계: 녹음 — 이 구간에만 AudioRecord(소유자=WHISPER) 를 쥔다 ──
            val lease = micOwnership.acquire(MicOwner.WHISPER, SystemClock.elapsedRealtime(), WHISPER_ACQUIRE_WAIT_MS)
            if (lease == null) {
                LogBus.add("마이크", "Whisper 마이크 소유권 대기 실패 — " + micOwnership.snapshot() + " → 다시 듣기")
                main.post {
                    if (isWhisperActive(gen, myWhisper)) {
                        listeningActive = false
                        handleSilence(gen)
                    }
                }
                return
            }
            var rec: AudioRecord? = null
            var nsLease: NoiseSuppressorLifecycle? = null
            try {
                val source = if (Settings.micSource(this) == Settings.MIC_SOURCE_VOICE) {
                    MediaRecorder.AudioSource.VOICE_RECOGNITION
                } else {
                    MediaRecorder.AudioSource.MIC
                }
                val minBuf = AudioRecord.getMinBufferSize(
                    WhisperSttClient.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = Math.max(minBuf, WHISPER_FRAME_SAMPLES * 2 * 4)
                val r = AudioRecord(
                    source,
                    WhisperSttClient.SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes
                )
                rec = r
                if (r.state != AudioRecord.STATE_INITIALIZED) {
                    LogBus.add("인식", "Whisper 마이크를 열 수 없어요 → 구글 STT로 대체")
                    main.post { if (isWhisperActive(gen, myWhisper)) onWhisperFailed(gen) }
                    return
                }
                whisperRecord = r
                if (!isWhisperActive(gen, myWhisper)) return
                r.startRecording()
                if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    LogBus.add("인식", "Whisper 마이크 녹음을 시작하지 못했어요 → 구글 STT로 대체")
                    main.post { if (isWhisperActive(gen, myWhisper)) onWhisperFailed(gen) }
                    return
                }
                // v3.6.12 (P2-6): 실제 녹음 객체 수명주기 추적 등록 (release 완료 뒤 finally 에서 해제)
                micOwnership.attachRecord(r)
                // v3.6.13 (P1-3): NoiseSuppressor — NoiseSuppressor.isAvailable() 인 기기에서만 Whisper AudioRecord 세션에 조용히 연결.
                //  지원 안 함 · 생성 실패 · 활성 실패 · 예외 모두 녹음을 막지 않는다 (finally 에서 한 번만 release).
                val nsLife = NoiseSuppressorLifecycle(
                    available = try {
                        NoiseSuppressor.isAvailable()
                    } catch (t: Throwable) {
                        false
                    },
                    create = { sid ->
                        try {
                            NoiseSuppressor.create(sid)
                        } catch (t: Throwable) {
                            null
                        }
                    },
                    enable = { fx ->
                        val ns = fx as NoiseSuppressor
                        try {
                            ns.enabled = true
                            ns.enabled
                        } catch (t: Throwable) {
                            false
                        }
                    },
                    release = { fx -> (fx as NoiseSuppressor).release() }
                )
                nsLease = nsLife
                LogBus.add("마이크", nsLife.attach(r.audioSessionId) + " · 세션=" + r.audioSessionId + " · 세대=" + lease.generation)
                LogBus.add(
                    "마이크",
                    "입력 시작 — Whisper 녹음 · 소유자=" + lease.owner.label + " · 세대=" + lease.generation + " · " + micOwnership.snapshot()
                )
                val level = QuietCommand(ambient)   // 바닥(floorRms)·발화 판정만 빌린다 — 녹음은 원음 그대로
                val end = CommandEnd()
                val frame = ShortArray(WHISPER_FRAME_SAMPLES)
                var lastUiAt = 0L
                // v3.6.21-fast-listen: 응답음이 우는 동안 미리 연 마이크 — 게이트가 열릴 때까지(응답음 실제 끝 + 꼬리 여유)
                // 들어오는 PCM 은 응답음 꼬리이므로 버린다. 이 프레임은 VAD·발화 근거·Whisper 입력 어디에도 들어가지 않는다.
                var warmup = gate != null && !gate.isOpenAt(SystemClock.elapsedRealtime())
                val warmFrame = if (warmup) ShortArray(WHISPER_WARMUP_FRAME_SAMPLES) else null
                var discardedSamples = 0
                if (gate != null && !warmup) {
                    LogBus.add("인식", "게이트가 이미 열려 있어 바로 Whisper 녹음 시작 · 세대=" + lease.generation)
                }
                while (isWhisperActive(gen, myWhisper) && total < WhisperSttClient.MAX_SAMPLES) {
                    if (warmup && gate != null) {
                        // 워밍업: 20ms 씩 읽어 AudioRecord 버퍼를 비우며 게이트가 열리기를 기다린다
                        val nw = r.read(warmFrame!!, 0, warmFrame.size)
                        if (nw <= 0) {
                            if (MicRecoveryPolicy.isDeadObject(nw)) {
                                deadObject = true
                                LogBus.add("마이크", "Whisper 입력 ERROR_DEAD_OBJECT(" + nw + ") — 세대=" + lease.generation + " · 객체를 버리고 다시 듣기(재생성)")
                                break
                            }
                            throw IllegalStateException("Whisper 마이크 " + nw)
                        }
                        val nowWarm = SystemClock.elapsedRealtime()
                        if (!gate.isOpenAt(nowWarm)) {
                            // 아직 응답음 구간 — 그대로 버린다
                            discardedSamples += nw
                            continue
                        }
                        // v3.6.23-stt-timeout-cooldown: 게이트가 이 프레임 도중에 열렸다 — 프레임을 통째로 버리지 않고
                        //  '게이트가 열린 뒤' 부분(샘플 단위)만 남겨 실제 폐기를 '남은 응답음 + 꼬리 여유 60ms' 로 맞춘다
                        //  (통째로 버리던 v3.6.21 은 꼬리 여유에 최대 20ms 가 더 붙어 첫 음절이 잘릴 수 있었다).
                        val keep = FastListenPolicy.boundaryKeepSamples(nw, nowWarm, gate.openAtElapsed)
                        discardedSamples += nw - keep
                        warmup = false
                        val chimeMs = WakeChime.durationMs(WakeChime.normalizeOption(config.wakeChime))
                        LogBus.add(
                            "인식",
                            FastListenPolicy.warmupDiscardLog(
                                discardedSamples * 1000L / WhisperSttClient.SAMPLE_RATE,
                                chimeMs,
                                FastListenPolicy.WHISPER_CHIME_TAIL_GUARD_MS,
                                keep * 1000L / WhisperSttClient.SAMPLE_RATE
                            ) + " — 지금부터 Whisper 녹음 시작 · 세대=" + lease.generation
                        )
                        if (keep > 0) {
                            // 게이트가 열린 뒤의 꼬리 조각 — 버리지 않고 녹음 첫 부분으로 넣는다
                            System.arraycopy(warmFrame, nw - keep, frame, 0, keep)
                            System.arraycopy(frame, 0, pcm, total, keep)
                            total += keep
                            level.apply(frame, keep)
                            val pseudoChars = if (end.voicedFrames > 0) 1 else 0
                            if (end.feed(keep, level.lastRms, level.ambient, pseudoChars, false, level.floorRms)) break
                        }
                        continue
                    }
                    val want = Math.min(frame.size, WhisperSttClient.MAX_SAMPLES - total)
                    val n = r.read(frame, 0, want)
                    if (n <= 0) {
                        // v3.6.11: ERROR_DEAD_OBJECT — 이 세대의 AudioRecord 를 버리고 다음 시도에서 새 객체로 연다
                        if (MicRecoveryPolicy.isDeadObject(n)) {
                            deadObject = true
                            LogBus.add("마이크", "Whisper 입력 ERROR_DEAD_OBJECT(" + n + ") — 세대=" + lease.generation + " · 객체를 버리고 다시 듣기(재생성)")
                            break
                        }
                        throw IllegalStateException("Whisper 마이크 " + n)
                    }
                    System.arraycopy(frame, 0, pcm, total, n)
                    total += n
                    level.apply(frame, n)   // 게인 적용 결과는 버린다 — Whisper 에는 원음을 보낸다
                    // 글자(부분 결과)가 없으니 발화가 감지된 뒤에는 임시 글자 1을 넘겨 '무음 2초' 규칙을 쓰게 한다
                    val pseudoChars = if (end.voicedFrames > 0) 1 else 0
                    val finish = end.feed(n, level.lastRms, level.ambient, pseudoChars, false, level.floorRms)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUiAt >= 200L) {
                        lastUiAt = now
                        val rms = level.lastRms.toFloat()
                        val db = Math.max(0.0, 20.0 * Math.log10(Math.max(level.lastRms, 1.0) / Math.max(level.ambient, 50.0))).toFloat()
                        lastRmsLevel = rms
                        lastDbLevel = db
                        LiveTranscriptBus.updatePartial("듣는 중…", rms, db)
                    }
                    if (finish) break
                }
                if (!deadObject && isWhisperActive(gen, myWhisper)) {
                    reason = end.reason
                    activeMs = end.active / 16
                    voicedFrames = end.voicedFrames
                    frames = end.totalFrames
                    // v3.6.13 (P1-3): 높은 바닥(TV·배경 소음) 발화 끝 판정이 쓰였는지 진단 한 줄
                    if (end.elevatedFloor && end.foregroundLevelRms > 0.0) {
                        LogBus.add(
                            "인식",
                            String.format(
                                Locale.US,
                                "Whisper 종료 판정 — 높은 바닥 모드 · 앞쪽 발화 수준 %.0f · 바닥 %.0f · 배경 복귀 %d프레임 · 사유=%s",
                                end.foregroundLevelRms, if (level.floorRms > 0.0) level.floorRms else ambient, end.returnedFrames, end.reason
                            )
                        )
                    }
                }
            } finally {
                // v3.6.11: 원음이 이미 메모리(pcm)에 확보됐다 — 네트워크 업로드(최대 12초) 전에 AudioRecord 를 즉시 stop/release 하고
                // 소유권을 놓는다 (예전에는 업로드가 끝나야 finally 에서 release 해서 업로드 동안 마이크를 쥐고 있었다).
                val r = rec
                if (r != null) {
                    try {
                        if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
                    } catch (t: Throwable) {
                        // 무시
                    }
                    micOwnership.markStopped(lease.owner, lease.generation)
                    try {
                        // v3.6.13 (P1-3): NoiseSuppressor 는 AudioRecord.release 전에 정확히 한 번 해제
                        nsLease?.close()
                    } catch (t: Throwable) {
                        // 무시
                    }
                    try {
                        r.release()
                    } catch (t: Throwable) {
                        // 무시
                    }
                    micOwnership.detachRecord(r)
                    if (whisperRecord === r) whisperRecord = null
                } else {
                    micOwnership.markStopped(lease.owner, lease.generation)
                }
                micOwnership.release(lease.owner, lease.generation)
                LogBus.add("마이크", "입력 해제 — Whisper 녹음 종료 · 세대=" + lease.generation + " · " + micOwnership.snapshot())
            }
            if (deadObject) {
                main.post {
                    if (isWhisperActive(gen, myWhisper)) {
                        val g = gate
                        if (g != null && !g.isOpenAt(SystemClock.elapsedRealtime()) && pendingAfterGateAction == null) {
                            // v3.6.21-fast-listen: 응답음이 아직 울리는 중 — 게이트가 열린 뒤로 다시 듣기를 미룬다
                            pendingAfterGateGen = gen
                            pendingAfterGateAction = {
                                listeningActive = false
                                handleSilence(gen)
                            }
                            LogBus.add("인식", "Whisper DEAD_OBJECT — 응답음이 끝난 뒤 다시 듣습니다")
                        } else {
                            listeningActive = false
                            handleSilence(gen)
                        }
                    }
                }
                return
            }
            if (!isWhisperActive(gen, myWhisper)) return
            val totalMs = total / 16
            val original = pcm.copyOf(total)
            // v3.6.8-context-vad: 여백을 뺀 실제 음성 근거 (20ms 프레임 · 연속 구간 · 에너지 · 배경 대비 · 꼬리 모양)
            val evidence = WhisperSttClient.analyzeSpeech(original, ambient)
            val trimmed = WhisperSttClient.trimSilencePcm16(original, WhisperSttClient.TRIM_PADDING_MS, ambient)
            val trimmedMs = trimmed.size / 16
            LogBus.add(
                "인식",
                WhisperSttClient.formatRecordLog(reason, totalMs, activeMs, voicedFrames, frames, evidence, trimmedMs)
            )
            if (trimmed.isEmpty()) {
                LogBus.add(
                    "인식",
                    "Whisper 전송 생략 · 사유=말소리 없음(무음 제거 후 0ms) · 녹음 " + totalMs +
                        "ms · 발화 " + voicedFrames + "/" + frames + "프레임 → 올리지 않고 다시 듣기"
                )
                main.post {
                    if (isWhisperActive(gen, myWhisper)) {
                        listeningActive = false
                        handleSilence(gen)
                    }
                }
                return
            }
            val wav = try {
                WhisperSttClient.buildWav16kMono(trimmed)
            } catch (t: Throwable) {
                LogBus.add("인식", "Whisper WAV 만들기 실패 · " + (t.message ?: t.javaClass.simpleName) + " → 구글 STT로 대체")
                main.post { if (isWhisperActive(gen, myWhisper)) onWhisperFailed(gen) }
                return
            }
            // v3.6.8-context-vad: 응답음 꼬리·숨소리·기침·배경 잡음은 Whisper 로 올리지 않는다 ("아" · "오븐 비공자" 헛인식 차단)
            val decision = WhisperSttClient.evaluateSpeech(voicedFrames, activeMs, wav.size, evidence)
            if (!decision.send) {
                LogBus.add(
                    "인식",
                    WhisperSttClient.formatRejectLog(decision, voicedFrames, frames, activeMs, totalMs, trimmedMs, wav.size, evidence)
                )
                main.post {
                    if (isWhisperActive(gen, myWhisper)) {
                        listeningActive = false
                        handleSilence(gen)
                    }
                }
                return
            }
            // v3.6.8-context-vad + v3.6.10-anti-echo: 실패·오류로 오염되지 않은 짧은 키워드 힌트만 보낸다
            // (place_hint ≤40자 · 키워드 ≤32자 · 기본 "" · 힌트 글자 수만 로그)
            val hint = whisperHint
            LogBus.add(
                "인식",
                WhisperSttClient.formatSendLog(decision, trimmedMs, wav.size, hint.length)
            )
            main.post { if (isWhisperActive(gen, myWhisper)) setPhase(VoicePhase.RECOGNIZING, "Whisper 인식 중…") }
            val cfg = Settings.get(this)
            val result = WhisperSttClient.uploadWav(cfg.baseUrl, cfg.token, wav, hint, WHISPER_TIMEOUT_MS)
            // v3.6.22-whisper-cooldown: 429(rate_limited) 때만 다음 대화부터 Whisper 를 건너뛰도록 쿨다운 종료 시각을 저장한다
            //  (빈 발화·짧은 잡음 거르기·시간 초과·연결 실패·404 등은 쿨다운을 걸지 않는다)
            //  서버의 속도 제한은 대화 사정과 무관하므로, 대화가 끊겨 아래 결과 처리를 건너뛰더라도 먼저 기록한다.
            // v3.6.23-stt-timeout-cooldown: 연결 실패·시간 초과가 연속 2회면 3분 쿨다운(429 의 10분은 그대로).
            //  성공하거나 네트워크 실패가 아닌 결과면 연속 카운터를 0으로 되돌린다.
            val nowMs = System.currentTimeMillis()
            val outcome = WhisperCooldownPolicy.afterFailure(
                result.httpCode, result.error, result.retryAfterMs, Settings.whisperNetFailStreak(this), nowMs
            )
            Settings.setWhisperNetFailStreak(this, outcome.streak)
            val cooldownUntil = if (WhisperCooldownPolicy.startsCooldown(outcome)) {
                Settings.setWhisperCooldownUntil(this, outcome.cooldownUntilMs, outcome.reason)
                outcome.cooldownUntilMs
            } else 0L
            // v3.6.10-anti-echo: Whisper 결과가 보낸 힌트의 메아리(부분 문자열/높은 일치율)이고 대비<26dB 면 환각
            //   (실사고 13:54:39: 대비 20.0dB · 200ms 잡음 → 힌트 100자 문장을 그대로 복창)
            val hintEcho = result.ok && !result.noSpeech && result.text.isNotBlank() &&
                WhisperHintPolicy.isHintEcho(result.text, hint, evidence.contrastDb, activeMs)
            main.post {
                if (!isWhisperActive(gen, myWhisper)) return@post
                listeningActive = false
                if (result.ok && !result.noSpeech && result.text.isNotBlank()) {
                    val prov = result.provider.ifEmpty { "whisper" }
                    LogBus.add("인식", "Whisper 결과 (" + prov + " · " + result.latencyMs + "ms): \"" + result.text + "\"")
                    if (hintEcho) {
                        // v3.6.10-anti-echo: 환각(무음 재청취) — 이 문장을 지니에게 보내지 않고 다시 듣는다
                        LogBus.add("대화", "힌트 메아리 의심 — 다시 들을게요")
                        handleSilence(gen)
                        return@post
                    }
                    handleHeard(result.text, gen)
                } else if (result.ok) {
                    // v3.6.4-whisper-fix: no_speech: true · 빈 텍스트는 오류도 발화도 아니다 → 조용히 다시 듣기 (askJini 로 보내지 않는다)
                    val why = if (result.noSpeech) "no_speech" else "빈 텍스트"
                    LogBus.add(
                        "인식",
                        "Whisper 무음 판정 (" + why + " · " + result.provider.ifEmpty { "whisper" } + " · " + result.latencyMs + "ms) → 다시 듣기"
                    )
                    handleSilence(gen)
                } else {
                    LogBus.add("인식", "Whisper 실패(" + result.error + ") → 구글 STT로 대체")
                    if (cooldownUntil > 0L) {
                        // v3.6.22-whisper-cooldown: 429 → 이 대화는 구글 대체로 이어 가고, 다음 "지니야" 호출부터는 쿨다운 동안 Whisper 를 건너뛴다
                        // v3.6.23-stt-timeout-cooldown: 시간 초과·연결 실패 2회 연속도 3분 쿨다운 (사유별 문구)
                        LogBus.add("인식", WhisperCooldownPolicy.startLog(Math.max(0L, cooldownUntil - System.currentTimeMillis()), outcome.reason))
                    } else if (outcome.reason.isEmpty() && WhisperCooldownPolicy.isNetworkFailure(result.httpCode, result.error) && outcome.streak > 0) {
                        // v3.6.23: 아직 1회째 — 다음에 또 연결 실패면 3분 쿨다운이 걸린다는 것을 로그로 남긴다
                        LogBus.add("인식", WhisperCooldownPolicy.streakLog(outcome.streak))
                    }
                    onWhisperFailed(gen)
                }
            }
        } catch (t: Throwable) {
            if (isWhisperActive(gen, myWhisper)) {
                LogBus.add(
                    "인식",
                    "Whisper 녹음 오류 · " + t.javaClass.simpleName + (t.message?.let { " " + it } ?: "") + " → 구글 STT로 대체"
                )
                main.post { if (isWhisperActive(gen, myWhisper)) onWhisperFailed(gen) }
            }
        }
    }

    /**
     * v3.6.3-whisper: Whisper 실패 → 이번 대화는 구글 SpeechRecognizer(ko-KR) 로 대체한다 (메인 스레드).
     * 그마저 네트워크 오류면 기존 onOnlineError → tryOfflineFallback 이 오프라인 1.14 로 이어 간다.
     */
    private fun onWhisperFailed(gen: Int) {
        if (!isTurnActive(gen)) return
        // v3.6.21-fast-listen: 응답음이 아직 울리거나 꼬리 여유 중이면 게이트가 열린 뒤로 구글 대체를 미룬다 (응답음 누출 방지)
        val gate = fastListenGate
        val now = SystemClock.elapsedRealtime()
        if (gate != null && !gate.isOpenAt(now)) {
            if (pendingAfterGateAction == null) {
                pendingAfterGateGen = gen
                pendingAfterGateAction = {
                    main.postDelayed({
                        if (isTurnActive(gen)) onWhisperFailed(gen)
                    }, Math.max(0L, FastListenPolicy.GOOGLE_CHIME_TAIL_GUARD_MS - FastListenPolicy.WHISPER_CHIME_TAIL_GUARD_MS))
                }
                LogBus.add("인식", "Whisper 준비 실패 — 응답음이 끝난 뒤 구글 STT로 대체합니다")
            }
            return
        }
        listeningActive = false
        whisperFallbackInTurn = true
        stopWhisperCapture()
        // v3.6.23-stt-timeout-cooldown: Whisper 실패로 같은 턴에서 구글 STT 로 떨어질 때 — 지금 말을 해야 할지 헷갈리지 않게
        //  '구글 인식으로 전환 중…' 을 짧게 보여 주고, 구글 인식이 실제로 열리면(onReadyForSpeech) 기존 '마이크 준비 중…' 로 돌아간다.
        val takeoverStatus = OnlineSttPolicy.googlePreparingStatus(true)
        setPhase(VoicePhase.PREPARING, takeoverStatus)
        LiveTranscriptBus.updatePartial(takeoverStatus, lastRmsLevel, lastDbLevel)
        startSpeechRecognizer(gen, 0, takeoverStatus)
    }

    /**
     * v3.6.2-online-stt: 온라인 음성인식(Android SpeechRecognizer · 구글 한국어 STT).
     * 시작음·TTS 는 마이크를 열기 전에 이미 끝난 상태다(시작음 누출 방지). QuietCommandAudio PCM 주입은 쓰지 않는다.
     * 결과는 Google STT 가 말이 끝나면 바로 돌려준다 — 1.14 CommandEnd 20초 상한 멈춤이 없다.
     */
    private fun startSpeechRecognizer(gen: Int, attempt: Int = 0, preparingStatus: String = OnlineSttPolicy.googlePreparingStatus(false)) {
        if (!isTurnActive(gen)) return
        if (attempt == 0) destroyRecognizer()   // v3.6.3-whisper: Whisper 녹음이 남아 있으면 정리하고 마이크를 넘겨받는다
        // v3.6.11: 마이크 소유권 게이트 — 이전 경로(Whisper · 호출어 대기)의 AudioRecord.release 가 끝난 뒤에만 구글 인식을 시작한다.
        //          메인 스레드는 대기하지 않고 50ms 간격으로 다시 확인한다 (최대 1초).
        val lease = micOwnership.tryAcquire(MicOwner.SPEECH_RECOGNIZER, SystemClock.elapsedRealtime())
        if (lease == null) {
            val holder = micOwnership.current()?.let { it.owner.label + "·세대=" + it.generation } ?: "없음"
            if (attempt < 20) {
                if (attempt == 0) {
                    LogBus.add("마이크", "마이크 소유권 대기 — 소유자=" + holder + " · 해제 뒤 구글 인식 시작 · " + micOwnership.snapshot())
                }
                listeningActive = true
                main.postDelayed({
                    if (isTurnActive(gen)) {
                        listeningActive = false
                        startSpeechRecognizer(gen, attempt + 1, preparingStatus)
                    }
                }, 50L)
                return
            }
            LogBus.add("마이크", "마이크 소유권 확보 실패 — 소유자=" + holder + " · " + micOwnership.snapshot() + " → 다시 듣기")
            listeningActive = false
            handleSilence(gen)
            return
        }
        listenStart = SystemClock.elapsedRealtime()
        setPhase(VoicePhase.PREPARING, preparingStatus)
        LiveTranscriptBus.updatePartial(preparingStatus, lastRmsLevel, lastDbLevel)
        val r = ensureRecognizer()
        if (r == null) {
            LogBus.add("인식", "이 폰에서 음성 인식(SpeechRecognizer)을 쓸 수 없어요. Google 앱과 마이크 권한을 확인해 주세요.")
            micOwnership.forceRelease(MicOwner.SPEECH_RECOGNIZER)
            if (tryOfflineFallback(gen, "인식기를 쓸 수 없음")) return
            finishConversation("음성 인식을 쓸 수 없어요", gen)
            return
        }
        listeningActive = true
        showOverlayIfNeeded()
        LogBus.add("마이크", "입력 시작 — 구글 음성인식 · 세대=" + lease.generation + " · " + micOwnership.snapshot())
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
        }
        try {
            r.setRecognitionListener(onlineListener(gen))
            r.startListening(intent)
        } catch (t: Throwable) {
            listeningActive = false
            destroyRecognizer()
            LogBus.add("인식", "듣기 시작 실패: " + (t.message ?: t.javaClass.simpleName))
            main.postDelayed({ if (isTurnActive(gen)) handleSilence(gen) }, 400L)
            return
        }
        LogBus.add("인식", "온라인 듣기 시작 · ko-KR · 마이크 열림 · 응답음 끝 + " + FastListenPolicy.GOOGLE_CHIME_TAIL_GUARD_MS + "ms · TTS 안내 끝 + " + ONLINE_MIC_GUARD_MS + "ms")
        armOnlineTimeout(gen)
    }

    /** v3.6.2-online-stt: 온라인 무응답 감시 — 말이 시작·부분 결과가 올 때마다 다시 15초를 센다 (긴 문장을 끊지 않는다) */
    private fun armOnlineTimeout(gen: Int) {
        cancelRecognitionTimeout()
        val timeout = Runnable {
            if (isTurnActive(gen) && listeningActive) {
                listeningActive = false
                LogBus.add("인식", (ONLINE_RECOG_TIMEOUT_MS / 1000L).toString() + "초 동안 아무 반응이 없어 다시 들을게요")
                destroyRecognizer()
                handleSilence(gen)
            }
        }
        recognitionTimeout = timeout
        main.postDelayed(timeout, ONLINE_RECOG_TIMEOUT_MS)
    }

    private fun onlineListener(gen: Int): RecognitionListener = object : RecognitionListener {
        private fun valid() = isTurnActive(gen) && listeningActive
        override fun onReadyForSpeech(params: Bundle?) {
            if (valid()) {
                LogBus.add("인식", "온라인 인식 준비 완료 · " + (SystemClock.elapsedRealtime() - listenStart) + "ms")
                // v3.6.23-stt-timeout-cooldown: 구글 인식이 실제로 열렸다 — '구글 인식으로 전환 중…' 이 남아 있으면 기존 '마이크 준비 중…' 로 되돌린다
                if (phase == VoicePhase.PREPARING && AppState.statusText == OnlineSttPolicy.GOOGLE_TAKEOVER_STATUS) {
                    val baseStatus = OnlineSttPolicy.googlePreparingStatus(false)
                    setPhase(VoicePhase.PREPARING, baseStatus)
                    LiveTranscriptBus.updatePartial(baseStatus, lastRmsLevel, lastDbLevel)
                }
            }
        }
        override fun onBeginningOfSpeech() {
            if (!valid()) return
            LogBus.add("인식", "온라인 말 시작 감지 · " + (SystemClock.elapsedRealtime() - listenStart) + "ms")
            armOnlineTimeout(gen)
        }
        override fun onRmsChanged(rmsdB: Float) {
            if (!valid()) return
            // v3.1-kws: SpeechRecognizer 음량(-2~10 dB)을 RMS 로 바꿔 오버레이에 표시
            val rms = (32767.0 * Math.pow(10.0, (rmsdB - 10.0) / 20.0)).toFloat()
            lastRmsLevel = rms
            lastDbLevel = rmsdB
            LiveTranscriptBus.updateLevel(rms, rmsdB)
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            if (valid()) LogBus.add("인식", "온라인 말 끝 감지 · " + (SystemClock.elapsedRealtime() - listenStart) + "ms")
        }
        override fun onPartialResults(partialResults: Bundle?) {
            if (!valid()) return
            val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
            if (p.isNotEmpty()) {
                LiveTranscriptBus.updatePartial(p, lastRmsLevel, lastDbLevel)
                armOnlineTimeout(gen)
            }
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onResults(results: Bundle?) {
            if (valid()) onOnlineResults(gen, results)
        }
        override fun onError(error: Int) {
            if (valid()) onOnlineError(gen, error)
        }
    }

    /** v3.6.2-online-stt: 온라인 인식 결과 — 비었으면 무음 재시도, 있으면 그대로 handleHeard */
    private fun onOnlineResults(gen: Int, results: Bundle?) {
        listeningActive = false
        cancelRecognitionTimeout()
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
        val confidence = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.firstOrNull() ?: -1f
        destroyRecognizer()
        if (!isTurnActive(gen)) return
        if (text.isEmpty()) {
            LogBus.add("인식", "온라인 결과 없음 (confidence=" + confidence + ") → 다시 듣기")
            handleSilence(gen)
            return
        }
        LogBus.add(
            "인식",
            "온라인 인식 결과 · " + text.length + "자 · confidence=" + confidence +
                " · " + (SystemClock.elapsedRealtime() - listenStart) + "ms"
        )
        handleHeard(text, gen)
    }

    /** v3.6.2-online-stt: 온라인 인식 오류 — 네트워크 오류면 오프라인 1.14 대체(있으면) 또는 안내 후 종료 */
    private fun onOnlineError(gen: Int, code: Int) {
        listeningActive = false
        cancelRecognitionTimeout()
        destroyRecognizer()
        if (!isTurnActive(gen)) return
        LogBus.add("인식", "온라인 인식 오류 코드 " + code + " (" + errorName(code) + ")")
        if (code == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            finishConversation("마이크 권한이 없어요 — 앱 설정에서 마이크 권한을 허용해 주세요", gen)
            return
        }
        if (OnlineSttPolicy.isOnlineUnavailableError(code)) {
            if (tryOfflineFallback(gen, errorName(code))) return
            announceNoNetwork(gen)
            return
        }
        handleSilence(gen)
    }

    /** v3.6.2-online-stt: 인터넷이 없어 온라인 인식이 안 될 때 한 번 안내하고 대화를 끝낸다 */
    private fun announceNoNetwork(gen: Int) {
        val msg = "인터넷 연결이 없어 음성 인식을 못 했어요."
        LogBus.add("대화", msg)
        AppState.lastReply = msg
        setPhase(VoicePhase.SPEAKING, "안내 중…")
        val sp = speaker
        if (sp == null) {
            finishConversation("인터넷 연결 없음", gen)
            return
        }
        sp.speak(msg, config.ttsRate) {
            main.post {
                if (isTurnActive(gen)) finishConversation("인터넷 연결 없음 — 온라인 음성인식 불가", gen)
            }
        }
    }

    /**
     * v3.6.2-online-stt: 온라인 인식이 네트워크·서버 오류로 안 되면, 오프라인 모델이 있을 때만 1.14 오프라인 캡처로
     * 이번 대화를 이어 간다 (엔진이 호출어 없이 바로 캡처 시작 → 결과는 handleCaptureResult 로 돌아온다).
     */
    private fun tryOfflineFallback(gen: Int, why: String): Boolean {
        val cfg = Settings.get(this)
        config = cfg
        val eng = wakeEngine as? SherpaKwsWakeEngine
        val kwsEngine = cfg.wakeMode == Settings.WAKE_MODE_KWS && eng != null
        val modelReady = SherpaModelManager.isReady(this)
        if (!OnlineSttPolicy.canFallbackOffline(true, modelReady, kwsEngine)) {
            LogBus.add(
                "인식",
                "온라인 인식 불가(" + why + ") · 오프라인 모델" + (if (modelReady) " 있음" else " 없음") +
                    (if (kwsEngine) "" else " · KWS 호출어 엔진 아님") + " → 오프라인 전환 못 함"
            )
            return false
        }
        LogBus.add("인식", "온라인 인식 불가(" + why + ") → 오프라인 모델(1.14) 명령 캡처로 이번 대화를 이어갑니다")
        stopBargeIn()
        cancelRecognitionTimeout()
        releaseCue()
        destroyRecognizer()
        try {
            speaker?.stopSpeaking()
        } catch (t: Throwable) {
            // 무시
        }
        listeningActive = false
        conversation = false
        captureConversation = false
        offlineFallbackArmed = true
        setPhase(VoicePhase.WAKEWORD, "오프라인 음성 인식으로 듣는 중…")
        try {
            eng!!.startOfflineCapture(commandAmbient)
        } catch (t: Throwable) {
            offlineFallbackArmed = false
            LogBus.add("인식", "오프라인 전환 실패 · " + t.javaClass.simpleName + " → 호출어 대기로 복귀")
            if (running && !paused) startWakeOrIdle()
        }
        return true
    }

    private fun cancelRecognitionTimeout() {
        recognitionTimeout?.let { main.removeCallbacks(it) }
        recognitionTimeout = null
    }

    private fun handleSilence(gen: Int) {
        if (!isTurnActive(gen)) return
        silenceRetries++
        if (silenceRetries <= MAX_SILENCE_RETRIES) {
            LogBus.add("대화", "무음 — 다시 들을게요 (" + silenceRetries + "/" + MAX_SILENCE_RETRIES + ")")
            main.postDelayed({
                if (isTurnActive(gen) && !listeningActive) startListening(gen)
            }, 400L)
        } else {
            finishConversation("무음이 계속돼 대화를 끝낼게요", gen)
        }
    }

    private fun handleHeard(text: String, gen: Int) {
        if (!isTurnActive(gen)) return
        // v3.6.4-whisper-fix: 빈 텍스트는 발화가 아니다 — AI로 보내지 않고 다시 듣는다
        if (text.isBlank()) {
            LogBus.add("인식", "빈 인식 결과 → 다시 듣기")
            handleSilence(gen)
            return
        }
        AppState.lastHeard = text
        LogBus.add("나", VoicePrivacy.safe(text))
        LiveTranscriptBus.updateFinal(text, lastRmsLevel, lastDbLevel)
        config = Settings.get(this)
        if (isEndPhrase(text, config.endRegex)) {
            LogBus.add("대화", "종료 명령 인식(\"" + VoicePrivacy.safe(text) + "\") → 대기 모드로 돌아가요")
            finishConversation("", gen)
            return
        }
        // v3.6.0-wake-guard: 본문 듣기 중 짧은 호출어 단독("지니야?" · 오인식 "기미야?")은 8095/8096 AI로 보내지 않고 다시 듣는다
        if (WakeWordGuard.isWakeOnly(text, config.wakeWords)) {
            handleWakeOnly(text, gen)
            return
        }
        // v3.6.1-capture-fix: 잘린 1글자·군말 조각("아" · "음" · "ㅇ" 등)은 8095/8096 AI로 보내지 않고 다시 듣는다
        if (WakeWordGuard.isIncompleteFragment(text, captureHadStrongSignal())) {
            handleFragment(text, gen)
            return
        }
        askJini(text, gen)
    }

    /** v3.6.1-capture-fix: 1.14 QuietCommand 캡처에서 소리(발화)가 0.6초 이상 있었는지 (SpeechRecognizer 경로는 false) */
    private fun captureHadStrongSignal(): Boolean {
        if (!captureConversation) return false
        val eng = wakeEngine as? SherpaKwsWakeEngine ?: return false
        return eng.lastCaptureActiveMs >= FRAGMENT_MIN_SIGNAL_MS
    }

    /**
     * v3.6.1-capture-fix: 본문이 1글자 조각·군말("아" · "음" · "ㅇ")로만 들어오면 AI 호출 없이(8095/8096 0회 · 문맥 변화 0)
     * "잘 못 들었어요, 다시 말씀해 주세요." 안내 뒤 바로 다시 듣는다. 연달아 MAX_FRAGMENT_RETRIES 번까지 다시 듣고,
     * 그 뒤에도 또 조각이면 대화를 끝낸다(무한 반복 없음).
     */
    private fun handleFragment(text: String, gen: Int) {
        if (!isTurnActive(gen)) return
        fragmentRetries++
        if (fragmentRetries > MAX_FRAGMENT_RETRIES) {
            LogBus.add("대화", "너무 짧은 인식(\"" + VoicePrivacy.safe(text) + "\")이 계속돼 대화를 끝낼게요")
            finishConversation("", gen)
            return
        }
        LogBus.add("대화", "너무 짧은 인식(\"" + VoicePrivacy.safe(text) + "\") — 다시 들을게요")
        setPhase(VoicePhase.RECOGNIZING, "다시 말씀해 주세요")
        LiveTranscriptBus.updatePartial("다시 말씀해 주세요", lastRmsLevel, lastDbLevel)
        val cfg = config
        val sp = speaker
        if (sp == null) {
            main.postDelayed({ if (isTurnActive(gen)) startListening(gen) }, 150L)
            return
        }
        // v3.6.4-whisper-fix: Whisper 경로면 안내 TTS 꼬리가 섞이지 않게 220ms 여유
        val guardMs = postCueGuardMs()
        sp.speak(FRAGMENT_PROMPT, cfg.ttsRate) {
            main.postDelayed({ if (isTurnActive(gen)) startListening(gen) }, guardMs)
        }
    }

    /**
     * v3.6.0-wake-guard: 본문 듣기 중 짧은 호출어 단독이 들리면 AI 호출 없이(문맥 삭제 0 · API 0회) 응답음을 울리고
     * 바로 질문을 다시 듣는다. 호출어만 연달아 들리면 MAX_WAKE_RETRIES 번까지 다시 듣고 대화를 끝낸다.
     */
    private fun handleWakeOnly(text: String, gen: Int) {
        if (!isTurnActive(gen)) return
        wakeRetries++
        if (wakeRetries > MAX_WAKE_RETRIES) {
            LogBus.add("대화", "본문 중 호출어 인식(\"" + VoicePrivacy.safe(text) + "\") → 호출어만 계속 들려 대화를 끝낼게요")
            finishConversation("", gen)
            return
        }
        LogBus.add("대화", "본문 중 호출어 인식(\"" + VoicePrivacy.safe(text) + "\") → 질문 다시 듣기")
        // v3.6.21-fast-listen: 응답음이 실제로 끝나면 최소 꼬리 여유만 두고 바로 다시 듣는다
        playChimeThenListen(gen, "다시 말씀해 주세요", "다시 말씀해 주세요")
    }

    /** v3.5.9-bargein-end: 종료어 판정은 EndCommandMatcher(순수 Kotlin · 단위시험 가능)에 맡긴다 */
    private fun isEndPhrase(text: String, regex: String): Boolean {
        if (!EndCommandMatcher.isValidRegex(regex)) {
            LogBus.add("대화", "종료어 정규식이 올바르지 않아 기본 종료어로 판단합니다: " + regex)
        }
        return EndCommandMatcher.isEnd(text, regex)
    }

    private fun askJini(text: String, gen: Int) {
        val cfg = config
        silenceRetries = 0
        wakeRetries = 0
        fragmentRetries = 0
        // v3.6.3-whisper: 다음 발화의 Whisper 힌트는 답변 도착 때 hintState 가 정한다
        val seq = ++requestSeq
        thinkingStartedAt = SystemClock.elapsedRealtime()
        setPhase(VoicePhase.THINKING, "지니가 생각 중…")
        val session = Settings.sessionId(this)
        executor?.execute {
            val request = if (SchedulePanel.isSchedule(text)) text else runCatching { AnswerGuide.request(text) }.getOrDefault(text)
            // v3.6.17-url-loc: 설정이 켜져 있고 위치 권한이 있으면 마지막 위치를 함께(없으면 null → 생략)
            val loc = runCatching { ClientLocation.lastKnownIfAllowed(this) }.getOrNull()
            val reply = JiniClient.ask(cfg.baseUrl, cfg.token, request, session, cfg.detailedDiagnostics, loc?.first, loc?.second)
            val presentation = runCatching { AnswerGuide.answer(text,reply.text) }
                .getOrElse { arrayOf(reply.text,reply.text) }
            main.post {
                // v3.6.16-typing-priority: 글자 질문이 음성 대화를 중단했으면 늦게 온 음성 응답은 버린다
                if (!TypedPriorityPolicy.isVoiceReplyCurrent(seq, gen, requestSeq, turnGen, running, paused, conversation)) return@post
                if (reply.error.isNotEmpty()) {
                    // v3.6.8-context-vad: 통신 오류는 직전 정상 힌트를 덮어쓰지 않는다
                    // v3.6.9-final: reply.text 에 세션 리셋 문구("질문을 처음부터 다시 말씀해 주세요.")가 있으면 초기화로 판단
                    applyHintDecision(hintState.onReply(text, "", replyOk = false, replyText = reply.text))
                    LogBus.add("8095", "오류: " + reply.error)
                    AppState.answerQuestion = text
                    AppState.lastReply = "(" + reply.error + ")"
                    val spoken = if (reply.errorSpeech.isNotEmpty()) reply.errorSpeech else "지니한테 연결하지 못했어요."
                    speakReply(spoken, gen)
                } else {
                    // v3.6.8-context-vad: 정상 대화/검색이면 교체 · 검색 실패/잘린 인식/세션 리셋이면 유지·초기화
                    // v3.6.9-final: 서버 구조화 상태(quality · evidence_fallback · no_new_place · no_evidence · error · place_hint)를 함께 넘긴다
                    applyHintDecision(
                        hintState.onReply(
                            text,
                            presentation[1],
                            replyOk = true,
                            replyText = reply.text,
                            serverHint = reply.sttHint,
                            status = reply.status
                        )
                    )
                    AppState.answerQuestion = AnswerGuide.question(text)
                    AppState.lastReply = (if(reply.paidAnswer) "GPT 유료 답변\n\n" else "") + presentation[0] + reply.evidence
                    LogBus.add(if(reply.paidAnswer) "지니 GPT" else "지니", presentation[0])
                    speakReply(presentation[1], gen)
                }
            }
        }
    }

    private fun speakReply(text: String, gen: Int) {
        if (!isTurnActive(gen)) return
        val cfg = config
        // v3.6.3-whisper: 다음 발화의 Whisper 힌트는 askJini 응답 처리 때 hintState 가 정한다 (v3.6.8)
        setPhase(VoicePhase.SPEAKING, "답변 중…")
        // v3.5.9-bargein-end: 답변을 읽는 동안 "지니야" 하면 바로 멈추고 다시 듣는다
        startBargeIn()
        // v3.6.4-whisper-fix: Whisper 경로면 답변 TTS 꼬리가 섞이지 않게 220ms 여유 (구글 STT 는 120ms 그대로)
        val guardMs = postCueGuardMs()
        speaker?.speak(text, cfg.ttsRate) {
            // v3.6.2-online-stt: TTS 가 끝난 뒤 +120ms 여유 뒤에 마이크를 연다 (답변 꼬리가 다음 인식에 섞이지 않게)
            main.postDelayed({
                if (isTurnActive(gen)) {
                    stopBargeIn()
                    startListening(gen)
                }
            }, guardMs)
        }
    }

    // ───────────────────────────── v3.5.9-bargein-end: 답변 중 중단(바지인) ─────────────────────────────

    /** 답변 낭독이 시작될 때 호출어("지니야") 감시를 켠다 — 전용 호출어 모델이 없으면 조용히 생략. */
    private fun startBargeIn() {
        if (mediaOwner != null) return
        if (!Settings.bargeInEnabled(this)) return
        if (!KwsModelManager.isReady(this)) {
            if (!bargeInUnavailableLogged) {
                bargeInUnavailableLogged = true
                LogBus.add("호출어", "답변 중 중단(바지인) 생략 — 전용 호출어 모델이 없어요")
            }
            return
        }
        // 마이크가 겹치지 않게 이전 감시를 먼저 완전히 내린다
        stopBargeIn()
        // SpeechRecognizer 경로: 결과를 받은 뒤 마이크를 쥐고 있을 수 있어 바지인 감시 전에 놓아 준다
        if (!captureConversation) {
            try {
                destroyRecognizer()
            } catch (t: Throwable) {
                // 무시
            }
        }
        val listener = BargeInListener(applicationContext, { keyword, detail ->
            handleBargeIn(turnGen, keyword, detail)
        }, micOwnership)
        bargeIn = listener
        val started = try {
            listener.start()
        } catch (t: Throwable) {
            LogBus.add("호출어", "답변 중 중단 대기 시작 실패 · " + t.javaClass.simpleName)
            false
        }
        if (!started) {
            bargeIn = null
            try {
                listener.stop()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /** 바지인 감시를 멈추고 마이크를 놓는다 (다음 듣기 · 대화 종료 · 일시중지 · 서비스 정지 전에 항상 호출). */
    private fun stopBargeIn() {
        val l = bargeIn
        bargeIn = null
        if (l != null) {
            try {
                l.stop()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /** 답변 낭독 중 "지니야" 감지 (메인 스레드) — TTS 즉시 정지 → 응답음 → 바로 다시 듣기 */
    private fun handleBargeIn(gen: Int, keyword: String, detail: String) {
        if (!isTurnActive(gen)) return
        if (phase != VoicePhase.SPEAKING) return
        stopBargeIn()
        // TTS 즉시 정지 — stopSpeaking 이 완료 콜백을 지워 다음 듣기가 중복으로 열리지 않는다
        try {
            speaker?.stopSpeaking()
        } catch (t: Throwable) {
            // 무시
        }
        LogBus.add("호출어", "답변 중 중단(\"" + keyword + "\") → 다시 듣기")
        if (detail.isNotEmpty()) LogBus.add("호출어", "중단 근거 · " + detail)
        // 선택한 호출 응답음(또는 짧은 준비음)을 울린 뒤 실제 재생이 끝나면 바로 다음 문장을 듣는다
        // v3.6.21-fast-listen: 응답음이 우는 동안 Whisper 녹음기를 미리 열고 실제 완료 + 60ms 부터 모은다
        playChimeThenListen(gen, "다시 말씀해 주세요", "다시 말씀해 주세요")
    }

    /**
     * v3.6.8-context-vad: 힌트 갱신 결과를 Whisper 힌트 스냅샷에 반영하고 진단 로그를 한 줄 남긴다.
     *  - 힌트 원문은 로그에 쓰지 않는다 (글자 수만) · REPLACED/KEPT/RESET 여부와 사유만 기록.
     *  - 초기화는 지울 힌트가 있을 때만 로그를 남긴다 (호출어 대기마다 반복 로그 방지).
     */
    private fun applyHintDecision(d: HintDecision) {
        val had = whisperHint.isNotEmpty()
        whisperHint = d.hint
        when (d.action) {
            HintAction.REPLACED -> LogBus.add("인식", "Whisper 힌트 교체 · " + d.reason + " · " + d.length + "자")
            HintAction.KEPT -> LogBus.add("인식", "Whisper 힌트 유지 · " + d.reason + " · " + d.length + "자")
            HintAction.RESET -> if (had) LogBus.add("인식", "Whisper 힌트 초기화 · " + d.reason)
            HintAction.NONE -> {}
        }
    }

    private fun finishConversation(reason: String, gen: Int) {
        if (gen != turnGen) return
        turnGen++
        // v3.6.8-context-vad: 대화 종료 — 이전 검색 힌트가 다음 새 대화로 유입되지 않게 초기화
        applyHintDecision(hintState.reset("대화 종료"))
        conversation = false
        captureConversation = false
        listeningActive = false
        wakeRetries = 0
        fragmentRetries = 0
        stopBargeIn()
        cancelRecognitionTimeout()
        cancelWakeRetry()
        destroyRecognizer()
        speaker?.stopSpeaking()
        if (reason.isNotEmpty()) LogBus.add("대화", reason)
        if (!running) {
            setPhase(VoicePhase.STOPPED, "꺼져 있음")
            return
        }
        if (paused) {
            setPhase(VoicePhase.PAUSED, "일시 중지됨 — 알림의 '다시 듣기'를 누르면 재개")
            return
        }
        val cfg = Settings.get(this)
        config = cfg
        // v3.6.11: 대화 종료 직후 호출 대기 복귀 — 입력 0 초기 재연결 간격을 단축 대상으로 표시
        returnFromConversation = true
        if (cfg.playEndSound) {
            endSoundStartedAt = SystemClock.elapsedRealtime()
            setPhase(VoicePhase.END_SOUND, "종료음 재생 후 호출어 대기로 돌아가요")
            speaker?.playEndSound {
                if (running && !paused && !conversation) startWakeOrIdle()
            }
        } else {
            startWakeOrIdle()
        }
    }

    // ───────────────────────────── v3.5.5-wake114-eco: 1.14 호출부 캡처 연결 ─────────────────────────────

    /** SherpaKwsWakeEngine(1.14 호출부 캡처) → VoiceService 다리 */
    private val captureHost = object : WakeCaptureHost {
        override fun onWakeAccepted(keyword: String, ambient: Double): Boolean = engineWakeAccepted(keyword, ambient)

        override fun speakPrompt(text: String, done: () -> Unit) {
            main.post {
                val sp = speaker
                // v3.6.16-typing-priority: 글자 질문이 우선 점유한 뒤 늦게 온 안내 낭독은 글자 답변을 덮지 않는다
                if (sp == null || !running || mediaOwner != null || !conversation) {
                    done()
                    return@post
                }
                sp.speak(text, config.ttsRate) { done() }
            }
        }

        override fun cancelPrompt() {
            main.post {
                // v3.6.16-typing-priority: 글자 질문 점유 중 늦게 온 취소가 글자 답변 낭독을 멈추지 않는다
                if (mediaOwner != null || !conversation) return@post
                try {
                    speaker?.stopSpeaking()
                } catch (t: Throwable) {
                    // 무시
                }
            }
        }

        override fun onCaptureInfo(info: String, rms: Double, partial: String) {
            engineCaptureInfo(info, rms, partial)
        }

        override fun onCommandResult(text: String) {
            main.post { handleCaptureResult(text) }
        }

        override fun onCaptureUnavailable(keyword: String, ambient: Double) {
            main.post { fallbackToSpeechRecognizer(keyword, ambient) }
        }
    }

    /** 엔진 스레드 → 메인 스레드 동기 호출 (호출 수락 여부를 엔진이 기다린다) */
    private fun engineWakeAccepted(keyword: String, ambient: Double): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return acceptCaptureWake(keyword, ambient, -1L)
        // v3.6.12 (P2-5): 이번 수락 요청의 세대 번호 — 700ms 안에 메인 스레드가 못 받으면 무효화되어
        //             뒤늦게 실행된 수락 요청은 대화를 시작하지 않는다
        val gen = acceptGate.next()
        val latch = CountDownLatch(1)
        val ok = booleanArrayOf(false)
        main.post {
            try {
                if (acceptGate.isCurrent(gen)) ok[0] = acceptCaptureWake(keyword, ambient, gen)
            } finally {
                latch.countDown()
            }
        }
        val answered = try {
            latch.await(700L, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!answered) {
            // 대기 만료 — 메인 스레드에 남은 이 세대의 수락 요청을 무효화한다
            acceptGate.invalidate(gen)
            LogBus.add("호출어", "호출 수락 대기 700ms 만료 — 지연 실행될 수락 요청 무효화 · 세대=" + gen)
            return false
        }
        return ok[0]
    }

    /** 1.14 호출 감지 수락 — 대화 상태를 만들지만 엔진은 멈추지 않는다 (엔진이 계속 안내·캡처) */
    private fun acceptCaptureWake(keyword: String, ambient: Double, acceptGen: Long): Boolean {
        // v3.6.12 (P2-5): 기다리는 동안 다음 요청이 시작됐거나(세대 변경) 만료된 요청이면 수락하지 않는다
        if (acceptGen >= 0L && !acceptGate.isCurrent(acceptGen)) return false
        if (mediaOwner != null) return false
        // v3.6.2-online-stt: 온라인 인식 네트워크 오류로 오프라인 1.14 캡처에 넘어가는 강제 호출은 한 번만 받는다
        val forced = offlineFallbackArmed
        offlineFallbackArmed = false
        if (!running || paused) return false
        if (!forced && (conversation || phase != VoicePhase.WAKEWORD)) return false
        if (forced && conversation) return false
        val cfg = Settings.get(this)
        config = cfg
        val now = SystemClock.elapsedRealtime()
        if (!forced) {
            if (now - lastWakeAt < (cfg.cooldownSec * 1000f).toLong()) return false
            if (WakeMatcher.normalize(keyword).isEmpty()) return false
        }
        commandAmbient = ambient
        lastWakeAt = now
        cancelBootDelay()
        turnGen++
        conversation = true
        captureConversation = true
        listeningActive = true
        silenceRetries = 0
        wakeRetries = 0
        fragmentRetries = 0
        stopBargeIn()
        cancelRecognitionTimeout()
        cancelWakeRetry()
        main.removeCallbacks(wakeStableCheck)
        destroyRecognizer()
        try {
            speaker?.stopSpeaking()
        } catch (t: Throwable) {
            // 무시
        }
        try {
            speaker?.stopEndSound()
        } catch (t: Throwable) {
            // 무시
        }
        showOverlayIfNeeded()
        setPhase(VoicePhase.PREPARING, "듣기 준비 중…")
        try {
            LiveTranscriptBus.onWakeDetected(keyword, 0f, 0f)
        } catch (t: Throwable) {
            // 무시
        }
        LogBus.add(
            "호출어",
            (if (forced) "온라인 오류 대체 → " else "감지! \"" + keyword + "\" → ") +
                "1.14 호출부 명령 캡처 시작 (안내 + LeadIn 160ms · 배경 " + fmt(ambient.toFloat(), 1) + ")"
        )
        return true
    }

    /** 엔진 스레드의 캡처 진행 상태 → 메인에서 상태·오버레이 갱신 (250ms 스로틀) */
    private fun engineCaptureInfo(info: String, rms: Double, partial: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastCaptureInfoAt < 250L) return
        lastCaptureInfoAt = now
        main.post {
            if (!captureConversation || !conversation || paused) return@post
            // 캡처가 끝나 답변(THINKING/SPEAKING)으로 넘어간 뒤 뒤늦게 도착한 상태 갱신은 버린다
            if (phase != VoicePhase.RECOGNIZING && phase != VoicePhase.PREPARING) return@post
            AppState.update(VoicePhase.RECOGNIZING, info)
            val db = if (rms > 0.0) 20.0 * Math.log10(Math.max(rms, 1.0) / Math.max(commandAmbient, 50.0)) else 0.0
            LiveTranscriptBus.updatePartial(if (partial.isEmpty()) "듣는 중…" else partial, rms.toFloat(), db.toFloat())
        }
    }

    /** 1.14 캡처 결과 처리 (메인 스레드) — 빈 결과는 무음 재시도, 있으면 handleHeard 로 */
    private fun handleCaptureResult(text: String) {
        if (!captureConversation || !conversation) return
        val gen = turnGen
        if (!isTurnActive(gen)) return
        listeningActive = false
        cancelRecognitionTimeout()
        LogBus.add("인식", "명령 캡처 종료 · " + (if (text.isEmpty()) "결과 없음" else text.length.toString() + "자"))
        if (text.isEmpty()) {
            handleSilence(gen)
        } else {
            handleHeard(text, gen)
        }
    }

    /** 한국어 인식 모델을 열지 못했을 때 — 기존 SpeechRecognizer 대화로 넘긴다 */
    private fun fallbackToSpeechRecognizer(keyword: String, ambient: Double) {
        if (mediaOwner != null || !running || paused || conversation || phase != VoicePhase.WAKEWORD) return
        commandAmbient = ambient
        lastWakeAt = SystemClock.elapsedRealtime()
        LogBus.add("호출어", "1.14 명령 캡처를 쓸 수 없어 기존 SpeechRecognizer 대화로 전환")
        beginConversation()
    }

    // ───────────────────────────── v3.5.5-wake114-eco: 자동 주소 전환 네트워크 감시 ─────────────────────────────

    /** 자동 주소 전환 설정에 따라 네트워크 변경 콜백을 등록/해제한다 (변경 때만 내부 /health 재확인). */
    private fun syncAutoUrlNetworkCallback() {
        val want = running && Settings.autoUrlEnabled(this)
        if (want && autoUrlNetworkCallback == null) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        LogBus.add("주소", "네트워크 연결 변경 감지 → 자동 주소 확인")
                        AutoUrl.refreshAsync(applicationContext, "네트워크 연결")
                    }

                    override fun onLost(network: Network) {
                        LogBus.add("주소", "네트워크 끊김 감지 → 자동 주소 확인")
                        AutoUrl.refreshAsync(applicationContext, "네트워크 끊김")
                    }

                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        // 신호 세기 등 빈번한 변화는 무시 (onAvailable/onLost 때만 확인)
                    }
                }
                cm.registerNetworkCallback(NetworkRequest.Builder().build(), cb)
                autoUrlNetworkCallback = cb
            } catch (t: Throwable) {
                LogBus.add("주소", "네트워크 감시 등록 실패 · " + t.javaClass.simpleName)
                autoUrlNetworkCallback = null
            }
        } else if (!want && autoUrlNetworkCallback != null) {
            unregisterAutoUrlNetworkCallback()
        }
    }

    private fun unregisterAutoUrlNetworkCallback() {
        val cb = autoUrlNetworkCallback
        autoUrlNetworkCallback = null
        if (cb != null) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    // ───────────────────────────── v3.6.11: 시스템 녹음 상태 진단 (API 29+) ─────────────────────────────

    /**
     * AudioManager.registerAudioRecordingCallback — 다른 앱이 마이크를 열거나 시스템이 이 앱을 무음 처리하면
     * [마이크] 로그로 남긴다 (원인 분류: 다른 앱 점유 vs 시스템 무음 vs 장치 문제). 토큰·원음 없음.
     */
    private fun registerMicCallback() {
        if (Build.VERSION.SDK_INT < 29 || micCallback != null) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val cb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    val list = configs ?: emptyList()
                    // v3.6.12 (P2-3): 목록의 첫 번째 녹음 설정을 내 것으로 간주하지 않는다 —
                    // 내 AudioRecord(attachedRecord/whisperRecord)의 activeRecordingConfiguration 과 같은 세션인 것만 내 설정이다.
                    var ownCfg: AudioRecordingConfiguration? = null
                    if (Build.VERSION.SDK_INT >= 29) {
                        val own = (micOwnership.attachedRecord() as? AudioRecord) ?: whisperRecord
                        try {
                            ownCfg = own?.activeRecordingConfiguration
                        } catch (t: Throwable) {
                            ownCfg = null
                        }
                    }
                    var mySilenced: Boolean? = null
                    var mySource = -1
                    var mineInList = false
                    if (ownCfg != null) {
                        try {
                            mySilenced = ownCfg.isClientSilenced
                            mySource = ownCfg.clientAudioSource
                        } catch (t: Throwable) {
                            mySilenced = null
                            mySource = -1
                        }
                        for (c in list) {
                            try {
                                if (c.clientAudioSessionId == ownCfg.clientAudioSessionId) {
                                    mineInList = true
                                    break
                                }
                            } catch (t: Throwable) {
                                // 다른 앱의 녹음 설정은 비교할 수 없다
                            }
                        }
                    }
                    val silenced = if (ownCfg == null) "내 녹음 없음" else (mySilenced?.toString() ?: "확인불가")
                    val src = if (mySource >= 0) audioSourceValueLabel(mySource) else "-"
                    LogBus.add(
                        "마이크",
                        "시스템 녹음 상태 변경 — 녹음 앱 " + list.size + "개 · 내 설정 목록에 " + (if (mineInList) "있음" else "없음") +
                            " · 내 무음=" + silenced + " · 내 입력=" + src +
                            " · " + micOwnership.snapshot()
                    )
                }
            }
            // 콜백은 메인 Handler 로 받는다 (API 29+ 공개 오버로드: AudioRecordingCallback, Handler)
            am.registerAudioRecordingCallback(cb, main)
            micCallback = cb
        } catch (t: Throwable) {
            LogBus.add("마이크", "녹음 상태 콜백 등록 실패 · " + t.javaClass.simpleName)
        }
    }

    private fun unregisterMicCallback() {
        val cb = micCallback
        micCallback = null
        if (cb != null && Build.VERSION.SDK_INT >= 29) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                if (am != null && cb is AudioManager.AudioRecordingCallback) am.unregisterAudioRecordingCallback(cb)
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    private fun audioSourceValueLabel(source: Int): String = when (source) {
        MediaRecorder.AudioSource.MIC -> "MIC(" + source + ")"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION(" + source + ")"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION(" + source + ")"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER(" + source + ")"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED(" + source + ")"
        else -> "SOURCE(" + source + ")"
    }

    // ───────────────────────────── SpeechRecognizer ─────────────────────────────

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return null
        return try {
            val created = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer = created
            created
        } catch (t: Throwable) {
            LogBus.add("인식", "SpeechRecognizer 생성 실패: " + (t.message ?: t.javaClass.simpleName))
            null
        }
    }

    private fun destroyRecognizer() {
        releaseCue()
        // v3.6.3-whisper: Whisper 녹음 스레드·AudioRecord 도 함께 정리 (메인 스레드에서만 불린다)
        stopWhisperCapture()
        val r = recognizer
        recognizer = null
        if (r != null) {
            try {
                r.cancel()
            } catch (t: Throwable) {
                // 무시
            }
            try {
                r.destroy()
            } catch (t: Throwable) {
                // 무시
            }
        }
        // v3.6.12 (P2-4): cancel/destroy 로 구글 인식기를 먼저 멈춘 뒤에 소유권을 해제한다
        // (v3.6.11 은 소유권부터 강제 해제해서 다음 경로가 아직 cancel 중인 인식기와 잠시 겹칠 수 있었다)
        micOwnership.forceRelease(MicOwner.SPEECH_RECOGNIZER)
    }

    private fun errorName(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "마이크 오류"
        SpeechRecognizer.ERROR_CLIENT -> "클라이언트 오류"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한 없음"
        SpeechRecognizer.ERROR_NETWORK -> "네트워크 오류"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 시간 초과"
        SpeechRecognizer.ERROR_NO_MATCH -> "무음·못 알아들음"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "인식기 사용 중"
        SpeechRecognizer.ERROR_SERVER -> "인식 서버 오류"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말이 없음"
        else -> "알 수 없음"
    }

    // ───────────────────────────── 점검(헬스체크) ─────────────────────────────

    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                healthCheck()
            } catch (t: Throwable) {
                LogBus.add("점검", "점검 중 오류: " + (t.message ?: t.javaClass.simpleName))
            }
            main.postDelayed(this, WATCHDOG_MS)
        }
    }

    private fun healthCheck() {
        if(mediaOwner!=null) return
        val wl = wakeLock
        if (wl != null && !wl.isHeld) {
            try {
                wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            } catch (t: Throwable) {
                // 무시
            }
        }
        if (paused) return
        val now = SystemClock.elapsedRealtime()
        when (phase) {
            VoicePhase.WAKEWORD -> {
                if (wakeEngine?.isActive() != true) {
                    LogBus.add("점검", "호출어 엔진이 꺼져 있어 다시 시작합니다")
                    try {
                        wakeEngine?.stop()
                    } catch (t: Throwable) {
                        // 무시
                    }
                    scheduleWakeRetry()
                }
            }
            VoicePhase.THINKING -> {
                if (now - thinkingStartedAt > THINKING_TIMEOUT_MS) {
                    LogBus.add("점검", "답장이 너무 오래 걸려 다시 들을게요")
                    requestSeq++
                    speaker?.stopSpeaking()
                    startListening(turnGen)
                }
            }
            VoicePhase.END_SOUND -> {
                if (now - endSoundStartedAt > END_SOUND_TIMEOUT_MS) {
                    LogBus.add("점검", "종료음이 멈춘 것 같아 호출어 대기로 돌아갑니다")
                    speaker?.stopEndSound()
                    conversation = false
                    startWakeOrIdle()
                }
            }
            VoicePhase.ERROR -> {
                if (wakeRetryRunnable == null) scheduleWakeRetry()
            }
            else -> {
                // IDLE 등은 대기
            }
        }
    }

    // ───────────────────────────── WakeLock ─────────────────────────────

    private fun acquireWakeLockIfNeeded() {
        if (!Settings.wakeLock(this)) {
            releaseWakeLock()
            return
        }
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "JiniVoice:VoiceLoop")
            wl.setReferenceCounted(false)
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
            wakeLock = wl
            LogBus.add("서비스", "화면 꺼져도 계속 듣기(WakeLock) 켬")
        } catch (t: Throwable) {
            LogBus.add("서비스", "WakeLock 사용 불가: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun releaseWakeLock() {
        val wl = wakeLock
        wakeLock = null
        if (wl != null) {
            try {
                if (wl.isHeld) wl.release()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    // ───────────────────────────── 알림 ─────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // v2.0: 앱 이름을 'AI음성비서'로 바꿈 — 이미 만든 알림 채널도 이름이 갱신되도록 매번 createNotificationChannel 호출
            val ch = NotificationChannel(CHANNEL_ID, "AI음성비서 상태", NotificationManager.IMPORTANCE_LOW)
            ch.description = "호출어 대기·대화 상태 표시"
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String, p: VoicePhase): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPi = PendingIntent.getActivity(this, 0, openIntent, flags)
        val pausePi = PendingIntent.getService(
            this, 1,
            Intent(this, VoiceService::class.java).setAction(ACTION_TOGGLE_PAUSE), flags
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, VoiceService::class.java).setAction(ACTION_STOP), flags
        )
        val pauseLabel = if (p == VoicePhase.PAUSED) "다시 듣기" else "일시 중지"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("AI음성비서 · " + p.badge)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentPi)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, pauseLabel, pausePi)
            .addAction(0, "중지", stopPi)
            .build()
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification(AppState.statusText, phase))
        } catch (t: Throwable) {
            // 무시
        }
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            // 무시
        }
        foregroundStarted = false
    }

    // ───────────────────────────── 공통 ─────────────────────────────

    private fun setPhase(newPhase: VoicePhase, status: String) {
        phase = newPhase
        AppState.update(newPhase, status)
        updateNotification()
    }

    private fun fmt(v: Float, digits: Int): String = String.format(Locale.US, "%." + digits + "f", v)
}
