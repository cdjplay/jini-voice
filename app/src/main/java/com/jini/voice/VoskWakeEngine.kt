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

/**
 * Vosk 오프라인 한국어 인식으로 호출어를 기다리는 엔진.
 * - AudioRecord(16kHz·모노·PCM16) → Recognizer.acceptWaveForm
 * - partial / text 결과를 콜백(onText)으로 올려보낸다 (Vosk 스레드에서 호출됨)
 * - 모델은 서비스가 끝날 때까지 한 번만 메모리에 올린다 (release() 호출 시 해제)
 * - v1.1 진단: Vosk 가 들은 말을 [Vosk] 로그로 남기고(설정으로 끌 수 있음),
 *   마이크 입력 피크를 첫 2초 뒤 1회 + 이후 15초마다 점검해 상태가 바뀔 때만 [마이크] 로그로 남긴다.
 */
class VoskWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean) -> Unit,
    private val onError: (message: String) -> Unit
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val HEARD_LOG_MIN_INTERVAL_MS = 600L // partial 로그 최소 간격
        private const val MIC_HEALTH_FIRST_DELAY_MS = 2000L // 녹음 시작 후 첫 점검
        private const val MIC_HEALTH_INTERVAL_MS = 15000L // 이후 점검 간격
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
        val mySession = ++session
        val worker = Thread {
            var reported = false
            try {
                val m = ensureModel()
                val rec = Recognizer(m, SAMPLE_RATE.toFloat())
                recognizer = rec
                val source = audioSource()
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
                    } catch (t2: Throwable) {
                        // 무시
                    }
                    reported = true
                    running = false
                    onError("마이크를 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                    return@Thread
                }
                record = ar
                LogBus.add("마이크", "입력 시작 — " + audioSourceLabel() + " 16kHz 모노")
                ar.startRecording()
                val frame = ShortArray(FRAME_SAMPLES)
                var lastPartial = ""

                // ── [들은 말] 로그 상태 ──
                var lastLoggedText = ""
                var lastLoggedAt = 0L

                // ── [마이크] 볼륨 헬스 상태 ──
                val startedAt = SystemClock.elapsedRealtime()
                var nextMicCheckAt = startedAt + MIC_HEALTH_FIRST_DELAY_MS
                var windowPeak = 0
                var lastMicState = -1 // -1 아직 모름, 0 무음, 1 정상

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

                    val accepted = rec.acceptWaveForm(frame, n)
                    if (accepted) {
                        lastPartial = ""
                        val text = JSONObject(rec.getResult()).optString("text", "")
                        if (text.isNotBlank() && running && session == mySession) {
                            logHeard(text, true)
                            onText(text, true)
                        }
                    } else {
                        val partial = JSONObject(rec.getPartialResult()).optString("partial", "")
                        if (partial.isNotBlank() && running && session == mySession) {
                            // 로그는 600ms 간격·같은 문자열 중복 금지로 도배를 막는다
                            logHeard(partial, false)
                            if (partial != lastPartial) {
                                lastPartial = partial
                                onText(partial, false)
                            }
                        }
                    }

                    // 마이크 입력 볼륨 헬스: 첫 2초 뒤 1회 + 이후 15초마다, 상태가 바뀔 때만 로그
                    val now = SystemClock.elapsedRealtime()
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
