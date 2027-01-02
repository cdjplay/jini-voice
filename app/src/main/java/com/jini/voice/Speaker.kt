package com.jini.voice

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * TTS(한국어) 낭독 + 종료음(res/raw/lamp_end.mp3) 재생.
 * 모든 콜백은 메인 스레드에서 호출된다.
 */
class Speaker(private val context: Context) {
    companion object {
        /** v3.6.26-notify-ack: [speakResult] 실패 사유 (서버 ACK failed 의 reason) */
        const val REASON_TTS_UNAVAILABLE = "tts_unavailable"
        const val REASON_NO_TTS_ENGINE = "no_tts_engine"
        const val REASON_START_FAILED = "tts_start_failed"
        const val REASON_EXCEPTION = "tts_exception"
        const val REASON_TIMEOUT = "tts_timeout"
        const val REASON_ERROR = "tts_error"

        /**
         * v3.6.33-tts-lead: 답변 앞 무음 깨우기(ms).
         * 대기 중인 폰·블루투스 스피커 앰프가 깨어나는 ~0.3~0.5초 사이에 첫 음절이 잘리지 않도록
         * 본문을 말하기 전에 이 길이의 무음을 먼저 재생한다.
         */
        const val LEAD_SILENCE_MS = 450L
        /** v3.6.33-tts-lead: 앞 무음 발화 id 접두사 (본문 id "utt-N" → 앞 무음 id "silence-utt-N") */
        private const val LEAD_SILENCE_PREFIX = "silence-"
    }

    private val main = Handler(Looper.getMainLooper())
    private val counter = AtomicInteger(0)

    private var tts: TextToSpeech? = null
    private var ttsInitStarted = false
    @Volatile
    private var ttsReady = false
    @Volatile
    private var ttsFailed = false
    private var pendingOnInit: (() -> Unit)? = null

    private var currentUtteranceId: String? = null
    private var currentOnDone: (() -> Unit)? = null
    /** v3.6.26-notify-ack: 재생 결과(성공 여부 · 실패 사유)를 함께 받는 콜백 (speakResult 전용) */
    private var currentOnResult: ((Boolean, String) -> Unit)? = null
    private var currentTimeout: Runnable? = null
    /** v3.6.16-typing-priority: TTS 못 쓸 때의 지연 완료 — stopSpeaking 이 즉시 취소한다 */
    private var delayedDoneTask: Runnable? = null

    private var endPlayer: MediaPlayer? = null
    /** v3.6.16-typing-priority: 종료음 안전 타이머 — stopEndSound 가 즉시 취소한다 */
    private var endFallback: Runnable? = null

