package com.jini.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v3.0: sherpa-onnx 스트리밍 한국어 음성인식(OnlineRecognizer)으로 호출어를 기다리는 엔진.
 *
 *  - 모델: `sherpa-onnx-streaming-zipformer-korean-2024-06-16` (int8 · 약 132MB · Apache 2.0 · 오프라인)
 *  - 마이크 16kHz 모노 PCM16 (0.1초 = 1600 샘플 프레임) → `OnlineStream.acceptWaveform` → `decode`
 *  - Vosk 와 달리 Grammar·흡수 단어 48개 같은 꼼수 없이 **진짜 한국어 문장을 그대로 전사**한다.
 *      [Sherpa] "들은 문장"  (partial 은 문장이 바뀔 때만 · 최소 300ms 간격 · 설정의 진단 로그 토글 연동)
 *  - 호출어 판정: 실시간 partial/final 전사에 설정 호출어("뚱이 대답" 등)가
 *      · 공백 제거 후 정확히 들어 있거나
 *      · 발음이 비슷하면(자모 분해 + 흔한 혼동 정리, 민감도 연동 유사도 기준 — WakeMatcher)
 *    즉시 깨운다. `[호출어] 감지! "뚱이 대답" (전체: "…") — 중간인식|확정 · 정확|발음 유사 93% · …`
 *  - v2.6 그대로 유지하는 TV 연동·음량 게이트:
 *      · 거실 삼성 TV 전원 상태 15초 폴링 (GET /samsung/status)
 *          TV 켜짐 = 기준 발화 3000 (TV 오탐 차단) / TV 꺼짐 = 1800 (작은 호출 즉시 통과)
 *          최초·조회 실패 시 안전 기본값 3000, 3회 연속 실패 시 3000 폴백
 *      · 부분(partial) 즉시 감지: dB 게이트 ON 이면 `발화 RMS ≥ 현재 기준` 그리고 `배경 대비 +15.0dB 이상`,
 *        쿨다운(설정 기본 2.5초) 준수. dB 게이트 OFF 면 음량 조건 없이 즉시.
 *      · 확정(final) 감지: dB 게이트 ON 이면 조용한 방(배경 RMS < 300)은 자동 통과,
 *        아니면 `배경 대비 deltaDb ≥ 설정 기준(기본 +6.5dB)`. 최소 피크 800.
 *        전체 단어가 5개를 넘는 장문 속 매칭은 `발화 ≥ 현재 기준 && +15.0dB` 인 강한 호출만 통과(장문 예외).
 *  - v1.5 마이크 0 입력 자동 복구(6초→10초→15초·최대 5회), [마이크] 볼륨 헬스 로그, 부팅 대기·WakeLock 은 VoiceService.
 */
class SherpaWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean, score: Int) -> Unit,
    private val onError: (message: String) -> Unit,
    /** v3.6.11: 서비스 전체가 공유하는 마이크 소유권 게이트 (동시 점유 0 · 세대 분리) */
    private val mic: MicOwnership = MicOwnership(),
    /** v3.6.12 (P1-3): 엔진 재시작을 넘어 공유하는 재생성 예산 — 시간창 안 전체 상한 */
    private val budget: MicRecreateBudget = MicRecreateBudget()
) : WakeEngine {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val SHERPA_LOG_MIN_INTERVAL_MS = 300L // partial 로그 최소 간격 (바뀔 때만)
        private const val MIC_HEALTH_FIRST_DELAY_MS = 2000L
        private const val MIC_HEALTH_INTERVAL_MS = 15000L
        private const val NUM_THREADS = 2

        // ── v1.5: 소리 입력 0 자동 재연결 ──
        private const val ZERO_MIC_WAIT_FIRST_MS = 6000L
        private const val ZERO_MIC_WAIT_SECOND_MS = 10000L
        private const val ZERO_MIC_WAIT_MAX_MS = 15000L
        private const val ZERO_MIC_MAX_ATTEMPTS = 5
        private const val MIC_REOPEN_PAUSE_MS = 300L

        /** 배경 RMS 가 이보다 작으면 TV 없는 조용한 방으로 보고 dB 게이트 자동 통과 */
        const val DB_GATE_QUIET_AMBIENT_RMS = 300.0
        /** 최근 5초 배경 추적 창 (0.1초 프레임 50개) */
        const val AMBIENT_WINDOW_FRAMES = 50
        /** 피크가 이보다 작으면 [Sherpa] 진단 로그를 찍지 않는다 (무음 헛소리 억제) */
        const val QUIET_LOG_SUPPRESS_PEAK = 1200
        /** v1.4: 발화 구간 최소 피크 — 이보다 작으면 무음/초저소음으로 거부 */
        const val MIN_PEAK = 800

        /** v1.9: 이 단어 수를 넘는 장문 속 부분일치는 강한 호출(발화 기준 + dB)만 예외 통과 */
        const val MAX_PARTIAL_WORDS = 5
        /** v2.6: 중간인식 즉시 통과에 필요한 배경 대비 최소 상대 음량 dB */
        const val PARTIAL_INSTANT_MIN_DELTA_DB = 15.0
        /** v2.0: 장문 예외에 필요한 배경 대비 최소 상대 음량 dB */
        const val LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB = 15.0
        /** v2.1: '중간인식 보류' 로그를 남기는 최소 발화 RMS — 이보다 작으면 조용히 스킵 */
        const val PARTIAL_SKIP_LOG_MIN_RMS = 1000.0

        // ── v2.6: 거실 삼성 TV 전원 연동 자동 전환 ──
        /** TV 켜짐/기본값(조회 실패 포함) → 기준 발화 3000 (TV 오탐 차단) */
        const val TV_ON_MIN_RMS = 3000
        /** TV 꺼짐(off/standby) → 기준 발화 1800 (작은 호출 즉시 통과) */
        const val TV_OFF_MIN_RMS = 1800
        const val TV_STATUS_POLL_INTERVAL_MS = 15000L
        const val TV_STATUS_MAX_FAILURES = 3

        /** v1.7: 발화 구간 RMS 가 배경 RMS 보다 얼마나 큰지(dB) — 20·log10(발화 / max(배경, 100)) */
        fun relativeDb(utterRms: Double, ambientRms: Double): Double {
            val ambient = Math.max(ambientRms, 100.0)
            val utter = Math.max(utterRms, 1.0)
            return 20.0 * log10(utter / ambient)
        }

        /** 로그용 dB 표기 — 항상 "+X.XdB (배경=AAA / 발화=BBB)" 형태 */
        fun dbDetail(deltaDb: Double, ambientRms: Double, utterRms: Double): String =
            String.format(Locale.US, "%+.1fdB (배경=%.0f / 발화=%.0f)", deltaDb, ambientRms, utterRms)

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

    private var recognizer: OnlineRecognizer? = null
    @Volatile
    private var thread: Thread? = null

    /** v3.6.12 (P1-4): 살아 있는 작업 스레드 추적 · 네이티브 모델 해제를 마지막 스레드 종료 뒤로 미루는 게이트 */
    private val modelGate = NativeModelGate()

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
    private fun ensureRecognizer(): OnlineRecognizer {
        val existing = recognizer
        if (existing != null) return existing
        if (!SherpaModelManager.isReady(context)) {
            throw IllegalStateException("한국어 모델이 아직 없어요 — 설정에서 '한국어 모델 다운로드'를 눌러 주세요")
        }
        val t0 = SystemClock.elapsedRealtime()
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = SherpaModelManager.encoderPath(context),
                    decoder = SherpaModelManager.decoderPath(context),
                    joiner = SherpaModelManager.joinerPath(context),
                ),
                tokens = SherpaModelManager.tokensPath(context),
                numThreads = NUM_THREADS,
                debug = false,
                provider = "cpu",
                modelType = "zipformer", // zipformer v1 (streaming-zipformer-korean-2024-06-16)
            ),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0.0f),
                rule2 = EndpointRule(true, 1.2f, 0.0f),
                rule3 = EndpointRule(false, 0.0f, 20.0f),
            ),
            enableEndpoint = true,
            decodingMethod = "greedy_search",
            maxActivePaths = 4,
        )
        val created = OnlineRecognizer(config = config)
        recognizer = created
        LogBus.add(
            "Sherpa",
            "모델 로드 완료 — " + SherpaModelManager.MODEL_NAME + " (int8 · " +
                String.format(Locale.US, "%.1f", (SystemClock.elapsedRealtime() - t0) / 1000.0) +
                "초 · 스레드 " + NUM_THREADS + ")"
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
            // v3.6.11: 이 세대만의 녹음 객체·소유권 — finally 에서 공유 필드 record 를 다시 읽지 않는다
            var myAr: AudioRecord? = null
            var myLease: MicOwnership.Lease? = null
            // v3.6.11: finally 에서도 이 세대의 AudioRecord 만 해제할 수 있게 함수를 바깥에 선언한다
            var releaseOwned: (String) -> Unit = { _ -> }
            try {
                if (Settings.wakeWords(context).isEmpty()) {
                    throw IllegalStateException("호출어가 비어 있어요 — 설정에서 호출어를 입력해 주세요")
                }
                val rec = ensureRecognizer()
                val config = Settings.get(context)
                val sensitivity = config.sensitivity
                val wakeWords = config.wakeWords
                val dbGateEnabled = config.dbGateEnabled
                val dbGateDeltaDb = config.dbGateDeltaDb
                val cooldownMs = (config.cooldownSec * 1000f).toLong()

                // v2.6: 거실 삼성 TV 전원 상태 폴링 시작 (듣는 동안 15초마다 · stop() 시 종료)
                startTvStatusPoller(config.baseUrl, config.token, mySession)

                val st = rec.createStream()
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

                // v3.6.11: 이 세대의 AudioRecord 만 stop → release → 소유권 해제
                fun releaseLocal(why: String) {
                    val a = myAr
                    val l = myLease
                    myAr = null
                    myLease = null
                    if (a != null) {
                        if (record === a) record = null
                        try {
                            if (a.recordingState == AudioRecord.RECORDSTATE_RECORDING) a.stop()
                        } catch (t: Throwable) {
                            // 무시
                        }
                        if (l != null) mic.markStopped(l.owner, l.generation)
                        try {
                            a.release()
                        } catch (t: Throwable) {
                            // 무시
                        }
                        // v3.6.12 (P2-6): 실제 녹음 객체 수명주기 추적 해제 — release 완료 뒤
                        mic.detachRecord(a)
                    } else if (l != null) {
                        mic.markStopped(l.owner, l.generation)
                    }
                    if (l != null) {
                        mic.release(l.owner, l.generation)
                        LogBus.add("마이크", "입력 해제 — " + why + " · 세대=" + l.generation + " · " + mic.snapshot())
                    }
                }
                releaseOwned = { why -> releaseLocal(why) }

                /**
                 * v3.6.12 (P1-1): 소유권 획득 → AudioRecord 생성 → 시작을 [MicOpenFlow] 로 묶는다
                 * (acquire 직후 myLease 에 저장 → 생성자 예외·실패·취소에도 정확히 한 번 반납).
                 */
                fun openOwned(purpose: String): AudioRecord? {
                    var failReason = ""
                    val opened = try {
                        MicOpenFlow.open<AudioRecord>(
                            mic, MicOwner.KWS, SystemClock.elapsedRealtime(), 3000L,
                            canContinue = { running && session == mySession },
                            bindLease = { l -> myLease = l },
                            create = { openMic() },
                            start = { rec ->
                                rec.startRecording()
                                val ok = rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
                                if (!ok) LogBus.add("마이크", "입력 시작 실패 — 상태=" + rec.recordingState + " · 세대=" + (myLease?.generation ?: -1L))
                                ok
                            },
                            bindObject = { rec ->
                                myAr = rec
                                record = rec
                            },
                            attach = { rec -> mic.attachRecord(rec) },
                            releaseAll = { releaseOwned("입력 열기 실패") },
                            onFail = { why -> failReason = why }
                        )
                    } catch (t: Throwable) {
                        failReason = "예외: " + t.javaClass.simpleName
                        null
                    }
                    if (opened == null) {
                        LogBus.add(
                            "마이크",
                            (if (failReason == "소유권 대기 시간 초과") "소유권 대기 시간 초과 — 호출어 대기 마이크를 열지 못했습니다"
                            else "입력 열기 실패(" + failReason + ") — 호출어 대기 마이크를 열지 못했습니다") +
                                " · " + mic.snapshot()
                        )
                        return null
                    }
                    LogBus.add(
                        "마이크",
                        "입력 시작 — " + audioSourceLabel() + " 16kHz 모노 · 소유자=" + MicOwner.KWS.label +
                            " · 세대=" + (myLease?.generation ?: -1L) + (if (purpose.isNotEmpty()) " · " + purpose else "") +
                            " · " + mic.snapshot()
                    )
                    return opened
                }

                val firstAr = openOwned("")
                if (firstAr == null) {
                    if (!running || session != mySession) return@Thread
                    reported = true
                    running = false
                    onError("마이크를 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                    return@Thread
                }
                var ar: AudioRecord = firstAr
                LogBus.add(
                    "Sherpa",
                    "스트리밍 한국어 인식 엔진 시작 — " + SherpaModelManager.MODEL_NAME + " (int8) · 호출어 " +
                        wakeWords.size + "개(" + wakeWords.joinToString(", ") + ") · 민감도 " + fmt2(sensitivity) +
                        " (발음 유사도 기준 " + fmt2(WakeMatcher.similarityThreshold(sensitivity)) + ") · 쿨다운 " +
                        fmt1(config.cooldownSec) + "초 · dB 게이트 " +
                        (if (dbGateEnabled) {
                            "ON(+" + fmt1(dbGateDeltaDb) + "dB, 배경<" + DB_GATE_QUIET_AMBIENT_RMS.roundToInt() + " 자동통과)"
                        } else {
                            "OFF"
                        }) +
                        " · 기준 발화 ≥TV연동(꺼짐" + TV_OFF_MIN_RMS + "/켜짐" + TV_ON_MIN_RMS + "·현재 " + currentMinRms +
                        "·+" + fmt1(PARTIAL_INSTANT_MIN_DELTA_DB.toFloat()) + "dB) · 장문 최대 " + MAX_PARTIAL_WORDS + "단어"
                )
                val frame = ShortArray(FRAME_SAMPLES)

                // ── 전사(partial) 로그 상태 ──
                var lastPartialText = ""
                var lastSherpaLogText = ""
                var lastSherpaLogAt = 0L

                // ── 발화 구간 음량 상태 ──
                var utterPeak = 0
                var utterRmsMax = 0.0
                val rmsWindow = DoubleArray(AMBIENT_WINDOW_FRAMES)
                var rmsWindowPos = 0
                var rmsWindowCount = 0

                // ── 호출어 감지 상태 ──
                var lastWakeEmitAt = 0L
                var partialSkipLogged = false
                var cooldownLogged = false
                var wokeInUtterance = false

                fun pushFrameRms(r: Double) {
                    rmsWindow[rmsWindowPos] = r
                    rmsWindowPos = (rmsWindowPos + 1) % AMBIENT_WINDOW_FRAMES
                    if (rmsWindowCount < AMBIENT_WINDOW_FRAMES) rmsWindowCount++
                }

                fun currentAmbientRms(): Double = ambientPercentile(rmsWindow, rmsWindowCount)

                fun logSherpa(text: String, isFinal: Boolean, peak: Int) {
                    if (!Settings.sherpaLog(context)) return
                    if (!isFinal && peak < QUIET_LOG_SUPPRESS_PEAK) return
                    val now = SystemClock.elapsedRealtime()
                    if (!isFinal) {
                        if (text == lastSherpaLogText) return
                        if (now - lastSherpaLogAt < SHERPA_LOG_MIN_INTERVAL_MS) return
                    }
                    lastSherpaLogText = text
                    lastSherpaLogAt = now
                    if (isFinal) {
                        LogBus.add("Sherpa", "\"" + text + "\" (확정)")
                    } else {
                        LogBus.add("Sherpa", "\"" + text + "\"")
                    }
                }

                fun matchLabel(m: WakeMatcher.WakeMatch): String =
                    if (m.exact) "정확 일치" else "발음 유사 " + (m.similarity * 100f).roundToInt() + "%"

                fun handlePartial(text: String, peak: Int, utterRms: Double, ambientRms: Double) {
                    logSherpa(text, false, peak)
                    if (!running || session != mySession) return
                    val match = WakeMatcher.find(text, wakeWords, sensitivity) ?: return
                    val deltaDb = relativeDb(utterRms, ambientRms)
                    val now = SystemClock.elapsedRealtime()
                    val uttText = String.format(Locale.US, "%.0f", utterRms)
                    val deltaText = String.format(Locale.US, "%+.1f", deltaDb)
                    val bgText = String.format(Locale.US, "%.0f", ambientRms)
                    val minRms = currentMinRms
                    val strongOk = utterRms >= minRms.toDouble() && deltaDb >= PARTIAL_INSTANT_MIN_DELTA_DB

                    // 1) dB 게이트 ON 이면 발화 기준(현재 동적 기준) + 배경 대비 +15.0dB 를 만족해야 즉시 깨운다
                    if (dbGateEnabled && !strongOk) {
                        if (!partialSkipLogged && utterRms >= PARTIAL_SKIP_LOG_MIN_RMS) {
                            partialSkipLogged = true
                            val why = if (utterRms < minRms.toDouble()) {
                                "발화 부족 (발화=" + uttText + " < " + minRms + ", " + deltaText + "dB)"
                            } else {
                                "배경 대비 음량 부족 (" + deltaText + "dB < +" +
                                    fmt1(PARTIAL_INSTANT_MIN_DELTA_DB.toFloat()) + "dB, 발화=" + uttText +
                                    " · 배경=" + bgText + ")"
                            }
                            LogBus.add(
                                "호출어",
                                "중간인식 보류 \"" + match.phrase + "\" (전체: \"" + text + "\") — " + why
                            )
                        }
                        return
                    }

                    // 2) 쿨다운 — 방금 깨운 호출 뒤에는 다시 깨우지 않는다 (같은 문장의 확정 결과 포함)
                    if (lastWakeEmitAt != 0L && now - lastWakeEmitAt < cooldownMs) {
                        if (!cooldownLogged) {
                            cooldownLogged = true
                            val leftSec = (cooldownMs - (now - lastWakeEmitAt)) / 1000.0
                            LogBus.add(
                                "호출어",
                                "중간인식 보류 \"" + match.phrase + "\" (전체: \"" + text + "\") — 쿨다운 (남은 " +
                                    String.format(Locale.US, "%.1f", leftSec) + "초)"
                            )
                        }
                        return
                    }

                    // 통과 — 즉시 깨운다
                    lastWakeEmitAt = now
                    partialSkipLogged = true
                    wokeInUtterance = true
                    val gateNote = if (dbGateEnabled) " · 기준 발화 " + minRms else " · dB 게이트 꺼짐"
                    LogBus.add(
                        "호출어",
                        "감지! \"" + match.phrase + "\" (전체: \"" + text + "\") — 중간인식 · " + matchLabel(match) +
                            " · 발화=" + uttText + " · " + deltaText + "dB (배경=" + bgText + ")" + gateNote
                    )
                    onText(match.phrase, true, (match.similarity * 100f).roundToInt())
                }

                fun handleFinal(text: String, peak: Int, utterRms: Double, ambientRms: Double) {
                    logSherpa(text, true, peak)
                    if (!running || session != mySession) return
                    val match = WakeMatcher.find(text, wakeWords, sensitivity) ?: return
                    val deltaDb = relativeDb(utterRms, ambientRms)
                    val dbText = dbDetail(deltaDb, ambientRms, utterRms)
                    val quietRoom = ambientRms < DB_GATE_QUIET_AMBIENT_RMS
                    val now = SystemClock.elapsedRealtime()
                    val uttText = String.format(Locale.US, "%.0f", utterRms)
                    val minRms = currentMinRms

                    // 1) 쿨다운 — 중간인식에서 이미 깼거나 직전 호출 뒤에는 중복으로 깨우지 않는다
                    if (lastWakeEmitAt != 0L && now - lastWakeEmitAt < cooldownMs) {
                        LogBus.add(
                            "호출어",
                            "확정 결과 보류 \"" + match.phrase + "\" (전체: \"" + text + "\") — 쿨다운 (남은 " +
                                String.format(Locale.US, "%.1f", (cooldownMs - (now - lastWakeEmitAt)) / 1000.0) + "초)"
                        )
                        return
                    }

                    // 2) 장문 속 부분일치 — 전체 단어가 5개를 넘으면 강한 호출만 예외 통과
                    val totalWords = WakeMatcher.tokens(text).size
                    val matchWords = WakeMatcher.tokens(match.phrase).size.coerceAtLeast(1)
                    if (totalWords > MAX_PARTIAL_WORDS && totalWords > matchWords) {
                        val strongLong = dbGateEnabled &&
                            utterRms >= minRms.toDouble() &&
                            deltaDb >= LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB
                        if (strongLong) {
                            LogBus.add(
                                "호출어",
                                "장문 예외 통과 \"" + match.phrase + "\" (전체: \"" + text + "\") — 단어 " + totalWords +
                                    "개 · 발화=" + uttText + " · " + String.format(Locale.US, "%+.1f", deltaDb) +
                                    "dB (배경=" + String.format(Locale.US, "%.0f", ambientRms) + ") · 기준 발화 " + minRms
                            )
                        } else {
                            val longWhy = when {
                                !dbGateEnabled -> "dB 게이트 꺼짐"
                                utterRms < minRms.toDouble() -> "발화=" + uttText + " < " + minRms
                                else -> "배경 대비 음량 부족 (" + String.format(Locale.US, "%+.1f", deltaDb) +
                                    "dB < +" + fmt1(LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB.toFloat()) + "dB)"
                            }
                            if (peak >= QUIET_LOG_SUPPRESS_PEAK || utterRms >= PARTIAL_SKIP_LOG_MIN_RMS) {
                                LogBus.add(
                                    "호출어",
                                    "후보 무시 \"" + match.phrase + "\" (전체: \"" + text + "\") — 장문 속 부분일치 (단어 " +
                                        totalWords + "개 > 최대 " + MAX_PARTIAL_WORDS + "개 · " + longWhy + ") · " + dbText
                                )
                            }
                            return
                        }
                    }

                    // 3) 최소 음량
                    if (peak < MIN_PEAK) {
                        LogBus.add(
                            "호출어",
                            "후보 무시 \"" + match.phrase + "\" (전체: \"" + text + "\") — 소리 너무 작음(피크=" +
                                peak + ") · " + dbText
                        )
                        return
                    }

                    // 4) dB 게이트 — 조용한 방(배경 RMS<300)은 자동 통과
                    if (dbGateEnabled && !quietRoom && deltaDb < dbGateDeltaDb) {
                        LogBus.add(
                            "호출어",
                            "후보 무시 \"" + match.phrase + "\" (전체: \"" + text + "\") — TV 대비 음량 부족 (" +
                                String.format(Locale.US, "%+.1f", deltaDb) + "dB < +" + fmt1(dbGateDeltaDb) + "dB) · " + dbText
                        )
                        return
                    }

                    val gateNote = when {
                        !dbGateEnabled -> " · dB 게이트 꺼짐"
                        quietRoom -> " · 조용한 방 자동 통과"
                        else -> ""
                    }
                    lastWakeEmitAt = now
                    wokeInUtterance = true
                    LogBus.add(
                        "호출어",
                        "감지! \"" + match.phrase + "\" (전체: \"" + text + "\") — 확정 · " + matchLabel(match) +
                            " · " + dbText + gateNote + " · 기준 발화 " + minRms
                    )
                    onText(match.phrase, true, (match.similarity * 100f).roundToInt())
                }

                // ── [마이크] 볼륨 헬스 상태 ──
                val startedAt = SystemClock.elapsedRealtime()
                var nextMicCheckAt = startedAt + MIC_HEALTH_FIRST_DELAY_MS
                var windowPeak = 0
                var lastMicState = -1

                // ── v1.5: 소리 입력 0 자동 재연결 상태 ──
                var zeroSinceAt = 0L
                var zeroRetryAttempts = 0
                var zeroGaveUp = false
                // v3.6.12 (P1-3): 정상 입력 연속 시작 시각 — 충분히(HEALTHY_RESET_MS) 이어져야 카운터 초기화
                var healthySinceAt = 0L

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
                    }
                    if (framePeak > windowPeak) windowPeak = framePeak
                    if (framePeak > utterPeak) utterPeak = framePeak

                    val frameRms = sqrt(sumSq / n.coerceAtLeast(1))
                    pushFrameRms(frameRms)
                    if (frameRms > utterRmsMax) utterRmsMax = frameRms

                    val samples = FloatArray(n)
                    for (i in 0 until n) samples[i] = frame[i] / 32768.0f
                    st.acceptWaveform(samples, SAMPLE_RATE)
                    while (rec.isReady(st)) rec.decode(st)
                    val text = rec.getResult(st).text.trim()
                    val endpoint = rec.isEndpoint(st)

                    if (text.isNotEmpty() && text != lastPartialText) {
                        lastPartialText = text
                        val ambient = currentAmbientRms()
                        if (endpoint) {
                            handleFinal(text, utterPeak, utterRmsMax, ambient)
                        } else if (!wokeInUtterance) {
                            handlePartial(text, utterPeak, utterRmsMax, ambient)
                        } else {
                            logSherpa(text, false, utterPeak)
                        }
                    } else if (endpoint && text.isNotEmpty() && !wokeInUtterance) {
                        // partial 과 같은 문장으로 끝났지만 아직 깨지 않았다 → 확정 경로로 한 번 더 판정
                        handleFinal(text, utterPeak, utterRmsMax, currentAmbientRms())
                    }

                    // v3.1-kws: 실시간 전사글자·음량 오버레이용 발행 (LiveMicOverlay 리스너가 있을 때만 메인으로 전달)
                    run {
                        val ovDb = relativeDb(frameRms, currentAmbientRms())
                        if (text.isEmpty()) {
                            LiveTranscriptBus.updatePartial("", frameRms.toFloat(), ovDb.toFloat())
                        } else if (endpoint) {
                            LiveTranscriptBus.updateFinal(text, frameRms.toFloat(), ovDb.toFloat())
                        } else {
                            LiveTranscriptBus.updatePartial(text, frameRms.toFloat(), ovDb.toFloat())
                        }
                    }

                    if (endpoint) {
                        rec.reset(st)
                        lastPartialText = ""
                        utterPeak = 0
                        utterRmsMax = 0.0
                        partialSkipLogged = false
                        cooldownLogged = false
                        wokeInUtterance = false
                    }

                    // ── v1.5: 소리 입력 0 자동 재연결 ──
                    val now = SystemClock.elapsedRealtime()
                    if (framePeak > 0) {
                        zeroSinceAt = 0L
                        // v3.6.12 (P1-3): 한 프레임 peak>0 으로는 초기화하지 않는다 — 정상 입력이 HEALTHY_RESET_MS 연속일 때만
                        if (healthySinceAt == 0L) healthySinceAt = now
                        if (zeroRetryAttempts > 0 && now - healthySinceAt >= MicInputHealth.HEALTHY_RESET_MS) {
                            LogBus.add(
                                "마이크",
                                "정상 입력 " + (MicInputHealth.HEALTHY_RESET_MS / 1000L) + "초 연속 (피크=" + framePeak + ") — 자동 재연결 카운터 초기화"
                            )
                            zeroRetryAttempts = 0
                        }
                        if (now - healthySinceAt >= MicInputHealth.HEALTHY_RESET_MS) zeroGaveUp = false
                    } else {
                        healthySinceAt = 0L
                        if (zeroSinceAt == 0L) zeroSinceAt = now
                        if (!zeroGaveUp) {
                            val zeroFor = now - zeroSinceAt
                            val waitMs = when (zeroRetryAttempts) {
                                0 -> ZERO_MIC_WAIT_FIRST_MS
                                1 -> ZERO_MIC_WAIT_SECOND_MS
                                else -> ZERO_MIC_WAIT_MAX_MS
                            }
                            if (zeroFor >= waitMs) {
                                if (zeroRetryAttempts >= ZERO_MIC_MAX_ATTEMPTS || !budget.tryConsume(now)) {
                                    zeroGaveUp = true
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 계속 — 자동 재연결 " + ZERO_MIC_MAX_ATTEMPTS +
                                            "회 또는 시간창 " + MicRecoveryPolicy.RECREATE_WINDOW_MAX + "회/" +
                                            (MicRecoveryPolicy.RECREATE_WINDOW_MS / 60000L) + "분 한도 뒤 잠시 멈춥니다 (소리가 들어오면 다시 재시도)"
                                    )
                                } else {
                                    zeroRetryAttempts++
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 지속 → 자동 재연결 시도 (" + zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS + ")"
                                    )
                                    // v3.6.11: 이 세대만 stop → release → 소유권 해제 뒤 새 객체 (공유 record 미사용)
                                    releaseOwned("입력 0 자동 재연결")
                                    try {
                                        Thread.sleep(MIC_REOPEN_PAUSE_MS)
                                    } catch (e: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                    }
                                    if (!running || session != mySession) break
                                    val fresh = openOwned(
                                        "자동 재연결 " + zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS
                                    )
                                    if (fresh == null) {
                                        reported = true
                                        onError("마이크를 다시 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                                        break
                                    }
                                    ar = fresh
                                    utterPeak = 0
                                    utterRmsMax = 0.0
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
                // v3.6.11: 공유 필드 record 가 아니라 이 세대만의 myAr 만 stop/release + 소유권 해제
                releaseOwned("호출어 대기 종료")
                if (thread === Thread.currentThread()) thread = null
                // v3.6.12 (P1-4): 이 스레드가 마지막 작업 스레드일 때만 네이티브 모델을 해제한다
                val plan = modelGate.workerExited(Thread.currentThread())
                for (r in plan.retired) {
                    try {
                        r.release()
                    } catch (t: Throwable) {
                        // 무시
                    }
                }
                if (plan.freeCurrentModels) {
                    freeModels()
                    LogBus.add("Sherpa", "작업 스레드 종료 — 보류해 둔 네이티브 모델 해제 완료")
                }
                if (running && session == mySession && !reported) {
                    onError("호출어 스레드가 예기치 않게 멈췄어요")
                }
            }
        }
        worker.name = "jini-sherpa-kws"
        thread = worker
        modelGate.workerStarted(worker)
        worker.start()
    }

    /**
     * v2.6: 거실 삼성 TV 전원 상태 폴러 — 듣는 동안 15초마다 GET {baseUrl}/samsung/status 를 조회해
     * 동적 기준 발화(currentMinRms)를 바꾼다.
     *  - TV 켜짐(on)            → 3000 (TV 오탐 차단)
     *  - TV 꺼짐(off / standby) → 1800 (작은 호출 즉시 통과)
     *  - 최초 기본값 · 조회 실패 → 안전 기본값 3000 (유효한 직전 상태가 있으면 유지, 3회 연속 실패 시 3000 폴백)
     *  - 로그는 상태가 바뀔 때만 1줄, 조회 오류는 오류 구간 최초 1회 또는 상태 전환 시에만 1줄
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
        t.name = "jini-tv-status"
        tvPoller = t
        t.start()
    }

    /** 마이크·스트림만 정리하고 모델(인식기)은 메모리에 남긴다. */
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
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(800)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // v3.6.12 (P1-4): 스레드가 실제로 끝났을 때만 thread 를 비운다 — 살아 있으면 release()/모델 해제가 그 스레드를 추적한다
        if (t == null || !t.isAlive) thread = null
        LiveTranscriptBus.clear()
    }

    /** 서비스 종료 시 모델까지 해제 */
    override fun release() {
        stop()
        // v3.6.12 (P1-4): 작업 스레드가 모두 끝난 뒤에만 네이티브 모델을 해제한다 (살아 있으면 마지막 스레드가 종료할 때 해제)
        if (modelGate.requestModelRelease()) {
            freeModels()
        } else {
            LogBus.add(
                "Sherpa",
                "네이티브 모델 해제 보류 — 작업 스레드가 아직 끝나지 않아 마지막 스레드가 종료할 때 해제 · " + modelGate.liveWorkerCount() + "개"
            )
        }
    }

    /** v3.6.12: 인식 모델 실제 해제 — 작업 스레드가 없을 때만 호출된다 */
    private fun freeModels() {
        synchronized(this) {
            try {
                recognizer?.release()
            } catch (t: Throwable) {
                // 무시
            }
            recognizer = null
        }
    }

    override fun isActive(): Boolean = running && thread != null
}
