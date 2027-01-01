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

    /** v3.6.15-typing-tts: 서비스가 꺼져 있을 때만 쓰는 보조 Speaker (같은 Speaker 클래스 재사용) */
    private var fallbackSpeaker: Speaker? = null
    /** v3.6.16-typing-priority: 질문 회차 — 새 전송이 이전 회차의 늦은 HTTP 응답·낭독 완료·감시 타이머를 모두 무효화한다 */
    private var jobToken = 0
    /** v3.6.16-typing-priority: 이전 회차 낭독 안전 타이머 (새 질문이 중단할 때 바로 해제) */
    private var guardTimer: Runnable? = null

    /** 낭독 안전 상한: TTS 초기화 대기(SPEAK_GUARD_BASE_MS) + Speaker 자체 발화 제한과 같은 계산 */
    private const val SPEAK_GUARD_BASE_MS = 12000L
    private const val SPEAK_TIMEOUT_MAX_MS = 90000L

    fun send(context: Context, input: String): String? {
        val q = input.trim()
        // v3.6.18-empty-stop: 빈 입력으로 전송을 누르면 오류 안내 대신 읽기·대화를 즉시 멈추고 호출어 대기로 돌아간다
        if (q.isEmpty()) {
            stopAllToStandby()
            return null
        }
        if (q.length > 1500) return "한 번에 1,500자까지 입력해 주세요."
        val cfg = Settings.get(context)
        if (cfg.baseUrl.isBlank() || cfg.token.isBlank()) return "설정에서 서버 주소와 인증 정보를 확인해 주세요."
        val session = Settings.sessionId(context)
        // v3.6.16-typing-priority: 진행 중인 음성 대화·낭독·듣기를 즉시 중단하고 글자 질문이 미디어를 우선 확보한다.
        // (첨부 처리 등 다른 기능이 미디어를 쥐고 있으면 기존처럼 보류 안내)
        if (!VoiceService.preemptForTypedQuestion(this)) return "음성 대화나 첨부 처리가 끝난 뒤 전송해 주세요."
        val token = ++jobToken
        guardTimer?.let { main.removeCallbacks(it) }
        guardTimer = null
        stopFallbackSpeech()
        busy = true
        try {
            thread(name = "JiniTyped") {
                // (화면 표시 문구, 낭독 문구)
                val outcome: Pair<String, String> = try {
                    // v3.6.17-url-loc: 설정이 켜져 있고 위치 권한이 있으면 마지막 위치를 함께(없으면 null → 생략)
                    val loc = runCatching { ClientLocation.lastKnownIfAllowed(context) }.getOrNull()
                    val reply = JiniClient.ask(cfg.baseUrl, cfg.token, q, session, cfg.detailedDiagnostics, loc?.first, loc?.second)
                    when {
                        reply.error.isNotEmpty() -> {
                            val spoken = reply.errorSpeech.ifBlank { "응답을 확인할 수 없어요." }
                            (spoken + "\n기기 명령은 실행 여부를 확인한 뒤 다시 보내세요.") to spoken
                        }
                        reply.text.isBlank() -> {
                            val notice = "답변이 비어 있어요. 실행 여부를 확인해 주세요."
                            notice to notice
                        }
                        else -> {
                            val guide = runCatching { AnswerGuide.answer(q, reply.text) }.getOrNull()
                            val shown = guide?.getOrNull(0) ?: reply.text
                            // v3.6.15-typing-tts: 낭독은 음성 답변과 같은 문장([1]) — 유료 접두·근거는 읽지 않는다
                            val voice = guide?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: shown
                            ((if (reply.paidAnswer) "GPT 유료 답변\n\n" else "") + shown + reply.evidence) to voice
                        }
                    }
                } catch (_: Exception) {
                    val notice = "응답을 확인하지 못했어요. 기기 상태를 확인한 뒤 다시 보내세요."
                    notice to notice
                }
                main.post {
                    // v3.6.16-typing-priority: 새 질문이 접수됐으면 이전 회차의 늦은 응답은 버린다
                    if (!TypedPriorityPolicy.isTypedJobCurrent(token, jobToken)) return@post
                    AppState.answerQuestion = q
                    AppState.lastReply = outcome.first
                    if (cfg.typedTts && outcome.second.isNotBlank()) {
                        // 화면에 답변을 먼저 올린 뒤 낭독하고, 낭독이 끝나면 busy·media 를 푼다
                        AppState.notifyScreen()
                        speakAndRelease(context, cfg, outcome.second, token)
                    } else {
                        release()
                    }
                }
            }
        } catch (_: Exception) {
            release()
            return "전송을 시작할 수 없어요."
        }
        AppState.answerQuestion = q
        AppState.lastReply = TypedPriorityPolicy.WAITING_REPLY
        AppState.notifyScreen()
        return null
    }

    /**
     * v3.6.18-empty-stop: 빈 입력 전송 — 진행 중인 글자 낭독(서비스·보조 Speaker) · 대기 중인 HTTP 응답 · 안전 타이머 ·
     * 음성 대화(낭독·듣기·바지인·Whisper·구글 인식·오버레이)를 모두 즉시 중단하고 호출어 대기로 복귀한다.
     *  - jobToken 을 올려 이전 회차의 늦은 HTTP 응답과 낭독 onDone 이 화면·낭독·미디어를 다시 건드리지 못한다.
     *  - 미디어 해제는 VoiceService.stopAllForEmptySend 가 소유자 확인 뒤 정확히 1회 처리한다(다른 소유자는 건드리지 않음).
     */
    private fun stopAllToStandby() {
        jobToken++
        guardTimer?.let { main.removeCallbacks(it) }
        guardTimer = null
        stopFallbackSpeech()
        busy = false
        // 아직 답을 기다리는 중이면 그 대기 문구만 치운다 — 이미 받은 답변은 화면에 그대로 둔다
        if (AppState.lastReply == TypedPriorityPolicy.WAITING_REPLY) {
            AppState.lastReply = ""
            AppState.answerQuestion = ""
        }
        val handled = VoiceService.stopAllForEmptySend(this)
        if (!handled) {
            AppState.update(VoicePhase.IDLE, TypedPriorityPolicy.EMPTY_STOP_STATUS_NO_SERVICE)
        }
        LogBus.add("입력", TypedPriorityPolicy.EMPTY_SEND_LOG)
        AppState.notifyScreen()
    }

    /** v3.6.16-typing-priority: 서비스가 없을 때 쓰던 보조 Speaker 의 이전 낭독도 즉시 멈춘다 */
    private fun stopFallbackSpeech() {
        val sp = fallbackSpeaker ?: return
        try {
            sp.stopSpeaking()
        } catch (_: Throwable) {
            // 무시
        }
    }

    /**
     * v3.6.15-typing-tts: 설정이 켜져 있고 읽을 말이 있을 때만 불린다 — 기존 Speaker 로 낭독한다.
     * holdMedia 점유는 낭독이 끝나거나(TTS onDone) 실패·시간 초과 때까지 유지하고, 그때 busy 와 함께 정확히 1회 푼다.
     * 지금은 VoiceService.holdMedia 가 mediaOwner 를 쥐고 있어 음성 대화·호출어 대기가 시작될 수 없다(겹침 0).
     * v3.6.16-typing-priority: 새 질문이 접수되면 회차(jobToken)가 바뀌어 이전 회차의 onDone·타이머는 아무 일도 하지 않는다.
     */
    private fun speakAndRelease(context: Context, cfg: AppConfig, speech: String, token: Int) {
        var done = false
        val finish: () -> Unit = {
            if (!done && TypedPriorityPolicy.isTypedJobCurrent(token, jobToken)) {
                done = true
                guardTimer?.let { main.removeCallbacks(it) }
                guardTimer = null
                release()
            }
        }
        val timeoutMs = SPEAK_GUARD_BASE_MS + Math.min(SPEAK_TIMEOUT_MAX_MS, 8000L + speech.length * 350L)
        val g = Runnable { finish() }
        guardTimer = g
        main.postDelayed(g, timeoutMs)
        try {
            if (!VoiceService.speakTyped(speech, cfg.ttsRate) { finish() }) {
                val sp = fallbackSpeaker ?: Speaker(context.applicationContext).also { fallbackSpeaker = it }
                sp.speak(speech, cfg.ttsRate) { finish() }
            }
        } catch (_: Throwable) {
            finish()
        }
    }

    private fun release() {
        busy = false
        VoiceService.releaseMedia(this)
        AppState.notifyScreen()
    }
}
