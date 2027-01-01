package com.jini.voice

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * v3.6.22-whisper-cooldown: 무료 Groq Whisper(서버 `/voice/stt`) 가 HTTP 429(rate_limited) 로 막혔을 때
 * 다음 호출부터 10분 동안 Whisper 시도(녹음 5~8초 + 업로드 + 429)를 건너뛰고 구글 STT 로 바로 듣는 정책.
 * Android 의존 없음 · JVM 단위시험 가능.
 *
 *  - v3.6.20/v3.6.21: 429 를 받으면 그 대화에서만 `whisperFallbackInTurn = true` → 다음 "지니야" 호출에서
 *    `VoiceService.kt` 가 다시 `whisperFallbackInTurn = false` 로 돌려, 또 Whisper 로 녹음(5~8초)＋업로드 →
 *    또 429 → 그제야 구글 STT("마이크 준비 중…"). 사용자에게는 "문장을 듣고 있어요" 상태로 5~8초 멈춘 것처럼 보였다.
 *  - 이제 429 / rate_limited 를 받은 순간 [untilAfterFailure] 로 쿨다운 종료 시각(벽시계 ms)을 잡아 저장하고,
 *    그 시각 전에는 [usesWhisper] 가 false → 첫 듣기부터 응답음 뒤 구글 STT 로 바로 듣는다
 *    (v3.6.21 의 실제 재생 완료 + 100ms, 응답음 끄기면 0ms).
 *  - 쿨다운은 [COOLDOWN_MS] 10분이 기본이고, 서버가 `Retry-After` 를 주면 그 값을 [MIN_COOLDOWN_MS] 1분 ~
 *    [MAX_COOLDOWN_MS] 30분 안으로 다듬어 쓴다.
 *  - 쿨다운이 끝나면(`nowMs >= untilMs`) 다음 새 대화부터 자동으로 Whisper 를 다시 시도한다.
 *  - 시계가 뒤로 가거나 저장 값이 비정상으로 먼 미래(남은 시간 > 30분)면 무시한다([remainingMs]).
 *  - 429 / rate_limited 일 때만 쿨다운을 건다 — 빈 발화 · 짧은 잡음 거르기 · 일시적 연결 끊김(시간 초과 · 연결 실패)·
 *    no_speech · 404/401 등은 건드리지 않는다 ([isRateLimitFailure]).
 *
 * v3.6.23-stt-timeout-cooldown: 무료 Groq Whisper 가 아니라 **연결 단계**에서 막힐 때(외부 DuckDNS 주소 · 시간 초과/연결 실패)도
 *  같은 대화가 매번 5초를 멈추지 않게 한다.
 *  - 실사용 로그(2027-01-01 13:02:37 재시작 · 외부 주소): `Whisper 실패(시간 초과(12000ms))` 가 13:02:53 · 13:03:30 · 13:03:49
 *    세 번 연속 — 실제로는 connectTimeout 5000ms 에 걸린 것을 12000ms 로 잘못 적고 있었다(WhisperSttClient.timeoutErrorText 수정).
 *  - 429 / rate_limited 10분 쿨다운([COOLDOWN_MS])은 그대로 두고,
 *    **연결 실패·시간 초과**([isNetworkFailure])가 **연속 2회**([NETWORK_FAILURE_THRESHOLD])면 **3분**([NETWORK_COOLDOWN_MS]) 쿨다운을 건다.
 *  - 빈 발화 · no_speech · 404/401/5xx 같은 HTTP 응답 · 레이트 리밋은 세지 않는다.
 *  - 성공하거나(또는 네트워크 실패가 아닌 결과) 설정을 OFF→ON 하면 연속 카운터를 0으로 되돌린다.
 *  - 쿨다운 사유(REASON_RATE_LIMIT / REASON_NETWORK)를 따로 저장해 로그 문구를 구분한다.
 */