    fun init() {
        if (ttsInitStarted) return
        ttsInitStarted = true
        ttsReady = false
        ttsFailed = false
        try {
            tts = TextToSpeech(context.applicationContext, TextToSpeech.OnInitListener { status ->
                main.post { onTtsInit(status) }
            })
        } catch (t: Throwable) {
            ttsFailed = true
            LogBus.add("TTS", "TTS를 만들지 못했어요: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun onTtsInit(status: Int) {
        val engine = tts
        if (status == TextToSpeech.SUCCESS && engine != null) {
            try {
                val res = engine.setLanguage(Locale.KOREAN)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    LogBus.add("TTS", "한국어 목소리가 없어요. 설정 > TTS에서 한국어 음성을 설치해 주세요.")
                }
            } catch (t: Throwable) {
                LogBus.add("TTS", "한국어 설정 오류: " + (t.message ?: t.javaClass.simpleName))
            }
            try {
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        // v3.6.33-tts-lead: 앞 무음 완료는 본문 완료가 아니다 — 콜백을 조기 호출하지 않는다
                        if (isLeadSilenceId(utteranceId)) return
                        main.post { finishUtterance(utteranceId, true, "") }
                    }

                    @Suppress("DEPRECATION")
                    override fun onError(utteranceId: String?) {
                        // v3.6.33-tts-lead: 앞 무음 실패는 무시 — 본문 발화·완료를 그대로 기다린다
                        if (isLeadSilenceId(utteranceId)) return
                        main.post { finishUtterance(utteranceId, false, REASON_ERROR) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (isLeadSilenceId(utteranceId)) return
                        main.post { finishUtterance(utteranceId, false, REASON_ERROR) }
                    }
                })
            } catch (t: Throwable) {
                LogBus.add("TTS", "TTS 리스너 설정 오류: " + (t.message ?: t.javaClass.simpleName))
            }
            ttsReady = true
        } else {
            ttsFailed = true
            LogBus.add("TTS", "TTS 초기화 실패 (코드 " + status + ") — 소리 없이 화면과 로그로만 알려요.")
        }
        val pending = pendingOnInit
        pendingOnInit = null
        pending?.invoke()
    }

    /** text 를 rate 배속으로 읽고, 다 읽으면 onDone() 을 부른다. (v3.6.26: 내부적으로 [speakResult] 사용 — 동작 동일) */
    fun speak(text: String, rate: Float, onDone: () -> Unit) {
        speakResult(text, rate) { _, _ -> onDone() }
    }

    /**
     * v3.6.26-notify-ack: [speak] 와 같지만 실제 재생 결과를 함께 알린다.
     *  - 성공(onDone): onResult(true, "")
     *  - 실패(엔진 없음 · 시작 실패 · 예외 · 오류 콜백 · 타임아웃): onResult(false, 사유) — 어느 경우든 정확히 한 번 부른다.
     */
    fun speakResult(text: String, rate: Float, onResult: (Boolean, String) -> Unit) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            main.post { onResult(true, "") }
            return
        }
        init()
        if (ttsFailed) {
            delayedDone(clean, onResult, false, REASON_TTS_UNAVAILABLE)
            return
        }
        if (!ttsReady) {
            pendingOnInit = { speakResult(clean, rate, onResult) }
            return
        }
        val engine = tts
        if (engine == null) {
            delayedDone(clean, onResult, false, REASON_NO_TTS_ENGINE)
            return
        }

        // 이전 발화 정리
        currentTimeout?.let { main.removeCallbacks(it) }
        currentTimeout = null
        currentOnDone = null
        currentOnResult = null
        currentUtteranceId = null
        delayedDoneTask?.let { main.removeCallbacks(it) }
        delayedDoneTask = null

        val id = "utt-" + counter.incrementAndGet()
        val leadId = LEAD_SILENCE_PREFIX + id
        currentUtteranceId = id
        currentOnResult = onResult
        try {
            engine.setSpeechRate(rate.coerceIn(0.5f, 1.5f))
            val params = Bundle()
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            // v3.6.33-tts-lead: 답변 앞에 짧은 무음을 먼저 큐에 넣어 스피커/블루투스 앰프를 깨운 뒤(QUEUE_FLUSH),
            // 본문을 이어 붙인다(QUEUE_ADD). 앞 무음이 실패(ERROR 반환·예외)하면 즉시 본문 QUEUE_FLUSH 로
            // 폴백해 무음 실패가 말하기 실패로 번지지 않게 한다. 앞 무음의 onDone/onError 는 본문 결과가 아니므로
            // 리스너에서 무시한다(위 isLeadSilenceId) — 콜백은 본문 id 로만 정확히 1회.
            val leadStarted = try {
                engine.playSilentUtterance(LEAD_SILENCE_MS, TextToSpeech.QUEUE_FLUSH, leadId) == TextToSpeech.SUCCESS
            } catch (t: Throwable) {
                LogBus.add("TTS", "앞 무음 실패 — 본문 바로 재생: " + (t.message ?: t.javaClass.simpleName))
                false
            }
            if (!leadStarted) {
                LogBus.add("TTS", "앞 무음 시작 실패 — 본문 바로 재생")
            }
            val result = engine.speak(
                clean,
                if (leadStarted) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH,
                params,
                id
            )
            if (result != TextToSpeech.SUCCESS) {
                finishUtterance(id, false, REASON_START_FAILED)
                return
            }
        } catch (t: Throwable) {
            LogBus.add("TTS", "말하기 실패: " + (t.message ?: t.javaClass.simpleName))
            finishUtterance(id, false, REASON_EXCEPTION)
            return
        }
        val timeoutMs = Math.min(90000L, 8000L + LEAD_SILENCE_MS + clean.length * 350L)
        val timeout = Runnable { finishUtterance(id, false, REASON_TIMEOUT) }
        currentTimeout = timeout
        main.postDelayed(timeout, timeoutMs)
    }

    /** v3.6.33-tts-lead: 앞 무음 발화 id 인지 — 앞 무음의 onDone/onError 는 본문 결과가 아니므로 무시한다. */
    private fun isLeadSilenceId(utteranceId: String?): Boolean =
        utteranceId != null && utteranceId.startsWith(LEAD_SILENCE_PREFIX)

    /** TTS 를 못 쓸 때: 글자 길이만큼 기다린 뒤 다음 단계로 넘어가게 한다. */
    private fun delayedDone(text: String, onResult: (Boolean, String) -> Unit, ok: Boolean, reason: String) {
        val ms = Math.min(20000L, 1200L + text.length * 110L)
        delayedDoneTask?.let { main.removeCallbacks(it) }
        val task = Runnable {
            delayedDoneTask = null
            onResult(ok, reason)
        }
        delayedDoneTask = task
        main.postDelayed(task, ms)
    }

    private fun finishUtterance(id: String?, ok: Boolean, reason: String) {
        val cur = currentUtteranceId ?: return
        if (id != null && id != cur) return
        currentUtteranceId = null
        currentTimeout?.let { main.removeCallbacks(it) }
        currentTimeout = null
        val cb = currentOnResult ?: currentOnDone?.let { done -> { _: Boolean, _: String -> done() } }
        currentOnResult = null
        currentOnDone = null
        cb?.invoke(ok, reason)
    }

    fun stopSpeaking() {
        pendingOnInit = null
        currentUtteranceId = null
        currentTimeout?.let { main.removeCallbacks(it) }
        currentTimeout = null
        currentOnDone = null
        currentOnResult = null
        delayedDoneTask?.let { main.removeCallbacks(it) }
        delayedDoneTask = null
        try {
            tts?.stop()
        } catch (t: Throwable) {
            // 무시
        }
    }

    /** 내장 종료음(lamp_end.mp3)을 재생하고 끝나면 onDone() */
    fun playEndSound(onDone: () -> Unit) {
        stopEndSound()
        val mp: MediaPlayer? = try {
            MediaPlayer.create(context.applicationContext, R.raw.lamp_end)
        } catch (t: Throwable) {
            null
        }
        if (mp == null) {
            main.post(onDone)
            return
        }
        endPlayer = mp
        var finished = false
        var fallback: Runnable? = null
        val finish: () -> Unit = {
            if (!finished) {
                finished = true
                fallback?.let { main.removeCallbacks(it) }
                if (endFallback === fallback) endFallback = null
                if (endPlayer === mp) {
                    endPlayer = null
                    try {
                        mp.release()
                    } catch (t: Throwable) {
                        // 무시
                    }
                    // v3.6.16-typing-priority: stopEndSound 으로 이미 멈춘 재생은 늦게 완료 콜백을 부르지 않는다
                    onDone()
                }
            }
        }
        mp.setOnCompletionListener { finish() }
        mp.setOnErrorListener { _, _, _ ->
            finish()
            true
        }
        try {
            mp.start()
        } catch (t: Throwable) {
            finish()
            return
        }
        val fb = Runnable { finish() }
        fallback = fb
        endFallback = fb
        main.postDelayed(fb, 6000L)
    }

    fun stopEndSound() {
        endFallback?.let { main.removeCallbacks(it) }
        endFallback = null
        val p = endPlayer
        endPlayer = null
        if (p != null) {
            try {
                p.stop()
            } catch (t: Throwable) {
                // 무시
            }
            try {
                p.release()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    // v3.6.26-notify-ack: currentOnDone 은 speak() 호환용으로 남겨 둔다 (speakResult 사용 시 currentOnResult 로 전달)
    fun shutdown() {
        stopSpeaking()
        stopEndSound()
        try {
            tts?.shutdown()
        } catch (t: Throwable) {
            // 무시
        }
        tts = null
        ttsInitStarted = false
        ttsReady = false
    }
}
