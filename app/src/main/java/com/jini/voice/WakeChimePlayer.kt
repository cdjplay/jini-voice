package com.jini.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * v3.6.6-chime-2x: 호출 응답음 실제 재생기.
 *
 *  - 1번 띵 / 2번 딩동 / 3번 딩동뎅 : [WakeChime.synthesize] 로 만든 PCM(16-bit 모노 · 44100Hz)을
 *    AudioTrack(USAGE_MEDIA · CONTENT_TYPE_SONIFICATION · MODE_STATIC)으로 끝까지 재생한다.
 *    USAGE_MEDIA 는 지니 TTS 와 같은 스트림이라, 지니 목소리가 들리는 스피커 볼륨 그대로 응답음이 난다.
 *  - 4번 끄기 : 아무 소리도 내지 않는다.
 *  - ToneGenerator 는 AudioTrack 초기화·재생이 실패했을 때만 쓰는 최후의 대체(짧은 TONE_PROP_BEEP)로만 남긴다.
 *    (v3.6.5 처럼 beep 선택지를 ToneGenerator 로 재생하지 않는다 — 모든 선택지가 같은 PCM 합성기를 쓴다.)
 *
 *  메인 스레드를 막지 않는다 — AudioTrack/ToneGenerator 생성·쓰기·재생은 단일 작업 스레드에서 하고,
 *  재생이 끝나면(길이 + 여유 180ms) 메인 Handler 가 반드시 release 한다.
 *  새 소리를 요청하면 이전 소리는 즉시 멈추고 해제한다. 오디오 출력이 없는 기기에서도 예외 없이 조용히 false.
 */
object WakeChimePlayer {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jini-wake-chime").apply { isDaemon = true }
    }
    private val generation = AtomicInteger(0)
    private val lock = Any()

    private var track: AudioTrack? = null
    private var tone: ToneGenerator? = null
    private var releaseTask: Runnable? = null

    private const val RELEASE_MARGIN_MS = 180L

    /** AudioTrack 이 실패했을 때만 쓰는 최후의 ToneGenerator 대체음 길이(ms) */
    private const val FALLBACK_TONE_MS = 120

    /**
     * 호출 응답음 재생 요청 (어느 스레드에서 불러도 된다 — 보통 메인).
     * @return 실제 재생을 요청했으면 true. 끄기(off)이거나 요청이 무시되면 false.
     */
    fun play(option: String, volume: Int): Boolean {
        val opt = WakeChime.normalizeOption(option)
        if (opt == WakeChime.OPTION_OFF) {
            cancel()
            return false
        }
        val vol = WakeChime.normalizeVolume(volume)
        val myGen = generation.incrementAndGet()
        stopAndReleaseCurrent()
        val duration = WakeChime.durationMs(opt)
        worker.execute {
            if (generation.get() != myGen) return@execute
            var started = false
            try {
                val pcm = WakeChime.synthesize(opt, vol)
                if (pcm.isNotEmpty()) {
                    val built = buildTrack(pcm)
                    if (built != null) {
                        val accepted = synchronized(lock) {
                            if (generation.get() != myGen) false else {
                                track = built
                                true
                            }
                        }
                        if (!accepted) {
                            runCatching { built.release() }
                            return@execute
                        }
                        started = runCatching { built.play() }.isSuccess
                        if (!started) {
                            // play() 실패 → 잡고 있던 AudioTrack 을 바로 정리하고 최후 대체로 넘어간다
                            synchronized(lock) { if (track === built) track = null }
                            runCatching { built.release() }
                        }
                    }
                }
            } catch (t: Throwable) {
                // 오디오 출력 없음 · 다른 앱 독점 · 기기 오류 → 최후 대체(ToneGenerator)로 시도
                started = false
            }
            var usedMs = duration
            if (!started) {
                // 최후의 수단 — AudioTrack 초기화·재생 실패 시에만 ToneGenerator(조용히 실패하면 소리 없음)
                started = startToneFallback(myGen, vol)
                if (started) usedMs = FALLBACK_TONE_MS
            }
            if (started) {
                scheduleRelease(myGen, usedMs + RELEASE_MARGIN_MS)
            } else {
                // 시작하지 못했으면 잡고 있던 자원을 바로 정리한다
                releaseIfGeneration(myGen)
            }
        }
        return true
    }

    /** 재생 중인 호출 응답음을 즉시 멈추고 해제한다 (대화가 빨리 끝났을 때 · 서비스 종료 때). */
    fun cancel() {
        generation.incrementAndGet()
        stopAndReleaseCurrent()
    }

    /** 최후의 수단 — AudioTrack 이 안 될 때만 ToneGenerator 로 짧은 삐 소리를 낸다. */
    private fun startToneFallback(myGen: Int, volume: Int): Boolean {
        return try {
            val t = ToneGenerator(AudioManager.STREAM_MUSIC, volume.coerceIn(0, 100))
            val accepted = synchronized(lock) {
                if (generation.get() != myGen) false else {
                    tone = t
                    true
                }
            }
            if (!accepted) {
                runCatching { t.release() }
                return false
            }
            runCatching { t.startTone(ToneGenerator.TONE_PROP_BEEP, FALLBACK_TONE_MS) }.getOrDefault(false)
        } catch (t: Throwable) {
            false
        }
    }

    private fun buildTrack(pcm: ShortArray): AudioTrack? {
        val bytes = pcm.size * 2
        val built = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(WakeChime.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } catch (t: Throwable) {
            null
        } ?: return null
        if (built.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { built.release() }
            return null
        }
        val written = runCatching { built.write(pcm, 0, pcm.size) }.getOrDefault(-1)
        if (written < 0) {
            runCatching { built.release() }
            return null
        }
        return built
    }

    private fun scheduleRelease(myGen: Int, delayMs: Long) {
        val r = Runnable { releaseIfGeneration(myGen) }
        main.post {
            val ok = synchronized(lock) {
                if (generation.get() != myGen) false else {
                    releaseTask?.let { main.removeCallbacks(it) }
                    releaseTask = r
                    true
                }
            }
            if (ok) main.postDelayed(r, delayMs)
        }
    }

    private fun releaseIfGeneration(myGen: Int) {
        val tr: AudioTrack?
        val tn: ToneGenerator?
        synchronized(lock) {
            if (generation.get() != myGen) return
            generation.incrementAndGet()
            tr = track
            tn = tone
            track = null
            tone = null
            releaseTask?.let { main.removeCallbacks(it) }
            releaseTask = null
        }
        release(tr, tn)
    }

    private fun stopAndReleaseCurrent() {
        val tr: AudioTrack?
        val tn: ToneGenerator?
        synchronized(lock) {
            releaseTask?.let { main.removeCallbacks(it) }
            releaseTask = null
            tr = track
            tn = tone
            track = null
            tone = null
        }
        release(tr, tn)
    }

    private fun release(tr: AudioTrack?, tn: ToneGenerator?) {
        if (tr != null) {
            runCatching { if (tr.playState == AudioTrack.PLAYSTATE_PLAYING) tr.stop() }
            runCatching { tr.release() }
        }
        if (tn != null) {
            runCatching { tn.stopTone() }
            runCatching { tn.release() }
        }
    }
}
