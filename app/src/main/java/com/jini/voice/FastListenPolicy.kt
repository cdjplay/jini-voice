package com.jini.voice

/**
 * v3.6.21-fast-listen: 호출 응답음 직후 첫 질문을 놓치지 않는 '빠른 첫 듣기' 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 * 실사용 보고(2027-01-01): "앱에서 호출하고 호출음 나오고 말하면 안되네 약간 딜레이가 있네? 그 다음질문부턴 바로 되는데?"
 *
 * v3.6.20 까지의 첫 듣기:
 *  - `WakeChimePlayer.play()` 를 부른 시각 + 응답음 길이(240/420/620ms) + 220ms(Whisper) / 120ms(구글) 를
 *    한 번에 `postDelayed` 로 기다린 뒤에야 `startListening()` → 그 뒤에야 Whisper 스레드가 AudioRecord 를
 *    만들고 `startRecording()` 을 했다.
 *  - 게다가 `MediaPlayer` 재생 시작은 비동기(작업 스레드의 WAV 준비 → 메인에서 prepare/start)라 호출 시각과
 *    실제 재생 시각이 어긋났고, AudioRecord 생성·시작 시간까지 더해져 응답음이 끝나고 300ms 안팎 뒤에야
 *    첫 PCM 이 들어왔다. 그 뒤에 바로 말한 첫 질문의 첫 음절이 잘리거나 통째로 놓였다.
 *  - 반면 두 번째 질문부터는 응답음이 없어 바로 들었기 때문에 "그 다음질문부턴 바로" 되었다.
 *
 * v3.6.21 의 첫 듣기:
 *  - 기준을 '호출 시각 + 고정 지연' 이 아니라 **실제 재생 완료 시각**(MediaPlayer OnCompletionListener) 과
 *    **실제 WAV 길이**([WakeChime.durationMs] 와 정확히 같다)로 바꾼다.
 *  - Whisper 경로(기본): 응답음이 우는 동안 Whisper 녹음기(AudioRecord·NoiseSuppressor)를 미리 열어 두고,
 *    재생이 실제로 끝난 뒤 [WHISPER_CHIME_TAIL_GUARD_MS](60ms) 부터 PCM 을 모은다. 그 전에 들어오는 응답음
 *    꼬리 프레임은 VAD·발화 근거·Whisper 입력 어디에도 넣지 않고 버린다(예전 220ms 여유의 목적 그대로).
 *    → 첫 음절이 응답음 끝과 거의 동시에 시작해도 녹음기가 이미 열려 있어 잡힌다.
 *  - 구글 SpeechRecognizer 경로: 실제 재생 완료 + [GOOGLE_CHIME_TAIL_GUARD_MS](100ms) 뒤에 시작한다.
 *  - 응답음 4번 끄기 · 재생 요청 실패: 기다리지 않고 즉시(0ms) 듣는다.
 *  - 재생이 늦게 시작되어도 호출 시각 기준의 어림 타이머로 마이크를 열지 않는다 — 실제 재생 완료를 기다린다.
 *  - 완료 콜백이 오지 않으면 실제 재생 시작 + WAV 길이 + [COMPLETION_FALLBACK_MARGIN_MS](90ms) 를 완료로 본다.
 *  - 재생 요청 뒤 [START_TIMEOUT_MS](1000ms) 안에 재생이 시작되지 않으면 재생을 취소하고 바로 듣는다.
 *
 *  응답음 꼬리 보호는 기존 필터(WhisperHintPolicy.isHintEcho · WhisperSttClient.evaluateSpeech 의 fadingTail ·
 *  WakeWordGuard.isIncompleteFragment 의 1글자 "아")와 함께 이중으로 남아 있다.
 */
object FastListenPolicy {
    /** Whisper 경로: 실제 재생 완료 뒤 버리는 꼬리 여유 (ms) — v3.6.4 의 220ms → 60ms */
    const val WHISPER_CHIME_TAIL_GUARD_MS = 60L

    /** 구글 SpeechRecognizer 경로: 실제 재생 완료 뒤 여유 (ms) — v3.6.2 의 120ms → 100ms */
    const val GOOGLE_CHIME_TAIL_GUARD_MS = 100L

    /** 재생 완료 콜백이 오지 않을 때: 실제 재생 시작 + WAV 길이 + 이 값(ms)을 완료 시각으로 본다 */
    const val COMPLETION_FALLBACK_MARGIN_MS = 90L

    /** 재생 요청 뒤 이 시간(ms) 안에 재생이 시작되지 않으면 재생을 취소하고 바로 듣는다 */
    const val START_TIMEOUT_MS = 1000L

    /** VoiceService 최종 안전 마감에 더하는 여유 (ms) — 모든 콜백이 사라진 경우에만 쓰인다 */
    const val HARD_BACKSTOP_BUFFER_MS = 200L

    /** 경로별 응답음 꼬리 여유 (ms) */
    fun chimeTailGuardMs(whisperPath: Boolean): Long =
        if (whisperPath) WHISPER_CHIME_TAIL_GUARD_MS else GOOGLE_CHIME_TAIL_GUARD_MS

