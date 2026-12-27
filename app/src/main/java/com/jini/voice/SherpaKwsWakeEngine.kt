package com.jini.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v3.1-kws: sherpa-onnx 전용 호출어 검출(KeywordSpotter) 엔진.
 *
 *  - 모델: `kairess/ko-kws-zipformer-tiny` (int8 · 약 8.9MB · Apache 2.0 · 오프라인)
 *  - 마이크 16kHz 모노 PCM16 (0.1초 = 1600 샘플) → OnlineStream.acceptWaveform → KeywordSpotter.decode
 *  - 호출어: 설정의 호출어 목록을 내장 bpe.model 로 BPE 토큰화해 `keywords.txt` 로 등록
 *      · 민감도 슬라이더 → threshold (기본 0.75 → 0.247), 가산점 boost 2.0
 *      · 키워드가 문턱값을 넘으면 `[호출어] 감지! … (전용 호출어(KeywordSpotter))` 로그 후 onText → VoiceService 대화 시작
 *  - v3.0 / v2.6 음량 보호 유지:
 *      · 거실 삼성 TV 전원 15초 폴링 (TV 켜짐 = 기준 발화 3000 / 꺼짐 = 1800)
 *      · dB 게이트 (기본 ON +6.5dB, 조용한 방 배경<300 자동 통과) · 최소 피크 800 · 쿨다운(설정 기본 2.5초)
 *      · 소리 입력 0 자동 재연결 (6→10→15초 · 최대 5회) · [마이크] 볼륨 헬스 로그
 *  - 마이크 레벨/상태는 LiveTranscriptBus 로도 발행 (실시간 자막·음량 오버레이)
 *  - 부팅 10초 대기 · WakeLock · 서비스 생명주기는 기존 VoiceService 그대로.
 */
class SherpaKwsWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean, score: Int) -> Unit,
    private val onError: (message: String) -> Unit
) : WakeEngine {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val NUM_THREADS = 2
        private const val MAX_ACTIVE_PATHS = 4
        private const val NUM_TRAILING_BLANKS = 1

        private const val MIC_HEALTH_FIRST_DELAY_MS = 2000L
        private const val MIC_HEALTH_INTERVAL_MS = 15000L

        // ── v1.5: 소리 입력 0 자동 재연결 (SherpaWakeEngine v3.0 과 동일) ──
        private const val ZERO_MIC_WAIT_FIRST_MS = 6000L
        private const val ZERO_MIC_WAIT_SECOND_MS = 10000L
        private const val ZERO_MIC_WAIT_MAX_MS = 15000L
        private const val ZERO_MIC_MAX_ATTEMPTS = 5
        private const val MIC_REOPEN_PAUSE_MS = 300L

        /** 배경 RMS 가 이보다 작으면 TV 없는 조용한 방으로 보고 dB 게이트 자동 통과 */
        const val DB_GATE_QUIET_AMBIENT_RMS = 300.0
        /** 최근 5초 배경 추적 창 (0.1초 프레임 50개) */
        const val AMBIENT_WINDOW_FRAMES = 50
        /** 피크가 이보다 작으면 [호출어] 보류 로그를 찍지 않는다 */
        const val QUIET_LOG_SUPPRESS_PEAK = 1200
        /** v1.4: 발화 구간 최소 피크 — 이보다 작으면 무음/초저소음으로 거부 */
        const val MIN_PEAK = 800
        /** 키워드가 잡히는 순간의 발화 음량/피크를 추정하는 최근 창 (0.1초 프레임 20개 = 2초) */
        const val UTTER_WINDOW_FRAMES = 20
        /** 오버레이에 '듣는 중…' 을 띄우기 시작하는 최소 RMS */
        const val OVERLAY_ACTIVE_RMS = 400.0

        // ── v2.6: 거실 삼성 TV 전원 연동 자동 전환 ──
        const val TV_ON_MIN_RMS = 3000
        const val TV_OFF_MIN_RMS = 1800
        const val TV_STATUS_POLL_INTERVAL_MS = 15000L
        const val TV_STATUS_MAX_FAILURES = 3

        /** 발화 구간 RMS 가 배경 RMS 보다 얼마나 큰지(dB) — 20·log10(발화 / max(배경, 100)) */
        fun relativeDb(utterRms: Double, ambientRms: Double): Double {
            val ambient = Math.max(ambientRms, 100.0)
            val utter = Math.max(utterRms, 1.0)
            return 20.0 * log10(utter / ambient)
        }

        /** 최근 5초 프레임 RMS 배열에서 25th percentile(배경 소음 추정) */
        fun ambientPercentile(samples: DoubleArray, count: Int): Double {
            val n = count.coerceIn(0, samples.size)
            if (n <= 0) return 0.0
            val arr = samples.copyOfRange(0, n)
            arr.sort()
            val idx = (n / 4).coerceIn(0, n - 1)
            return arr[idx]
        }
    }

    private var spotter: KeywordSpotter? = null
    private var spotterKey: String = ""
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var session = 0

    @Volatile
    private var record: AudioRecord? = null

    /** 현재 적용 중인 동적 기준 발화 RMS — 거실 TV 켜짐/기본 3000, 꺼짐 1800 */
    @Volatile
    private var currentMinRms: Int = TV_ON_MIN_RMS

    /** TV 전원 상태 폴링 스레드 (데몬 · stop() 시 종료) */
    @Volatile
    private var tvPoller: Thread? = null

    /** 마지막으로 로그에 남긴 TV 상태 (같은 상태는 engine 재시작 후에도 다시 로그하지 않는다) */
    @Volatile
    private var lastLoggedTvOn: Boolean? = null

    @Synchronized
    private fun ensureSpotter(key: String, threshold: Float): KeywordSpotter {
        val existing = spotter
        if (existing != null && spotterKey == key) return existing
        if (!KwsModelManager.isReady(context)) {
            throw IllegalStateException("전용 호출어 모델이 아직 없어요 — 설정에서 '전용 호출어 모델 다운로드'를 눌러 주세요")
        }
        try {
            existing?.release()
        } catch (t: Throwable) {
            // 무시
        }
        spotter = null
        spotterKey = ""
        val t0 = SystemClock.elapsedRealtime()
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
            keywordsFile = KwsModelManager.keywordsPath(context),
            keywordsScore = KwsModelConfig.KEYWORD_BOOST,
            keywordsThreshold = threshold,
            numTrailingBlanks = NUM_TRAILING_BLANKS,
        )
        val created = KeywordSpotter(null, config)
        spotter = created
        spotterKey = key
        LogBus.add(
            "KWS",
            "전용 호출어 모델 로드 완료 — " + KwsModelConfig.MODEL_NAME + " (int8 · " +
                String.format(Locale.US, "%.1f", (SystemClock.elapsedRealtime() - t0) / 1000.0) +
                "초 · 스레드 " + NUM_THREADS + " · threshold " + KwsModelConfig.formatThreshold(threshold) + ")"
        )
        return created
    }

    /** 설정에 따른 AudioRecord 입력 소스 (기본 MIC, 설정에서 VOICE_RECOGNITION 으로 변경 가능) */
    private fun audioSource(): Int =
        if (Settings.micSource(context) == Settings.MIC_SOURCE_VOICE) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }

    private fun audioSourceLabel(): String = Settings.micSourceLabel(Settings.micSource(context))

    private fun fmt2(v: Float): String = String.format(Locale.US, "%.2f", v)
    private fun fmt1(v: Float): String = String.format(Locale.US, "%.1f", v)

    override fun start() {
        stop()
        running = true
        currentMinRms = TV_ON_MIN_RMS // 시작 시 안전 기본값 3000 (첫 조회는 폴러가 즉시)
        val mySession = ++session
        val worker = Thread {
            var reported = false
            var stream: OnlineStream? = null
            try {
                val cfg = Settings.get(context)
                val wakeWords = cfg.wakeWords
                if (wakeWords.isEmpty()) {
                    throw IllegalStateException("호출어가 비어 있어요 — 설정에서 호출어를 입력해 주세요")
                }
                val sensitivity = cfg.sensitivity
                val threshold = KwsModelConfig.thresholdForSensitivity(sensitivity)
                val kb = KwsModelManager.ensureKeywords(context, wakeWords, threshold)
                if (kb.skipped.isNotEmpty()) {
                    LogBus.add("KWS", "모델 어휘로 바꿀 수 없어 건너뛴 호출어: " + kb.skipped.joinToString(", "))
                }
                val key = kb.lines.joinToString("|") + "#" + KwsModelConfig.formatThreshold(threshold) +
                    "#" + KwsModelConfig.KEYWORD_BOOST
                val kws = ensureSpotter(key, threshold)
                val dbGateEnabled = cfg.dbGateEnabled
                val dbGateDeltaDb = cfg.dbGateDeltaDb
                val cooldownMs = (cfg.cooldownSec * 1000f).toLong()

                // v2.6: 거실 삼성 TV 전원 상태 폴링 시작 (듣는 동안 15초마다 · stop() 시 종료)
                startTvStatusPoller(cfg.baseUrl, cfg.token, mySession)

                val st = kws.createStream()
                stream = st

                val source = audioSource()
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = Math.max(minBuf, FRAME_SAMPLES * 2 * 4)

                fun openMic(): AudioRecord? {
                    val a = AudioRecord(
                        source,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes
                    )
                    if (a.state != AudioRecord.STATE_INITIALIZED) {
                        try {
                            a.release()
                        } catch (t2: Throwable) {
                            // 무시
                        }
                        return null
                    }
                    return a
                }

                val firstAr = openMic()
                if (firstAr == null) {
                    reported = true
                    running = false
                    onError("마이크를 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                    return@Thread
                }
                var ar: AudioRecord = firstAr
                record = ar
                LogBus.add("마이크", "입력 시작 — " + audioSourceLabel() + " 16kHz 모노")
                LogBus.add(
                    "KWS",
                    "전용 호출어 대기 시작 — 호출어 " + wakeWords.size + "개(" + wakeWords.joinToString(", ") + ") → keywords.txt " +
                        kb.lines.size + "줄 · 민감도 " + fmt2(sensitivity) + " (threshold " +
                        KwsModelConfig.formatThreshold(threshold) + " · boost " + fmt1(KwsModelConfig.KEYWORD_BOOST) + ") · 쿨다운 " +
                        fmt1(cfg.cooldownSec) + "초 · dB 게이트 " +
                        (if (dbGateEnabled) {
                            "ON(+" + fmt1(dbGateDeltaDb) + "dB, 배경<" + DB_GATE_QUIET_AMBIENT_RMS.roundToInt() + " 자동통과)"
                        } else {
                            "OFF"
                        }) +
                        " · 기준 발화 ≥TV연동(꺼짐" + TV_OFF_MIN_RMS + "/켜짐" + TV_ON_MIN_RMS + "·현재 " + currentMinRms + ")"
                )
                ar.startRecording()

                val frame = ShortArray(FRAME_SAMPLES)
                val floats = FloatArray(FRAME_SAMPLES)

                // ── 배경 소음 창 (최근 5초, 25th percentile) ──
                val rmsWindow = DoubleArray(AMBIENT_WINDOW_FRAMES)
                var rmsWindowPos = 0
                var rmsWindowCount = 0

                // ── 최근 발화 창 (최근 2초) — 키워드가 잡히는 순간의 발화 음량/피크 추정 ──
                val utterRmsRing = DoubleArray(UTTER_WINDOW_FRAMES)
                val utterPeakRing = IntArray(UTTER_WINDOW_FRAMES)
                var utterPos = 0
                var utterCount = 0

                fun pushFrame(r: Double, peak: Int) {
                    rmsWindow[rmsWindowPos] = r
                    rmsWindowPos = (rmsWindowPos + 1) % AMBIENT_WINDOW_FRAMES
                    if (rmsWindowCount < AMBIENT_WINDOW_FRAMES) rmsWindowCount++
                    utterRmsRing[utterPos] = r
                    utterPeakRing[utterPos] = peak
                    utterPos = (utterPos + 1) % UTTER_WINDOW_FRAMES
                    if (utterCount < UTTER_WINDOW_FRAMES) utterCount++
                }

                fun resetUtter() {
                    for (i in 0 until UTTER_WINDOW_FRAMES) {
                        utterRmsRing[i] = 0.0
                        utterPeakRing[i] = 0
                    }
                    utterPos = 0
                    utterCount = 0
                }

                fun utterRmsMax(): Double {
                    var m = 0.0
                    for (i in 0 until utterCount) if (utterRmsRing[i] > m) m = utterRmsRing[i]
                    return m
                }

                fun utterPeakMax(): Int {
                    var m = 0
                    for (i in 0 until utterCount) if (utterPeakRing[i] > m) m = utterPeakRing[i]
                    return m
                }

                fun currentAmbientRms(): Double = ambientPercentile(rmsWindow, rmsWindowCount)

                var lastWakeAt = 0L
                var lastRejectLogAt = 0L

                // ── [마이크] 볼륨 헬스 상태 ──
                val startedAt = SystemClock.elapsedRealtime()
                var nextMicCheckAt = startedAt + MIC_HEALTH_FIRST_DELAY_MS
                var windowPeak = 0
                var lastMicState = -1

                // ── v1.5: 소리 입력 0 자동 재연결 상태 ──
                var zeroSinceAt = 0L
                var zeroRetryAttempts = 0
                var zeroGaveUp = false

                while (running && session == mySession) {
                    val n = ar.read(frame, 0, frame.size)
                    if (n < 0) {
                        reported = true
                        onError("마이크 읽기 오류 (" + n + ")")
                        break
                    }
                    if (n == 0) continue

                    var framePeak = 0
                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val v = frame[i].toInt()
                        val a = if (v < 0) -v else v
                        if (a > framePeak) framePeak = a
                        sumSq += v.toDouble() * v.toDouble()
                        floats[i] = frame[i] / 32768.0f
                    }
                    if (framePeak > windowPeak) windowPeak = framePeak
                    val frameRms = sqrt(sumSq / n.coerceAtLeast(1))
                    pushFrame(frameRms, framePeak)
                    val ambientNow = currentAmbientRms()
                    val dbNow = relativeDb(frameRms, ambientNow)

                    st.acceptWaveform(floats.copyOf(n), SAMPLE_RATE)
                    while (kws.isReady(st)) {
                        kws.decode(st)
                        val result = kws.getResult(st)
                        val kw = result.keyword.trim()
                        if (kw.isEmpty()) continue

                        val now = SystemClock.elapsedRealtime()
                        val utterRms = utterRmsMax()
                        val peak = utterPeakMax()
                        val amb = currentAmbientRms()
                        val deltaDb = relativeDb(utterRms, amb)
                        val quietRoom = amb < DB_GATE_QUIET_AMBIENT_RMS
                        val minRms = currentMinRms

                        val levelOk = !dbGateEnabled || quietRoom ||
                            (utterRms >= minRms.toDouble() && deltaDb >= dbGateDeltaDb)
                        val peakOk = peak >= MIN_PEAK
                        val cooldownOk = lastWakeAt == 0L || now - lastWakeAt >= cooldownMs

                        if (levelOk && peakOk && cooldownOk) {
                            lastWakeAt = now
                            LiveTranscriptBus.onWakeDetected(kw, frameRms.toFloat(), dbNow.toFloat())
                            LogBus.add(
                                "호출어",
                                "감지! \"" + kw + "\" (전용 호출어 KeywordSpotter) · 발화=" +
                                    String.format(Locale.US, "%.0f", utterRms) + " · " +
                                    String.format(Locale.US, "%+.1f", deltaDb) + "dB (배경=" +
                                    String.format(Locale.US, "%.0f", amb) + " · 피크=" + peak + ")" +
                                    (if (!dbGateEnabled) " · dB 게이트 꺼짐" else if (quietRoom) " · 조용한 방 자동 통과" else "") +
                                    " · threshold " + KwsModelConfig.formatThreshold(threshold)
                            )
                            onText(kw, true, 100)
                        } else {
                            val why = when {
                                !cooldownOk -> "쿨다운 (남은 " +
                                    String.format(Locale.US, "%.1f", (cooldownMs - (now - lastWakeAt)) / 1000.0) + "초)"
                                !peakOk -> "소리 너무 작음 (피크=" + peak + ")"
                                utterRms < minRms.toDouble() -> "발화 부족 (발화=" +
                                    String.format(Locale.US, "%.0f", utterRms) + " < " + minRms + ", " +
                                    String.format(Locale.US, "%+.1f", deltaDb) + "dB)"
                                else -> "배경 대비 음량 부족 (" + String.format(Locale.US, "%+.1f", deltaDb) +
                                    "dB < +" + fmt1(dbGateDeltaDb) + "dB, 배경=" + String.format(Locale.US, "%.0f", amb) + ")"
                            }
                            if (now - lastRejectLogAt >= 1000L && (peak >= QUIET_LOG_SUPPRESS_PEAK || utterRms >= 1000.0)) {
                                lastRejectLogAt = now
                                LogBus.add("호출어", "후보 보류 \"" + kw + "\" — " + why)
                            }
                        }
                        kws.reset(st)
                        resetUtter()
                    }

                    // 실시간 자막/음량 오버레이 (0.1초마다 — 리스너가 있을 때만 메인으로 전달됨)
                    if (frameRms >= OVERLAY_ACTIVE_RMS) {
                        LiveTranscriptBus.updatePartial("듣는 중…", frameRms.toFloat(), dbNow.toFloat())
                    } else {
                        LiveTranscriptBus.updatePartial("", frameRms.toFloat(), dbNow.toFloat())
                    }

                    // ── v1.5: 소리 입력 0 자동 재연결 ──
                    val now = SystemClock.elapsedRealtime()
                    if (framePeak > 0) {
                        zeroSinceAt = 0L
                        if (zeroRetryAttempts > 0) {
                            LogBus.add("마이크", "소리 입력 회복 (피크=" + framePeak + ") — 자동 재연결 카운터 초기화")
                            zeroRetryAttempts = 0
                        }
                        zeroGaveUp = false
                    } else {
                        if (zeroSinceAt == 0L) zeroSinceAt = now
                        if (!zeroGaveUp) {
                            val zeroFor = now - zeroSinceAt
                            val waitMs = when (zeroRetryAttempts) {
                                0 -> ZERO_MIC_WAIT_FIRST_MS
                                1 -> ZERO_MIC_WAIT_SECOND_MS
                                else -> ZERO_MIC_WAIT_MAX_MS
                            }
                            if (zeroFor >= waitMs) {
                                if (zeroRetryAttempts >= ZERO_MIC_MAX_ATTEMPTS) {
                                    zeroGaveUp = true
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 계속 — 자동 재연결 " + ZERO_MIC_MAX_ATTEMPTS +
                                            "회 뒤 잠시 멈춥니다 (소리가 들어오면 다시 재시도)"
                                    )
                                } else {
                                    zeroRetryAttempts++
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 지속 → 자동 재연결 시도 (" + zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS + ")"
                                    )
                                    record = null
                                    try {
                                        ar.stop()
                                    } catch (t: Throwable) {
                                        // 무시
                                    }
                                    try {
                                        ar.release()
                                    } catch (t: Throwable) {
                                        // 무시
                                    }
                                    try {
                                        Thread.sleep(MIC_REOPEN_PAUSE_MS)
                                    } catch (e: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                    }
                                    if (!running || session != mySession) break
                                    val fresh = openMic()
                                    if (fresh == null) {
                                        reported = true
                                        onError("마이크를 다시 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                                        break
                                    }
                                    ar = fresh
                                    record = fresh
                                    fresh.startRecording()
                                    resetUtter()
                                    windowPeak = 0
                                    lastMicState = -1
                                    zeroSinceAt = SystemClock.elapsedRealtime()
                                    nextMicCheckAt = zeroSinceAt + MIC_HEALTH_FIRST_DELAY_MS
                                    LogBus.add(
                                        "마이크",
                                        "입력 다시 시작 — " + audioSourceLabel() + " 16kHz 모노 (자동 재연결 " +
                                            zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS + ")"
                                    )
                                    continue
                                }
                            }
                        }
                    }

                    // 마이크 입력 볼륨 헬스: 첫 2초 뒤 1회 + 이후 15초마다, 상태가 바뀔 때만 로그
                    if (now >= nextMicCheckAt) {
                        val state = if (windowPeak <= 0) 0 else 1
                        if (state != lastMicState) {
                            lastMicState = state
                            if (state == 0) {
                                LogBus.add("마이크", "소리 입력 0 (다른 앱 점유/무음 가능)")
                            } else {
                                LogBus.add("마이크", "정상 (피크=" + windowPeak + ")")
                            }
                        }
                        windowPeak = 0
                        nextMicCheckAt = now + MIC_HEALTH_INTERVAL_MS
                    }
                }
            } catch (err: Throwable) {
                if (running && session == mySession) {
                    reported = true
                    onError(err.message ?: err.javaClass.simpleName)
                }
            } finally {
                try {
                    stream?.release()
                } catch (t: Throwable) {
                    // 무시
                }
                val ar = record
                record = null
                try {
                    ar?.stop()
                } catch (t: Throwable) {
                    // 무시
                }
                try {
                    ar?.release()
                } catch (t: Throwable) {
                    // 무시
                }
                if (running && session == mySession && !reported) {
                    onError("호출어 스레드가 예기치 않게 멈췄어요")
                }
            }
        }
        worker.name = "jini-kws-sherpa"
        thread = worker
        worker.start()
    }

    /**
     * v2.6: 거실 삼성 TV 전원 상태 폴러 — 듣는 동안 15초마다 GET {baseUrl}/samsung/status 를 조회해
     * 동적 기준 발화(currentMinRms)를 바꾼다.
     *  - TV 켜짐(on)            → 3000 (TV 오탐 차단)
     *  - TV 꺼짐(off / standby) → 1800 (작은 호출 즉시 통과)
     *  - 최초 기본값 · 조회 실패 → 안전 기본값 3000 (유효한 직전 상태가 있으면 유지, 3회 연속 실패 시 3000 폴백)
     */
    private fun startTvStatusPoller(baseUrl: String, token: String, mySession: Int) {
        val t = Thread {
            var failStreak = 0
            var errorLogged = false
            while (running && session == mySession) {
                val res = JiniClient.fetchSamsungStatus(baseUrl, token)
                val tvOn: Boolean? = when {
                    res.ok && res.power == "on" -> true
                    res.ok && (res.power == "off" || res.power == "standby") -> false
                    else -> null
                }
                if (tvOn != null) {
                    failStreak = 0
                    errorLogged = false
                    val newMin = if (tvOn) TV_ON_MIN_RMS else TV_OFF_MIN_RMS
                    currentMinRms = newMin
                    if (lastLoggedTvOn != tvOn) {
                        lastLoggedTvOn = tvOn
                        if (tvOn) {
                            LogBus.add("TV연동", "거실 TV 켜짐 → 기준 발화 " + newMin + " (TV 오탐 차단)")
                        } else {
                            LogBus.add("TV연동", "거실 TV 꺼짐 → 기준 발화 " + newMin + " (작은 호출 즉시 통과)")
                        }
                    }
                } else {
                    failStreak++
                    val reason = if (res.ok) "power=" + res.power.ifBlank { "?" } else res.error.ifBlank { "조회 실패" }
                    if (!errorLogged) {
                        errorLogged = true
                        LogBus.add("TV연동", "상태 조회 실패 (" + reason.take(120) + ") → 기준 발화 " + currentMinRms + " 유지")
                    }
                    if (failStreak >= TV_STATUS_MAX_FAILURES) {
                        if (currentMinRms != TV_ON_MIN_RMS) {
                            currentMinRms = TV_ON_MIN_RMS
                            LogBus.add(
                                "TV연동",
                                "상태 조회 " + TV_STATUS_MAX_FAILURES + "회 연속 실패 → 안전 기준 발화 " + TV_ON_MIN_RMS +
                                    " (TV 오탐 차단)"
                            )
                        }
                        lastLoggedTvOn = true
                    }
                }
                // 15초 간격 — 200ms 씩 끊어 잠가 stop() 시 즉시 종료
                val until = SystemClock.elapsedRealtime() + TV_STATUS_POLL_INTERVAL_MS
                while (running && session == mySession && SystemClock.elapsedRealtime() < until) {
                    try {
                        Thread.sleep(200L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                }
            }
        }
        t.isDaemon = true
        t.name = "jini-kws-tv-status"
        tvPoller = t
        t.start()
    }

    /** 마이크·스트림만 정리하고 모델(KeywordSpotter)은 메모리에 남긴다. */
    override fun stop() {
        running = false
        session++
        val poller = tvPoller
        tvPoller = null
        if (poller != null && poller != Thread.currentThread()) {
            poller.interrupt()
            try {
                poller.join(300)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val ar = record
        if (ar != null) {
            try {
                ar.stop()
            } catch (t: Throwable) {
                // 무시
            }
        }
        val t = thread
        thread = null
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(800)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        LiveTranscriptBus.clear()
    }

    /** 서비스 종료 시 모델까지 해제 */
    override fun release() {
        stop()
        synchronized(this) {
            try {
                spotter?.release()
            } catch (t: Throwable) {
                // 무시
            }
            spotter = null
            spotterKey = ""
        }
    }

    override fun isActive(): Boolean = running && thread != null
}