object WhisperCooldownPolicy {
    /** 기본 쿨다운 — 10분 */
    const val COOLDOWN_MS = 600_000L
    /** 서버 Retry-After 를 받아도 이보다 짧게는 두지 않는다 — 1분 */
    const val MIN_COOLDOWN_MS = 60_000L
    /** 상한 — 30분. 이보다 오래 남은 종료 시각은 비정상(시계 되돌림 등)으로 보고 무시한다 */
    const val MAX_COOLDOWN_MS = 1_800_000L
    /** SharedPreferences 저장 키 (값: epoch ms 문자열 · 없거나 0이면 쿨다운 아님) */
    const val PREF_KEY = "whisper_cooldown_until_ms"
    /** 저장 값 없음 = 쿨다운 아님 */
    const val DEFAULT_UNTIL_MS = 0L
    /** Retry-After 없음/해석 불가 표시 */
    const val NO_RETRY_AFTER_MS = -1L

    // ── v3.6.23-stt-timeout-cooldown: 시간 초과·연결 실패 2회 연속 → 3분 쿨다운 ──
    /** 시간 초과·연결 실패가 이 횟수만큼 연속이면 쿨다운을 건다 */
    const val NETWORK_FAILURE_THRESHOLD = 2
    /** 시간 초과·연결 실패 연속 시 쿨다운 길이 — 3분 (429 의 10분과 별개) */
    const val NETWORK_COOLDOWN_MS = 180_000L
    /** 연속 시간 초과·연결 실패 횟수 저장 키 (값: 정수 문자열 · 없으면 0) */
    const val NET_PREF_KEY = "whisper_net_fail_streak"
    /** 쿨다운 사유 저장 키 ("rate_limit" · "network" · 없으면 "") */
    const val REASON_PREF_KEY = "whisper_cooldown_reason"
    /** 429 / rate_limited 로 인한 10분 쿨다운 사유 */
    const val REASON_RATE_LIMIT = "rate_limit"
    /** 시간 초과·연결 실패 연속 2회로 인한 3분 쿨다운 사유 */
    const val REASON_NETWORK = "network"

    /** 오류 문구 안의 '429' — 1429 · 4290 처럼 다른 숫자의 일부는 걸리지 않게 앞뒤가 숫자가 아닌 것만 */
    private val HTTP_429 = Regex("(^|[^0-9])429([^0-9]|$)")

    /**
     * Whisper 실패가 429 / rate_limited 인가 — 쿨다운은 이 경우에만 건다.
     *  - HTTP 상태 코드가 429 이거나
     *  - 오류 문구에 `rate_limited` 또는 낱말로서의 `429` 가 있을 때 (`HTTP 429 rate_limited` · `groq_http_429` · 8096 `rate_limited`)
     *  - 그 밖(시간 초과 · 연결 실패 · 404 · 401 · 413 · 500 · no_speech · 빈 텍스트)은 false.
     */
    fun isRateLimitFailure(httpCode: Int, error: String): Boolean {
        if (httpCode == 429) return true
        val e = error.lowercase(Locale.US)
        if (e.contains("rate_limited")) return true
        return HTTP_429.containsMatchIn(e)
    }

    /**
     * v3.6.23-stt-timeout-cooldown: Whisper 실패가 **응답을 받지 못한 연결 실패·시간 초과**인가 — 연속 카운터에 세는 대상.
     *  - httpCode 가 0(HTTP 응답 없음)이고 오류 문구가 "연결 시간 초과(" · "응답 시간 초과(" · "시간 초과("(v3.6.22 이전 문구) · "연결 실패 " 일 때만 true.
     *  - 429/rate_limited · HTTP 404/401/413/5xx · no_speech · 빈 텍스트 · 빈 응답/JSON 아님 · 토큰/주소 없음 · WAV 비어 있음은 false.
     *  - 429 는 10분 쿨다운([isRateLimitFailure])이 따로 맡는다.
     */
    fun isNetworkFailure(httpCode: Int, error: String): Boolean {
        if (httpCode != 0) return false
        val e = error.trim()
        if (e.isEmpty() || isRateLimitFailure(httpCode, e)) return false
        return e.startsWith("연결 시간 초과") || e.startsWith("응답 시간 초과") ||
            e.startsWith("시간 초과") || e.startsWith("연결 실패")
    }

