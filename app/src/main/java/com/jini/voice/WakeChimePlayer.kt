package com.jini.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * v3.6.7-chime-fix: 호출 응답음 실제 재생기 — MediaPlayer 로 캐시된 WAV 파일을 재생한다.
 *
 *  - 1번 띵 / 2번 딩동 / 3번 딩동뎅 : [WakeChime.toWavBytes] 로 만든 표준 44바이트 RIFF/WAVE
 *    (16-bit LE 모노 · 44100Hz)를 context.cacheDir/jini_chime_<option>_<volume>.wav 에 저장하고
 *    MediaPlayer(USAGE_MEDIA · CONTENT_TYPE_SONIFICATION · setDataSource(경로) · prepare · start)로 재생한다.
 *    설정의 종료음 미리 듣기(SettingsActivity.previewEndSound)가 그대로 쓰는 재생 엔진과 같다.
 *    이미 만들어 둔 같은 이름·같은 크기의 WAV 가 있으면 다시 합성하지 않고 그대로 재사용한다.
 *  - 4번 끄기 : 아무 소리도 내지 않는다.
 *  - v3.6.6 의 AudioTrack(MODE_STATIC) 과 ToneGenerator(TONE_PROP_BEEP) 최후 대체는 **완전히 삭제**했다.
 *    (AudioTrack 이 실패하면 세 선택지가 모두 똑같은 삐 소리로 떨어지던 문제 → 이제 실패는 조용히 숨기지 않고
 *     "WakeChimePlayer: fail <opt> <err>" logcat + [응답음] 재생 실패 로그 + 미리 듣기 토스트로 드러낸다.)
 *
 *  메인 스레드를 막지 않는다 — WAV 파일 준비는 단일 작업 스레드에서 하고, MediaPlayer 생성·prepare·start 와
 *  해제는 메인 Looper 에서 한다. 재생이 끝나면 setOnCompletionListener 가 즉시 해제하고,
 *  완료 콜백이 오지 않는 경우를 대비해 길이 + 400ms 뒤 안전 해제도 예약한다.
 *  새 소리를 요청하면 이전 소리는 즉시 멈추고 해제한다.
 */
object WakeChimePlayer {
    private const val TAG = "WakeChimePlayer"

