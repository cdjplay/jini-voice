package com.jini.voice

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** 화면 배지에 쓰는 상태 */
enum class VoicePhase(val badge: String) {
    STOPPED("중지됨"),
    IDLE("대기"),
    WAKEWORD("호출 대기"),
    PREPARING("준비 중"),
    RECOGNIZING("듣는 중"),
    THINKING("답변 중"),
    SPEAKING("답변 중"),
    END_SOUND("대기"),
    PAUSED("일시 중지"),
    ERROR("오류")
}

/** 서비스 ↔ 화면 공유 상태 (메인 스레드로 알림) */
object AppState {
    @Volatile
    var phase: VoicePhase = VoicePhase.STOPPED
        private set

    @Volatile
    var statusText: String = "꺼져 있음"
        private set

    @Volatile
    var lastHeard: String = ""

    @Volatile
    var answerQuestion: String = ""

    @Volatile
    var lastReply: String = ""

    @Volatile
    var serviceRunning: Boolean = false

    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())

    fun update(newPhase: VoicePhase, newStatus: String) {
        phase = newPhase
        statusText = newStatus
        notifyScreen()
    }

    fun notifyScreen() {
        main.post {
            for (l in listeners) {
                try {
                    l()
                } catch (t: Throwable) {
                    // 화면 갱신 오류는 무시
                }
            }
        }
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }
}
