package com.jini.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
 */
class VoskWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean) -> Unit,
    private val onError: (message: String) -> Unit
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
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
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = Math.max(minBuf, FRAME_SAMPLES * 2 * 4)
                val ar = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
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
                ar.startRecording()
                val frame = ShortArray(FRAME_SAMPLES)
                var lastPartial = ""
                while (running && session == mySession) {
                    val n = ar.read(frame, 0, frame.size)
                    if (n < 0) {
                        reported = true
                        onError("마이크 읽기 오류 (" + n + ")")
                        break
                    }
                    if (n == 0) continue
                    val accepted = rec.acceptWaveForm(frame, n)
                    if (accepted) {
                        lastPartial = ""
                        val text = JSONObject(rec.getResult()).optString("text", "")
                        if (text.isNotBlank() && running && session == mySession) onText(text, true)
                    } else {
                        val partial = JSONObject(rec.getPartialResult()).optString("partial", "")
                        if (partial.isNotBlank() && partial != lastPartial && running && session == mySession) {
                            lastPartial = partial
                            onText(partial, false)
                        }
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
