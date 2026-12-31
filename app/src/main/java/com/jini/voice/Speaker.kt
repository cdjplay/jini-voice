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
                        main.post { finishUtterance(utteranceId) }
                    }

                    @Suppress("DEPRECATION")
                    override fun onError(utteranceId: String?) {
                        main.post { finishUtterance(utteranceId) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        main.post { finishUtterance(utteranceId) }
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

    /** text 를 rate 배속으로 읽고, 다 읽으면 onDone() 을 부른다. */
    fun speak(text: String, rate: Float, onDone: () -> Unit) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            main.post(onDone)
            return
        }
        init()
        if (ttsFailed) {
            delayedDone(clean, onDone)
            return
        }
        if (!ttsReady) {
            pendingOnInit = { speak(clean, rate, onDone) }
            return
        }
        val engine = tts
        if (engine == null) {
            delayedDone(clean, onDone)
            return
        }

        // 이전 발화 정리
        currentTimeout?.let { main.removeCallbacks(it) }
        currentTimeout = null
        currentOnDone = null
        currentUtteranceId = null
        delayedDoneTask?.let { main.removeCallbacks(it) }
        delayedDoneTask = null

        val id = "utt-" + counter.incrementAndGet()
        currentUtteranceId = id
        currentOnDone = onDone
        try {
            engine.setSpeechRate(rate.coerceIn(0.5f, 1.5f))
            val params = Bundle()
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
            val result = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, params, id)
            if (result != TextToSpeech.SUCCESS) {
                finishUtterance(id)
                return
            }
        } catch (t: Throwable) {
            LogBus.add("TTS", "말하기 실패: " + (t.message ?: t.javaClass.simpleName))
            finishUtterance(id)
            return
        }
        val timeoutMs = Math.min(90000L, 8000L + clean.length * 350L)
        val timeout = Runnable { finishUtterance(id) }
        currentTimeout = timeout
        main.postDelayed(timeout, timeoutMs)
    }

    /** TTS 를 못 쓸 때: 글자 길이만큼 기다린 뒤 다음 단계로 넘어가게 한다. */
    private fun delayedDone(text: String, onDone: () -> Unit) {
        val ms = Math.min(20000L, 1200L + text.length * 110L)
        delayedDoneTask?.let { main.removeCallbacks(it) }
        val task = Runnable {
            delayedDoneTask = null
            onDone()
        }
        delayedDoneTask = task
        main.postDelayed(task, ms)
    }

    private fun finishUtterance(id: String?) {
        val cur = currentUtteranceId ?: return
        if (id != null && id != cur) return
        currentUtteranceId = null
        currentTimeout?.let { main.removeCallbacks(it) }
        currentTimeout = null
        val cb = currentOnDone
        currentOnDone = null
        cb?.invoke()
    }

    fun stopSpeaking() {
        pendingOnInit = null
        currentUtteranceId = null
        currentTimeout?.let { main.removeCallbacks(it) }
        currentTimeout = null
        currentOnDone = null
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
