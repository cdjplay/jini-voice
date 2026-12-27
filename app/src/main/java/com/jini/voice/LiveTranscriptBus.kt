package com.jini.voice

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * v3.1-kws: 실시간 마이크 상태 스냅샷
 *  - liveText: 지금 듣고 있는/인식한 글자 (전용 호출어 모드에서는 "듣는 중…")
 *  - isFinal: 확정된 문장인지
 *  - rms / dbDelta: 마이크 입력 레벨과 배경 대비 dB
 *  - detectedKeyword: 호출어가 감지된 순간의 키워드 (없으면 null)
 */
data class LiveMicSnapshot(
    val liveText: String = "",
    val isFinal: Boolean = false,
    val rms: Float = 0f,
    val dbDelta: Float = 0f,
    val detectedKeyword: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * 마이크 입력 시 실시간 글자 / dB / 호출어 감지 이벤트를
 * 화면 오버레이(LiveMicOverlay)와 메인 화면이 함께 받는 버스.
 *
 * v3.1-kws: 원본 모듈의 kotlinx-coroutines StateFlow 대신, 이 앱(AppState·LogBus)과 같은
 * 리스너 + 메인 Handler 방식으로 바꿔 의존성을 늘리지 않았다. (공개 API 이름은 그대로 유지)
 */
object LiveTranscriptBus {
    @Volatile
    var state: LiveMicSnapshot = LiveMicSnapshot()
        private set

    private val listeners = CopyOnWriteArraySet<(LiveMicSnapshot) -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun addListener(listener: (LiveMicSnapshot) -> Unit) {
        listeners.add(listener)
        main.post { safeCall(listener, state) }
    }

    fun removeListener(listener: (LiveMicSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun hasListeners(): Boolean = listeners.isNotEmpty()

    private fun safeCall(listener: (LiveMicSnapshot) -> Unit, snap: LiveMicSnapshot) {
        try {
            listener(snap)
        } catch (t: Throwable) {
            // 화면 갱신 오류는 무시
        }
    }

    private fun publish(snap: LiveMicSnapshot) {
        state = snap
        if (listeners.isEmpty()) return
        main.post {
            for (l in listeners) safeCall(l, snap)
        }
    }

    fun updatePartial(text: String, rms: Float, dbDelta: Float) {
        publish(
            LiveMicSnapshot(
                liveText = text,
                isFinal = false,
                rms = rms,
                dbDelta = dbDelta,
                detectedKeyword = null
            )
        )
    }

    fun updateFinal(text: String, rms: Float, dbDelta: Float) {
        publish(
            LiveMicSnapshot(
                liveText = text,
                isFinal = true,
                rms = rms,
                dbDelta = dbDelta,
                detectedKeyword = null
            )
        )
    }

    fun onWakeDetected(keyword: String, rms: Float, dbDelta: Float) {
        publish(
            LiveMicSnapshot(
                liveText = keyword,
                isFinal = true,
                rms = rms,
                dbDelta = dbDelta,
                detectedKeyword = keyword
            )
        )
    }

    /** 글자는 그대로 두고 레벨(RMS/dB)만 갱신 — SpeechRecognizer onRmsChanged 같은 소스용 */
    fun updateLevel(rms: Float, dbDelta: Float) {
        val s = state
        publish(s.copy(rms = rms, dbDelta = dbDelta, timestampMs = System.currentTimeMillis()))
    }

    fun clear() {
        publish(LiveMicSnapshot())
    }
}
