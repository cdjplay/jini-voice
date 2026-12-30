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
 * v3.5.6-chime: 호출 응답음 실제 재생기.
 *
 *  - dingdong / tingting : [WakeChime.synthesize] 로 만든 PCM 을 AudioTrack(USAGE_MEDIA · CONTENT_TYPE_SONIFICATION ·
 *                          MODE_STATIC · 44100Hz 모노)으로 재생. 재생은 짧은 길이(260/210ms) 그대로 끝까지 나온다.
 *  - beep                : 기존과 같은 ToneGenerator(STREAM_MUSIC, 볼륨) 의 TONE_PROP_BEEP (80ms).
 *  - off                 : 아무 소리도 내지 않는다.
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
                if (opt == WakeChime.OPTION_BEEP) {
                    val t = ToneGenerator(AudioManager.STREAM_MUSIC, vol)
                    val accepted = synchronized(lock) {
                        if (generation.get() != myGen) false else { tone = t; true }
                    }
                    if (!accepted) {
                        runCatching { t.release() }
                        return@execute
                    }
                    started = runCatching {
                        t.startTone(ToneGenerator.TONE_PROP_BEEP, WakeChime.BEEP_DURATION_MS)
                    }.getOrDefault(false)
                } else {
                    val pcm = WakeChime.synthesize(opt, vol)
                    if (pcm.isEmpty()) return@execute
                    val built = buildTrack(pcm) ?: return@execute
                    val accepted = synchronized(lock) {
                        if (generation.get() != myGen) false else { track = built; true }
                    }
                    if (!accepted) {
                        runCatching { built.release() }
                        return@execute
                    }
                    started = runCatching { built.play() }.isSuccess
                }
            } catch (t: Throwable) {
                // 오디오 출력 없음 · 다른 앱 독점 · 기기 오류 → 조용히 무시
                started = false
            }
            if (started) {
                scheduleRelease(myGen, duration + RELEASE_MARGIN_MS)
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
