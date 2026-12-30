package com.jini.voice

/**
 * v3.5.5-wake114-eco: SherpaKwsWakeEngine 의 1.14 호출부(안내 · LeadIn · QuietCommand/CommandEnd 캡처)와
 * VoiceService 를 잇는 다리. VoiceService 가 구현한다.
 *
 *  - [onWakeAccepted] 는 엔진 스레드에서 불린다 → VoiceService 가 메인 스레드에서 대화 상태를 만들고 동기로 결과를 돌려준다.
 *  - [speakPrompt] 는 "네, 말씀하세요." 안내 TTS — 끝나면 done() 을 부른다 (메인 스레드).
 *  - [onCaptureInfo] 는 캡처 진행 상태(오버레이/상태 표시) — 엔진 스레드에서 자주 불릴 수 있다.
 *  - [onCommandResult] 는 인식된 명령 문장(빈 문자열 가능) — 메인 스레드에서 처리.
 *  - [onCaptureUnavailable] 는 명령 인식 모델(한국어 ASR)을 열지 못했을 때 — 기존 SpeechRecognizer 대화로 넘긴다.
 */
interface WakeCaptureHost {
    fun onWakeAccepted(keyword: String, ambient: Double): Boolean
    fun speakPrompt(text: String, done: () -> Unit)
    fun onCaptureInfo(info: String, rms: Double, partial: String)
    fun onCommandResult(text: String)
    fun onCaptureUnavailable(keyword: String, ambient: Double)
    /** 안내 TTS 가 제한 시간 안에 끝나지 않았을 때 멈춘다 (메인 스레드) */
    fun cancelPrompt() {}
}
