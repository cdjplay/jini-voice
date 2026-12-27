package com.jini.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Vosk 오프라인 한국어 인식으로 호출어를 기다리는 엔진.
 * - AudioRecord(16kHz·모노·PCM16) → Recognizer.acceptWaveForm
 * - partial / text 결과를 콜백(onText)으로 올려보낸다 (Vosk 스레드에서 호출됨)
 * - 모델은 서비스가 끝날 때까지 한 번만 메모리에 올린다 (release() 호출 시 해제)
 * - v1.1 진단: Vosk 가 들은 말을 [Vosk] 로그로 남기고(설정으로 끌 수 있음),
 *   마이크 입력 피크를 첫 2초 뒤 1회 + 이후 15초마다 점검해 상태가 바뀔 때만 [마이크] 로그로 남긴다.
 * - v1.2 호출어 전용 모드(Grammar, 기본 ON):
 *   검색 범위를 호출어 구문 + 공백 변형 + "[unk]" 로 제한한다. 모델 사전에 없는 호출어는
 *   VoskGrammar 가 걸러서(또는 비슷한 사전 단어로 대체) Grammar 를 만들고, 만들 수 없거나
 *   생성이 실패하면 [호출어] "Grammar 모드 실패 → 일반 모드로 전환: ..." 로그를 남기고 일반 모드로 폴백한다.
 *   이 모델은 [unk] 거부가 동작하지 않아(사전에 [unk] 없음) 다른 말도 호출어 단어로 바뀌므로,
 *   Grammar 모드에서는 확정(final) 결과만, 호출어 구문과 맞고 + 신뢰 점수가 기준 이상일 때만 감지한다.
 */
class VoskWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean, score: Int) -> Unit,
    private val onError: (message: String) -> Unit
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val HEARD_LOG_MIN_INTERVAL_MS = 600L // partial 로그 최소 간격
        private const val MIC_HEALTH_FIRST_DELAY_MS = 2000L // 녹음 시작 후 첫 점검
        private const val MIC_HEALTH_INTERVAL_MS = 15000L // 이후 점검 간격

        // ── v1.5: 소리 입력 0 자동 재연결 ──
        // 피크가 0 인 상태가 연속으로 지속되면 AudioRecord 를 stop/release 후 다시 연다.
        // 재연결까지 기다리는 무음 지속 시간(백오프): 6초 → 10초 → 15초(이후 동일), 무음 구간당 최대 5회.
        private const val ZERO_MIC_WAIT_FIRST_MS = 6000L   // 첫 감지: 연속 6초(첫 건강 점검 2초 + 추가 4초)
        private const val ZERO_MIC_WAIT_SECOND_MS = 10000L // 두 번째: 10초
        private const val ZERO_MIC_WAIT_MAX_MS = 15000L    // 세 번째부터: 15초
        private const val ZERO_MIC_MAX_ATTEMPTS = 5        // 한 번의 무음 구간당 최대 재연결 횟수
        private const val MIC_REOPEN_PAUSE_MS = 300L       // release 후 다시 열기 전 잠깐 쉬는 시간

        /**
         * v1.4: 민감도(0.55 기본) → 기준 점수 연동. Vosk alternatives[0].confidence(0~100) 와 비교한다.
         * 기준 = 75 + ((0.55 - 민감도) * 60) → 0.55→75, 0.40→84, 0.70→66, 0.75→63 (v1.5 기본값)
         * (민감도를 올리면 기준이 낮아져 잘 잡고, 내리면 기준이 높아져 TV 잡음을 철저히 막는다)
         */
        fun grammarMinScore(sensitivity: Float): Int =
            (75f + ((0.55f - sensitivity.coerceIn(0.1f, 0.9f)) * 60f)).roundToInt().coerceIn(45, 95)

        /** v1.4: 발화 구간 최대 피크(음량) 최소 기준 — 이보다 작으면 무음/초저소음으로 거부 */
        const val GRAMMAR_MIN_PEAK = 800

        private fun scoreText(score: Double): String =
            if (score.isNaN()) "?" else String.format(Locale.US, "%.0f", score)
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var session = 0

    @Volatile
    private var record: AudioRecord? = null

    /** 지금 돌고 있는 인식기가 Grammar(호출어 전용) 모드인지 — 감지된 텍스트를 VoiceService 가 어떻게 다룰지 결정 */
    @Volatile
    private var grammarActive = false

    fun isGrammarActive(): Boolean = grammarActive

    @Synchronized
    private fun ensureModel(): Model {
        val existing = model
        if (existing != null) return existing
        if (!ModelManager.isReady(context)) throw IllegalStateException("한국어 모델이 아직 없어요")
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val loaded = Model(ModelManager.modelDir(context).absolutePath)
        model = loaded
        return loaded
    }

    /** 설정에 따른 AudioRecord 입력 소스 (기본 MIC, 설정에서 VOICE_RECOGNITION 으로 변경 가능) */
    private fun audioSource(): Int =
        if (Settings.micSource(context) == Settings.MIC_SOURCE_VOICE) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }

    private fun audioSourceLabel(): String = Settings.micSourceLabel(Settings.micSource(context))

    fun start() {
        stop()
        running = true
        grammarActive = false
        val mySession = ++session
        val worker = Thread {
            var reported = false
            try {
                val m = ensureModel()

                // ── v1.2: 호출어 전용 모드(Grammar) 인식기 준비 (실패 시 안전 폴백) ──
                // v1.4: 기준 점수를 민감도 슬라이더와 연동 (0.55→75, 0.40→84, 0.70→66)
                val sensitivity = Settings.sensitivity(context)
                val minScore = grammarMinScore(sensitivity)
                var grammarRec: Recognizer? = null
                var planHolder: VoskGrammar.Plan? = null
                if (Settings.grammarOnly(context)) {
                    val plan = VoskGrammar.planFor(ModelManager.modelDir(context), Settings.wakeWords(context))
                    if (!plan.vocabAvailable) {
                        LogBus.add("호출어", "Grammar 모드 실패 → 일반 모드로 전환: " + (plan.reason ?: "모델 사전을 읽지 못했어요"))
                    } else if (plan.grammar.isEmpty()) {
                        LogBus.add("호출어", "Grammar 모드 실패 → 일반 모드로 전환: " + (plan.reason ?: "호출어가 모델 사전에 없어요"))
                    } else {
                        try {
                            val g = Recognizer(m, SAMPLE_RATE.toFloat(), plan.grammarJson)
                            g.setMaxAlternatives(1) // 확정 결과에 confidence(신뢰 점수)를 받기 위해
                            grammarRec = g
                            planHolder = plan
                            LogBus.add(
                                "호출어",
                                "호출어 전용 모드(Grammar) 시작 — " + plan.summary() +
                                    " · 기준 점수 " + minScore +
                                    " (민감도 " + String.format(Locale.US, "%.2f", sensitivity) + " 연동)" +
                                    " · 확정 결과만 감지"
                            )
                            if (plan.acceptEntries.isEmpty()) {
                                LogBus.add(
                                    "호출어",
                                    "2단어 호출어 없음 — 설정에서 '뚱이 대답'·'둥이 대답'·'비서 대답'처럼 " +
                                        "4음절 이상 2단어 호출어를 넣어 주세요 (1단어 단독은 오탐 방지를 위해 깨우지 않아요)"
                                )
                            }
                        } catch (t: Throwable) {
                            LogBus.add("호출어", "Grammar 모드 실패 → 일반 모드로 전환: " + (t.message ?: t.javaClass.simpleName))
                            grammarRec = null
                            planHolder = null
                        }
                    }
                }
                val grammarPlan: VoskGrammar.Plan? = planHolder
                val usedGrammar = grammarRec != null && grammarPlan != null
                val rec: Recognizer = grammarRec ?: run {
                    LogBus.add("호출어", "일반 모드(오픈 어휘) 인식기 시작")
                    Recognizer(m, SAMPLE_RATE.toFloat())
                }
                grammarActive = usedGrammar
                recognizer = rec

                val source = audioSource()
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = Math.max(minBuf, FRAME_SAMPLES * 2 * 4)

                // v1.5: AudioRecord 열기를 함수로 빼서 자동 재연결에서도 같은 설정으로 다시 열 수 있게 함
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
                ar.startRecording()
                val frame = ShortArray(FRAME_SAMPLES)
                var lastPartial = ""

                // ── [들은 말] 로그 상태 (일반 모드) ──
                var lastLoggedText = ""
                var lastLoggedAt = 0L

                // ── [전용] 로그 상태 (Grammar 모드) ──
                var lastGrammarLogged = ""
                var lastGrammarLoggedAt = 0L
                var lastGrammarSeen = ""
                // v1.4: 1단어 단독 후보 무시 로그 도배 방지 (같은 문구 5초에 1번)
                var lastSingleIgnoreText = ""
                var lastSingleIgnoreAt = 0L
                // v1.4: 현재 발화 구간 최대 피크 (확정 결과 때 소리 크기 문턱 검사에 사용)
                var utterPeak = 0

                // ── [마이크] 볼륨 헬스 상태 ──
                val startedAt = SystemClock.elapsedRealtime()
                var nextMicCheckAt = startedAt + MIC_HEALTH_FIRST_DELAY_MS
                var windowPeak = 0
                var lastMicState = -1 // -1 아직 모름, 0 무음, 1 정상

                // ── v1.5: 소리 입력 0 자동 재연결 상태 ──
                var zeroSinceAt = 0L        // 이번 무음 구간이 시작된 시각 (피크>0 이 들어오면 0 으로 리셋)
                var zeroRetryAttempts = 0   // 이번 무음 구간에서 시도한 재연결 횟수 (정상 소리 들어오면 0 으로 리셋)
                var zeroGaveUp = false      // 이번 무음 구간에서 5회를 다 써서 재연결을 멈춘 상태

                fun logHeard(text: String, isFinal: Boolean) {
                    if (!Settings.voskLog(context)) return
                    val now = SystemClock.elapsedRealtime()
                    if (isFinal) {
                        lastLoggedText = ""
                        lastLoggedAt = now
                        LogBus.add("Vosk", "\"" + text + "\" (확정)")
                        return
                    }
                    if (text == lastLoggedText) return
                    if (now - lastLoggedAt < HEARD_LOG_MIN_INTERVAL_MS) return
                    lastLoggedText = text
                    lastLoggedAt = now
                    LogBus.add("Vosk", "\"" + text + "\"")
                }

                // Grammar 모드 로그: [unk] 는 cleanCandidate 에서 사라지므로 도배되지 않고, 실제 후보만 남긴다
                fun logGrammar(raw: String, isFinal: Boolean) {
                    if (!Settings.voskLog(context)) return
                    val now = SystemClock.elapsedRealtime()
                    if (isFinal) {
                        lastGrammarLogged = ""
                        lastGrammarLoggedAt = now
                        LogBus.add("Vosk", "[전용] \"" + raw + "\" (확정)")
                        return
                    }
                    if (raw == lastGrammarLogged) return
                    if (now - lastGrammarLoggedAt < HEARD_LOG_MIN_INTERVAL_MS) return
                    lastGrammarLogged = raw
                    lastGrammarLoggedAt = now
                    LogBus.add("Vosk", "[전용] \"" + raw + "\"")
                }

                fun handleGrammarPartial(rawPartial: String, plan: VoskGrammar.Plan) {
                    val cand = VoskGrammar.cleanCandidate(rawPartial)
                    if (cand.isEmpty() || cand == lastGrammarSeen) return
                    lastGrammarSeen = cand
                    logGrammar(cand, false)
                    // Grammar 모드에서는 partial 로 감지하지 않는다 (이 모델은 다른 말도 호출어 단어로 바뀌어
                    // partial 오탐이 잦음 — 확정 결과 + 신뢰 점수로만 감지)
                }

                fun handleGrammarFinal(resultJson: String, plan: VoskGrammar.Plan, minScore: Int, peak: Int) {
                    lastGrammarSeen = ""
                    val obj = JSONObject(resultJson)
                    var text = ""
                    var score = Double.NaN
                    val alts = obj.optJSONArray("alternatives")
                    if (alts != null && alts.length() > 0) {
                        val a = alts.optJSONObject(0)
                        if (a != null) {
                            text = a.optString("text", "")
                            if (a.has("confidence")) score = a.optDouble("confidence", Double.NaN)
                        }
                    }
                    if (text.isBlank()) text = obj.optString("text", "")
                    val cand = VoskGrammar.cleanCandidate(text)
                    if (cand.isEmpty()) return
                    logGrammar(cand, true)
                    if (!running || session != mySession) return
                    val okEntry = VoskGrammar.isAcceptable(plan, cand)
                    val st = scoreText(score)
                    if (okEntry && peak < GRAMMAR_MIN_PEAK) {
                        // v1.4: 무음·초저소음에서 잡힌 것 → 거부
                        LogBus.add(
                            "호출어",
                            "[전용] 후보 무시 \"" + cand + "\" — 소리 너무 작음(피크=" + peak + ")"
                        )
                        return
                    }
                    val scoreOk = score.isNaN() || score >= minScore
                    if (okEntry && scoreOk) {
                        onText(cand, true, if (score.isNaN()) -1 else score.roundToInt())
                    } else if (okEntry) {
                        // 호출어 모양이지만 신뢰 점수가 낮음 (TV·먼 소리) → 무시
                        LogBus.add(
                            "호출어",
                            "[전용] 후보 무시 \"" + cand + "\" — 점수 " + st +
                                " < 기준 " + minScore
                        )
                    } else if (plan.excludedSingles.any { WakeMatcher.normalize(it) == WakeMatcher.normalize(cand) }) {
                        // v1.4: 1단어 단독은 깨우지 않는다 — 왜 무시됐는지 가끔만 남긴다
                        val now = SystemClock.elapsedRealtime()
                        if (cand != lastSingleIgnoreText || now - lastSingleIgnoreAt >= 5000L) {
                            lastSingleIgnoreText = cand
                            lastSingleIgnoreAt = now
                            LogBus.add(
                                "호출어",
                                "[전용] 후보 무시 \"" + cand + "\" — 1단어 단독(2단어 구문만 인정) · 점수 " + st +
                                    " / 기준 " + minScore
                            )
                        }
                    }
                }

                while (running && session == mySession) {
                    val n = ar.read(frame, 0, frame.size)
                    if (n < 0) {
                        reported = true
                        onError("마이크 읽기 오류 (" + n + ")")
                        break
                    }
                    if (n == 0) continue

                    // 이번 프레임의 피크(절댓값 최대) 누적
                    var framePeak = 0
                    for (i in 0 until n) {
                        val v = frame[i].toInt()
                        val a = if (v < 0) -v else v
                        if (a > framePeak) framePeak = a
                    }
                    if (framePeak > windowPeak) windowPeak = framePeak

                    if (framePeak > utterPeak) utterPeak = framePeak

                    val accepted = rec.acceptWaveForm(frame, n)
                    if (accepted) {
                        lastPartial = ""
                        if (usedGrammar && grammarPlan != null) {
                            handleGrammarFinal(rec.getResult(), grammarPlan, minScore, utterPeak)
                        } else {
                            val text = JSONObject(rec.getResult()).optString("text", "")
                            if (text.isNotBlank() && running && session == mySession) {
                                logHeard(text, true)
                                onText(text, true, -1)
                            }
                        }
                        utterPeak = 0 // v1.4: 다음 발화 구간은 새로 잰다
                    } else {
                        if (usedGrammar && grammarPlan != null) {
                            val partial = JSONObject(rec.getPartialResult()).optString("partial", "")
                            if (partial.isNotBlank() && running && session == mySession) {
                                handleGrammarPartial(partial, grammarPlan)
                            }
                        } else {
                            val partial = JSONObject(rec.getPartialResult()).optString("partial", "")
                            if (partial.isNotBlank() && running && session == mySession) {
                                // 로그는 600ms 간격·같은 문자열 중복 금지로 도배를 막는다
                                logHeard(partial, false)
                                if (partial != lastPartial) {
                                    lastPartial = partial
                                    onText(partial, false, -1)
                                }
                            }
                        }
                    }

                    // ── v1.5: 소리 입력 0 자동 재연결 ──
                    // 정상 피크(>0)가 한 번이라도 들어오면 카운터 리셋, 0 인 상태가 계속되면
                    // 6초 → 10초 → 15초 간격으로 AudioRecord 를 번거롭게 닫고 다시 연다 (최대 5회).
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
                                    // 다시 열었으니 새 프레임부터 새로 잽니다
                                    utterPeak = 0
                                    windowPeak = 0
                                    lastMicState = -1
                                    zeroSinceAt = SystemClock.elapsedRealtime()
                                    nextMicCheckAt = zeroSinceAt + MIC_HEALTH_FIRST_DELAY_MS
                                    LogBus.add("마이크", "입력 다시 시작 — " + audioSourceLabel() + " 16kHz 모노 (자동 재연결 " + zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS + ")")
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
                try {
                    recognizer?.close()
                } catch (t: Throwable) {
                    // 무시
                }
                recognizer = null
                grammarActive = false
                if (running && session == mySession && !reported) {
                    onError("호출어 스레드가 예기치 않게 멈췄어요")
                }
            }
        }
        thread = worker
        worker.start()
    }

    /** 마이크·인식기만 정리하고 모델은 메모리에 남긴다. */
    fun stop() {
        running = false
        session++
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
    }

    /** 서비스 종료 시 모델까지 해제 */
    fun release() {
        stop()
        try {
            model?.close()
        } catch (t: Throwable) {
            // 무시
        }
        model = null
    }

    fun isActive(): Boolean = running && thread != null
}