    /** 완료 콜백이 오지 않아도 반드시 해제하기 위한 여유 (ms) */
    private const val RELEASE_MARGIN_MS = 400L

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jini-wake-chime").apply { isDaemon = true }
    }
    private val generation = AtomicInteger(0)
    private val lock = Any()

    private var player: MediaPlayer? = null
    private var releaseTask: Runnable? = null

    /**
     * 호출 응답음 재생 요청 (어느 스레드에서 불러도 된다 — 보통 메인).
     * @param context  cacheDir 를 얻기 위한 Context (applicationContext 를 보관한다)
     * @param onError  재생 준비·시작에 실패했을 때 메인 스레드에서 받을 오류 문구 (선택 · 설정 미리 듣기 토스트용)
     * @return 재생을 요청했으면 true. 끄기(off)이거나 요청이 무시되면 false.
     */
    fun play(context: Context, option: String, volume: Int, onError: ((String) -> Unit)? = null): Boolean {
        val opt = WakeChime.normalizeOption(option)
        if (opt == WakeChime.OPTION_OFF) {
            cancel()
            return false
        }
        val vol = WakeChime.normalizeVolume(volume)
        val appContext = context.applicationContext ?: context
        val myGen = generation.incrementAndGet()
        stopAndReleaseCurrent()
        val duration = WakeChime.durationMs(opt)
        val label = WakeChime.label(opt)
        worker.execute {
            if (generation.get() != myGen) return@execute
            val file = ensureWavFile(appContext, opt, vol)
            if (file == null) {
                fail(myGen, onError, opt, "WAV 파일을 만들지 못했습니다")
                return@execute
            }
            main.post { startPlayback(myGen, opt, vol, label, duration, file, onError) }
        }
        return true
    }

    /** 재생 중인 호출 응답음을 즉시 멈추고 해제한다 (대화가 빨리 끝났을 때 · 서비스 종료 때). */
    fun cancel() {
        generation.incrementAndGet()
        stopAndReleaseCurrent()
    }

    /** 메인 Looper 에서 MediaPlayer 를 만들고 준비해 재생한다 (previewEndSound 와 같은 경로). */
    private fun startPlayback(
        myGen: Int,
        opt: String,
        vol: Int,
        label: String,
        duration: Int,
        file: File,
        onError: ((String) -> Unit)?
    ) {
        if (generation.get() != myGen) return
        var created: MediaPlayer? = null
        try {
            created = MediaPlayer()
            created.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            created.setDataSource(file.absolutePath)
            created.prepare()
        } catch (t: Throwable) {
            runCatching { created?.release() }
            fail(myGen, onError, opt, errorText(t))
            return
        }
        val mp = created
        val accepted = synchronized(lock) {
            if (generation.get() != myGen) false else {
                player = mp
                true
            }
        }
        if (!accepted) {
            runCatching { mp.release() }
            return
        }
        mp.setOnCompletionListener { releaseIfGeneration(myGen) }
        mp.setOnErrorListener { _, what, extra ->
            Log.e(TAG, "fail " + opt + " onError what=" + what + " extra=" + extra)
            LogBus.add("응답음", "재생 실패 · " + label + " · onError(" + what + "/" + extra + ")")
            notify(onError, "onError(" + what + "/" + extra + ")")
            main.post { releaseIfGeneration(myGen) }
            true
        }
        try {
            mp.start()
        } catch (t: Throwable) {
            fail(myGen, onError, opt, errorText(t))
            return
        }
        LogBus.add("응답음", "재생 · " + label + " · " + duration + "ms · 볼륨 " + vol + " · MediaPlayer")
        scheduleRelease(myGen, duration + RELEASE_MARGIN_MS)
    }

    /** 실패를 조용히 삼키지 않는다 — logcat("WakeChimePlayer: fail <opt> <err>") + AppLog([응답음]) + 선택 콜백 */
    private fun fail(myGen: Int, onError: ((String) -> Unit)?, opt: String, err: String) {
        if (generation.get() != myGen) return
        Log.e(TAG, "fail " + opt + " " + err)
        LogBus.add("응답음", "재생 실패 · " + WakeChime.label(opt) + " · " + err)
        notify(onError, err)
        main.post { releaseIfGeneration(myGen) }
    }

    private fun notify(onError: ((String) -> Unit)?, err: String) {
        val cb = onError ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { cb(err) }
        } else {
            main.post { runCatching { cb(err) } }
        }
    }

    private fun errorText(t: Throwable): String {
        val msg = t.message?.trim().orEmpty()
        return if (msg.isEmpty()) t.javaClass.simpleName else t.javaClass.simpleName + ": " + msg
    }

    /**
     * cacheDir/jini_chime_<option>_<volume>.wav 를 준비한다.
     *  - 같은 이름·같은 크기의 올바른 RIFF/WAVE 파일이 이미 있으면 다시 합성하지 않고 재사용한다.
     *  - 없거나 크기·머리가 다르면 [WakeChime.toWavBytes] 로 새로 만들어 임시 파일 → 이름 바꾸기로 교체한다.
     */
    private fun ensureWavFile(context: Context, opt: String, vol: Int): File? {
        val dir = context.cacheDir ?: return null
        val expected = WakeChime.wavBytesFor(opt)
        if (expected <= 0) return null
        val file = File(dir, WakeChime.cacheFileName(opt, vol))
        if (isValidWav(file, expected)) return file
        return try {
            val bytes = WakeChime.toWavBytes(opt, vol)
            if (bytes.size != expected) return null
            if (!dir.exists()) dir.mkdirs()
            val tmp = File(dir, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                FileOutputStream(file).use { out ->
                    out.write(bytes)
                    out.flush()
                }
            }
            if (isValidWav(file, expected)) file else null
        } catch (t: Throwable) {
            Log.e(TAG, "fail " + opt + " wav write " + errorText(t))
            null
        }
    }

    /** 44바이트 RIFF/WAVE 머리와 data 크기(파일 크기 - 44)가 기대값과 같은지 확인한다. */
    private fun isValidWav(file: File, expectedBytes: Int): Boolean {
        if (!file.isFile || file.length() != expectedBytes.toLong()) return false
        val head = ByteArray(WakeChime.WAV_HEADER_BYTES)
        val read = try {
            file.inputStream().use { it.read(head) }
        } catch (t: Throwable) {
            return false
        }
        if (read != WakeChime.WAV_HEADER_BYTES) return false
        val riff = String(head, 0, 4, Charsets.US_ASCII)
        val wave = String(head, 8, 4, Charsets.US_ASCII)
        val data = String(head, 36, 4, Charsets.US_ASCII)
        val dataSize = (head[40].toInt() and 0xFF) or
            ((head[41].toInt() and 0xFF) shl 8) or
            ((head[42].toInt() and 0xFF) shl 16) or
            ((head[43].toInt() and 0xFF) shl 24)
        return riff == "RIFF" && wave == "WAVE" && data == "data" &&
            dataSize == expectedBytes - WakeChime.WAV_HEADER_BYTES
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
        val mp: MediaPlayer?
        synchronized(lock) {
            if (generation.get() != myGen) return
            generation.incrementAndGet()
            mp = player
            player = null
            releaseTask?.let { main.removeCallbacks(it) }
            releaseTask = null
        }
        release(mp)
    }

    private fun stopAndReleaseCurrent() {
        val mp: MediaPlayer?
        synchronized(lock) {
            releaseTask?.let { main.removeCallbacks(it) }
            releaseTask = null
            mp = player
            player = null
        }
        release(mp)
    }

    private fun release(mp: MediaPlayer?) {
        if (mp == null) return
        runCatching { if (mp.isPlaying) mp.stop() }
        runCatching { mp.release() }
    }
}