    /**
     * 응답음이 실제로 끝난(완료 콜백) 시각 → 마이크/녹음기가 PCM 을 모으기 시작할 시각.
     *  - Whisper 60ms · 구글 100ms · 응답음이 없으면(끄기·실패) 완료 시각 그대로(0ms).
     */
    fun listenAtFromCompletion(whisperPath: Boolean, completedAtMs: Long): Long =
        completedAtMs + chimeTailGuardMs(whisperPath)

    /**
     * 응답음 재생 결과에 따른 마이크 열기 지연 (ms).
     *  - chimePlayed=false (4번 끄기 · 재생 요청 실패): 0 — 기다리지 않고 즉시 듣는다.
     *  - completedAtMs≥0 (실제 재생 완료 시각을 안다): 완료 + 꼬리 여유 (Whisper 60 · 구글 100).
     *  - completedAtMs<0 (아직 재생 중·완료 전): -1 — 고정 지연을 쓰지 않고 완료 콜백을 기다린다.
     */
    fun listenDelayMs(whisperPath: Boolean, chimePlayed: Boolean, completedAtMs: Long = -1L): Long = when {
        !chimePlayed -> 0L
        completedAtMs >= 0L -> chimeTailGuardMs(whisperPath)
        else -> -1L
    }

    /** 호출 응답음 WAV 의 실제 길이 (ms) — 44.1kHz 16-bit 모노 WAV 샘플 수가 정확히 ms 와 같다 */
    fun wavDurationMs(chimeOption: String): Long =
        WakeChime.durationMs(WakeChime.normalizeOption(chimeOption)).toLong()

    /**
     * 완료 콜백이 오지 않을 때: 실제 재생 시작 시각 + 실제 WAV 길이 + [COMPLETION_FALLBACK_MARGIN_MS] 를 완료 시각으로 본다.
     * (호출 시각이 아니라 MediaPlayer.start() 가 실제로 성공한 시각이 기준 — 재생이 늦게 시작되어도 어긋나지 않는다.)
     */
    fun completionFallbackAt(playbackStartAtMs: Long, chimeOption: String): Long =
        playbackStartAtMs + wavDurationMs(chimeOption) + COMPLETION_FALLBACK_MARGIN_MS

    /** 완료 콜백 대신 실제 재생 시작 시각으로 계산한 PCM 수집 시작 시각 (완료 대체 + 꼬리 여유) */
    fun listenAtFromFallback(whisperPath: Boolean, playbackStartAtMs: Long, chimeOption: String): Long =
        listenAtFromCompletion(whisperPath, completionFallbackAt(playbackStartAtMs, chimeOption))

    /** 재생 시작 감시 마감 — 이 시각까지 재생이 시작되지 않으면 재생을 취소하고 바로 듣는다 */
    fun startTimeoutAt(playCallAtMs: Long): Long = playCallAtMs + START_TIMEOUT_MS

    /**
     * VoiceService 최종 안전 마감 (재생 요청 시각 기준 지연 ms):
     * [START_TIMEOUT_MS] + WAV 길이 + [COMPLETION_FALLBACK_MARGIN_MS] + 꼬리 여유 + [HARD_BACKSTOP_BUFFER_MS].
     * WakeChimePlayer 의 완료·실패·시작 감시가 모두 오지 않는 경우에만 쓰인다.
     */
    fun hardBackstopDelayMs(whisperPath: Boolean, chimeOption: String): Long =
        START_TIMEOUT_MS + wavDurationMs(chimeOption) + COMPLETION_FALLBACK_MARGIN_MS +
            chimeTailGuardMs(whisperPath) + HARD_BACKSTOP_BUFFER_MS
}

/**
 * v3.6.21-fast-listen: Whisper 첫 듣기 게이트 (Android 의존 없음 · JVM 단위시험 가능).
 *  - [openAtElapsed] 전까지 들어오는 PCM 은 응답음 꼬리로 보고 버린다.
 *  - 게이트는 가장 이른 시각으로 한 번 열리면 되돌리지 않는다 (완료 콜백 · 끄기 즉시 · 최종 안전 마감 중 먼저 온 것).
 */
class FastListenGate(openAtElapsed: Long = Long.MAX_VALUE) {
    @Volatile
    var openAtElapsed: Long = openAtElapsed
        private set

    /** 한 번이라도 열렸는가 */
    val isOpen: Boolean
        get() = openAtElapsed != Long.MAX_VALUE

    /** 이 시각(=SystemClock.elapsedRealtime)이면 게이트가 열려 있는가 */
    fun isOpenAt(nowMs: Long): Boolean = isOpen && nowMs >= openAtElapsed

    /** 게이트를 [elapsedMs] 에 연다 — 이미 더 이른 시각으로 열려 있으면 그대로 둔다 */
    fun openAt(elapsedMs: Long) {
        synchronized(this) {
            if (openAtElapsed == Long.MAX_VALUE || elapsedMs < openAtElapsed) openAtElapsed = elapsedMs
        }
    }
}
