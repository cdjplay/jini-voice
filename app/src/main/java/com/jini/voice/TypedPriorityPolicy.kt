package com.jini.voice

/**
 * v3.6.16-typing-priority: 글자 질문이 진행 중인 음성 대화를 중단하고 우선 처리될 때의 순수 정책.
 *
 *  - 중단 순간 [invalidate] 로 음성 대화 세대(turnGen) · HTTP 응답 회차(requestSeq) · Whisper 녹음 세대(whisperGen)를
 *    모두 올린다. 그래야 늦게 도착한 음성 HTTP 응답 · Whisper 결과 · TTS 완료 콜백 · 지연 듣기가
 *    새 글자 질문의 화면과 낭독을 덮거나 마이크를 다시 열지 못한다.
 *  - 글자 질문도 회차(jobToken)를 두어 새 전송이 이전 회차의 늦은 응답·낭독 완료·안전 타이머를 무효화한다.
 *  - 미디어 점유는 다른 기능(첨부 처리 등)이 쥐고 있으면 빼앗지 않고, 비어 있거나 이미 글자 질문 소유일 때만 이어받는다.
 *
 * Android 의존 없음 — JVM 단위시험에서 그대로 컴파일해 검증한다.
 */
object TypedPriorityPolicy {

    // ── v3.6.18-empty-stop: 빈 입력으로 전송 버튼을 누르면 읽기·대화를 멈추고 호출어 대기로 복귀 ──
    /** 빈 전송 중단 때 LogBus 에 남기는 한 줄 */
    const val EMPTY_SEND_LOG = "빈 전송 → 읽기/대화 중단, 호출어 대기로 복귀"
    /** 서비스가 호출어 대기로 복귀했을 때의 짧은 상태 문구 (배지: 호출 대기) */
    const val EMPTY_STOP_STATUS = "중단하고 호출어 대기 중"
    /** 호출어 대기 서비스가 꺼져 있을 때의 짧은 상태 문구 (배지: 대기) */
    const val EMPTY_STOP_STATUS_NO_SERVICE = "중단했어요 · 호출어 대기 꺼짐"
    /** 다른 기능(첨부 처리 등)이 미디어를 쥐고 있어 호출어 대기 복귀를 잠시 기다릴 때 */
    const val EMPTY_STOP_STATUS_WAIT_MEDIA = "중단했어요 · 다른 작업 뒤 호출어 대기"
    /** 답변을 기다리는 동안 화면에 띄우는 문구 — 빈 전송으로 중단하면 이 대기 문구만 지운다 */
    const val WAITING_REPLY = "답변을 기다리고 있어요…"

    /** 글자 질문 우선 중단 때 올리는 세대 묶음 */
    data class Generations(val turnGen: Int, val requestSeq: Int, val whisperGen: Int)

    fun invalidate(turnGen: Int, requestSeq: Int, whisperGen: Int): Generations =
        Generations(turnGen + 1, requestSeq + 1, whisperGen + 1)

    /** 도착한 음성 HTTP 응답(seq, gen)이 아직 현재 음성 대화 회차의 것인가 */
    fun isVoiceReplyCurrent(
        seq: Int,
        gen: Int,
        requestSeq: Int,
        turnGen: Int,
        running: Boolean,
        paused: Boolean,
        conversation: Boolean
    ): Boolean = seq == requestSeq && gen == turnGen && running && !paused && conversation

    /** 이전 글자 질문 회차(jobToken)의 늦은 응답·낭독 완료가 지금 회차를 건드려도 되는가 */
    fun isTypedJobCurrent(jobToken: Int, currentJobToken: Int): Boolean = jobToken == currentJobToken

    /** 새 글자 질문이 미디어를 이어받을 수 있는가 — 다른 소유자(첨부 처리 등)가 쥐고 있으면 거절 */
    fun canTakeOverMedia(mediaOwner: Any?, requester: Any): Boolean = mediaOwner == null || mediaOwner === requester
}
