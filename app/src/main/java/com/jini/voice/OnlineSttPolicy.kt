package com.jini.voice

/**
 * v3.6.2-online-stt: 온라인 음성인식(SpeechRecognizer · 구글 한국어 STT) ↔ 오프라인 1.14 모델 라우팅 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  - 호출어("지니야")는 언제나 1.14 전용 호출어 KWS(ko-kws-zipformer-tiny 8.9MB · StandbyGate 절전)가 잡는다.
 *  - 본문·명령 인식은 설정 [Settings.onlineStt] (기본 ON):
 *      · ON  → Android SpeechRecognizer(온라인 구글 한국어 STT). 고유명사("산티탐 무카타")·명령어("사무실 주등 꺼")를 정확히 받는다.
 *      · OFF → 1.14 오프라인 모델(약 126MB) 명령 캡처 (v3.6.1 QuietCommand·CommandEnd 그대로). 모델이 없으면 SpeechRecognizer 로 대체.
 *  - 시작음·안내 TTS 는 마이크를 열기 전에 끝내고 [MIC_GUARD_MS](120ms) 여유 뒤에 SpeechRecognizer.startListening() 을 호출한다
 *    → 시작음·TTS 문장이 온라인 STT 결과에 섞이지 않는다.
 *    (v3.6.21-fast-listen 부터 호출 응답음은 [FastListenPolicy] 가 실제 재생 완료 + 100ms(구글) / 60ms(Whisper) 로 계산한다.
 *     [micOpenDelayMs] · [whisperMicOpenDelayMs] 는 v3.6.20 까지의 고정 지연 기록과 TTS 뒤 여유 계산용으로 남아 있다.)
 *  - 온라인 인식이 네트워크 오류(ERROR_NETWORK · ERROR_NETWORK_TIMEOUT · ERROR_SERVER)로 실패하면
 *    오프라인 모델이 있을 때만 1.14 캡처로 이번 대화를 대신 이어 간다.
 *
 * v3.6.23-stt-timeout-cooldown: Whisper 실패로 같은 턴에서 구글 STT 로 떨어질 때의 준비 상태 문구.
 *  - Whisper가 실패해 구글 SpeechRecognizer 로 넘어가는 동안에는 [GOOGLE_TAKEOVER_STATUS]("구글 인식으로 전환 중…")를
 *    짧게 보여 주고, 구글 인식이 실제로 열리면(onReadyForSpeech) 기존 [GOOGLE_PREPARING_STATUS]("마이크 준비 중…") 로 돌아간다.
 *  - 사용자가 "지금 말을 해야 하나?" 하고 헷갈리지 않게 하기 위한 것이고, 일반 구글 경로(처음부터 구글)는 문구가 그대로다.
 */
object OnlineSttPolicy {
    /** 기본값 — 온라인 음성인식(구글) 사용 */
    const val DEFAULT_ONLINE_STT = true
    /** 시작음·TTS 가 끝난 뒤 마이크를 열기까지 여유 (ms) — VoiceService.ONLINE_MIC_GUARD_MS 와 같다 */
    const val MIC_GUARD_MS = 120
    /**
     * v3.6.4-whisper-fix: Whisper 경로(서버 /voice/stt)에서 시작음·TTS 뒤 여유 (ms) — VoiceService.WHISPER_MIC_GUARD_MS 와 같다.
     * 실사고: 띵띵(210ms) + 120ms 여유로 마이크를 열자 응답음 꼬리가 1프레임 잡혀 "아" 로 받아썼다 → Whisper 는 220ms 여유.
     */
    const val WHISPER_MIC_GUARD_MS = 220
    /** 온라인 SpeechRecognizer 무응답 감시 (ms) — 이 안에 아무 콜백이 없으면 다시 듣는다 */
    const val RECOG_TIMEOUT_MS = 15000

    /** 설정 화면 스위치 이름·설명 (한 줄) */
    const val SWITCH_LABEL = "온라인 음성인식 (권장)"
    const val SWITCH_NOTE = "고유명사·명령어 인식이 더 정확해요 (인터넷 필요)"

