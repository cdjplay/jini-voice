package com.jini.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.util.ArrayDeque
import java.util.Arrays
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.regex.Pattern
import kotlin.math.sqrt

/**
 * v3.1-kws: sherpa-onnx 전용 호출어 검출(KeywordSpotter) 엔진.
 *
 *  - 모델: `kairess/ko-kws-zipformer-tiny` (int8 · 약 8.9MB · Apache 2.0 · 오프라인)
 *  - 마이크 16kHz 모노 PCM16 (0.1초 = 1600 샘플) → OnlineStream.acceptWaveform → KeywordSpotter.decode
 *  - 호출어: 설정의 호출어 목록을 내장 bpe.model 로 BPE 토큰화해 `keywords.txt` 로 등록
 *      · 민감도 슬라이더 → threshold (기본 0.75 → 0.125), 가산점 boost 2.0
 *      · 키워드가 문턱값을 넘으면 `[호출어] 감지! … (전용 호출어(KeywordSpotter))` 로그 후 onText → VoiceService 대화 시작
 *  - 주변 소음에 맞춘 호출 기준. TV 상태를 조회하지 않는다.
 *  - v3.5.1-quiet-wake: 조용한 방(배경 RMS<150, TV OFF) 구간에서만 PCM 입력 정규화 기준 완화(6800)
 *      + 발화 프레임 소프트 게인(최대 4배·피크 클리핑 방지) + dB 게이트 2.0dB 완화 + 피크 하한 완화.
 *      배경 RMS ≥ 150(시끄러운 방/TV ON)과 5초 학습 전 구간은 v3.5.0 과 동일한 수식·판정을 쓴다(QuietWakePolicy).
 *  - v3.5.5-wake114-eco (Jini-WakeCheck-1.14 호출부 이식):
 *      · 배터리 절약 모드(StandbyGate): 배터리 사용 중(또는 항상) 1스레드 · 1.6초 조용하면 추론 중단 ·
 *        잠든 동안 0.2초 묶음 읽기 · 0.5초 프리롤 링을 새 스트림에 되감아 재개. 전원 상태는
 *        ACTION_BATTERY_CHANGED + ACTION_POWER_CONNECTED/DISCONNECTED 로 안전하게 추적(RECEIVER_NOT_EXPORTED).
 *      · 호출 감도 2단: soft(작은 목소리 · 2.4 · 0.080, 기본) / standard(기존 · 2.0 · 민감도 슬라이더).
 *      · 1.14 호출부 본문 캡처: "네, 말씀하세요." 안내 동안 마이크를 끊지 않고 LeadIn(160ms 프리롤) →
 *        QuietCommand(실시간 → 원음 재인식 → 구간별 음량 보정 3단계) + CommandEnd(20초 상한 · 문장 종료 1.2초 ·
 *        무음 2초 · 신호 후 무음 · 9초 결과 없음) + ShortResult. 한국어 모델(약 132MB)이 있을 때만 쓰고,
 *        없으면 기존 SpeechRecognizer 대화 경로를 그대로 쓴다.
 *  - 무음 입력 재연결과 5초 단위 마이크 진단을 유지한다.
 *  - v3.6.29-wake-tight: TV 수준 boost 2.4 → 2.0 통일(keywords-tv-0.125-b2.0.txt) ·
 *      TV/큰 소음 잠금(roomLockedNoisy) 중에는 순간 배경이 150 미만으로 내려가도 조용한 방 완화·자동 통과를 닫는다 ·
 *      매우 조용한 방(배경<50) 자동 통과에 물리 바닥(발화 ≥280 · 피크 ≥900) · 하강 유지 6초 · 전환 재로드 지연 로그.
 *  - v3.6.30-wake-smooth: 방 전환 재로드를 비동기·단일 모델로 바꿨다(옛 모델을 먼저 내리고 로더 스레드가 새 KeywordSpotter 생성 ·
 *      동시 생존 모델 항상 1개) · 그 동안 마이크는 계속 읽어 최대 5초 오디오를 보관하고 새 모델이 준비되면 보관분부터
 *      같은 경로로 이어 듣는다(전환 중 호출어 누락 최소화) · 실패하면 동기 재시도 · 엔진 종료 시 로더 결과는 로더가 직접 해제.
 *  - v3.6.31-wake-final: ① 전환을 일으킨 바로 그 프레임(100ms)도 보관 목록에 먼저 넣어 잃지 않는다(배경·발화 통계는 중복으로 넣지 않음)
 *      ② 호출어 모델 생성은 단일 1스레드 실행기(jini-kws-loader)로 직렬화 — ensureSpotter(동기)·비동기 재로드 공통, 동시 생성 최대 1개 ·
 *      요청 세대(generation)가 바뀐 옛 요청은 시작 전에 건너뛰고 늦게 끝난 모델은 즉시 해제 ③ 보관 프레임 녹음 시각·초과 폐기량·재생 소요시간 로그.
 *  - v3.6.32-wake-final: ① 전환 첫 보관 프레임(전환을 일으킨 그 프레임)은 배경 창(rmsWindow)에만 이미 들어가 있으므로 재생할 때
 *      배경 RMS 집계만 건너뛰고, resetUtter() 로 비워진 발화 통계(utterRms·utterPeak)에는 정확히 1회 반영한다(정상 재로드·동기 재시도 공통).
 *      ② 호출어 모델 생성 직렬화 실행기(kwsLoaderLock·kwsLoaderExec)와 요청 세대(kwsLoadGeneration)를 엔진 인스턴스에서
 *      companion object(프로세스 공유)로 올렸다 — 엔진 객체를 교체(release → 새 객체 → start)해도 동시에 만드는 모델은 항상 최대 1개.
 *      release() 는 공유 실행기를 shutdown 하지 않고 세대만 올린다(진행 중 생성은 끝난 뒤 스스로 해제 · daemon 1스레드 유지).
 *  - 마이크 레벨/상태는 LiveTranscriptBus 로도 발행 (실시간 자막·음량 오버레이)
 *  - 부팅 10초 대기 · WakeLock · 서비스 생명주기는 기존 VoiceService 그대로.
 */
class SherpaKwsWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean, score: Int) -> Unit,
    private val onError: (message: String) -> Unit,
    /** v3.6.11: 서비스 전체가 공유하는 마이크 소유권 게이트 (동시 점유 0 · 세대 분리) */
    private val mic: MicOwnership = MicOwnership(),
    /** v3.6.12 (P1-3): 엔진 재시작(서비스 자동 재시작 포함)을 넘어 공유하는 재생성 예산 — 시간창 안 전체 상한 */
    private val budget: MicRecreateBudget = MicRecreateBudget()
) : WakeEngine {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val NUM_THREADS = 2
        private const val ECO_NUM_THREADS = 1
        private const val MAX_ACTIVE_PATHS = 6
        private const val NUM_TRAILING_BLANKS = 1

        private const val MIC_HEALTH_FIRST_DELAY_MS = 5000L
        private const val MIC_HEALTH_INTERVAL_MS = 5000L

        // ── v1.5: 소리 입력 0 자동 재연결 (SherpaWakeEngine v3.0 과 동일) — v3.6.11: 정책 상수는 MicRecoveryPolicy ──
        private const val ZERO_MIC_WAIT_FIRST_MS = MicRecoveryPolicy.ZERO_MIC_WAIT_FIRST_MS
        private const val ZERO_MIC_WAIT_SECOND_MS = MicRecoveryPolicy.ZERO_MIC_WAIT_SECOND_MS
        private const val ZERO_MIC_WAIT_MAX_MS = MicRecoveryPolicy.ZERO_MIC_WAIT_MAX_MS
        private const val ZERO_MIC_MAX_ATTEMPTS = MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS
        private const val MIC_REOPEN_PAUSE_MS = MicRecoveryPolicy.MIC_REOPEN_PAUSE_MS
        /** v3.6.11: 이전 소유자 release 를 작업 스레드에서 기다리는 최대 시간 (메인 스레드는 절대 대기하지 않는다) */
        private const val MIC_ACQUIRE_WAIT_MS = 3000L

        /** 최근 5초 배경 추적 창 (0.1초 프레임 50개) */
        const val AMBIENT_WINDOW_FRAMES = QuietWakePolicy.AMBIENT_WINDOW_FRAMES
        /** v3.5.1: 배경 RMS 가 이보다 작으면 조용한 방 정책 적용(이상은 v3.5.0 그대로) */
        const val QUIET_ROOM_RMS = QuietWakePolicy.QUIET_ROOM_RMS
        /** 키워드가 잡히는 순간의 발화 음량/피크를 추정하는 최근 창 (0.1초 프레임 20개 = 2초) */
        const val UTTER_WINDOW_FRAMES = 20
        /** 오버레이에 '듣는 중…' 을 띄우기 시작하는 최소 RMS */
        const val OVERLAY_ACTIVE_RMS = 400.0

        // ── v3.5.5-wake114-eco: 1.14 호출부 상수 ──
        /** 안내 문구 (1.14 prompt 와 동일) */
        const val PROMPT_TEXT = "네, 말씀하세요."
        /** 안내 TTS 최대 대기 (ms) */
        private const val PROMPT_TIMEOUT_MS = 15000L
        /** 캡처 종료 뒤 VoiceService 결정(다음 문장/대화 끝)을 기다리는 최대 시간 (ms) */
        private const val CAPTURE_WAIT_MS = 120000L
        /** 절전 잠든 동안 묶음 읽기 크기 — 0.2초(3200샘플) */
        private const val ECO_BATCH_SAMPLES = 3200
        /** 호출 대기 복귀 전 쉬는 시간 (1.14 와 동일) */
        private const val AFTER_TURN_PAUSE_MS = 400L
        /** 절전 상태 요약 로그 간격 */
        private const val GATE_REPORT_INTERVAL_MS = 60000L
        /** v3.6.30: 비동기 재로드 동안 보관하는 오디오 백로그 상한 (0.1초 × 50 = 5초 · 160KB) */
        private const val RELOAD_BACKLOG_MAX_FRAMES = 50
        private const val REQUEST_NONE = 0
        private const val REQUEST_NEXT_CAPTURE = 1
        private const val REQUEST_STOP = 2
        private const val REQUEST_TIMEOUT = 3

        // Estimate the noise floor from low-energy frames. The configured
        // dB margin is applied separately and can raise this minimum.
        // v3.5.1: 조용한 방(배경<150) 완화 계수만큼 100+2·amb → 80+amb 로 보간
        fun adaptiveMinRms(ambient: Double): Int = QuietWakePolicy.adaptiveMinRms(ambient)

        /** 발화 구간 RMS 가 배경 RMS 보다 얼마나 큰지(dB) — 20·log10(발화 / max(배경, 50)) */
        fun relativeDb(utterRms: Double, ambientRms: Double): Double =
            QuietWakePolicy.relativeDb(utterRms, ambientRms)

        /** 최근 5초 프레임 RMS 배열에서 25th percentile(배경 소음 추정) */
        fun ambientPercentile(samples: DoubleArray, count: Int): Double {
            val n = count.coerceIn(0, samples.size)
            if (n <= 0) return 0.0
            val arr = samples.copyOfRange(0, n)
            arr.sort()
            val idx = (n / 4).coerceIn(0, n - 1)
            return arr[idx]
        }

        /**
         * v3.6.1-capture-fix: 호출 직전 배경의 보수적 추정 — 최근 5초 창의 10% 분위.
         * 25% 분위(ambientPercentile)는 창 안에 호출어·앱 시작음·이전 TTS 가 2초 이상 섞이면 부풀려진다
         * (2026-12-31 08:55:42 실사고: 실제 바닥 30 인 방에서 배경=253 → 대화 내내 253.1 고정).
         * 10% 분위는 창의 90% 가 소리여도 바닥을 찾아낸다. 캡처(QuietCommand·CommandEnd)의 배경은 이 값과
         * 25% 분위 중 낮은 쪽을 쓴다. 호출 판정(QuietWakePolicy.decide)은 기존 25% 분위 그대로다.
         */
        fun captureAmbientPercentile(samples: DoubleArray, count: Int): Double =
            QuietWakePolicy.captureAmbientPercentile(samples, count)

        private val CLEAN_PATTERN: Pattern = Pattern.compile("^(?:네[,.!? ]*)?말씀 *하세요[,.!? ]*")

        /** 1.14 clean: 앞의 "네, 말씀하세요." 꼬리를 지운다 */
        fun cleanText(result: String): String =
            CLEAN_PATTERN.matcher(result.trim()).replaceFirst("").trim()

        /**
         * v3.6.32-wake-final: 호출어 모델 생성 직렬화 실행기 — 엔진 인스턴스가 아니라 프로세스가 공유한다(companion · 1스레드 jini-kws-loader · daemon).
         *  - v3.6.31 은 이 실행기가 엔진 인스턴스마다 따로 있어서, 엔진 객체를 바꿀 때(release → 새 객체 → start) 옛 객체의 생성이 끝나기 전에
         *    새 객체가 자기 실행기에서 곧바로 buildSpotter 를 시작할 수 있었다(동시 생성 2개).
         *  - 이제 모든 SherpaKwsWakeEngine 인스턴스의 ensureSpotter(동기) 와 비동기 재로드가 이 한 실행기에서 차례로 돈다 — 동시에 생성 중인 모델 최대 1개.
         *  - release() 에서 shutdown 하지 않는다(daemon 스레드 1개 · 유휴 시 비용 없음): shutdown 하면 새 객체가 새 실행기를 만드는 사이
         *    옛 실행기의 진행 중 생성과 겹칠 수 있기 때문이다.
         */
        private val kwsLoaderLock = Any()
        private var kwsLoaderExec: ExecutorService? = null

        /** v3.6.32: 모델 생성 요청 세대(프로세스 공유) — 새 요청·엔진 해제(release)가 들어오면 이전 세대 요청은 시작 전에 건너뛰고, 늦게 끝난 모델은 즉시 해제한다. */
        private val kwsLoadGeneration = AtomicLong(0L)

        /** v3.6.32: 호출어 모델 생성 전용 단일 스레드 실행기 (이름 jini-kws-loader · daemon · 프로세스 공유) */
        private fun kwsLoader(): ExecutorService = synchronized(kwsLoaderLock) {
            val cur = kwsLoaderExec
            if (cur != null && !cur.isShutdown) cur
            else Executors.newSingleThreadExecutor { r ->
                Thread(r, "jini-kws-loader").apply { isDaemon = true }
            }.also { kwsLoaderExec = it }
        }
    }

    /** v3.5.5-wake114-eco: 1.14 호출부 캡처 결과를 VoiceService 로 넘기는 다리 (VoiceService 가 설정) */
    var captureHost: WakeCaptureHost? = null

    private var spotter: KeywordSpotter? = null
    private var spotterKey: String = ""
    @Volatile
    private var thread: Thread? = null

    /** v3.6.12 (P1-4): 살아 있는 작업 스레드 추적 · 네이티브 모델 해제를 마지막 스레드 종료 뒤로 미루는 게이트 */
    private val modelGate = NativeModelGate()

    /** v3.5.5-wake114-eco: 1.14 명령 캡처용 한국어 인식기 (처음 캡처할 때 한 번만 로드) */
    private var asr: OnlineRecognizer? = null

    @Volatile
    private var running = false

    @Volatile
    private var session = 0

    @Volatile
    private var record: AudioRecord? = null

    /** v3.6.11: 대화 종료 직후 호출 대기로 돌아왔는가 — 입력 0 첫 재연결 대기를 1/2/4초로 단축한다 */
    @Volatile
    private var afterConversationReturn: Boolean = false

    /** v3.6.11: VoiceService 가 대화 종료 직후 호출 대기를 시작할 때 부른다 (다음 호출 인식 뒤 자동 해제) */
    fun setAfterConversation(on: Boolean) {
        afterConversationReturn = on
    }

    /** v3.5.5-wake114-eco: 전원 연결 여부 (ACTION_POWER_CONNECTED/DISCONNECTED + ACTION_BATTERY_CHANGED) */
    @Volatile
    private var plugged: Boolean = true

    private var powerReceiver: BroadcastReceiver? = null

    /** v3.5.5-wake114-eco: 캡처 결과를 기다리는 동안 VoiceService 결정(다음 문장/중지)을 받는 잠금 */
    private val captureLock = ReentrantLock()
    private val captureCond = captureLock.newCondition()
    @Volatile
    private var captureWaiting: Boolean = false
    private var captureCommand: Int = REQUEST_NONE

    /** v3.6.2-online-stt: 온라인 인식 네트워크 오류 → 호출어 없이 1.14 오프라인 캡처를 한 번 시작할 때 (메인 스레드 설정 · 엔진 스레드 읽기) */
    @Volatile
    private var forcedCapturePending: Boolean = false
    @Volatile
    private var forcedCaptureAmbient: Double = -1.0

    @Synchronized
    private fun ensureSpotter(key: String, threshold: Float, boost: Float, threads: Int, keywordsFileName: String = KwsModelConfig.wakeFile(threshold, boost), callerSession: Int = session): KeywordSpotter {
        // v3.6.31: 이미 새 세션으로 바뀌었으면 이전 작업 스레드의 요청은 아무것도 건드리지 않고 버린다
        if (callerSession != session) throw IllegalStateException("이전 작업 스레드의 호출어 모델 요청 — 건너뜀")
        val existing = spotter
        if (existing != null && spotterKey == key) return existing
        if (!KwsModelManager.isReady(context)) {
            throw IllegalStateException("전용 호출어 모델이 아직 없어요 — 설정에서 '전용 호출어 모델 다운로드'를 눌러 주세요")
        }
        try {
            if (existing != null) {
                // v3.6.12 (P1-4): 다른 작업 스레드가 아직 옛 스포터를 쓰고 있으면 지금 풀지 않고 보류한다
                val deferred = modelGate.retire {
                    try {
                        existing.release()
                    } catch (t: Throwable) {
                        // 무시
                    }
                }
                if (deferred) LogBus.add("KWS", "이전 호출어 모델 해제 보류 — 다른 작업 스레드 종료 뒤 해제")
            }
        } catch (t: Throwable) {
            // 무시
        }
        spotter = null
        spotterKey = ""
        val t0 = SystemClock.elapsedRealtime()
        // v3.6.31: 동기 생성도 비동기 재로드와 같은 1스레드 실행기(jini-kws-loader)로 보낸다 —
        //  앞선 재로드 생성이 아직 돌고 있으면 그게 끝난 뒤에 시작하므로 동시에 만드는 네이티브 모델은 항상 1개다.
        val gen = kwsLoadGeneration.incrementAndGet()
        val fut = kwsLoader().submit(Callable {
            // 이전 세대 요청이면 시작도 하지 않고 건너뛴다
            if (kwsLoadGeneration.get() != gen) return@Callable null
            val sp = buildSpotter(threshold, boost, threads, keywordsFileName)
            if (kwsLoadGeneration.get() != gen) {
                // 더 새로운 요청이 이 세대를 대체했다 — 완성된 모델은 여기서 즉시 해제한다
                try {
                    sp.release()
                } catch (t: Throwable) {
                    // 무시
                }
                return@Callable null
            }
            sp
        })
        val created: KeywordSpotter? = try {
            fut.get()
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is Exception) throw cause
            if (cause is Error) throw cause
            throw e
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("호출어 모델 로드를 기다리다 중단했어요")
        }
        if (created == null) {
            // 더 새로운 요청이 이 세대를 건너뛰게 했다 — 그 요청이 공유 필드에 올린 모델이 있으면 그것을 쓰고, 없으면 건너뛴다
            //  (재시도로 새 세대를 다시 뒤집지 않는다 — 그 반복이 세션 사이에 서로를 무한히 대체할 수 있어 한 번만 시도한다)
            val cur = spotter
            if (cur != null && spotterKey == key) return cur
            throw IllegalStateException("호출어 모델 로드가 새 요청으로 대체되어 중단됐어요")
        }
        val result = created
        spotter = result
        spotterKey = key
        LogBus.add(
            "KWS",
            "전용 호출어 모델 로드 완료 — " + KwsModelConfig.MODEL_NAME + " (int8 · " +
                String.format(Locale.US, "%.1f", (SystemClock.elapsedRealtime() - t0) / 1000.0) +
                "초 · 스레드 " + threads + " · boost " + String.format(Locale.US, "%.1f", boost) +
                " · threshold " + KwsModelConfig.formatThreshold(threshold) + ")"
        )
        return result
    }

    /**
     * v3.6.30-wake-smooth: KeywordSpotter 네이티브 객체 생성만 담당한다(공유 필드·로그 없음).
     *  - 동기 ensureSpotter 와 비동기 로더가 같이 쓴다. 로더는 이 함수만 호출하고 공유 필드(spotter·spotterKey·kws·st)는 절대 건드리지 않는다.
     *  - v3.6.31: 두 호출 모두 단일 1스레드 실행기(jini-kws-loader) 위에서 돈다 — 이 함수가 동시에 두 번 돌지 않는다.
     */
    private fun buildSpotter(threshold: Float, boost: Float, threads: Int, keywordsFileName: String): KeywordSpotter {
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0.0f),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = KwsModelManager.encoderPath(context),
                    decoder = KwsModelManager.decoderPath(context),
                    joiner = KwsModelManager.joinerPath(context),
                ),
                tokens = KwsModelManager.tokensPath(context),
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            maxActivePaths = MAX_ACTIVE_PATHS,
            keywordsFile = java.io.File(KwsModelManager.modelDir(context), keywordsFileName).absolutePath,
            keywordsScore = boost,
            keywordsThreshold = threshold,
            numTrailingBlanks = NUM_TRAILING_BLANKS,
        )
        return KeywordSpotter(null, config)
    }

    /**
     * v3.6.30: 비동기 재로드 시작 전 — 지금 스포터를 공유 필드에서 내리고 안전하게 해제한다(작업 스레드 전용).
     *  - 옛 모델을 먼저 내린 뒤 로더 스레드가 새 모델을 만든다 — 두 KeywordSpotter 가 동시에 살아 있지 않다(메모리 2배 방지).
     *  - modelGate.retire: 다른 작업 스레드가 아직 쓰고 있으면 마지막 스레드 종료 때 해제한다(v3.6.12 규칙 그대로).
     */
    @Synchronized
    private fun retireSpotterForReload(): Boolean {
        val existing = spotter ?: return false
        spotter = null
        spotterKey = ""
        return try {
            modelGate.retire {
                try {
                    existing.release()
                } catch (t: Throwable) {
                    // 무시
                }
            }
        } catch (t: Throwable) {
            false
        }
    }

    /** v3.6.30: 로더 스레드가 만든 스포터를 공유 필드에 등록한다(작업 스레드에서만 호출). */
    @Synchronized
    private fun adoptReloadedSpotter(created: KeywordSpotter, key: String) {
        val old = spotter
        spotter = created
        spotterKey = key
        if (old != null && old !== created) {
            try {
                old.release()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /** v3.5.5-wake114-eco: 1.14 명령 캡처용 한국어 인식기(약 132MB 모델) — 없거나 실패하면 null */
    @Synchronized
    private fun ensureAsr(): OnlineRecognizer? {
        val existing = asr
        if (existing != null) return existing
        if (!SherpaModelManager.isReady(context)) return null
        return try {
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
                    modelType = "zipformer",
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
            asr = created
            LogBus.add(
                "인식",
                "1.14 명령 인식 모델 로드 완료 — " + SherpaModelManager.MODEL_NAME + " (int8 · " +
                    String.format(Locale.US, "%.1f", (SystemClock.elapsedRealtime() - t0) / 1000.0) + "초)"
            )
            created
        } catch (t: Throwable) {
            LogBus.add("인식", "1.14 명령 인식 모델을 열지 못했어요 · " + t.javaClass.simpleName + (t.message?.let { " " + it } ?: ""))
            null
        }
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

    /** ACTION_BATTERY_CHANGED 현재값으로 전원 연결 여부 확인 (1.14 external() 과 동일) */
    private fun isPlugged(): Boolean {
        return try {
            val b = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            b == null || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 1) != 0
        } catch (t: Throwable) {
            true
        }
    }

    private fun registerPowerReceiver() {
        try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val connected = Intent.ACTION_POWER_CONNECTED == i?.action
                    plugged = connected
                    if (running) LogBus.add("마이크", if (connected) "전원 연결" else "전원 분리")
                }
            }
            val pf = IntentFilter(Intent.ACTION_POWER_CONNECTED)
            pf.addAction(Intent.ACTION_POWER_DISCONNECTED)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(r, pf, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(r, pf)
            }
            powerReceiver = r
        } catch (t: Throwable) {
            LogBus.add("마이크", "전원 상태 수신 등록 실패 · " + t.javaClass.simpleName)
        }
    }

    private fun unregisterPowerReceiver() {
        val r = powerReceiver
        powerReceiver = null
        if (r != null) {
            try {
                context.unregisterReceiver(r)
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    /**
     * v3.5.5-wake114-eco: VoiceService 가 다음 문장 캡처를 요청할 때 부른다 (메인 스레드).
     * 엔진 스레드가 캡처 결과를 넘기고 결정을 기다리는 중일 때만 받아들인다.
     */
    fun captureNext(): Boolean {
        captureLock.lock()
        try {
            if (!running || !captureWaiting) return false
            captureCommand = REQUEST_NEXT_CAPTURE
            captureWaiting = false
            captureCond.signalAll()
            return true
        } finally {
            captureLock.unlock()
        }
    }

    /**
     * v3.6.2-online-stt: 온라인 음성인식이 네트워크 오류로 실패했을 때 — 호출어 없이 바로 1.14 오프라인 캡처를 시작한다 (메인 스레드).
     * 엔진 스레드가 켜지자마자 host.onWakeAccepted → runCaptureConversation 으로 이어 가고, 캡처 대화가 끝나면 스레드를 닫는다.
     */
    fun startOfflineCapture(ambient: Double) {
        forcedCaptureAmbient = ambient
        forcedCapturePending = true
        start()
    }

    private fun awaitCaptureCommand(timeoutMs: Long, mySession: Int): Int {
        captureLock.lock()
        try {
            if (!running || session != mySession) return REQUEST_STOP
            captureWaiting = true
            captureCommand = REQUEST_NONE
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (running && session == mySession) {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0L) {
                    captureWaiting = false
                    return REQUEST_TIMEOUT
                }
                try {
                    captureCond.await(Math.min(left, 200L), TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    captureWaiting = false
                    return REQUEST_STOP
                }
                if (captureCommand == REQUEST_NEXT_CAPTURE) {
                    captureWaiting = false
                    return REQUEST_NEXT_CAPTURE
                }
            }
            captureWaiting = false
            return REQUEST_STOP
        } finally {
            captureLock.unlock()
        }
    }

    /**
     * 1.14 prompt(): "네, 말씀하세요." 안내를 트는 동안 마이크를 계속 읽어 LeadIn(최근 160ms)에 담고,
     * 안내가 끝나면 그 꼬리를 돌려준다. 취소·실패면 null.
     */
    private fun promptAndLeadIn(host: WakeCaptureHost, mic: AudioRecord, mySession: Int): ShortArray? {
        val done = CountDownLatch(1)
        host.speakPrompt(PROMPT_TEXT) { done.countDown() }
        val lead = LeadIn()
        val frame = ShortArray(320)
        val end = SystemClock.elapsedRealtime() + PROMPT_TIMEOUT_MS
        while (running && session == mySession && SystemClock.elapsedRealtime() < end) {
            val n = mic.read(frame, 0, frame.size)
            if (n <= 0) throw IllegalStateException("안내 중 마이크 " + n)
            lead.push(frame, n)
            if (done.count == 0L) {
                val tail = lead.take()
                LogBus.add("호출어", "안내 완료 · 연속 입력 " + (tail.size / 16) + "ms")
                return tail
            }
        }
        if (running && session == mySession) {
            LogBus.add("호출어", "안내 실패 · TTS 설정 확인")
            host.cancelPrompt()
        }
        return null
    }

    /** 후속 문장 캡처 전 160ms 프리롤 (안내 TTS 없음 — 페이드 없이 그대로 이어 붙인다) */
    private fun preRollLead(mic: AudioRecord, mySession: Int): ShortArray {
        val lead = LeadIn()
        val frame = ShortArray(320)
        var total = 0
        while (running && session == mySession && total < LeadIn.SAMPLES) {
            val n = mic.read(frame, 0, frame.size)
            if (n <= 0) throw IllegalStateException("명령 대기 중 마이크 " + n)
            lead.push(frame, n)
            total += n
        }
        return lead.take()
    }

    /**
     * 1.14 capture() 이식 — 실시간 QuietCommand → CommandEnd 로 문장을 듣고,
     * 짧은 결과(ShortResult.check)면 원음 재인식(2차) → 구간별 음량 보정(3차) → ShortResult.choose 로 고른다.
     * 스트림(OnlineStream) 3개는 모두 finally 에서 해제한다.
     */
    private fun captureCommand(
        host: WakeCaptureHost,
        mic: AudioRecord,
        a: OnlineRecognizer,
        b: ShortArray,
        ambient: Double,
        lead: ShortArray,
        fadeLead: Boolean,
        mySession: Int
    ): String {
        val level = QuietCommand(ambient)
        val s = a.createStream("")
        try {
            host.onCaptureInfo("문장을 듣고 있어요", 0.0, "")
            LogBus.add("인식", "본문 듣기 · 1.14 QuietCommand (배경 " + String.format(Locale.US, "%.1f", level.ambient) + ")")
            s.acceptWaveform(FloatArray(4800), SAMPLE_RATE)
            val leadLen = lead.size
            // 안내 꼬리(리드인)는 0.12→1.0 페이드로 이어 붙여 스피커 꼬리를 부드럽게 넘긴다 (1.14 와 동일).
            if (leadLen > 0) {
                val head = level.apply(lead, leadLen)
                if (fadeLead) {
                    for (j in head.indices) head[j] *= (0.12 + 0.88 * j / head.size).toFloat()
                }
                s.acceptWaveform(head, SAMPLE_RATE)
                Arrays.fill(lead, 0)
            }
            val start = SystemClock.elapsedRealtime()
            val end = CommandEnd()
            var total = 0
            var first = -1
            var clipped = 0
            var last = ""
            while (running && session == mySession && SystemClock.elapsedRealtime() - start < 24000 && total < 320000) {
                val n = mic.read(b, 0, b.size)
                if (n <= 0) throw IllegalStateException("마이크 " + n)
                for (j in 0 until n) if (Math.abs(b[j].toInt()) >= 32760) clipped++
                val frame = level.apply(b, n)
                if (first < 0 && level.lastRms >= Math.max(12.0, ambient * 1.8)) first = total / 16
                total += n
                s.acceptWaveform(frame, SAMPLE_RATE)
                while (running && session == mySession && a.isReady(s)) a.decode(s)
                val partial = cleanText(a.getResult(s).text)
                // v3.6.2-online-stt: 발화 문턱은 자체 측정 바닥(level.floorRms)을 쓴다 — 조용한 방에서 20초 멈춤 방지
                val finish = end.feed(n, level.lastRms, level.ambient, partial.length, partial.isNotEmpty() && partial == last && a.isEndpoint(s), level.floorRms)
                last = partial
                host.onCaptureInfo("문장 듣기 · 입력 " + Math.round(level.lastRms) + " · 인식 " + partial.length + "자", level.lastRms, partial)
                if (finish) break
            }
            if (!running || session != mySession) return ""
            try {
                mic.stop()
            } catch (t: Throwable) {
                // 무시
            }
            // v3.6.1-capture-fix: 이 캡처에서 소리(발화)가 있던 시간 — VoiceService 의 잘린 1글자 파편 판정에 쓴다
            lastCaptureActiveMs = end.active / 16
            LogBus.add(
                "인식",
                "수집 종료 · 포화 근접 " + clipped + "/" + total + " · " + end.reason + " · " + total / 16 +
                    "ms · 신호 " + end.active / 16 + "ms · 발화 " + end.voicedFrames + "/" + end.totalFrames +
                    "프레임 · 0이 아닌 입력 " + end.nonzero / 16 + "ms · 최대 중간 결과 " + end.maxChars + "자"
            )
            s.acceptWaveform(FloatArray(12800), SAMPLE_RATE)
            s.inputFinished()
            while (running && session == mySession && a.isReady(s)) a.decode(s)
            var result = cleanText(a.getResult(s).text)
            val firstText = result
            var secondText = ""
            var thirdText = ""
            LogBus.add(
                "인식",
                String.format(
                    Locale.KOREA,
                    "문장 보정 · 배경 %.1f · 최대 RMS %.1f · 최대 %.1f배 · 첫 신호 %s · 길이 %dms",
                    level.ambient, level.maxRms, level.maxScale, if (first < 0) "미확인" else first.toString() + "ms", total / 16
                )
            )
            // v3.6.1-capture-fix: 원음·게인·리미터 정직한 진단 로그 (0자/1자 원인이 음량·포화·과증폭 중 무엇인지 로그만으로 판별)
            LogBus.add(
                "인식",
                String.format(
                    Locale.KOREA,
                    "원음 진단 · 피크 %d · 최대 RMS %.1f · 게인 %.1f~%.1f배 · 출력 최대 %.2f · 리미터 %d프레임 · 발화 %d/%d프레임 · 바닥 %.1f→%.1f",
                    level.maxPeak, level.maxRms, level.minGain, level.maxGain, level.peakOut, level.limitedFrames,
                    level.voicedFrames, level.totalFrames, level.ambient, level.floorRms
                )
            )
            val review = ShortResult.check(result, end.active)
            if (running && session == mySession && review) {
                LogBus.add("인식", "본문 재검사 · 최초 " + firstText.length + "자 · 신호 " + end.active / 16 + "ms")
                val retry = level.retry(leadLen)
                if (retry == null) {
                    LogBus.add("인식", "재인식 생략 · " + level.skip)
                } else {
                    host.onCaptureInfo("문장 다시 인식 중", 0.0, "")
                    LogBus.add("인식", String.format(Locale.KOREA, "문장 재인식 · 원음 기준 %.2f배", level.retryScale))
                    val second = a.createStream("")
                    try {
                        second.acceptWaveform(FloatArray(4800), SAMPLE_RATE)
                        var off = 0
                        while (running && session == mySession && off < retry.size) {
                            second.acceptWaveform(retry.copyOfRange(off, Math.min(retry.size, off + 1600)), SAMPLE_RATE)
                            while (running && session == mySession && a.isReady(second)) a.decode(second)
                            off += 1600
                        }
                        if (running && session == mySession) {
                            second.acceptWaveform(FloatArray(12800), SAMPLE_RATE)
                            second.inputFinished()
                            while (running && session == mySession && a.isReady(second)) a.decode(second)
                            secondText = cleanText(a.getResult(second).text)
                            LogBus.add("인식", "재인식 결과 · " + secondText.length + "자")
                        }
                    } finally {
                        Arrays.fill(retry, 0f)
                        second.release()
                    }
                }
            }
            if (running && session == mySession && review && (firstText.isNotEmpty() || ShortResult.check(secondText, end.active))) {
                val local = level.localRetry(leadLen)
                if (local == null) {
                    LogBus.add("인식", "구간 보정 생략 · 유효 신호 부족")
                } else {
                    host.onCaptureInfo("구간별 음량 보정 중", 0.0, "")
                    val third = a.createStream("")
                    try {
                        third.acceptWaveform(FloatArray(4800), SAMPLE_RATE)
                        var off = 0
                        while (running && session == mySession && off < local.size) {
                            third.acceptWaveform(local.copyOfRange(off, Math.min(local.size, off + 1600)), SAMPLE_RATE)
                            while (running && session == mySession && a.isReady(third)) a.decode(third)
                            off += 1600
                        }
                        if (running && session == mySession) {
                            third.acceptWaveform(FloatArray(12800), SAMPLE_RATE)
                            third.inputFinished()
                            while (running && session == mySession && a.isReady(third)) a.decode(third)
                            thirdText = cleanText(a.getResult(third).text)
                            LogBus.add("인식", "구간 보정 결과 · " + thirdText.length + "자")
                        }
                    } finally {
                        Arrays.fill(local, 0f)
                        third.release()
                    }
                }
            }
            if (review && running && session == mySession) {
                result = ShortResult.choose(firstText, secondText, thirdText)
                if (firstText.isEmpty() && ShortResult.check(secondText, end.active) && ShortResult.letters(secondText).isNotEmpty()) {
                    result = ShortResult.choose(secondText, "", thirdText)
                }
                LogBus.add(
                    "인식",
                    "본문 선택 · 최초 " + firstText.length + "자 · 재인식 " + secondText.length + "자 · 구간 " +
                        thirdText.length + "자 · 최종 " + result.length + "자"
                )
            }
            // v3.6.1-capture-fix: 꼬리 무음(마지막 1.2초)에서 잰 배경 — 연속 대화 다음 문장의 배경으로 갱신한다
            lastCaptureTail = level.tailAmbient()
            return result
        } finally {
            level.clear()
            try {
                if (mic.recordingState == AudioRecord.RECORDSTATE_RECORDING) mic.stop()
            } catch (t: Throwable) {
                // 무시
            }
            s.release()
        }
    }

    /**
     * 1.14 호출부 대화 캡처 루프 — 안내 → 캡처 → 결과 전달 → VoiceService 결정 대기 → (다음 문장 | 복귀).
     * 반환: true = 호출 대기로 복귀, false = 엔진 중지(스레드 종료).
     *
     * v3.6.12 (P1-2): 본문 캡처가 끝나면(mic.stop 완료) 그 자리에서 AudioRecord 를 stop+release 하고 소유권을 반납한다.
     *  - v3.6.11 은 stop() 만 하고 KWS 소유권을 쥔 채 다음 캡처를 기다려서, 답변 낭독 중 BargeIn 이 800ms 뒤 실패했다.
     *  - 다음 문장 캡처 요청이 오면 그때 [openOwned] 로 소유권을 다시 얻어 새 AudioRecord 로 연다 (기존 객체를 되살리지 않는다).
     *  - 인식 완료 → 답변 낭독·BargeIn 감시(mic 해제 상태) → 다음 본문 인식(재획득) 순서로 소유권이 정상 인계된다.
     */
    private fun runCaptureConversation(
        host: WakeCaptureHost,
        firstAr: AudioRecord,
        asrEngine: OnlineRecognizer,
        buf: ShortArray,
        ambient: Double,
        mySession: Int,
        releaseOwned: (String) -> Unit,
        openOwned: (String) -> AudioRecord?
    ): Boolean {
        var ar = firstAr
        var firstRound = true
        // v3.6.1-capture-fix: 1.14 는 호출마다 배경을 새로 쟀지만 앱은 연속 대화에서 호출 순간 배경을 계속 재사용했다.
        // 이제 문장마다 직전 캡처의 꼬리 무음에서 잰 바닥으로 배경을 갱신한다 (낮아질 때만).
        var curAmbient = ambient
        while (running && session == mySession) {
            val text: String
            if (firstRound) {
                val lead = promptAndLeadIn(host, ar, mySession)
                if (!running || session != mySession) return false
                text = if (lead == null) "" else captureCommand(host, ar, asrEngine, buf, curAmbient, lead, true, mySession)
            } else {
                // v3.6.12: 다음 문장은 openOwned 가 방금 새로 열어 startRecording 한 AudioRecord 로 바로 읽는다
                val lead = preRollLead(ar, mySession)
                if (!running || session != mySession) return false
                text = captureCommand(host, ar, asrEngine, buf, curAmbient, lead, false, mySession)
            }
            firstRound = false
            // v3.6.12 (P1-2): 캡처가 끝났다 — 실제 stop+release 완료 뒤 소유권을 반납한다 (답변 중 BargeIn 이 마이크를 얻는다)
            releaseOwned("오프라인 본문 캡처 종료")
            if (!running || session != mySession) return false
            val tail = lastCaptureTail
            if (tail > 0.0 && tail < curAmbient) {
                val before = curAmbient
                curAmbient = tail
                LogBus.add("인식", String.format(Locale.US, "배경 갱신 · 꼬리 무음 기준 %.1f → %.1f (다음 문장)", before, curAmbient))
            }
            host.onCommandResult(text)
            val cmd = awaitCaptureCommand(CAPTURE_WAIT_MS, mySession)
            if (!running || session != mySession) return false
            if (cmd == REQUEST_NEXT_CAPTURE) {
                // v3.6.12: 다음 본문 인식 — 그때 소유권을 다시 얻는다 (BargeIn 등이 쓰고 있었으면 끝나길 기다린다)
                val fresh = openOwned("다음 문장 캡처")
                    ?: throw IllegalStateException("다음 문장 캡처를 위한 마이크를 열지 못했어요")
                ar = fresh
                continue
            }
            LogBus.add("인식", "명령 캡처 뒤 요청이 없어 호출 대기로 돌아갑니다")
            return true
        }
        return false
    }

    override fun start() {
        stop()
        running = true
        val mySession = ++session
        val worker = Thread {
            var reported = false
            var stream: OnlineStream? = null
            // v3.6.30: 비동기 모델 재로드 상태 — finally 에서도 포기·해제할 수 있게 try 바깥에 둔다
            var reload: SpotterReload? = null
            // v3.6.11: 이 세대만의 녹음 객체·소유권(captured local). finally 에서 공유 필드 record 를 다시 읽지 않는다
            var myAr: AudioRecord? = null
            var myLease: MicOwnership.Lease? = null
            val health = MicInputHealth(budget = budget)
            var zeroGaveUpLogged = false
            var lastZeroDiagAt = 0L
            var lastSilencedLogAt = 0L
            // v3.6.11: finally 에서도 이 세대의 AudioRecord 만 해제할 수 있게 함수를 바깥에 선언한다
            var releaseOwned: (String) -> Unit = { _ -> }
            try {
                val cfg = Settings.get(context)
                val wakeWords = cfg.wakeWords
                if (wakeWords.isEmpty()) {
                    throw IllegalStateException("호출어가 비어 있어요 — 설정에서 호출어를 입력해 주세요")
                }
                val sensitivity = cfg.sensitivity
                // v3.5.5-wake114-eco: 호출 감도 2단 — soft(작은 목소리 · 2.4/0.080, 기본) / standard(기존 · 민감도 슬라이더)
                val wakeSens = cfg.wakeSensitivity
                val standardSens = KwsModelConfig.isStandardWakeSensitivity(wakeSens)
                // v3.6.18: soft 모드는 0.080 → 0.100 → 0.125 자동 전환 · v3.6.28: 큰 소음(0.155 · 보정 2.0) 4단계
                var threshold = KwsModelConfig.thresholdForWakeSensitivity(wakeSens, sensitivity)
                var boost = KwsModelConfig.boostForWakeSensitivity(wakeSens)
                // 기존 감도(standard)는 슬라이더 문턱값과 무관하게 키워드 파일 keywords.txt 하나를 그대로 쓴다 (v3.6.26 동작 보존)
                fun wakeFileFor(thr: Float, b: Float): String =
                    if (standardSens) KwsModelConfig.KEYWORDS_FILE else KwsModelConfig.wakeFile(thr, b)
                val kb = KwsModelManager.ensureKeywords(context, wakeWords, threshold, boost, wakeFileFor(threshold, boost))
                // Per-keyword #threshold must match the global value on every switch.
                if (!standardSens) {
                    for (level in listOf(WakeRoom.MID, WakeRoom.TV, WakeRoom.LOUD)) {
                        KwsModelManager.ensureKeywords(context, wakeWords, level.threshold, level.boost,
                            KwsModelConfig.wakeFile(level.threshold, level.boost))
                    }
                    LogBus.add("KWS", "4단계 자동 시작 · 조용한 환경 0.080 / 중간 소음 0.100 / TV 수준 0.125(보정 2.0) / 큰 소음 0.155(보정 2.0) · 전환 유지 상승 " + fmt1(WakeRoomTracker.ASCENT_HOLD_FRAMES / 10f) + "초/하강 " + fmt1(WakeRoomTracker.DESCENT_HOLD_FRAMES / 10f) + "초 · TV·큰 소음 잠금")
                }
                if (kb.skipped.isNotEmpty()) {
                    LogBus.add("KWS", "모델 어휘로 바꿀 수 없어 건너뛴 호출어: " + kb.skipped.joinToString(", "))
                }
                fun spotterKeyFor(threads: Int): String =
                    kb.lines.joinToString("|") + "#" + wakeFileFor(threshold, boost) + "#" +
                        KwsModelConfig.formatThreshold(threshold) + "#" +
                        KwsModelConfig.formatBoost(boost) + "#" + threads

                val dbGateEnabled = cfg.dbGateEnabled
                val dbGateDeltaDb = cfg.dbGateDeltaDb
                val cooldownMs = (cfg.cooldownSec * 1000f).toLong()
                val ecoMode = cfg.ecoMode
                val host = captureHost

                // v3.5.5-wake114-eco: 전원 상태 (1.14 와 동일하게 이벤트 수신 + 현재값 조회)
                registerPowerReceiver()
                plugged = isPlugged()
                var eco = Settings.ecoActive(ecoMode, plugged)
                var kws = ensureSpotter(spotterKeyFor(if (eco) ECO_NUM_THREADS else NUM_THREADS), threshold, boost, if (eco) ECO_NUM_THREADS else NUM_THREADS, wakeFileFor(threshold, boost), mySession)

                var st: OnlineStream = kws.createStream()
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

                // v3.6.11: 이 세대의 AudioRecord 만 stop → release → 소유권 해제 (공유 필드 record 는 같은 객체일 때만 비운다)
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
                 * v3.6.12 (P1-1): 소유권 획득 → AudioRecord 생성 → startRecording 순서를 [MicOpenFlow] 로 묶는다.
                 *  - acquire 성공 즉시 myLease 에 저장하므로, 생성자 예외·생성 실패·시작 실패·취소 어느 경로에서도
                 *    releaseOwned 가 정확히 한 번 반납한다 (v3.6.11 은 생성을 다 마친 뒤 저장해 예외 시 누수 가능).
                 *  - 이전 세대의 stop/release 완료는 작업 스레드에서 기다린다(최대 [MIC_ACQUIRE_WAIT_MS] · 메인 스레드는 대기 안 함).
                 */
                fun openOwned(purpose: String): AudioRecord? {
                    var failReason = ""
                    val opened = try {
                        MicOpenFlow.open<AudioRecord>(
                            mic, MicOwner.KWS, SystemClock.elapsedRealtime(), MIC_ACQUIRE_WAIT_MS,
                            canContinue = { running && session == mySession },
                            bindLease = { l -> myLease = l },
                            create = { openMic() },
                            start = { rec ->
                                rec.startRecording()
                                val ok = rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
                                if (!ok) {
                                    LogBus.add(
                                        "마이크",
                                        "입력 시작 실패 — 상태=" + rec.recordingState + " · 소유자=" + MicOwner.KWS.label +
                                            " · 세대=" + (myLease?.generation ?: -1L) + " · 시스템무음=" + isClientSilenced(rec)
                                    )
                                }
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
                            " · 입력장치=" + routedDeviceLabel(opened) + " · " + mic.snapshot()
                    )
                    return opened
                }

                val firstAr = openOwned(if (afterConversationReturn) "대화 종료 직후 호출 대기 복귀" else "")
                if (firstAr == null) {
                    if (!running || session != mySession) return@Thread
                    reported = true
                    running = false
                    onError("마이크를 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                    return@Thread
                }
                var ar: AudioRecord = firstAr
                LogBus.add(
                    "KWS",
                    "전용 호출어 대기 시작 — 호출어 " + wakeWords.size + "개(" + wakeWords.joinToString(", ") + ") → keywords.txt " +
                        kb.lines.size + "줄 · 민감도 " + fmt2(sensitivity) + " · 호출 감도 " +
                        KwsModelConfig.wakeSensitivityLabel(wakeSens) + " (threshold " +
                        KwsModelConfig.formatThreshold(threshold) + " · boost " + fmt1(boost) + ") · 쿨다운 " +
                        fmt1(cfg.cooldownSec) + "초 · dB 게이트 " +
                        (if (dbGateEnabled) {
                            "ON(+" + fmt1(dbGateDeltaDb) + "dB)"
                        } else {
                            "OFF"
                        }) +
                        " · 조용한 방(배경<" + QUIET_ROOM_RMS.toInt() + ") 완화 v3.5.1: 정규화 " +
                        QuietWakePolicy.QUIET_INPUT_FLOOR.toInt() + " · 게인 ≤" + fmt1(QuietWakePolicy.QUIET_BOOST_MAX.toFloat()) +
                        "배 · dB -" + fmt1(QuietWakePolicy.QUIET_DB_RELIEF.toFloat()) + "dB" +
                        " · 매우 조용한 방(배경<" + QuietWakePolicy.QUIET_RMS.toInt() + ") 물리 바닥 ≥" +
                        QuietWakePolicy.VERY_QUIET_MIN_UTTER_RMS.toInt() + "·피크≥" + QuietWakePolicy.VERY_QUIET_MIN_PEAK +
                        " · TV/큰 소음 잠금(완화·자동 통과 닫힘)"
                )
                LogBus.add(
                    "KWS",
                    "배터리 절약 모드 · 설정 " + Settings.ecoModeLabel(ecoMode) + " · 지금 " +
                        (if (eco) "절전 (1스레드 · 1.6초 조용 뒤 추론 중단 · 0.2초 묶음 · 0.5초 프리롤)" else "일반 (2스레드)")
                )
                LogBus.add(
                    "KWS",
                    when {
                        // v3.6.3-whisper: 고정밀 Whisper(서버 /voice/stt · 무료 Groq) → 실패 시 구글 SpeechRecognizer → 오프라인 1.14
                        WhisperSttClient.commandSttMode(Settings.whisperStt(context), Settings.onlineStt(context)) == WhisperSttClient.MODE_WHISPER ->
                            "명령 인식 — 고정밀 Whisper(서버 /voice/stt · 무료 Groq) · 실패 시 구글 SpeechRecognizer 로 대체" +
                                (if (SherpaModelManager.isReady(context)) " · 그마저 네트워크 오류면 오프라인 1.14" else "") +
                                " · 호출어만 1.14 KWS 사용"
                        Settings.onlineStt(context) ->
                            "명령 인식 — 온라인 음성인식(구글 SpeechRecognizer) · 호출어만 1.14 KWS 사용" +
                                (if (SherpaModelManager.isReady(context)) " · 오프라인 모델은 설정 OFF 때 사용" else " · 오프라인 모델 없음")
                        host != null && SherpaModelManager.isReady(context) ->
                            "1.14 호출부 사용 — 안내 \"네, 말씀하세요.\" + LeadIn 160ms + QuietCommand 3단계 + CommandEnd"
                        else ->
                            "1.14 명령 캡처 불가(한국어 모델 없음) — 기존 SpeechRecognizer 대화 경로 사용"
                    }
                )
                val frame = ShortArray(FRAME_SAMPLES)
                val floats = FloatArray(FRAME_SAMPLES)
                // v3.5.5-wake114-eco: 절전 잠든 동안 0.2초 묶음 읽기 버퍼
                val batch = ShortArray(ECO_BATCH_SAMPLES)
                var remaining = 0
                val gate = StandbyGate()
                var decodesLogged = SystemClock.elapsedRealtime()

                // ── 배경 소음 창 (최근 5초, 25th percentile) ──
                val rmsWindow = DoubleArray(AMBIENT_WINDOW_FRAMES)
                var rmsWindowPos = 0
                var rmsWindowCount = 0

                // ── 최근 발화 창 (최근 2초) — 키워드가 잡히는 순간의 발화 음량/피크 추정 ──
                val utterRmsRing = DoubleArray(UTTER_WINDOW_FRAMES)
                val utterPeakRing = IntArray(UTTER_WINDOW_FRAMES)
                var utterPos = 0
                var utterCount = 0

                // v3.6.32: 배경 RMS 창(rmsWindow)과 발화 통계 창(utterRmsRing·utterPeakRing)을 따로 넣는다.
                //  보관 오디오의 첫 프레임(전환을 일으킨 프레임)은 배경 창에만 이미 들어가 있어서 배경만 건너뛰고 발화에는 1회 넣는다.
                fun pushAmbientFrame(r: Double) {
                    rmsWindow[rmsWindowPos] = r
                    rmsWindowPos = (rmsWindowPos + 1) % AMBIENT_WINDOW_FRAMES
                    if (rmsWindowCount < AMBIENT_WINDOW_FRAMES) rmsWindowCount++
                }

                fun pushUtterFrame(r: Double, peak: Int) {
                    utterRmsRing[utterPos] = r
                    utterPeakRing[utterPos] = peak
                    utterPos = (utterPos + 1) % UTTER_WINDOW_FRAMES
                    if (utterCount < UTTER_WINDOW_FRAMES) utterCount++
                }

                fun pushFrame(r: Double, peak: Int) {
                    pushAmbientFrame(r)
                    pushUtterFrame(r, peak)
                }

                fun resetUtter() {
                    for (i in 0 until UTTER_WINDOW_FRAMES) {
                        utterRmsRing[i] = 0.0
                        utterPeakRing[i] = 0
                    }
                    utterPos = 0
                    utterCount = 0
                }

                fun resetAmbient() {
                    for (i in 0 until AMBIENT_WINDOW_FRAMES) rmsWindow[i] = 0.0
                    rmsWindowPos = 0
                    rmsWindowCount = 0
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

                var quietGain = 1.0
                var lastWakeAt = 0L
                var lastRejectLogAt = 0L
                var captureDisabled = false
                val roomTracker = WakeRoomTracker()

                // ── v3.6.30-wake-smooth: 호출어 모델 비동기 재로드(단일 모델 유지) + 전환 중 오디오 백로그 재생 ──
                //  방 전환 때 옛 스트림·모델을 먼저 내리고 로더 스레드가 새 KeywordSpotter 를 만든다.
                //  그 동안 마이크는 계속 읽어 최대 5초 오디오를 reloadBacklog 에 보관하고, 새 모델이 준비되면
                //  그 오디오부터 같은 처리 경로(정규화·게이트·디코드·판정)로 순서대로 이어 듣는다.
                //  동시에 살아 있는 KeywordSpotter 는 항상 1개다(메모리 2배·OOM 위험 없음).
                var reloadStartedAt = 0L
                var reloadKey = ""
                var reloadThreshold = 0f
                var reloadBoost = 0f
                var reloadThreads = 0
                var reloadFile = ""
                var reloadToLabel = ""
                var reloadFromThreshold = 0f
                var reloadFromBoost = 0f
                var reloadAmbient = 0.0
                var reloadLockedBefore = false
                var reloadLockedAfter = false
                val reloadBacklog = ArrayDeque<ShortArray>()
                // ── v3.6.31: 보관 프레임 녹음 시각(elapsedRealtime · reloadBacklog 와 같은 순서·개수) · 초과 폐기량 · 재생 통계 ──
                val reloadBacklogAt = ArrayDeque<Long>()
                var reloadBacklogDropped = 0
                var backlogFirstFrameCounted = false
                var replayStartedAt = 0L
                var replayFrames = 0
                var replayFinishPending = false
                var replayingBacklog: Boolean

                // ── [마이크] 볼륨 헬스 상태 ──
                val startedAt = SystemClock.elapsedRealtime()
                var nextMicCheckAt = startedAt + MIC_HEALTH_FIRST_DELAY_MS
                var windowPeak = 0

                // ── v3.6.11: 입력 0 복구 상태는 MicInputHealth(health) 가 들고 있다 ──
                // ERROR_DEAD_OBJECT(-6): 기다리지 않고 이 세대의 AudioRecord 를 stop/release + 소유권 해제 뒤 새 객체를 만든다
                fun recreateOnDeadObject(got: Int): AudioRecord? {
                    val now = SystemClock.elapsedRealtime()
                    val act = health.onReadError(got, now)
                    LogBus.add(
                        "마이크",
                        "입력 읽기 ERROR_DEAD_OBJECT(" + got + ") → " +
                            (if (act == MicRecoveryAction.RECREATE_NOW) "객체 재생성" else "재생성 한도 초과") +
                            " · 세대=" + (myLease?.generation ?: -1L) + " · 시간창재생성=" + health.windowRecreates(now) +
                            "/" + MicRecoveryPolicy.RECREATE_WINDOW_MAX + " · " + mic.snapshot()
                    )
                    if (act != MicRecoveryAction.RECREATE_NOW) return null
                    releaseOwned("ERROR_DEAD_OBJECT")
                    if (!running || session != mySession) return null
                    val fresh = openOwned(
                        "ERROR_DEAD_OBJECT 재생성 " + health.attempts + "/" + MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS
                    ) ?: return null
                    health.onRecreated(SystemClock.elapsedRealtime())
                    quietGain = 1.0
                    resetUtter()
                    windowPeak = 0
                    remaining = 0
                    gate.reset()
                    return fresh
                }

                wakeLoop@ while (running && session == mySession) {
                    // ── v3.6.2-online-stt: 온라인 인식 불가(네트워크) → 호출어 없이 1.14 오프라인 캡처를 바로 시작 ──
                    if (forcedCapturePending) {
                        forcedCapturePending = false
                        val forcedHost = host
                        val forcedAsr = if (forcedHost != null && SherpaModelManager.isReady(context)) ensureAsr() else null
                        if (forcedHost != null && forcedAsr != null) {
                            val capAmb = Math.max(0.0, forcedCaptureAmbient)
                            LogBus.add(
                                "인식",
                                "오프라인 1.14 캡처 시작 · 온라인 인식 불가로 대체 (배경 " + fmt1(capAmb.toFloat()) + ")"
                            )
                            var accepted = false
                            try {
                                accepted = forcedHost.onWakeAccepted(BargeInPolicy.INTERRUPT_WAKE_WORD, capAmb)
                            } catch (t: Throwable) {
                                LogBus.add("호출어", "오프라인 대체 호출 전달 실패 · " + t.javaClass.simpleName)
                            }
                            if (accepted) {
                                remaining = 0
                                gate.reset()
                                resetUtter()
                                afterConversationReturn = false
                                health.reset()
                                var fault = false
                                try {
                                    // v3.6.12 (P1-2): 캡처 뒤 소유권을 반납하고, 다음 문장 요청 때 다시 연다
                                    runCaptureConversation(
                                        forcedHost, ar, forcedAsr, frame, capAmb, mySession,
                                        { why -> releaseOwned(why) }, { p -> openOwned(p) }
                                    )
                                } catch (t: Throwable) {
                                    fault = true
                                    if (running && session == mySession) {
                                        LogBus.add(
                                            "인식",
                                            "명령 캡처 오류 · " + t.javaClass.simpleName + (t.message?.let { " " + it } ?: "")
                                        )
                                    }
                                }
                                if (running && session == mySession && fault) {
                                    try {
                                        forcedHost.onCommandResult("")
                                    } catch (t: Throwable) {
                                        // 무시
                                    }
                                }
                                // 캡처 대화가 끝나면 이 스레드를 닫는다 — 대화가 끝나면 VoiceService 가 호출 대기 엔진을 새로 시작한다
                                break@wakeLoop
                            }
                        } else {
                            LogBus.add("인식", "오프라인 대체 불가 — 한국어 모델 없음 · 호출어 대기로 복귀")
                        }
                    }
                    // ── v3.6.30: 비동기 호출어 모델 재로드 완료 확인 ──
                    val pendingReload = reload
                    if (pendingReload != null && pendingReload.done) {
                        if (session != mySession) {
                            // v3.6.31: 새 세션으로 바뀐 뒤 끝난 재로드 결과는 채택하지 않고 정리한 뒤 이 스레드를 끝낸다
                            reload = null
                            val made = pendingReload.refuse()
                            try {
                                made?.release()
                            } catch (t: Throwable) {
                                // 무시
                            }
                            break@wakeLoop
                        }
                        reload = null
                        val tookAll = SystemClock.elapsedRealtime() - reloadStartedAt
                        var created = pendingReload.take()
                        if (created != null && pendingReload.generation != kwsLoadGeneration.get()) {
                            // v3.6.31: 더 새로운 세대 요청이 이미 시작됐다 — 이전 세대 모델은 채택하지 않고 즉시 해제한다
                            try {
                                created.release()
                            } catch (t: Throwable) {
                                // 무시
                            }
                            created = null
                        }
                        if (created != null) {
                            adoptReloadedSpotter(created, reloadKey)
                            kws = created
                            st = kws.createStream()
                            stream = st
                            resetUtter()
                            // v3.6.31: 첫 보관 프레임(전환을 일으킨 프레임)이 실제로 언제 녹음됐는지 + 초과 폐기량
                            val firstAt = if (reloadBacklogAt.isNotEmpty()) reloadBacklogAt.peekFirst() else 0L
                            val firstAge = if (firstAt > 0L) Math.max(0L, SystemClock.elapsedRealtime() - firstAt) else 0L
                            LogBus.add(
                                "KWS",
                                "전용 호출어 모델 로드 완료 — " + KwsModelConfig.MODEL_NAME + " (int8 · " +
                                    fmt1(pendingReload.tookMs / 1000f) + "초 · 스레드 " + reloadThreads + " · boost " +
                                    fmt1(reloadBoost) + " · threshold " + KwsModelConfig.formatThreshold(reloadThreshold) +
                                    ") · 비동기 재로드"
                            )
                            LogBus.add(
                                "KWS",
                                reloadToLabel + " · 호출어 문턱 " +
                                    KwsModelConfig.formatThreshold(reloadFromThreshold) + " → " +
                                    KwsModelConfig.formatThreshold(reloadThreshold) +
                                    " · 보정 " + fmt1(reloadFromBoost) + " → " + fmt1(reloadBoost) +
                                    " (배경 " + fmt1(reloadAmbient.toFloat()) + " · 작은 목소리)" +
                                    " · 모델 재로드 " + fmt1(tookAll / 1000f) + "초 · 듣기 중단 " + tookAll + "ms" +
                                    " · 보관 오디오 " + reloadBacklog.size + "프레임(" + (reloadBacklog.size * 100) + "ms) 이어 듣기 시작" +
                                    (if (firstAge > 0L) " · 첫 보관 프레임 " + firstAge + "ms 전 녹음" else "") +
                                    (if (reloadBacklogDropped > 0) " · 초과 폐기 " + reloadBacklogDropped + "프레임" else "") +
                                    (if (reloadLockedAfter && !reloadLockedBefore) " · TV/큰 소음 잠금 시작(조용한 방 완화·자동 통과 닫힘)"
                                    else if (!reloadLockedAfter && reloadLockedBefore) " · TV/큰 소음 잠금 해제"
                                    else if (reloadLockedAfter) " · TV/큰 소음 잠금 유지" else "")
                            )
                        } else if (!running || session != mySession) {
                            break@wakeLoop
                        } else {
                            // 로더 실패(또는 예기치 않은 취소) — 지금 바로 동기 재시도한다
                            val err = pendingReload.error
                            LogBus.add(
                                "KWS",
                                "비동기 호출어 재로드 실패 — 즉시 동기 재시도 · " +
                                    (err?.let { it.javaClass.simpleName + (it.message?.let { m -> " " + m } ?: "") }
                                        ?: if (pendingReload.skipped) "이전 세대 요청으로 건너뜀" else "취소")
                            )
                            kws = ensureSpotter(reloadKey, reloadThreshold, reloadBoost, reloadThreads, reloadFile, mySession)
                            st = kws.createStream()
                            stream = st
                            resetUtter()
                            LogBus.add(
                                "KWS",
                                reloadToLabel + " · 호출어 문턱 " +
                                    KwsModelConfig.formatThreshold(reloadFromThreshold) + " → " +
                                    KwsModelConfig.formatThreshold(reloadThreshold) +
                                    " · 보정 " + fmt1(reloadFromBoost) + " → " + fmt1(reloadBoost) +
                                    " · 모델 재로드(동기 재시도) " + fmt1((SystemClock.elapsedRealtime() - reloadStartedAt) / 1000f) + "초" +
                                    (if (reloadLockedAfter && !reloadLockedBefore) " · TV/큰 소음 잠금 시작(조용한 방 완화·자동 통과 닫힘)"
                                    else if (!reloadLockedAfter && reloadLockedBefore) " · TV/큰 소음 잠금 해제"
                                    else if (reloadLockedAfter) " · TV/큰 소음 잠금 유지" else "")
                            )
                        }
                    }
                    // ── v3.5.5-wake114-eco: 절전(eco) 상태 전환 — 1스레드/2스레드·스트림 재생성 ──
                    val wantedEco = Settings.ecoActive(ecoMode, plugged)
                    val ecoChanged = wantedEco != eco
                    if (ecoChanged && reload == null) {
                        LogBus.add("KWS", "절전 상태 전환 · " + gate.report(eco))
                        try {
                            st.release()
                        } catch (t: Throwable) {
                            // 무시
                        }
                        val threads = if (wantedEco) ECO_NUM_THREADS else NUM_THREADS
                        kws = ensureSpotter(spotterKeyFor(threads), threshold, boost, threads, wakeFileFor(threshold, boost), mySession)
                        st = kws.createStream()
                        stream = st
                        eco = wantedEco
                        remaining = 0
                        LogBus.add("KWS", if (eco) "배터리 절전 · 1스레드" else "일반 · 2스레드")
                    }

                    // ── 읽기: 절전 잠든 동안 0.2초 묶음(3200) → 0.1초씩 반으로 나눠 처리 ──
                    //  v3.6.30: 재로드가 끝나고 보관해 둔 오디오가 있으면 그것부터 순서대로 꺼내 같은 경로로 처리한다.
                    val n: Int
                    var fromBacklog = false
                    if (reload == null && reloadBacklog.isNotEmpty()) {
                        val raw = reloadBacklog.removeFirst()
                        if (reloadBacklogAt.isNotEmpty()) reloadBacklogAt.removeFirst()
                        n = raw.size
                        System.arraycopy(raw, 0, frame, 0, n)
                        replayingBacklog = true
                        fromBacklog = true
                        // v3.6.31: 보관 오디오 재생 통계 — 첫 프레임 시각과 "끝까지 재생했다" 표시(루프 끝에서 1줄 로그)
                        if (replayStartedAt == 0L) replayStartedAt = SystemClock.elapsedRealtime()
                        replayFrames++
                        if (reloadBacklog.isEmpty()) replayFinishPending = true
                    } else if (remaining > 0) {
                        n = remaining
                        System.arraycopy(batch, FRAME_SAMPLES, frame, 0, n)
                        remaining = 0
                        replayingBacklog = false
                    } else if (eco && gate.asleep) {
                        val got = ar.read(batch, 0, batch.size)
                        if (got <= 0) {
                            if (!running || session != mySession) break@wakeLoop
                            if (MicRecoveryPolicy.isDeadObject(got)) {
                                val fresh = recreateOnDeadObject(got)
                                if (fresh == null) {
                                    reported = true
                                    onError("마이크를 다시 열 수 없어요 — ERROR_DEAD_OBJECT 재생성 실패")
                                    break@wakeLoop
                                }
                                ar = fresh
                                continue@wakeLoop
                            }
                            reported = true
                            onError("마이크 읽기 오류 (" + got + ")")
                            break@wakeLoop
                        }
                        n = Math.min(FRAME_SAMPLES, got)
                        System.arraycopy(batch, 0, frame, 0, n)
                        remaining = got - n
                        replayingBacklog = false
                    } else {
                        val got = ar.read(frame, 0, frame.size)
                        if (got <= 0) {
                            if (!running || session != mySession) break@wakeLoop
                            if (MicRecoveryPolicy.isDeadObject(got)) {
                                val fresh = recreateOnDeadObject(got)
                                if (fresh == null) {
                                    reported = true
                                    onError("마이크를 다시 열 수 없어요 — ERROR_DEAD_OBJECT 재생성 실패")
                                    break@wakeLoop
                                }
                                ar = fresh
                                continue@wakeLoop
                            }
                            reported = true
                            onError("마이크 읽기 오류 (" + got + ")")
                            break@wakeLoop
                        }
                        n = got
                        replayingBacklog = false
                    }

                    // ── v3.6.30: 비동기 재로드 중 — 새 모델이 준비될 때까지 마이크는 계속 읽고 오디오만 보관한다 ──
                    //  (상한 50프레임 = 5초. 넘치면 새 프레임을 버린다 — 전환 직후의 소리를 우선 보관)
                    if (reload != null) {
                        if (reloadBacklog.size < RELOAD_BACKLOG_MAX_FRAMES) {
                            reloadBacklog.addLast(frame.copyOf(n))
                            reloadBacklogAt.addLast(SystemClock.elapsedRealtime())
                        } else {
                            // v3.6.31: 초과 폐기량 기록 — 첫 폐기만 바로 로그(A), 나머지는 재생 완료 로그에 합산
                            reloadBacklogDropped++
                            if (reloadBacklogDropped == 1) {
                                LogBus.add(
                                    "KWS",
                                    "보관 오디오 초과 폐기 시작 — 상한 " + RELOAD_BACKLOG_MAX_FRAMES + "프레임(" +
                                        (RELOAD_BACKLOG_MAX_FRAMES * 100) + "ms) 가득 참 · 이후 폐기량은 재생 완료 로그에 합산"
                                )
                            }
                        }
                        continue@wakeLoop
                    }

                    var framePeak = 0
                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val v = frame[i].toInt()
                        val a = if (v < 0) -v else v
                        if (a > framePeak) framePeak = a
                        sumSq += v.toDouble() * v.toDouble()
                    }
                    // Use the previous noise estimate so the current syllable does
                    // not raise its own floor. Keep all amplitude checks on raw PCM.
                    val ambientBefore = currentAmbientRms()
                    val frameRms = sqrt(sumSq / n.coerceAtLeast(1))
                    // v3.5.1: 조용한 방(배경<150)에서만 입력 정규화 기준을 낮추고 발화 프레임에 소프트 게인(≤4배)을 적용.
                    // 시끄러운 방·배경 학습 전(5초)은 v3.5.0 수식 그대로(QuietWakePolicy).
                    val settled = rmsWindowCount >= AMBIENT_WINDOW_FRAMES
                    // v3.6.29: TV/큰 소음 잠금 — TV·LOUD 방에 머무는 동안 배경이 순간 내려가도 완화·소프트 게인·정규화 바닥 낮춤을 닫는다
                    val roomLockedNoisy = roomTracker.lockedNoisy
                    val divisor = QuietWakePolicy.inputDivisor(ambientBefore, framePeak, settled, roomLockedNoisy)
                    val targetGain = QuietWakePolicy.targetGain(ambientBefore, frameRms, divisor, settled, roomLockedNoisy)
                    quietGain = QuietWakePolicy.smoothGain(quietGain, targetGain)
                    val safeGain = QuietWakePolicy.safeGain(quietGain, divisor, framePeak)
                    for (i in 0 until n) {
                        floats[i] = (frame[i] / divisor * safeGain).coerceIn(-1.0, 1.0).toFloat()
                    }
                    val out = floats.copyOf(n)
                    if (framePeak > windowPeak) windowPeak = framePeak
                    // v3.6.32: 첫 보관 프레임(전환을 일으킨 프레임)은 배경 창(rmsWindow)에 이미 들어가 있으므로 배경 RMS 집계만 다시 넣지 않는다.
                    //  발화 통계(utterRmsRing·utterPeakRing)는 재로드 완료 때 resetUtter() 로 비워졌으므로 이 프레임을 여기서 정확히 1회 넣는다
                    //  (v3.6.31 은 배경·발화를 함께 건너뛰어, 126번째 프레임이 2100 이어도 발화=560 으로 보였다 — 정상 재로드·동기 재시도 공통).
                    if (fromBacklog && backlogFirstFrameCounted) {
                        backlogFirstFrameCounted = false
                        pushUtterFrame(frameRms, framePeak)
                    } else {
                        pushFrame(frameRms, framePeak)
                    }
                    val ambientNow = currentAmbientRms()
                    val dbNow = relativeDb(frameRms, ambientNow)

                    if (!standardSens && !replayingBacklog) {
                        val wasRoom = roomTracker.room
                        val lockedBefore = roomTracker.lockedNoisy
                        if (roomTracker.step(settled, ambientNow)) {
                            // v3.6.31: 이미 새 세션으로 바뀌었으면 이전 작업 스레드는 전환·재로드를 시작하지 않는다(새 세션 모델을 건드리지 않게)
                            if (!running || session != mySession) break@wakeLoop
                            val oldThreshold = threshold
                            val oldBoost = boost
                            threshold = roomTracker.room.threshold
                            boost = roomTracker.room.boost
                            val lockedAfter = roomTracker.lockedNoisy
                            val threadsNow = if (eco) ECO_NUM_THREADS else NUM_THREADS
                            // v3.6.30: 전환 재로드를 비동기·단일 모델로 바꿨다.
                            //  ① 옛 스트림·모델을 먼저 내리고(retire) ② 로더 스레드가 새 KeywordSpotter 를 만든다(동시 생존 모델 1개)
                            //  ③ 그 동안 마이크는 계속 읽어 최대 5초를 reloadBacklog 에 보관 ④ 준비되면 보관 오디오부터 이어 듣는다.
                            reloadStartedAt = SystemClock.elapsedRealtime()
                            reloadKey = spotterKeyFor(threadsNow)
                            reloadThreshold = threshold
                            reloadBoost = boost
                            reloadThreads = threadsNow
                            reloadFile = wakeFileFor(threshold, boost)
                            reloadToLabel = roomTracker.room.label
                            reloadFromThreshold = oldThreshold
                            reloadFromBoost = oldBoost
                            reloadAmbient = ambientNow
                            reloadLockedBefore = lockedBefore
                            reloadLockedAfter = lockedAfter
                            LogBus.add(
                                "KWS",
                                "호출어 전환 재로드 시작(비동기 · 단일 모델) — " + wasRoom.label + " → " + roomTracker.room.label +
                                    " · 새 모델 준비 동안 마이크는 계속 읽어 최대 " + (RELOAD_BACKLOG_MAX_FRAMES / 10f) +
                                    "초 보관 뒤 순서대로 이어 듣기 (이전 문턱 " +
                                    KwsModelConfig.formatThreshold(oldThreshold) + " · 보정 " + fmt1(oldBoost) + ")"
                            )
                            try {
                                st.release()
                            } catch (t: Throwable) {
                                // 무시
                            }
                            stream = null
                            retireSpotterForReload()
                            reloadBacklog.clear()
                            reloadBacklogAt.clear()
                            reloadBacklogDropped = 0
                            // v3.6.31: 전환을 일으킨 바로 그 프레임도 먼저 보관한다(전에는 clear 직후 continue 로 이 100ms 가 사라졌다).
                            //  이 프레임은 이미 배경 창에 들어갔으므로 재생할 때 통계에는 다시 넣지 않는다(backlogFirstFrameCounted).
                            reloadBacklog.addLast(frame.copyOf(n))
                            reloadBacklogAt.addLast(SystemClock.elapsedRealtime())
                            backlogFirstFrameCounted = true
                            val rl = SpotterReload(kwsLoadGeneration.incrementAndGet())
                            val tThr = reloadThreshold
                            val tBoost = reloadBoost
                            val tThreads = reloadThreads
                            val tFile = reloadFile
                            // v3.6.31: 비동기 생성도 단일 1스레드 실행기(jini-kws-loader)에 맡긴다 — ensureSpotter 와 직렬화되어 동시 생성 모델 최대 1개.
                            //  요청 세대가 바뀌면(더 새로운 요청) 시작 전에 건너뛰고, 늦게 끝난 모델은 만든 자리에서 즉시 해제한다.
                            val rlGen = rl.generation
                            val loader = Runnable {
                                val lt0 = SystemClock.elapsedRealtime()
                                if (kwsLoadGeneration.get() != rlGen || rl.isRefused()) {
                                    rl.skipped = true
                                    rl.done = true
                                    return@Runnable
                                }
                                try {
                                    val sp = buildSpotter(tThr, tBoost, tThreads, tFile)
                                    if (kwsLoadGeneration.get() != rlGen) {
                                        // 더 새로운 세대가 들어왔다 — 이 모델은 쓰이지 않는다(즉시 해제)
                                        rl.skipped = true
                                        try {
                                            sp.release()
                                        } catch (t: Throwable) {
                                            // 무시
                                        }
                                    } else if (!rl.offer(sp)) {
                                        // 엔진이 먼저 끝났다 — 로더가 직접 해제한다
                                        try {
                                            sp.release()
                                        } catch (t: Throwable) {
                                            // 무시
                                        }
                                    }
                                } catch (t: Throwable) {
                                    rl.error = t
                                }
                                rl.tookMs = SystemClock.elapsedRealtime() - lt0
                                rl.done = true
                            }
                            reload = rl
                            try {
                                kwsLoader().execute(loader)
                            } catch (t: Throwable) {
                                rl.error = t
                                rl.done = true
                            }
                            continue@wakeLoop
                        }
                    }

                    // ── v3.5.5-wake114-eco: StandbyGate — 절전 잠든 프레임은 모델에 보내지 않는다 ──
                    val send = gate.feed(eco, settled, frame, n, ambientBefore)
                    if (send) {
                        if (gate.asleep || ecoChanged) {
                            try {
                                st.release()
                            } catch (t: Throwable) {
                                // 무시
                            }
                            st = kws.createStream()
                            stream = st
                            val before = gate.resume()
                            if (before.isNotEmpty()) st.acceptWaveform(before, SAMPLE_RATE)
                        }
                        st.acceptWaveform(out, SAMPLE_RATE)
                        gate.submitted += n
                    }
                    gate.remember(out)

                    if (send) {
                        decode@ while (running && session == mySession && kws.isReady(st)) {
                            kws.decode(st)
                            gate.decodes++
                            val result = kws.getResult(st)
                            val kw = result.keyword.trim()
                            if (kw.isEmpty()) continue

                            val now = SystemClock.elapsedRealtime()
                            val utterRms = utterRmsMax()
                            val peak = utterPeakMax()
                            val amb = currentAmbientRms()
                            val deltaDb = relativeDb(utterRms, amb)
                            val cooldownOk = lastWakeAt == 0L || now - lastWakeAt >= cooldownMs
                            // v3.5.1: 조용한 방(배경<150) 완화 정책 · 시끄러운 방(≥150)은 v3.5.0 과 동일 판정
                            val decision = QuietWakePolicy.decide(
                                utterRms = utterRms,
                                peak = peak,
                                amb = amb,
                                dbGateEnabled = dbGateEnabled,
                                userDeltaDb = dbGateDeltaDb,
                                minDeltaDb = Settings.MIN_DB_GATE_DELTA_DB,
                                settled = rmsWindowCount >= AMBIENT_WINDOW_FRAMES,
                                cooldownOk = cooldownOk,
                                roomLockedNoisy = roomTracker.lockedNoisy
                            )
                            val quietRoom = decision.quietAutoPass
                            val quietZone = decision.quietZone
                            val minRms = decision.minRms
                            val effectiveDeltaDb = decision.effectiveDeltaDb
                            val peakOk = decision.peakOk
                            val lockTag = if (decision.roomLockedNoisy) " · TV/큰 소음 잠금" else ""

                            if (decision.pass) {
                                lastWakeAt = now
                                afterConversationReturn = false
                                health.reset()
                                LiveTranscriptBus.onWakeDetected(kw, frameRms.toFloat(), dbNow.toFloat())
                                LogBus.add(
                                    "호출어",
                                    "감지! \"" + kw + "\" (전용 호출어 KeywordSpotter) · 발화=" +
                                        String.format(Locale.US, "%.0f", utterRms) + " · " +
                                        String.format(Locale.US, "%+.1f", deltaDb) + "dB (배경=" +
                                        String.format(Locale.US, "%.0f", amb) + " · 피크=" + peak + ")" +
                                        (if (!dbGateEnabled) " · dB 게이트 꺼짐"
                                        else if (quietRoom) " · 조용한 방 자동 통과(물리 바닥 ≥" +
                                            QuietWakePolicy.VERY_QUIET_MIN_UTTER_RMS.toInt() + "·피크≥" +
                                            QuietWakePolicy.VERY_QUIET_MIN_PEAK + ")"
                                        else if (quietZone) " · 조용한 방 완화(+" + fmt1(effectiveDeltaDb) +
                                            "dB · 최소 발화 " + minRms + " · 피크≥" + decision.peakFloor + ")"
                                        else "") +
                                        lockTag + (if (decision.lockBlockedRelief) " (조용한 방 완화 닫힘)" else "") +
                                        " · threshold " + KwsModelConfig.formatThreshold(threshold) +
                                        " · boost " + fmt1(boost) + " · 호출 감도 " + KwsModelConfig.wakeSensitivityLabel(wakeSens) +
                                        (if (eco) " · 절전 1스레드" else "")
                                )
                                // v3.6.1-capture-fix: 캡처 배경은 25% 분위(amb)와 10% 분위 중 낮은 쪽 — 호출어·시작음에 덜 오염된 값
                                val capAmb = Math.min(amb, captureAmbientPercentile(rmsWindow, rmsWindowCount))
                                lastCommandAmbient = capAmb
                                // v3.6.3-whisper: 본문 인식은 고정밀 Whisper(기본) 또는 구글 SpeechRecognizer — 호출어만 1.14 KWS 로 잡는다.
                                // 설정에서 Whisper·구글을 둘 다 끄고 오프라인 모델이 있을 때만 1.14 QuietCommand 캡처.
                                val sttMode = WhisperSttClient.commandSttMode(Settings.whisperStt(context), Settings.onlineStt(context))
                                val useCapture = host != null && !captureDisabled &&
                                    sttMode == WhisperSttClient.MODE_OFFLINE114 && SherpaModelManager.isReady(context)
                                if (!useCapture) {
                                    // Whisper · 구글(또는 모델 없는 폴백): VoiceService.beginConversation (Whisper 녹음 또는 SpeechRecognizer)
                                    onText(kw, true, 100)
                                    kws.reset(st)
                                    resetUtter()
                                } else {
                                    val accepted = try {
                                        host!!.onWakeAccepted(kw, capAmb)
                                    } catch (t: Throwable) {
                                        LogBus.add("호출어", "1.14 호출 전달 실패 · " + t.javaClass.simpleName)
                                        false
                                    }
                                    if (!accepted) {
                                        kws.reset(st)
                                        resetUtter()
                                    } else {
                                        remaining = 0
                                        gate.reset()
                                        resetUtter()
                                        val asrEngine = ensureAsr()
                                        if (asrEngine == null) {
                                            captureDisabled = true
                                            host!!.onCaptureUnavailable(kw, capAmb)
                                            kws.reset(st)
                                            if (!running || session != mySession) break@wakeLoop
                                        } else {
                                            var fault = false
                                            try {
                                                // v3.6.12 (P1-2): 캡처 뒤 소유권을 반납하고, 다음 문장 요청 때 다시 연다
                                                runCaptureConversation(
                                                    host!!, ar, asrEngine, frame, capAmb, mySession,
                                                    { why -> releaseOwned(why) }, { p -> openOwned(p) }
                                                )
                                            } catch (t: Throwable) {
                                                fault = true
                                                if (running && session == mySession) {
                                                    LogBus.add(
                                                        "인식",
                                                        "명령 캡처 오류 · " + t.javaClass.simpleName + (t.message?.let { " " + it } ?: "")
                                                    )
                                                }
                                            }
                                            if (!running || session != mySession) break@wakeLoop
                                            if (fault) {
                                                try {
                                                    host!!.onCommandResult("")
                                                } catch (t: Throwable) {
                                                    // 무시
                                                }
                                            }
                                            // v3.6.11: 예전에는 여기서 stop → 400ms → startRecording 으로 같은 AudioRecord 를 다시 열었지만
                                            // 곧바로 break@wakeLoop 로 스레드를 닫아 중복 startRecording 만 남겼다.
                                            // 이 세대는 여기서 닫고(finally 가 이 세대의 AudioRecord 만 stop/release + 소유권 해제),
                                            // VoiceService 가 대화 종료 뒤 새 호출 대기 엔진을 시작한다.
                                            try {
                                                Thread.sleep(AFTER_TURN_PAUSE_MS)
                                            } catch (e: InterruptedException) {
                                                Thread.currentThread().interrupt()
                                            }
                                            if (!running || session != mySession) break@wakeLoop
                                            LogBus.add("KWS", "명령 캡처 대화 종료 — 이 세대 마이크를 해제하고 호출 대기로 복귀 · " + gate.report(eco))
                                            break@wakeLoop
                                        }
                                    }
                                }
                            } else {
                                val why = when {
                                    !cooldownOk -> "쿨다운 (남은 " +
                                        String.format(Locale.US, "%.1f", (cooldownMs - (now - lastWakeAt)) / 1000.0) + "초)"
                                    decision.veryQuiet && !decision.floorOk ->
                                        "매우 조용한 방 물리 바닥 미달 (발화=" +
                                        String.format(Locale.US, "%.0f", utterRms) + "·피크=" + peak + " < 기준 발화≥" +
                                        QuietWakePolicy.VERY_QUIET_MIN_UTTER_RMS.toInt() + "·피크≥" + QuietWakePolicy.VERY_QUIET_MIN_PEAK +
                                        ", 배경=" + String.format(Locale.US, "%.0f", amb) + ")"
                                    !peakOk -> "소리 너무 작음 (피크=" + peak + " < " + decision.peakFloor + ")" + lockTag
                                    utterRms < minRms.toDouble() -> "발화 부족 (발화=" +
                                        String.format(Locale.US, "%.0f", utterRms) + " < " + minRms + ", " +
                                        String.format(Locale.US, "%+.1f", deltaDb) + "dB)" + lockTag
                                    else -> "배경 대비 음량 부족 (" + String.format(Locale.US, "%+.1f", deltaDb) +
                                        "dB < +" + fmt1(effectiveDeltaDb) + "dB, 배경=" + String.format(Locale.US, "%.0f", amb) + ")" + lockTag
                                }
                                if (now - lastRejectLogAt >= 1000L) {
                                    lastRejectLogAt = now
                                    LogBus.add("호출어", "후보 보류 \"" + kw + "\" — " + why)
                                }
                                kws.reset(st)
                                resetUtter()
                            }
                        }
                    }

                    // 실시간 자막/음량 오버레이 (0.1초마다 — 리스너가 있을 때만 메인으로 전달됨)
                    if (!gate.asleep) {
                        if (frameRms >= (if (ambientNow < QUIET_ROOM_RMS) maxOf(12.0, ambientNow * 1.8) else OVERLAY_ACTIVE_RMS)) {
                            LiveTranscriptBus.updatePartial("듣는 중…", frameRms.toFloat(), dbNow.toFloat())
                        } else {
                            LiveTranscriptBus.updatePartial("", frameRms.toFloat(), dbNow.toFloat())
                        }
                    }

                    // ── v3.6.11: 완전 무음(PCM 피크 0) vs 조용한 환경(피크>0) · 시스템 무음(isClientSilenced)은 재생성 금지 ──
                    val now2 = SystemClock.elapsedRealtime()
                    // v3.6.30: 보관 오디오 재생 중에는 마이크 무음/회복 판정을 건너뛴다(압축된 시간으로 재생되므로 실제 입력 상태가 아님)
                    if (!replayingBacklog) {
                    if (framePeak > 0) {
                        val wasZero = health.zeroSinceMs >= 0L
                        val prevAttempts = health.attempts
                        health.onFrame(now2, framePeak, false, ar.recordingState, afterConversationReturn)
                        if (wasZero && prevAttempts > 0) {
                            LogBus.add(
                                "마이크",
                                "소리 입력 회복 (피크=" + framePeak + ") — 장애 카운터는 정상 입력 " +
                                    (MicInputHealth.HEALTHY_RESET_MS / 1000L) + "초 연속 뒤 초기화 · " + mic.snapshot()
                            )
                        }
                        if (prevAttempts > 0 && health.attempts == 0) {
                            LogBus.add("마이크", "정상 입력 " + (MicInputHealth.HEALTHY_RESET_MS / 1000L) + "초 연속 — 자동 재연결 카운터 초기화 · " + mic.snapshot())
                        }
                        // v3.6.12 (P2-1): 정상 입력이 돌아오면 대화 종료 직후 단축 재시도 상태를 해제한다
                        // (다음 호출 감지까지 남아 수십 분 뒤 입력 0 에 잘못 적용되지 않게)
                        if (afterConversationReturn && MicRecoveryPolicy.shouldClearAfterConversation(wasZero, framePeak)) {
                            afterConversationReturn = false
                            LogBus.add("마이크", "정상 입력 복귀 — 대화 종료 직후 단축 재시도 상태 해제 · 세대=" + (myLease?.generation ?: -1L))
                        }
                        zeroGaveUpLogged = false
                    } else {
                        val silenced = isClientSilenced(ar)
                        val recState = ar.recordingState
                        val act = health.onFrame(now2, 0, silenced, recState, afterConversationReturn)
                        when (act) {
                            MicRecoveryAction.NONE -> {}
                            MicRecoveryAction.WAIT -> {
                                if (now2 - lastZeroDiagAt >= MicRecoveryPolicy.ZERO_DIAG_LOG_MS) {
                                    lastZeroDiagAt = now2
                                    LogBus.add(
                                        "마이크",
                                        MicRecoveryPolicy.diagLine(
                                            MicOwner.KWS, myLease?.generation ?: -1L, mic.activeCount(), health.lastZeroMs, 0,
                                            recState, silenced, routedDeviceLabel(ar), health.attempts, afterConversationReturn
                                        ) + " · 다음 재연결까지 " + Math.max(0L, health.lastWaitMs - health.lastZeroMs) + "ms"
                                    )
                                }
                            }
                            MicRecoveryAction.MONITOR_SILENCED -> {
                                if (now2 - lastSilencedLogAt >= MicRecoveryPolicy.SILENCED_MONITOR_LOG_MS) {
                                    lastSilencedLogAt = now2
                                    LogBus.add(
                                        "마이크",
                                        MicRecoveryPolicy.silencedStateLabel(health.lastSilencedMs) + " · " +
                                            MicRecoveryPolicy.diagLine(
                                                MicOwner.KWS, myLease?.generation ?: -1L, mic.activeCount(), health.lastZeroMs, 0,
                                                recState, true, routedDeviceLabel(ar), health.attempts, afterConversationReturn
                                            )
                                    )
                                }
                            }
                            MicRecoveryAction.GIVE_UP -> {
                                if (!zeroGaveUpLogged) {
                                    zeroGaveUpLogged = true
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 계속 — 자동 재연결 " + MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS +
                                            "회 또는 시간창 " + MicRecoveryPolicy.RECREATE_WINDOW_MAX + "회/" +
                                            (MicRecoveryPolicy.RECREATE_WINDOW_MS / 60000L) + "분 한도 뒤 잠시 멈춥니다 (소리가 들어오면 다시 시도) · 시간창재생성=" +
                                            health.windowRecreates(now2) + " · " + mic.snapshot()
                                    )
                                }
                            }
                            MicRecoveryAction.RECREATE_NOW -> {
                                LogBus.add(
                                    "마이크",
                                    "소리 입력 0 지속 → 자동 재연결 시도 (" + health.attempts + "/" + MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS +
                                        (if (afterConversationReturn) " · 대화 종료 직후 단축 간격" else "") + ") · " +
                                        MicRecoveryPolicy.diagLine(
                                            MicOwner.KWS, myLease?.generation ?: -1L, mic.activeCount(), health.lastZeroMs, 0,
                                            recState, silenced, routedDeviceLabel(ar), health.attempts, afterConversationReturn
                                        )
                                )
                                // 이 세대의 AudioRecord 만 stop → release → 소유권 해제 (다음 객체는 release 완료 뒤에 만들어진다)
                                releaseOwned("입력 0 자동 재연결")
                                try {
                                    Thread.sleep(MIC_REOPEN_PAUSE_MS)
                                } catch (e: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                }
                                if (!running || session != mySession) break@wakeLoop
                                val fresh = openOwned(
                                    "자동 재연결 " + health.attempts + "/" + MicRecoveryPolicy.ZERO_MIC_MAX_ATTEMPTS +
                                        (if (afterConversationReturn) " · 대화 종료 직후" else "")
                                )
                                if (fresh == null) {
                                    reported = true
                                    onError("마이크를 다시 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                                    break@wakeLoop
                                }
                                ar = fresh
                                health.onRecreated(SystemClock.elapsedRealtime())
                                quietGain = 1.0
                                resetUtter()
                                windowPeak = 0
                                remaining = 0
                                gate.reset()
                                nextMicCheckAt = SystemClock.elapsedRealtime() + MIC_HEALTH_FIRST_DELAY_MS
                                continue@wakeLoop
                            }
                        }
                    }
                    }

                    // Check between decoder iterations on the audio worker.
                    // Only replace after a loud interval ends on a quieter frame.
                    if (now2 >= nextMicCheckAt) {
                        val tag = if (framePeak < 250 && windowPeak >= 3500) {
                            val next = kws.createStream()
                            st.release()
                            st = next
                            stream = next
                            "KWS"
                        } else {
                            "마이크"
                        }
                        LogBus.add(
                            tag,
                            "정상 (피크=" + windowPeak + ") · 소유자=KWS · 세대=" + (myLease?.generation ?: -1L) +
                                " · " + mic.snapshot() + " · 입력장치=" + routedDeviceLabel(ar)
                        )
                        if (now2 - decodesLogged >= GATE_REPORT_INTERVAL_MS) {
                            decodesLogged = now2
                            plugged = isPlugged()
                            LogBus.add("KWS", gate.report(eco) + " · " + (if (plugged) "전원 연결" else "배터리"))
                        }
                        windowPeak = 0
                        nextMicCheckAt = now2 + MIC_HEALTH_INTERVAL_MS
                    }

                    // v3.6.31: 보관 오디오를 끝까지 재생했으면 소화에 걸린 시간과 초과 폐기량을 1줄 남긴다
                    if (replayFinishPending) {
                        replayFinishPending = false
                        val replayTookMs = Math.max(0L, SystemClock.elapsedRealtime() - replayStartedAt)
                        LogBus.add(
                            "KWS",
                            "보관 오디오 이어 듣기 완료 — " + replayFrames + "프레임 · 재생 " + replayTookMs + "ms" +
                                (if (reloadBacklogDropped > 0) " · 초과 폐기 " + reloadBacklogDropped + "프레임" else "") +
                                " · 재생 중 밀린 실시간 입력 약 " + replayTookMs + "ms"
                        )
                        replayFrames = 0
                        replayStartedAt = 0L
                    }
                }
            } catch (err: Throwable) {
                if (running && session == mySession) {
                    reported = true
                    onError(err.message ?: err.javaClass.simpleName)
                }
            } finally {
                // v3.6.30: 비동기 재로드가 진행 중이면 포기 표시 — 맡겨져 있던 모델이 있으면 여기서 해제한다
                //  (로더가 아직 만들 중이면 offer 가 false 를 돌려줘 로더가 스스로 해제한다)
                try {
                    val pend = reload
                    val made = pend?.refuse()
                    if (made != null) made.release()
                } catch (t: Throwable) {
                    // 무시
                }
                try {
                    stream?.release()
                } catch (t: Throwable) {
                    // 무시
                }
                // v3.6.11: 공유 필드 record 가 아니라 이 세대만의 myAr 만 stop/release + 소유권 해제
                // (예전에는 늦게 끝난 이전 세대 finally 가 새 세대의 AudioRecord 를 대신 release 했다)
                releaseOwned("호출어 대기 종료")
                unregisterPowerReceiver()
                if (thread === Thread.currentThread()) thread = null
                // v3.6.12 (P1-4): 이 스레드가 마지막 작업 스레드일 때만 네이티브 모델을 해제한다
                // (메인 스레드가 join 타임아웃 뒤 살아 있는 스레드의 모델을 먼저 풀어버리지 않는다)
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
                    LogBus.add("KWS", "작업 스레드 종료 — 보류해 둔 네이티브 모델 해제 완료")
                }
                if (running && session == mySession && !reported) {
                    onError("호출어 스레드가 예기치 않게 멈췄어요")
                }
            }
        }
        worker.name = "jini-kws-sherpa"
        thread = worker
        modelGate.workerStarted(worker)
        worker.start()
    }

    @Volatile
    var lastCommandAmbient: Double = -1.0
        private set

    /** v3.6.1-capture-fix: 직전 캡처 꼬리(마지막 1.2초) 무음에서 잰 배경 RMS — 다음 문장 배경 갱신용 (-1 = 측정 불가) */
    @Volatile
    private var lastCaptureTail: Double = -1.0

    /** v3.6.1-capture-fix: 직전 캡처에서 소리(발화)가 있던 시간(ms) — 잘린 1글자 파편 판정용 */
    @Volatile
    var lastCaptureActiveMs: Int = 0
        private set

    override fun stop() {
        running = false
        session++
        captureLock.lock()
        try {
            captureCommand = REQUEST_STOP
            captureWaiting = false
            captureCond.signalAll()
        } finally {
            captureLock.unlock()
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
            // v3.6.11: 메인 스레드를 오래 막지 않는다 — 이전 세대의 release 완료는 새 세대가 소유권 게이트에서 기다린다
            try {
                t.join(150)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // v3.6.12 (P1-4): 스레드가 실제로 끝났을 때만 thread 를 비운다 — 살아 있으면 release()/모델 해제가 그 스레드를 추적한다
        if (t == null || !t.isAlive) thread = null
        unregisterPowerReceiver()
        LiveTranscriptBus.clear()
    }

    /** v3.6.11: API 29+ AudioRecordingConfiguration.isClientSilenced() — 시스템이 명시적으로 이 앱의 마이크를 무음 처리했는가 */
    private fun isClientSilenced(ar: AudioRecord): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val cfg = ar.activeRecordingConfiguration
            cfg != null && cfg.isClientSilenced
        } catch (t: Throwable) {
            false
        }
    }

    /** v3.6.11: 진단용 입력 장치 (id·type) */
    private fun routedDeviceLabel(ar: AudioRecord): String {
        return try {
            val d = ar.routedDevice
            if (d == null) "없음" else "type=" + d.type + "·id=" + d.id
        } catch (t: Throwable) {
            "확인불가"
        }
    }

    /** 서비스 종료 시 모델까지 해제 */
    override fun release() {
        stop()
        // v3.6.32: 호출어 로더는 프로세스 공유 실행기(companion · 1스레드 jini-kws-loader)다 — 여기서 shutdown 하지 않는다.
        //  shutdown 하면 새 엔진 객체가 새 실행기를 만들어 옛 실행기의 진행 중 생성과 동시에 만들 수 있다.
        //  대신 세대만 올린다: 대기 중인 요청은 시작 전에 세대 불일치로 건너뛰고, 진행 중인 생성은 끝난 뒤 스스로 해제한다(기다리지 않음 · 메인 차단 금지).
        try {
            kwsLoadGeneration.incrementAndGet()
        } catch (t: Throwable) {
            // 무시
        }
        // v3.6.12 (P1-4): 작업 스레드가 모두 끝난 뒤에만 네이티브 모델(KeywordSpotter/OnlineRecognizer)을 해제한다.
        // v3.6.11 은 join(1500ms) 뒤에도 살아 있는 스레드를 모른 채 해제했고, stop() 이 thread=null 로 비운 뒤에는
        // 그 스레드를 기다릴 수조차 없었다. 이제 살아 있는 스레드가 있으면 보류하고 마지막 스레드가 종료할 때 해제한다 (메인 차단 없음).
        if (modelGate.requestModelRelease()) {
            freeModels()
        } else {
            LogBus.add(
                "KWS",
                "네이티브 모델 해제 보류 — 작업 스레드가 아직 끝나지 않아 마지막 스레드가 종료할 때 해제 · " + modelGate.liveWorkerCount() + "개"
            )
        }
    }

    /** v3.6.12: 네이티브 모델(키워드 스포터·1.14 인식기) 실제 해제 — 작업 스레드가 없을 때만 호출된다 */
    private fun freeModels() {
        synchronized(this) {
            try {
                spotter?.release()
            } catch (t: Throwable) {
                // 무시
            }
            spotter = null
            spotterKey = ""
            try {
                asr?.release()
            } catch (t: Throwable) {
                // 무시
            }
            asr = null
        }
    }

    override fun isActive(): Boolean = running && thread != null
}

/**
 * v3.6.30-wake-smooth: 비동기 호출어 모델 재로드 결과를 작업 스레드에 건네는 홀더.
 *  - 로더 스레드는 [offer] 로만 결과를 맡기고, 작업 스레드는 [take] 로만 가져간다(서로 잠금으로 보호).
 *  - 엔진이 먼저 끝나면 작업 스레드가 [refuse] 를 부르고, 그 뒤에 로더가 만든 모델은 offer 가 false 를 돌려줘
 *    로더가 직접 해제한다 — 취소와 맡기기 사이의 경쟁에서도 모델이 새지 않는다.
 *  - v3.6.31: 요청 세대(generation)를 함께 들고 있어, 세대가 바뀐 뒤에 끝난 옛 요청은 시작 전에 건너뛰고
 *    늦게 완성된 모델은 채택하지 않고 그 자리에서 해제한다.
 */
private class SpotterReload(
    /** v3.6.31: 이 재로드 요청의 세대 — 완료 시점에 최신 세대와 다르면 채택하지 않고 즉시 해제한다 */
    val generation: Long
) {
    private val lock = Any()
    @Volatile var done = false
    @Volatile var error: Throwable? = null
    @Volatile var tookMs = 0L
    /** v3.6.31: 세대 불일치·종료로 생성을 건너뛰었는가 */
    @Volatile var skipped = false
    private var spotter: KeywordSpotter? = null
    private var refused = false

    /** v3.6.31: 작업 스레드가 이미 포기했는가 — 로더가 시작 전에 보면 만들지 않는다 */
    fun isRefused(): Boolean = synchronized(lock) { refused }

    /** 로더가 만든 모델을 맡긴다. 이미 취소됐으면 false(로더가 직접 해제). */
    fun offer(sp: KeywordSpotter): Boolean = synchronized(lock) {
        if (refused) return false
        spotter = sp
        return true
    }

    /** 작업 스레드가 맡겨진 모델을 가져간다(없으면 null). */
    fun take(): KeywordSpotter? = synchronized(lock) {
        val s = spotter
        spotter = null
        return s
    }

    /** 작업 스레드가 재로드를 포기(엔진 종료) — 맡겨져 있던 모델을 돌려준다(로더가 아직 만들 중이면 로더가 해제). */
    fun refuse(): KeywordSpotter? = synchronized(lock) {
        refused = true
        val s = spotter
        spotter = null
        return s
    }
}