    /**
     * 한 번의 Whisper 결과(uploadWav)를 다음 상태로 바꾼 결과.
     *  - [streak]: 저장할 연속 시간 초과·연결 실패 횟수 (0 = 리셋 · 최대 [NETWORK_FAILURE_THRESHOLD])
     *  - [cooldownUntilMs]: 이번 결과로 새로 걸 쿨다운 종료 시각 (0 = 새 쿨다운 없음)
     *  - [reason]: 새 쿨다운의 사유 ([REASON_RATE_LIMIT] · [REASON_NETWORK] · 없으면 "")
     */
    data class FailureOutcome(val streak: Int, val cooldownUntilMs: Long, val reason: String)

    /** 이번 결과로 새 쿨다운을 거는가 */
    fun startsCooldown(outcome: FailureOutcome): Boolean = outcome.cooldownUntilMs > 0L

    /**
     * v3.6.23-stt-timeout-cooldown: Whisper 결과 하나를 반영한 다음 상태.
     *  - 429 / rate_limited → 연속 카운터 0 · 10분([COOLDOWN_MS], Retry-After 1~30분) 쿨다운 · 사유 REASON_RATE_LIMIT (v3.6.22 그대로)
     *  - 연결 실패·시간 초과 → 연속 카운터 +1 · 2회째([NETWORK_FAILURE_THRESHOLD])에 3분([NETWORK_COOLDOWN_MS]) 쿨다운 · 사유 REASON_NETWORK.
     *    쿨다운을 건 뒤에도 카운터는 2로 남는다 — 성공이나 설정 OFF→ON 전까지는 한 번만 더 실패해도 다시 3분 쿨다운(5초 멈춤을 한 번으로 줄임).
     *  - 그 밖(성공 · no_speech · 빈 텍스트 · HTTP 404/401/413/5xx · 빈 응답/JSON 아님 · 토큰/주소 없음) → 연속 카운터 0 · 새 쿨다운 없음.
     */
    fun afterFailure(
        httpCode: Int,
        error: String,
        retryAfterMs: Long,
        prevNetStreak: Int,
        nowMs: Long
    ): FailureOutcome {
        if (isRateLimitFailure(httpCode, error)) {
            return FailureOutcome(0, untilAfterFailure(nowMs, retryAfterMs), REASON_RATE_LIMIT)
        }
        if (isNetworkFailure(httpCode, error)) {
            val prev = if (prevNetStreak < 0) 0 else prevNetStreak
            val streak = prev + 1
            return if (streak >= NETWORK_FAILURE_THRESHOLD) {
                FailureOutcome(NETWORK_FAILURE_THRESHOLD, nowMs + NETWORK_COOLDOWN_MS, REASON_NETWORK)
            } else {
                FailureOutcome(streak, 0L, "")
            }
        }
        return FailureOutcome(0, 0L, "")
    }

    /**
     * `Retry-After` 헤더 값 → ms. 없거나 해석할 수 없으면 [NO_RETRY_AFTER_MS](-1).
     *  - 초 단위 정수: "120" → 120000 · "0" → 0 · 음수는 잘못된 값으로 -1
     *  - HTTP-date(RFC 1123): "Wed, 21 Oct 2015 07:28:00 GMT" → 그 시각까지 남은 ms (이미 지났으면 0)
     *  - [nowMs] 는 HTTP-date 를 풀 때만 쓴다 (기본 0 · 초 단위 값은 그대로 ms 로 바꾼다).
     */
    fun parseRetryAfterMs(raw: String?, nowMs: Long = 0L): Long {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty()) return NO_RETRY_AFTER_MS
        val secs = t.toLongOrNull()
        if (secs != null) {
            if (secs < 0L) return NO_RETRY_AFTER_MS
            if (secs == 0L) return 0L
            // 아주 큰 값도 넘치지 않게 자른다 (상한 MAX_COOLDOWN_MS 는 뒤에서 다시 적용)
            if (secs > 86_400L * 365L) return MAX_COOLDOWN_MS * 2L
            return secs * 1000L
        }
        return try {
            val at = ZonedDateTime.parse(t, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            Math.max(0L, at - nowMs)
        } catch (e: Exception) {
            NO_RETRY_AFTER_MS
        }
    }

