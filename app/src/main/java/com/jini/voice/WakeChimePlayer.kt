package com.jini.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
 *
 *  v3.6.21-fast-listen: 실제 재생 완료를 부르는 쪽(VoiceService)에 알려 준다.
 *   - [play] 의 onComplete 는 메인 스레드에서 정확히 한 번 불린다:
 *       · OnCompletionListener(실제 재생 완료)  · 재생 준비·시작 실패(소리가 나지 않음)  · 시작 시간 초과(취소)
 *       · 완료 콜백이 오지 않을 때: 실제 재생 시작 + 실제 WAV 길이 + [FastListenPolicy.COMPLETION_FALLBACK_MARGIN_MS]
 *     → VoiceService 는 '호출 시각 + 220ms' 같은 어림 지연 대신 이 실제 완료 시각 + 짧은 꼬리 여유(60ms)로 마이크를 연다.
 *   - [cancel] (대화 종료·새 재생 요청)은 완료로 부르지 않는다 — 부르는 쪽 세대 검사가 이미 그 턴을 버렸다.
 *   - 재생 시작 감시: play() 뒤 [FastListenPolicy.START_TIMEOUT_MS] 안에 MediaPlayer.start() 가 성공하지 못하면
 *     재생을 취소하고 오류·완료를 알린다 (마이크가 영영 닫혀 있지 않게).
 *
 *  v3.6.23-stt-timeout-cooldown: 완료 대체가 실제 재생 종료보다 먼저 끼어들지 않게 한다.
 *   - 실사용 로그(2027-01-01 13:02:44): 3번 딩동뎅 WAV 620ms 인데 OnCompletion 은 실제 시작 + 845ms 에 왔다 — 재생 지연 225ms.
 *     고정 여유 90ms 만 더한 완료 대체(710ms)가 먼저 '완료'로 처리해, 게이트가 응답음이 아직 울리는 중(845ms)에 열렸다.
 *   - 이제 OnCompletion 이 올 때마다 재생 지연(실제 경과 − WAV 길이)을 기억해(measuredOverheadMs) 완료 대체 시각에 더한다.
 *     실측 전에는 [FastListenPolicy.DEFAULT_PLAYBACK_OVERHEAD_MS] 250ms · 상한 [FastListenPolicy.MAX_PLAYBACK_OVERHEAD_MS] 1000ms.
 *     (OnCompletion 이 정상으로 오는 경우에는 먼저 도착하므로 예전과 달라지는 것이 없다)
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

    /** v3.6.23-stt-timeout-cooldown: 마지막으로 실측한 MediaPlayer 재생 지연(완료 경과 − WAV 길이 · ms) — 아직 없으면 -1 */
    @Volatile
    private var measuredOverheadMs: Long = -1L

    /**
     * v3.6.21-fast-listen: 한 번의 재생 요청 상태.
     *  - [completed] 로 완료 알림을 정확히 한 번만 보낸다 (OnCompletionListener · 완료 대체 타이머 · 실패 · 시작 시간 초과 중 먼저 온 것).
     *  - [started]/[startedAtMs] 는 MediaPlayer.start() 가 실제로 성공한 순간 — 완료 대체 시각의 기준이다.
     */
    private class Request(
        val gen: Int,
        val option: String,
        val volume: Int,
        val label: String,
        val durationMs: Int,
        val onComplete: (() -> Unit)?,
        val onError: ((String) -> Unit)?
    ) {
        val completed = AtomicBoolean(false)
        @Volatile
        var started = false
        @Volatile
        var startedAtMs = 0L
    }

    /**
     * 호출 응답음 재생 요청 (어느 스레드에서 불러도 된다 — 보통 메인).
     * @param context  cacheDir 를 얻기 위한 Context (applicationContext 를 보관한다)
     * @param onComplete v3.6.21-fast-listen: 실제 재생이 끝났거나(또는 소리가 나지 않게 실패·시간 초과했거나) 메인 스레드에서 정확히 한 번.
     *                   끄기(4번)로 곧바로 false 를 돌려준 경우에는 불리지 않는다 — 부르는 쪽이 바로 듣는다.
     * @param onError  재생 준비·시작에 실패했을 때 메인 스레드에서 받을 오류 문구 (선택 · 설정 미리 듣기 토스트용)
     * @return 재생을 요청했으면 true. 끄기(off)이거나 요청이 무시되면 false.
     */
    fun play(
        context: Context,
        option: String,
        volume: Int,
        onComplete: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        val opt = WakeChime.normalizeOption(option)
        if (opt == WakeChime.OPTION_OFF) {
            cancel()
            return false
        }
        val vol = WakeChime.normalizeVolume(volume)
        val appContext = context.applicationContext ?: context
        val myGen = generation.incrementAndGet()
        stopAndReleaseCurrent()
        val req = Request(myGen, opt, vol, WakeChime.label(opt), WakeChime.durationMs(opt), onComplete, onError)
        worker.execute {
            if (generation.get() != req.gen) return@execute
            val file = ensureWavFile(appContext, opt, vol)
            if (file == null) {
                fail(req, "WAV 파일을 만들지 못했습니다")
                return@execute
            }
            main.post { startPlayback(req, file) }
        }
        // v3.6.21-fast-listen: 재생 요청이 이 시간 안에 시작되지 않으면 재생을 취소하고 완료로 알린다
        // (작업 스레드 지연·prepare 멈춤 등으로 마이크가 영영 닫혀 있지 않게)
        main.postDelayed({
            if (generation.get() == req.gen && !req.started && !req.completed.get()) {
                Log.e(TAG, "fail " + req.option + " start timeout")
                LogBus.add("응답음", "재생 시작 지연 · " + req.label + " · " + FastListenPolicy.START_TIMEOUT_MS + "ms → 재생 취소하고 바로 듣기")
                notify(req.onError, "재생 시작 지연")
                completeIfCurrent(req)
                cancel()
            }
        }, FastListenPolicy.START_TIMEOUT_MS)
        return true
    }

    /** 재생 중인 호출 응답음을 즉시 멈추고 해제한다 (대화가 빨리 끝났을 때 · 서비스 종료 때). 완료 알림은 하지 않는다. */
    fun cancel() {
        generation.incrementAndGet()
        stopAndReleaseCurrent()
    }

    /** 메인 Looper 에서 MediaPlayer 를 만들고 준비해 재생한다 (previewEndSound 와 같은 경로). */
    private fun startPlayback(req: Request, file: File) {
        if (generation.get() != req.gen) return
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
            fail(req, errorText(t))
            return
        }
        val mp = created
        val accepted = synchronized(lock) {
            if (generation.get() != req.gen) false else {
                player = mp
                true
            }
        }
        if (!accepted) {
            runCatching { mp.release() }
            return
        }
        mp.setOnCompletionListener {
            val elapsedMs = SystemClock.elapsedRealtime() - req.startedAtMs
            LogBus.add("응답음", "재생 완료 · " + req.label + " · " + elapsedMs + "ms")
            // v3.6.23-stt-timeout-cooldown: 실제 재생 경과 − WAV 길이 = 재생 지연을 기억한다 (완료 대체가 실제 종료보다 먼저 끼어들지 않게)
            measuredOverheadMs = FastListenPolicy.measurePlaybackOverheadMs(req.durationMs, elapsedMs)
            completeIfCurrent(req)
            releaseIfGeneration(req.gen)
        }
        mp.setOnErrorListener { _, what, extra ->
            Log.e(TAG, "fail " + req.option + " onError what=" + what + " extra=" + extra)
            LogBus.add("응답음", "재생 실패 · " + req.label + " · onError(" + what + "/" + extra + ")")
            notify(req.onError, "onError(" + what + "/" + extra + ")")
            completeIfCurrent(req)
            main.post { releaseIfGeneration(req.gen) }
            true
        }
        try {
            mp.start()
        } catch (t: Throwable) {
            fail(req, errorText(t))
            return
        }
        req.started = true
        req.startedAtMs = SystemClock.elapsedRealtime()
        LogBus.add("응답음", "재생 · " + req.label + " · " + req.durationMs + "ms · 볼륨 " + req.volume + " · MediaPlayer")
        // v3.6.21-fast-listen: 완료 콜백이 오지 않으면 실제 재생 시작 + 실제 WAV 길이 + 짧은 여유를 완료로 본다
        // v3.6.23-stt-timeout-cooldown: 실측 재생 지연(OnCompletion 경과 − WAV 길이)을 더해 — 완료 대체가 실제 재생 종료보다 먼저
        //  '완료'로 처리해 응답음 꼬리가 녹음(인식)에 섞이던 것을 막는다 (실측 전 기본값 250ms · 상한 1000ms).
        val fallbackDelay = FastListenPolicy.completionFallbackAt(
            req.startedAtMs,
            req.option,
            FastListenPolicy.playbackOverheadForFallback(measuredOverheadMs)
        ) - req.startedAtMs
        main.postDelayed({
            if (generation.get() == req.gen && !req.completed.get()) {
                LogBus.add("응답음", "재생 완료 신호 없음 · " + req.label + " · 실제 시작 + " + fallbackDelay + "ms → 완료로 처리")
                completeIfCurrent(req)
            }
        }, fallbackDelay)
        scheduleRelease(req.gen, req.durationMs + RELEASE_MARGIN_MS)
    }

    /** 실패를 조용히 삼키지 않는다 — logcat("WakeChimePlayer: fail <opt> <err>") + AppLog([응답음]) + 선택 콜백 + 완료 알림 */
    private fun fail(req: Request, err: String) {
        if (generation.get() != req.gen) return
        Log.e(TAG, "fail " + req.option + " " + err)
        LogBus.add("응답음", "재생 실패 · " + req.label + " · " + err)
        notify(req.onError, err)
        completeIfCurrent(req)
        main.post { releaseIfGeneration(req.gen) }
    }

    private fun notify(onError: ((String) -> Unit)?, err: String) {
        val cb = onError ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { cb(err) }
        } else {
            main.post { runCatching { cb(err) } }
        }
    }

    /** v3.6.21-fast-listen: 완료 알림 — 현재 세대이고 한 번도 안 알렸을 때만 정확히 한 번, 메인 스레드에서 */
    private fun completeIfCurrent(req: Request) {
        if (generation.get() != req.gen) return
        if (!req.completed.compareAndSet(false, true)) return
        val cb = req.onComplete ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { cb() }
        } else {
            main.post { runCatching { cb() } }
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
