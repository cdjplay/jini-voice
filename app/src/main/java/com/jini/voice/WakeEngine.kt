package com.jini.voice

/**
 * v3.1-kws: 호출어 대기 엔진 공통 인터페이스.
 *  - 전용 호출어 모드: [SherpaKwsWakeEngine] (KeywordSpotter · ko-kws-zipformer-tiny · 약 8.9MB)
 *  - 자유 받아쓰기 모드: [SherpaWakeEngine] (OnlineRecognizer · streaming-zipformer-korean · 약 132MB)
 */
interface WakeEngine {
    fun start()
    fun stop()
    fun release()
    fun isActive(): Boolean
}
