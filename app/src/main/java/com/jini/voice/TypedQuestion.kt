package com.jini.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlin.concurrent.thread

/** Main-thread ownership survives Activity recreation. Never replay a submitted command. */
internal object TypedQuestion {
    private val main = Handler(Looper.getMainLooper())
    var busy = false
        private set

    fun send(context: Context, input: String): String? {
        val q = input.trim()
        if (q.isEmpty()) return "질문이나 명령을 입력해 주세요."
        if (q.length > 1500) return "한 번에 1,500자까지 입력해 주세요."
        if (busy) return "이전 답변을 기다려 주세요."
        val cfg = Settings.get(context)
        if (cfg.baseUrl.isBlank() || cfg.token.isBlank()) return "설정에서 서버 주소와 인증 정보를 확인해 주세요."
        val session = Settings.sessionId(context)
        if (!VoiceService.holdMedia(this)) return "음성 대화나 첨부 처리가 끝난 뒤 전송해 주세요."
        busy = true
        try {
            thread(name = "JiniTyped") {
                val result = try {
                    val reply = JiniClient.ask(cfg.baseUrl, cfg.token, q, session, cfg.detailedDiagnostics)
                    when {
                        reply.error.isNotEmpty() -> reply.errorSpeech.ifBlank { "응답을 확인할 수 없어요." } +
                            "\n기기 명령은 실행 여부를 확인한 뒤 다시 보내세요."
                        reply.text.isBlank() -> "답변이 비어 있어요. 실행 여부를 확인해 주세요."
                        else -> {
                            val shown = runCatching { AnswerGuide.answer(q, reply.text)[0] }.getOrDefault(reply.text)
                            (if (reply.paidAnswer) "GPT 유료 답변\n\n" else "") + shown + reply.evidence
                        }
                    }
                } catch (_: Exception) {
                    "응답을 확인하지 못했어요. 기기 상태를 확인한 뒤 다시 보내세요."
                }
                main.post {
                    AppState.answerQuestion = q
                    AppState.lastReply = result
                    release()
                }
            }
        } catch (_: Exception) {
            release()
            return "전송을 시작할 수 없어요."
        }
        AppState.answerQuestion = q
        AppState.lastReply = "답변을 기다리고 있어요…"
        AppState.notifyScreen()
        return null
    }

    private fun release() {
        busy = false
        VoiceService.releaseMedia(this)
        AppState.notifyScreen()
    }
}
