package com.jini.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.Locale
import kotlin.math.sqrt

/**
 * v3.5.9-bargein-end: 답변 낭독(SPEAKING) 중 "지니야" 로 말을 끊는 바지인(barge-in) 감시기.
 *
 *  - 답변을 읽기 시작할 때 VoiceService 가 [start] 로 켜고, 다음 듣기(1.14 CommandCapture · SpeechRecognizer)를
 *    열기 전에 [stop] 으로 반드시 끈다 → 마이크(AudioRecord) 충돌 0.
 *  - 전용 호출어 모델(ko-kws-zipformer-tiny · 약 8.9MB)이 없으면 [start] 가 false — 낭독은 그대로 진행된다.
 *  - 별도 KeywordSpotter 를 하나 더 띄워 "keywords-bargein.txt"(설정의 호출어 + "지니야")를 보수적인 문턱값·가산점으로 잡는다.
 *    (평소 호출 대기 엔진의 keywords.txt 는 건드리지 않는다)
 *  - 판정은 [BargeInPolicy] — 낭독 시작 350ms 에코 무시 · 높은 문턱값/낮은 가산점 · 더 강한 피크·dB 기준 · 쿨다운.
 *  - 마이크를 열지 못하거나 읽기 오류가 나도 절대 앱을 죽이지 않고 조용히 멈춘다 (낭독 계속).
 *  - 감지하면 [onBargeIn] 을 메인 스레드에서 한 번 부르고 스스로 마이크·모델을 놓는다.
 */