    // ── v3.6.23-stt-timeout-cooldown: Whisper 실패 → 구글 STT 전환 상태 문구 ──
    /** 구글 SpeechRecognizer 를 여는 동안 보여 주는 기존 상태 문구 */
    const val GOOGLE_PREPARING_STATUS = "마이크 준비 중…"
    /** Whisper 실패로 같은 턴에서 구글 STT 로 넘어가는 동안 잠시 보여 주는 상태 문구 */
    const val GOOGLE_TAKEOVER_STATUS = "구글 인식으로 전환 중…"

    /**
     * v3.6.23: 구글 SpeechRecognizer 준비 중 상태 문구 —
     * Whisper 실패로 떨어지는 경우([fromWhisperFailure] true)만 "구글 인식으로 전환 중…", 그 외는 기존 "마이크 준비 중…".
     */
    fun googlePreparingStatus(fromWhisperFailure: Boolean): String =
        if (fromWhisperFailure) GOOGLE_TAKEOVER_STATUS else GOOGLE_PREPARING_STATUS

    /** 본문 인식을 온라인 SpeechRecognizer(구글)로 할지 — 설정값 그대로 */
    fun useOnlineStt(onlineStt: Boolean): Boolean = onlineStt

    /** 1.14 오프라인 모델 명령 캡처(QuietCommand·CommandEnd)를 쓸지 — 토글이 OFF 이고 모델이 있을 때만 */
    fun useOffline114Capture(onlineStt: Boolean, offlineModelReady: Boolean): Boolean =
        !onlineStt && offlineModelReady

    /**
     * v3.6.6-chime-2x: 호출 응답음이 끝난 뒤 마이크를 열 때까지 기다릴 시간 (ms) — 응답음 길이 + 120ms 여유 (꺼짐·재생 실패면 120ms).
     * 1번 띵 240+120=360 · 2번 딩동 420+120=540 · 3번 딩동뎅 620+120=740 · 4번 끄기 120
     * v3.6.21-fast-listen: 앱의 호출 응답음 경로는 이 고정 지연 대신 [FastListenPolicy](실제 재생 완료 + 100ms · 끄기 즉시)를 쓴다.
     */
    fun micOpenDelayMs(chimeOption: String, chimePlayed: Boolean): Long {
        val chimeMs = if (chimePlayed) WakeChime.durationMs(chimeOption).toLong() else 0L
        return chimeMs + MIC_GUARD_MS
    }

    /**
     * v3.6.4-whisper-fix · v3.6.6-chime-2x: Whisper 경로에서 호출 응답음이 끝난 뒤 마이크를 열 때까지 (ms) — 응답음 길이 + 220ms 여유
     * (꺼짐·재생 실패면 220ms). 응답음 꼬리가 Whisper 입력에 섮이는 것을 막는다.
     * 1번 띵 240+220=460 · 2번 딩동 420+220=640 · 3번 딩동뎅 620+220=840 · 4번 끄기 220
     * v3.6.21-fast-listen: 앱의 호출 응답음 경로는 이 고정 지연 대신 [FastListenPolicy](실제 재생 완료 + 60ms · 끄기 즉시)를 쓴다.
     */
    fun whisperMicOpenDelayMs(chimeOption: String, chimePlayed: Boolean): Long {
        val chimeMs = if (chimePlayed) WakeChime.durationMs(chimeOption).toLong() else 0L
        return chimeMs + WHISPER_MIC_GUARD_MS
    }

    /**
     * SpeechRecognizer 오류 코드가 '온라인 인식 불가(네트워크·서버)'인가.
     *  1 = ERROR_NETWORK_TIMEOUT · 2 = ERROR_NETWORK · 4 = ERROR_SERVER (android.speech.SpeechRecognizer 상수값)
     */
    fun isOnlineUnavailableError(code: Int): Boolean = code == 1 || code == 2 || code == 4

    /** 네트워크 오류 때 오프라인 1.14 모델로 대신 이어 갈 수 있는가 (KWS 호출어 엔진 + 오프라인 모델 준비) */
    fun canFallbackOffline(onlineUnavailable: Boolean, offlineModelReady: Boolean, kwsWakeEngine: Boolean): Boolean =
        onlineUnavailable && offlineModelReady && kwsWakeEngine
}