    /**
     * 이번 429 에 걸 쿨다운 길이(ms).
     *  - Retry-After 없음([NO_RETRY_AFTER_MS] 이하) → 기본 [COOLDOWN_MS] 10분
     *  - Retry-After 있음 → [MIN_COOLDOWN_MS] 1분 ~ [MAX_COOLDOWN_MS] 30분 으로 다듬는다.
     */
    fun cooldownMsFor(retryAfterMs: Long): Long {
        if (retryAfterMs < 0L) return COOLDOWN_MS
        return retryAfterMs.coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS)
    }

    /** 429 시각 [nowMs] 에서 쿨다운 종료 시각(벽시계 ms) = now + [cooldownMsFor] */
    fun untilAfterFailure(nowMs: Long, retryAfterMs: Long = NO_RETRY_AFTER_MS): Long =
        nowMs + cooldownMsFor(retryAfterMs)

    /**
     * 지금 시각 [nowMs] 기준 남은 쿨다운(ms).
     *  - 저장 값 없음(<=0) · 만료(until <= now) → 0
     *  - 남은 시간이 [MAX_COOLDOWN_MS] 30분을 넘는 비정상 미래 값(시계 되돌림 등) → 0 (무시)
     */
    fun remainingMs(untilMs: Long, nowMs: Long): Long {
        if (untilMs <= nowMs) return 0L
        val left = untilMs - nowMs
        if (left > MAX_COOLDOWN_MS) return 0L
        return left
    }

    /** 지금 쿨다운 중인가 */
    fun isActive(untilMs: Long, nowMs: Long): Boolean = remainingMs(untilMs, nowMs) > 0L

    /** 남은 분 — 올림, 최소 1분 (0 이하이면 0) */
    fun remainingMinutes(remainingMs: Long): Int {
        if (remainingMs <= 0L) return 0
        return ((remainingMs + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
    }

    /**
     * 이번 듣기가 Whisper 경로인가 — v3.6.4 의 `Settings.whisperStt && !whisperFallbackInTurn` 에
     * v3.6.22 쿨다운 확인을 더한 것. 쿨다운 중이면 false → 첫 듣기부터 구글 STT 로 바로 간다.
     */
    fun usesWhisper(whisperStt: Boolean, fallbackInTurn: Boolean, untilMs: Long, nowMs: Long): Boolean =
        whisperStt && !fallbackInTurn && !isActive(untilMs, nowMs)

    /** 진단 로그 — 쿨다운 때문에 Whisper 를 건너뛰고 구글 STT 로 바로 시작할 때 (한 줄) · [reason] 으로 429/시간 초과 문구를 가른다 */
    fun skipLog(remainingMs: Long, reason: String = REASON_RATE_LIMIT): String =
        (if (reason == REASON_NETWORK) "Whisper 시간 초과·연결 실패 쿨다운 중 (남은 약 " else "Whisper 속도 제한 쿨다운 중 (남은 약 ") +
            remainingMinutes(remainingMs) + "분) → 구글 STT로 바로 시작"

    /** 진단 로그 — 429 또는 시간 초과·연결 실패 2회 연속으로 쿨다운을 시작할 때 (한 줄) */
    fun startLog(cooldownMs: Long, reason: String = REASON_RATE_LIMIT): String =
        if (reason == REASON_NETWORK) {
            "Whisper 시간 초과·연결 실패 " + NETWORK_FAILURE_THRESHOLD + "회 연속 — " + remainingMinutes(cooldownMs) +
                "분 쿨다운 시작 · 다음 호출부터 구글 STT로 바로 듣습니다"
        } else {
            "Whisper 속도 제한(429) — " + remainingMinutes(cooldownMs) + "분 쿨다운 시작 · 다음 호출부터 구글 STT로 바로 듣습니다"
        }

    /** 진단 로그 — 시간 초과·연결 실패가 1회 쌓였을 때(아직 쿨다운 전) 다음을 안내 (한 줄) */
    fun streakLog(streak: Int): String =
        "Whisper 시간 초과·연결 실패 " + streak + "/" + NETWORK_FAILURE_THRESHOLD + "회 연속 — 한 번 더 실패하면 " +
            remainingMinutes(NETWORK_COOLDOWN_MS) + "분 쿨다운"
}