class BargeInListener(
    private val context: Context,
    private val onBargeIn: (keyword: String, detail: String) -> Unit,
    /** v3.6.11: 서비스 전체가 공유하는 마이크 소유권 게이트 (동시 점유 0 · 세대 분리) */
    private val mic: MicOwnership = MicOwnership()
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val NUM_THREADS = 1
        private const val MAX_ACTIVE_PATHS = 6
        private const val NUM_TRAILING_BLANKS = 1
        private const val AMBIENT_WINDOW_FRAMES = QuietWakePolicy.AMBIENT_WINDOW_FRAMES
        private const val UTTER_WINDOW_FRAMES = 20
        private const val STOP_JOIN_MS = 600L

        /** 마지막으로 바지인이 통과한 시각 — 다음 낭독 때도 아주 짧은 사이 재감지를 막는다 (쿨다운) */
        @Volatile
        private var lastDetectedAtMs = 0L
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var running = false

    @Volatile
    private var session = 0

    @Volatile
    private var record: AudioRecord? = null
    /** v3.6.11: 이 바지인 세대의 마이크 소유권 */
    @Volatile
    private var lease: MicOwnership.Lease? = null
    private var spotter: KeywordSpotter? = null
    private var thread: Thread? = null
    private var startedAtMs = 0L
    private var idleDeltaDb = BargeInPolicy.DEFAULT_IDLE_DELTA_DB
    /** v3.6.2-online-stt: 로그용 평소 호출 문턱값·가산점 (바지인 0.120/2.0 ← 평소 0.080/2.4 확인용) */
    @Volatile
    private var idleThresholdLog = 0f
    @Volatile
    private var idleBoostLog = 0f

    fun isActive(): Boolean = running && thread != null

    /**
     * 낭독 시작 직후 호출 (메인 스레드).
     * 전용 호출어 모델이 없거나 준비에 실패하면 false — 예외 없이 조용히 돌아가고 낭독은 그대로 진행된다.
     */
    fun start(): Boolean {
        if (running) return true
        val app = context.applicationContext
        if (!KwsModelManager.isReady(app)) return false
        val cfg = Settings.get(app)
        if (cfg.wakeWords.isEmpty() && BargeInPolicy.INTERRUPT_WAKE_WORD.isEmpty()) return false
        return try {
            val idleThreshold = KwsModelConfig.thresholdForWakeSensitivity(cfg.wakeSensitivity, cfg.sensitivity)
            val idleBoost = KwsModelConfig.boostForWakeSensitivity(cfg.wakeSensitivity)
            val threshold = BargeInPolicy.thresholdFor(idleThreshold)
            val boost = BargeInPolicy.boostFor(idleBoost)
            // "지니야" 는 답변 도중 말을 끊을 때 부르는 호출어 — 설정 호출어와 함께 등록한다 (전용 파일 · 평소 keywords.txt 무변경)
            val words = (listOf(BargeInPolicy.INTERRUPT_WAKE_WORD) + cfg.wakeWords).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            KwsModelManager.ensureKeywords(app, words, threshold, boost, KwsModelConfig.BARGEIN_KEYWORDS_FILE)
            val source = if (cfg.micSource == Settings.MIC_SOURCE_VOICE) {
                MediaRecorder.AudioSource.VOICE_RECOGNITION
            } else {
                MediaRecorder.AudioSource.MIC
            }
            idleDeltaDb = cfg.dbGateDeltaDb
            idleThresholdLog = idleThreshold
            idleBoostLog = idleBoost
            startedAtMs = SystemClock.elapsedRealtime()
            running = true
            val my = ++session
            val worker = Thread { runLoop(my, threshold, boost, source) }
            worker.name = "jini-bargein"
            synchronized(lock) { thread = worker }
            worker.start()
            true
        } catch (t: Throwable) {
            running = false
            LogBus.add(
                "호출어",
                "답변 중 중단 대기 준비 실패 · " + t.javaClass.simpleName + (t.message?.let { " " + it } ?: "") +
                    " — 낭독은 그대로 계속"
            )
            false
        }
    }

    /**
     * 감시를 멈추고 마이크를 놓는다 — 다음 듣기(CommandCapture · SpeechRecognizer)를 열기 전에 반드시 부른다.
     * 스레드가 최대 [STOP_JOIN_MS] 안에 끝나고 AudioRecord·KeywordSpotter 를 해제한다.
     */
    fun stop() {
        var grabbed: Thread? = null
        var wasActive = false
        synchronized(lock) {
            wasActive = running || thread != null || record != null
            running = false
            session++
            grabbed = thread
            thread = null
        }
        if (!wasActive) return
        val ar = record
        if (ar != null) {
            try {
                ar.stop()
            } catch (e: Throwable) {
                // 무시
            }
        }
        val target = grabbed
        if (target != null && target != Thread.currentThread()) {
            try {
                target.join(STOP_JOIN_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        releaseAll()
    }

    private fun releaseAll() {
        val ar = synchronized(lock) {
            val a = record
            record = null
            a
        }
        val sp = synchronized(lock) {
            val s = spotter
            spotter = null
            s
        }
        if (ar != null) {
            try {
                ar.stop()
            } catch (e: Throwable) {
                // 무시
            }
            try {
                ar.release()
            } catch (e: Throwable) {
                // 무시
            }
        }
        // v3.6.11: AudioRecord.stop/release 가 끝난 뒤에만 이 세대의 마이크 소유권을 놓는다
        val ls = synchronized(lock) {
            val l = lease
            lease = null
            l
        }
        if (ls != null) {
            mic.markStopped(ls.owner, ls.generation)
            mic.release(ls.owner, ls.generation)
            LogBus.add("호출어", "바지인 마이크 해제 · 세대=" + ls.generation + " · " + mic.snapshot())
        }
        if (sp != null) {
            try {
                sp.release()
            } catch (e: Throwable) {
                // 무시
            }
        }
    }

    private fun runLoop(my: Int, threshold: Float, boost: Float, source: Int) {
        var stream: OnlineStream? = null
        try {
            // v3.6.11: 마이크 소유권을 먼저 얻는다 (다른 경로가 release 하기 전에는 AudioRecord 를 열지 않는다 · 작업 스레드)
            val myLease = mic.acquire(MicOwner.BARGE_IN, SystemClock.elapsedRealtime(), 800L)
            if (myLease == null) {
                LogBus.add(
                    "호출어",
                    "답변 중 중단 대기 마이크 소유권 대기 시간 초과 — 소유자=" + (mic.current()?.owner?.label ?: "없음") + " · 낭독은 그대로 계속"
                )
                return
            }
            lease = myLease
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufBytes = Math.max(minBuf, FRAME_SAMPLES * 2 * 4)
            val ar = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes
            )
            if (ar.state != AudioRecord.STATE_INITIALIZED) {
                try {
                    ar.release()
                } catch (e: Throwable) {
                    // 무시
                }
                LogBus.add("호출어", "답변 중 중단 대기 마이크를 열 수 없어요 — 낭독은 그대로 계속")
                return
            }
            if (!running || session != my) {
                try {
                    ar.release()
                } catch (e: Throwable) {
                    // 무시
                }
                return
            }
            synchronized(lock) { record = ar }

            val config = KeywordSpotterConfig(
                featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = KwsModelManager.encoderPath(context),
                        decoder = KwsModelManager.decoderPath(context),
                        joiner = KwsModelManager.joinerPath(context),
                    ),
                    tokens = KwsModelManager.tokensPath(context),
                    numThreads = NUM_THREADS,
                    debug = false,
                    provider = "cpu",
                ),
                maxActivePaths = MAX_ACTIVE_PATHS,
                keywordsFile = KwsModelManager.bargeInKeywordsPath(context),
                keywordsScore = boost,
                keywordsThreshold = threshold,
                numTrailingBlanks = NUM_TRAILING_BLANKS,
            )
            val created = KeywordSpotter(null, config)
            synchronized(lock) { spotter = created }
            val st = created.createStream()
            stream = st

            ar.startRecording()
            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                LogBus.add("호출어", "답변 중 중단 대기 마이크를 시작하지 못했어요 — 낭독은 그대로 계속")
                return
            }
            // 에코 무시 구간은 실제로 마이크를 읽기 시작한 때부터 350ms (모델 로드가 느려도 시작 에코를 건너뛴다)
            startedAtMs = SystemClock.elapsedRealtime()
            LogBus.add(
                "호출어",
                "답변 중 중단 대기 시작 — 답변을 읽는 동안 \"" + BargeInPolicy.INTERRUPT_WAKE_WORD +
                    "\" 하면 바로 멈춰요 · threshold " + KwsModelConfig.formatThreshold(threshold) +
                    " (평소 " + KwsModelConfig.formatThreshold(idleThresholdLog) + ")" +
                    " · boost " + String.format(Locale.US, "%.1f", boost) +
                    " (평소 " + String.format(Locale.US, "%.1f", idleBoostLog) + ")" +
                    " · 에코 무시 " + BargeInPolicy.ECHO_IGNORE_MS + "ms"
            )

            val frame = ShortArray(FRAME_SAMPLES)
            val floats = FloatArray(FRAME_SAMPLES)
            val rmsWindow = DoubleArray(AMBIENT_WINDOW_FRAMES)
            var rmsPos = 0
            var rmsCount = 0
            val utterRmsRing = DoubleArray(UTTER_WINDOW_FRAMES)
            val utterPeakRing = IntArray(UTTER_WINDOW_FRAMES)
            var utterPos = 0
            var utterCount = 0
            var quietGain = 1.0
            var lastRejectLogAt = 0L

            while (running && session == my) {
                val n = ar.read(frame, 0, frame.size)
                if (n <= 0) {
                    if (running && session == my) {
                        LogBus.add("호출어", "답변 중 중단 대기 마이크 읽기 오류 (" + n + ") — 낭독은 그대로 계속")
                    }
                    break
                }
                var framePeak = 0
                var sumSq = 0.0
                for (i in 0 until n) {
                    val v = frame[i].toInt()
                    val a = if (v < 0) -v else v
                    if (a > framePeak) framePeak = a
                    sumSq += v.toDouble() * v.toDouble()
                }
                val ambientBefore = percentile(rmsWindow, rmsCount)
                val frameRms = sqrt(sumSq / n.coerceAtLeast(1))
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - startedAtMs

                // 에코 무시 구간 — 폰 스피커 소리 시작(어택·끊김)은 모델에 넣지 않고 배경 추정만 갱신한다
                if (BargeInPolicy.isEchoWindow(elapsed)) {
                    rmsWindow[rmsPos] = frameRms
                    rmsPos = (rmsPos + 1) % AMBIENT_WINDOW_FRAMES
                    if (rmsCount < AMBIENT_WINDOW_FRAMES) rmsCount++
                    continue
                }

                val settled = rmsCount >= AMBIENT_WINDOW_FRAMES
                val divisor = QuietWakePolicy.inputDivisor(ambientBefore, framePeak, settled)
                val targetGain = QuietWakePolicy.targetGain(ambientBefore, frameRms, divisor, settled)
                quietGain = QuietWakePolicy.smoothGain(quietGain, targetGain)
                val safeGain = QuietWakePolicy.safeGain(quietGain, divisor, framePeak)
                for (i in 0 until n) {
                    floats[i] = (frame[i] / divisor * safeGain).coerceIn(-1.0, 1.0).toFloat()
                }
                val out = floats.copyOf(n)
                rmsWindow[rmsPos] = frameRms
                rmsPos = (rmsPos + 1) % AMBIENT_WINDOW_FRAMES
                if (rmsCount < AMBIENT_WINDOW_FRAMES) rmsCount++
                utterRmsRing[utterPos] = frameRms
                utterPeakRing[utterPos] = framePeak
                utterPos = (utterPos + 1) % UTTER_WINDOW_FRAMES
                if (utterCount < UTTER_WINDOW_FRAMES) utterCount++

                st.acceptWaveform(out, SAMPLE_RATE)
                while (running && session == my && created.isReady(st)) {
                    created.decode(st)
                    val kw = created.getResult(st).keyword.trim()
                    if (kw.isEmpty()) continue
                    val amb = percentile(rmsWindow, rmsCount)
                    val utterRms = maxRmsValue(utterRmsRing, utterCount)
                    val peak = maxPeakValue(utterPeakRing, utterCount)
                    val now2 = SystemClock.elapsedRealtime()
                    val dec = BargeInPolicy.decide(
                        enabled = true,
                        elapsedSinceTtsStartMs = now2 - startedAtMs,
                        utterRms = utterRms,
                        peak = peak,
                        amb = amb,
                        settled = settled,
                        cooldownOk = BargeInPolicy.cooldownOk(lastDetectedAtMs, now2),
                        idleDeltaDb = idleDeltaDb
                    )
                    if (dec.pass) {
                        lastDetectedAtMs = now2
                        val deltaDb = QuietWakePolicy.relativeDb(utterRms, amb)
                        val detail = String.format(
                            Locale.US,
                            "발화=%.0f · %+.1fdB (배경=%.0f · 피크=%d) · threshold %s · boost %.1f",
                            utterRms, deltaDb, amb, peak, KwsModelConfig.formatThreshold(threshold), boost
                        )
                        LogBus.add("호출어", "답변 중 중단 호출어 감지! \"" + kw + "\" · " + detail)
                        main.post { onBargeIn(kw, detail) }
                        return
                    }
                    val reason = dec.reason
                    if (now2 - lastRejectLogAt >= 1000L) {
                        lastRejectLogAt = now2
                        LogBus.add("호출어", "답변 중 중단 후보 보류 \"" + kw + "\" — " + reason)
                    }
                    created.reset(st)
                    for (i in 0 until UTTER_WINDOW_FRAMES) {
                        utterRmsRing[i] = 0.0
                        utterPeakRing[i] = 0
                    }
                    utterPos = 0
                    utterCount = 0
                }
            }
        } catch (t: Throwable) {
            if (running && session == my) {
                LogBus.add(
                    "호출어",
                    "답변 중 중단 대기 오류 · " + t.javaClass.simpleName + (t.message?.let { " " + it } ?: "") +
                        " — 낭독은 그대로 계속"
                )
            }
        } finally {
            try {
                stream?.release()
            } catch (t: Throwable) {
                // 무시
            }
            synchronized(lock) { if (session == my) running = false }
            releaseAll()
        }
    }

    private fun percentile(samples: DoubleArray, count: Int): Double {
        val n = count.coerceIn(0, samples.size)
        if (n <= 0) return 0.0
        val arr = samples.copyOfRange(0, n)
        arr.sort()
        val idx = (n / 4).coerceIn(0, n - 1)
        return arr[idx]
    }

    private fun maxRmsValue(samples: DoubleArray, count: Int): Double {
        var m = 0.0
        for (i in 0 until count.coerceIn(0, samples.size)) if (samples[i] > m) m = samples[i]
        return m
    }

    private fun maxPeakValue(samples: IntArray, count: Int): Int {
        var m = 0
        for (i in 0 until count.coerceIn(0, samples.size)) if (samples[i] > m) m = samples[i]
        return m
    }
}
