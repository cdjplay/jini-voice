package com.jini.voice

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * v3.6.25-local-notify → v3.6.26-notify-ack: 8095 알림 1건
 *  - id(단조 증가) · event · text(낭독 문구) · ts · attempt(재전송 회차 · 없으면 1)
 */
data class LocalNotifyAlert(
    val id: Long,
    val event: String,
    val text: String,
    val ts: Long,
    val attempt: Int = 1
)

/** v3.6.25-local-notify: 폴링 1회의 HTTP 응답 (시험에서 가짜 응답을 끼워 넣을 수 있게 분리) */
data class LocalNotifyHttpResponse(
    val code: Int,
    val body: String = "",
    val error: String = ""
)

/** v3.6.25-local-notify: GET {baseUrl}/voice/notify/poll 실행기 — 기본은 HttpURLConnection, 시험은 가짜로 교체 */
fun interface LocalNotifyFetcher {
    fun get(url: String, token: String, connectTimeoutMs: Int, readTimeoutMs: Int): LocalNotifyHttpResponse
}

/** v3.6.26-notify-ack: POST {baseUrl}/voice/notify/ack 응답 */
data class LocalNotifyAckResponse(
    val code: Int,
    val body: String = "",
    val error: String = ""
)

/** v3.6.26-notify-ack: POST {baseUrl}/voice/notify/ack 실행기 — 기본은 HttpURLConnection, 시험은 가짜로 교체 */
fun interface LocalNotifyAckSender {
    fun post(url: String, token: String, json: String, connectTimeoutMs: Int, readTimeoutMs: Int): LocalNotifyAckResponse
}

/** v3.6.25-local-notify / v3.6.26-notify-ack: /voice/notify/poll 응답 파싱 결과 */
data class LocalNotifyPollPayload(
    val ok: Boolean,
    val latestId: Long,
    val alerts: List<LocalNotifyAlert>
)

/**
 * v3.6.26-notify-ack: 8095 알림 대기열(GET /voice/notify/poll) 폴러 + 읽음 확인(POST /voice/notify/ack).
 *
 *  - Android 의존 0 (java.net.HttpURLConnection + org.json) — JVM 단위시험 가능.
 *  - 첫 폴링은 `?since=` 없이 호출해 서버의 현재 `latest_id` 만 기억한다 (옛 알림 재낭독 방지).
 *  - 이후 7초 간격으로 `?since=<lastSeenId>` 를 호출한다.
 *  - `since`(lastSeenId)는 **played 완료된 연속 id** 에서만 전진한다 (구서버 404 백오프 중에는 v3.6.25 처럼 전달 즉시 전진).
 *    → 서버가 재전송(retry_wait · attempt 상승)으로 같은 id 를 다시 내려보내도 앱이 놓치지 않는다.
 *  - 중복 낭독 방지:
 *      · played 로 기록된 id(ackedPlayedIds)는 다시 읽지 않는다 (재전송으로 내려오면 played ACK 만 다시 보냄).
 *      · 같은 id · 같은 attempt 는 한 번만 처리한다. attempt 가 올라오면(1→2→3) 아직 played 가 아니면 다시 재생한다.
 *  - ACK(JSON) — 같은 Bearer 토큰 · 3초 타임아웃 · 백그라운드 실행(UI 블로킹 없음):
 *      deferred(busy_conversation) · speaking · played · failed(reason)
 *  - 구서버(HOTFIX9.5 · /voice/notify/ack 404): ACK 를 10분간 조용히 생략하고 v3.6.25 처럼 정상 낭독·since 전진.
 *  - 404(폴링 미지원 · HOTFIX9.4 이하)는 로그 1회 + 60초 백오프, 그 밖의 오류는 조용히 무시.
 *  - 서버 재시작(latest_id < lastSeenId) 시 기준·중복기록을 자동 재동기화.
 *  - start()/stop() 은 데몬 스레드만 쓰고 stop() 에서 즉시 정리한다 (누수 0).
 */
class LocalNotifyPoller(
    private val baseUrlProvider: () -> String,
    private val tokenProvider: () -> String,
    private val onAlert: (LocalNotifyAlert) -> Unit,
    private val onLog: (String) -> Unit = {},
    private val fetcher: LocalNotifyFetcher = LocalNotifyFetcher { url, token, connectTimeoutMs, readTimeoutMs ->
        httpGet(url, token, connectTimeoutMs, readTimeoutMs)
    },
    private val intervalMs: Long = INTERVAL_MS,
    private val notFoundBackoffMs: Long = NOT_FOUND_BACKOFF_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleep: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val ackSender: LocalNotifyAckSender = LocalNotifyAckSender { url, token, json, connectTimeoutMs, readTimeoutMs ->
        httpPostAck(url, token, json, connectTimeoutMs, readTimeoutMs)
    },
    private val ackBackoffMs: Long = ACK_NOT_FOUND_BACKOFF_MS,
    ackExecutor: Executor? = null
) {
    companion object {
        const val POLL_PATH = "/voice/notify/poll"
        const val ACK_PATH = "/voice/notify/ack"
        const val INTERVAL_MS = 7000L
        const val CONNECT_TIMEOUT_MS = 3000
        const val READ_TIMEOUT_MS = 4000
        const val NOT_FOUND_BACKOFF_MS = 60000L
        const val NOT_FOUND_LOG =
            "서버(8095)가 아직 알림 대기열을 지원하지 않아요 (HOTFIX9.5 필요) · 60초 뒤 다시 확인합니다"
        const val RESTART_LOG_PREFIX = "서버 재시작 감지 — 알림 기준 재동기화"

        // v3.6.26-notify-ack: 읽음 확인 ACK
        const val ACK_CONNECT_TIMEOUT_MS = 3000
        const val ACK_READ_TIMEOUT_MS = 3000
        const val ACK_NOT_FOUND_BACKOFF_MS = 600000L // 10분 — 구서버(HOTFIX9.5 · ACK 404) 하위 호환
        const val ACK_NOT_FOUND_LOG =
            "서버(8095)가 아직 알림 ACK를 지원하지 않아요 (HOTFIX9.6 필요) · 10분간 ACK 없이 낭독만 합니다"
        const val ACK_STATUS_PLAYED = "played"
        const val ACK_STATUS_SPEAKING = "speaking"
        const val ACK_STATUS_DEFERRED = "deferred"
        const val ACK_STATUS_FAILED = "failed"
        const val ACK_REASON_BUSY = "busy_conversation"
        const val ACK_REASON_INTERRUPTED = "interrupted"
        const val ACK_REASON_CANCELLED = "cancelled"
        const val ACK_REASON_NO_SPEAKER = "no_speaker"
        const val ACK_THREAD_NAME = "jini-notify-ack"

        /** 화면·로그 표시용 낭독 줄 — "서버 알림 낭독 · id=… · event=… · (attempt=N ·) text=…" (태그는 LogBus 가 붙인다) */
        fun announceLog(alert: LocalNotifyAlert): String =
            "서버 알림 낭독 · id=" + alert.id + " · event=" + alert.event +
                (if (alert.attempt > 1) " · attempt=" + alert.attempt else "") +
                " · text=" + alert.text

        /** 낭독 중 상태 문구 */
        fun announceStatus(text: String): String = "서버 알림 낭독 중… · " + text

        internal fun normalizeBaseUrl(input: String): String {
            val v = input.trim()
            if (v.isEmpty()) return ""
            return if (v.startsWith("http://") || v.startsWith("https://")) v else "https://" + v
        }

        /** 첫 폴링은 since 없이 · 이후에는 ?since=<lastId> */
        internal fun pollUrl(baseUrl: String, sinceId: Long?): String {
            val base = normalizeBaseUrl(baseUrl).trimEnd('/')
            if (base.isEmpty()) return ""
            return if (sinceId == null) base + POLL_PATH else base + POLL_PATH + "?since=" + sinceId
        }

        /** v3.6.26-notify-ack: POST {base}/voice/notify/ack 주소 */
        internal fun ackUrl(baseUrl: String): String {
            val base = normalizeBaseUrl(baseUrl).trimEnd('/')
            if (base.isEmpty()) return ""
            return base + ACK_PATH
        }

        /**
         * v3.6.26-notify-ack: ACK JSON
         *  - played:    {"id":7,"attempt":1,"status":"played"}
         *  - deferred:  {"id":7,"attempt":1,"status":"deferred","reason":"busy_conversation"}
         *  - speaking:  {"id":7,"attempt":1,"status":"speaking"}
         *  - failed:    {"id":7,"attempt":2,"status":"failed","reason":"tts_timeout"}
         */
        fun ackPayload(id: Long, attempt: Int, status: String, reason: String? = null): String {
            val sb = StringBuilder()
            sb.append("{\"id\":").append(id)
            sb.append(",\"attempt\":").append(if (attempt < 1) 1 else attempt)
            sb.append(",\"status\":").append(JSONObject.quote(status))
            if (!reason.isNullOrEmpty()) sb.append(",\"reason\":").append(JSONObject.quote(reason))
            sb.append("}")
            return sb.toString()
        }

        /**
         * HOTFIX9.5/9.6 응답 JSON:
         *   {"ok":true,"latest_id":N,"alerts":[{"id":..,"event":..,"text":..,"ts":..,"attempt":..}]}
         * attempt 가 없으면 1 (HOTFIX9.5 하위 호환).
         */
        internal fun parsePollBody(body: String): LocalNotifyPollPayload? {
            val t = body.trim()
            if (t.isEmpty()) return null
            val obj = try {
                JSONObject(t)
            } catch (e: Exception) {
                return null
            }
            val latestId = obj.optLong("latest_id", -1L)
            if (latestId < 0L) return null
            val alerts = ArrayList<LocalNotifyAlert>()
            val arr = obj.optJSONArray("alerts")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val a = arr.optJSONObject(i) ?: continue
                    val id = a.optLong("id", -1L)
                    if (id <= 0L) continue
                    val attemptRaw = a.optInt("attempt", 1)
                    alerts.add(
                        LocalNotifyAlert(
                            id = id,
                            event = a.optString("event", ""),
                            text = a.optString("text", ""),
                            ts = a.optLong("ts", 0L),
                            attempt = if (attemptRaw < 1) 1 else attemptRaw
                        )
                    )
                }
            }
            return LocalNotifyPollPayload(obj.optBoolean("ok", false), latestId, alerts)
        }

        /** 실제 HTTP GET — Bearer 토큰 · 연결 3초 · 응답 4초. 어떤 예외도 던지지 않는다. */
        internal fun httpGet(
            url: String,
            token: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): LocalNotifyHttpResponse {
            var conn: HttpURLConnection? = null
            return try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.requestMethod = "GET"
                c.connectTimeout = connectTimeoutMs
                c.readTimeout = readTimeoutMs
                c.instanceFollowRedirects = false
                c.setRequestProperty("Authorization", "Bearer " + token)
                c.setRequestProperty("Accept", "application/json")
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val body = stream?.let { s ->
                    BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()
                LocalNotifyHttpResponse(code, body)
            } catch (t: Throwable) {
                LocalNotifyHttpResponse(0, "", t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    conn?.disconnect()
                } catch (t: Throwable) {
                    // 무시
                }
            }
        }

        /** 실제 HTTP POST /voice/notify/ack — Bearer 토큰 · JSON 본문 · 연결 3초 · 응답 3초. 예외를 던지지 않는다. */
        internal fun httpPostAck(
            url: String,
            token: String,
            json: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int
        ): LocalNotifyAckResponse {
            var conn: HttpURLConnection? = null
            return try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.requestMethod = "POST"
                c.connectTimeout = connectTimeoutMs
                c.readTimeout = readTimeoutMs
                c.instanceFollowRedirects = false
                c.doOutput = true
                c.setRequestProperty("Authorization", "Bearer " + token)
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.setRequestProperty("Accept", "application/json")
                val bytes = json.toByteArray(Charsets.UTF_8)
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val body = stream?.let { s ->
                    BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { r -> r.readText() }
                }.orEmpty()
                LocalNotifyAckResponse(code, body)
            } catch (t: Throwable) {
                LocalNotifyAckResponse(0, "", t.message ?: t.javaClass.simpleName)
            } finally {
                try {
                    conn?.disconnect()
                } catch (t: Throwable) {
                    // 무시
                }
            }
        }
    }

    /** null = 아직 첫 동기화 전(?since 없이 latest_id 만 기억) · 이 값이 poll 의 since 이자 "played 연속 커서" */
    @Volatile
    private var lastId: Long? = null

    /** 404 를 이미 한 번 로그했는지 — 성공 응답이 오면 다시 로그할 수 있게 되돌린다 */
    private var notFoundLogged = false

    /** 이 시각까지는 요청하지 않는다 (폴링 404 백오프) */
    private var backoffUntilMs = 0L

    @Volatile
    private var running = false

    private var thread: Thread? = null
    private val lock = Any()

    /** v3.6.26-notify-ack: played 완료된 id (ackedPlayedIds) — 다시는 읽지 않는다 */
    private val playedIds = LinkedHashSet<Long>()

    /** v3.6.26-notify-ack: id 별 가장 높은(처리한) attempt — 같은 attempt 중복 방지 · 더 높은 attempt 재시도 허용 */
    private val attemptState = HashMap<Long, Int>()

    /** v3.6.26-notify-ack: played 완료된 연속 id 커서 (lastAckedId) — lastSeenId(since) 와 함께 전진 */
    private var lastAckedId: Long = 0L

    /** v3.6.26-notify-ack: 지금까지 서비스로 전달한 가장 큰 id — 구서버(404) 전환 시 since 를 여기까지 맞춘다 */
    private var maxDeliveredId: Long = 0L

    /** v3.6.26-notify-ack: ACK 404 백오프 종료 시각 — 이때까지 ACK 를 조용히 생략(구서버 HOTFIX9.5) */
    private var ackBackoffUntilMs = 0L
    private var ackNotFoundLogged = false

    /** 주입되지 않았으면 ACK 전송 전용 데몬 스레드 1개를 필요할 때 만든다 (UI 블로킹 없음 · stop 에서 정리) */
    private val injectedAckExecutor: Executor? = ackExecutor
    private val ackExecLock = Any()
    private var ownedAckExecutor: ExecutorService? = null

    /** 지금까지 받은 마지막 기준 id (= poll since · null = 첫 동기화 전) */
    val lastSyncedId: Long?
        get() = lastId

    /** v3.6.26-notify-ack: played 완료된 연속 id 커서 */
    val lastAckedIdValue: Long
        get() = synchronized(lock) { lastAckedId }

    /** 서버 확인을 시작한다 (이미 실행 중이면 아무 일도 하지 않는다). */
    fun start() {
        synchronized(lock) {
            if (thread != null) return
            running = true
            val t = Thread({ runLoop() }, "jini-local-notify")
            t.isDaemon = true
            thread = t
            t.start()
        }
    }

    /** 폴러 스레드를 멈춘다 — interrupt 로 잠든 스레드를 깨우고 다음 루프에서 스스로 끝난다 (누수 0). */
    fun stop() {
        val t: Thread?
        synchronized(lock) {
            running = false
            t = thread
            thread = null
        }
        try {
            t?.interrupt()
        } catch (e: Throwable) {
            // 무시
        }
        val ex: ExecutorService? = synchronized(ackExecLock) {
            val cur = ownedAckExecutor
            ownedAckExecutor = null
            cur
        }
        try {
            ex?.shutdown() // 이미 들어간 ACK 는 마저 보내고 스레드 종료
        } catch (e: Throwable) {
            // 무시
        }
    }

    private fun runLoop() {
        while (running) {
            val delayMs = try {
                pollOnce(clock())
            } catch (t: Throwable) {
                // 어떤 오류도 폴러를 죽이지 않는다 — 조용히 다음 간격에 다시
                intervalMs
            }
            if (!running) break
            try {
                sleep(Math.max(0L, delayMs))
            } catch (e: InterruptedException) {
                if (!running) break
            }
        }
    }

    /**
     * 한 번 확인하고 다음 확인까지 기다릴 시간(ms)을 돌려준다 (메인 스레드에서 부르지 말 것 · 시험은 직접 호출).
     *  - 정상·조용한 오류: [intervalMs](7000) · 폴링 404: [notFoundBackoffMs](60000) · 백오프 중: 남은 시간
     */
    fun pollOnce(nowMs: Long = clock()): Long {
        val backoffLeft = backoffUntilMs - nowMs
        if (backoffLeft > 0L) return backoffLeft
        val base = normalizeBaseUrl(baseUrlProvider())
        val token = tokenProvider().trim()
        if (base.isEmpty() || token.isEmpty()) return intervalMs
        val since = lastId
        val url = pollUrl(base, since)
        val resp: LocalNotifyHttpResponse = try {
            fetcher.get(url, token, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS)
        } catch (t: Throwable) {
            LocalNotifyHttpResponse(0, "", t.message ?: t.javaClass.simpleName)
        }
        if (resp.code == 404) {
            // HOTFIX9.4 이하 · 미지원 — 조용히 있다가 60초 뒤 다시 (로그는 1회만)
            if (!notFoundLogged) {
                notFoundLogged = true
                safeLog(NOT_FOUND_LOG)
            }
            backoffUntilMs = nowMs + notFoundBackoffMs
            return notFoundBackoffMs
        }
        if (resp.code !in 200..299) return intervalMs
        backoffUntilMs = 0L
        val payload = parsePollBody(resp.body) ?: return intervalMs
        notFoundLogged = false
        if (!payload.ok) return intervalMs

        val toDeliver = ArrayList<LocalNotifyAlert>()
        val playedRedeliveries = ArrayList<LocalNotifyAlert>()
        val firstSync: Boolean
        synchronized(lock) {
            val cur = lastId
            if (cur == null) {
                // 첫 폴링 — 현재 latest_id 만 기억한다 (서버에 남아 있던 옛 알림은 낭독하지 않는다)
                lastId = payload.latestId
                if (lastAckedId < payload.latestId) lastAckedId = payload.latestId
                if (maxDeliveredId < payload.latestId) maxDeliveredId = payload.latestId
                firstSync = true
            } else {
                firstSync = false
                if (payload.latestId < cur) {
                    // 서버 재시작으로 id 가 1 부터 다시 시작 — 기준·중복기록을 맞춰 이후 새 알림을 놓치지 않게 한다
                    lastId = payload.latestId
                    lastAckedId = payload.latestId
                    maxDeliveredId = payload.latestId
                    playedIds.clear()
                    attemptState.clear()
                    safeLog(RESTART_LOG_PREFIX + " (id " + cur + " → " + payload.latestId + ")")
                } else {
                    val legacy = ackBackoffUntilMs > nowMs
                    val ordered = payload.alerts.sortedWith(compareBy({ it.id }, { it.attempt }))
                    for (a in ordered) {
                        if (a.id <= 0L || a.id > payload.latestId) continue
                        if (playedIds.contains(a.id)) {
                            // 이미 played — 절대 다시 읽지 않는다. 서버가 played ACK 를 못 받아 재전송한 것이면 ACK 만 다시 보낸다
                            playedRedeliveries.add(a)
                            continue
                        }
                        val prev: Int? = attemptState[a.id]
                        if (prev == null) {
                            if (a.id <= cur) continue // 기준 이하의 지나간 항목 (추적 중이 아닌 id)
                            attemptState[a.id] = a.attempt
                            if (maxDeliveredId < a.id) maxDeliveredId = a.id
                            if (legacy) advanceLegacyCursorLocked(a.id) // 구서버: v3.6.25 처럼 전달 즉시 since 전진
                            toDeliver.add(a)
                        } else if (a.attempt > prev) {
                            // 서버 재전송으로 attempt 상승(1→2→3) — 아직 played 가 아니므로 다시 재생 시도
                            attemptState[a.id] = a.attempt
                            if (maxDeliveredId < a.id) maxDeliveredId = a.id
                            if (legacy) advanceLegacyCursorLocked(a.id)
                            toDeliver.add(a)
                        }
                        // 그 밖(같은 id · 같거나 낮은 attempt)은 중복이므로 무시
                    }
                }
            }
        }
        if (firstSync) return intervalMs
        for (a in playedRedeliveries) {
            sendAck(a.id, a.attempt, ACK_STATUS_PLAYED, null)
        }
        for (a in toDeliver) {
            try {
                onAlert(a)
            } catch (t: Throwable) {
                // 낭독 처리 오류가 폴러를 멈추지 않는다
            }
        }
        return intervalMs
    }

    /** 구서버(404) 모드: 전달한 순서대로 since(lastSeenId) 를 전진 (v3.6.25 와 같은 커서) */
    private fun advanceLegacyCursorLocked(id: Long) {
        val cur = lastId ?: 0L
        if (id > cur) lastId = id
        if (lastAckedId < id) lastAckedId = id
    }

    /** v3.6.26-notify-ack: 이미 played 완료된 id 인지 */
    fun isPlayed(id: Long): Boolean = synchronized(lock) { playedIds.contains(id) }

    /** 화면·시험용 스냅샷: played 완료 id 목록 */
    fun playedIdsSnapshot(): List<Long> = synchronized(lock) { playedIds.toList() }

    /** v3.6.26-notify-ack: 지금이 ACK 404 백오프(구서버) 중인지 */
    fun isAckBackoffActive(nowMs: Long = clock()): Boolean = synchronized(lock) { ackBackoffUntilMs > nowMs }

    /** TTS 재생 시작 ACK (선택) — {"id","attempt","status":"speaking"} */
    fun ackSpeaking(alert: LocalNotifyAlert): Boolean =
        sendAckForAlert(alert, ACK_STATUS_SPEAKING, null)

    /** 대화 중 보류 ACK — {"id","attempt","status":"deferred","reason":"busy_conversation"} */
    fun ackDeferred(alert: LocalNotifyAlert, reason: String = ACK_REASON_BUSY): Boolean =
        sendAckForAlert(alert, ACK_STATUS_DEFERRED, reason)

    /** 대기 중인 알림이 이미 played 로 기록되면 ACK 를 보내지 않는다 */
    private fun sendAckForAlert(alert: LocalNotifyAlert, status: String, reason: String?): Boolean {
        val now = clock()
        val ok = synchronized(lock) {
            !playedIds.contains(alert.id) && ackBackoffUntilMs <= now
        }
        if (!ok) return false
        return sendAck(alert.id, alert.attempt, status, reason)
    }

    /**
     * TTS 실제 재생 완료 — {"id","attempt","status":"played"}
     *  · 해당 id 를 완료 집합(ackedPlayedIds)에 기록하고 lastAckedId · lastSeenId(since) 를 연속 구간만큼 전진.
     *  · 이미 played 인 id 의 중복 호출은 아무 일도 하지 않는다 (false).
     *  · 구서버 404 백오프 중에는 HTTP 를 보내지 않는다 (since 는 이미 전달 시점에 전진).
     */
    fun ackPlayed(alert: LocalNotifyAlert): Boolean {
        val now = clock()
        val legacy: Boolean
        val added: Boolean
        synchronized(lock) {
            if (playedIds.contains(alert.id)) return false
            playedIds.add(alert.id)
            attemptState.remove(alert.id)
            // played 완료된 연속 id 까지 커서 전진 (중간에 비어 있는 id 는 건너뛰지 않는다)
            var next = lastAckedId
            while (playedIds.contains(next + 1)) next++
            if (next > lastAckedId) lastAckedId = next
            val cur = lastId
            if (cur == null) {
                lastId = lastAckedId
            } else if (lastAckedId > cur) {
                lastId = lastAckedId
            }
            if (maxDeliveredId < alert.id) maxDeliveredId = alert.id
            legacy = ackBackoffUntilMs > now
            added = true
        }
        if (!added) return false
        if (legacy) return false
        return sendAck(alert.id, alert.attempt, ACK_STATUS_PLAYED, null)
    }

    /**
     * TTS 실패 · 오디오 포커스 실패 · 예외 · 타임아웃 · 중단 — {"id","attempt","status":"failed","reason":"…"}
     *  · 이 attempt 는 처리된 것으로 남겨 같은 attempt 재전송은 무시하고, 서버가 attempt 를 올려 재전송하면 다시 재생한다.
     */
    fun ackFailed(alert: LocalNotifyAlert, reason: String): Boolean {
        val now = clock()
        val send: Boolean
        synchronized(lock) {
            if (playedIds.contains(alert.id)) return false
            val prev: Int? = attemptState[alert.id]
            if (prev != null && alert.attempt < prev) return false // 더 최신 attempt 가 이미 처리 중
            attemptState[alert.id] = if (prev == null || alert.attempt > prev) alert.attempt else prev
            if (maxDeliveredId < alert.id) maxDeliveredId = alert.id
            send = ackBackoffUntilMs <= now
        }
        if (!send) return false
        return sendAck(alert.id, alert.attempt, ACK_STATUS_FAILED, reason)
    }

    /** ACK 를 백그라운드로 보낸다 — 토큰/주소 없음 · 백오프 중이면 보내지 않는다 */
    private fun sendAck(id: Long, attempt: Int, status: String, reason: String?): Boolean {
        val now = clock()
        val allowed = synchronized(lock) { ackBackoffUntilMs <= now }
        if (!allowed) return false
        val base = normalizeBaseUrl(baseUrlProvider())
        val token = tokenProvider().trim()
        if (base.isEmpty() || token.isEmpty()) return false
        val url = ackUrl(base)
        val json = ackPayload(id, attempt, status, reason)
        return try {
            executorForAck().execute {
                val resp = try {
                    ackSender.post(url, token, json, ACK_CONNECT_TIMEOUT_MS, ACK_READ_TIMEOUT_MS)
                } catch (t: Throwable) {
                    LocalNotifyAckResponse(0, "", t.message ?: t.javaClass.simpleName)
                }
                handleAckResult(resp, clock())
            }
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun executorForAck(): Executor {
        val injected = injectedAckExecutor
        if (injected != null) return injected
        synchronized(ackExecLock) {
            val cur = ownedAckExecutor
            if (cur != null && !cur.isShutdown) return cur
            val ex = Executors.newSingleThreadExecutor { r ->
                Thread(r, ACK_THREAD_NAME).apply { isDaemon = true }
            }
            ownedAckExecutor = ex
            return ex
        }
    }

    /**
     * ACK 응답 처리 (ACK 스레드).
     *  - 404: 구서버(HOTFIX9.5) — 10분간 ACK 생략. 지금까지 전달한 알림은 v3.6.25 처럼 처리된 것으로 보고 since 를 전진.
     *  - 2xx: 성공 — 404 로그 상태 초기화.
     *  - 그 밖(타임아웃·네트워크·5xx): 조용히 무시 (서버의 fetched 타임아웃 재전송 · 다음 poll 의 재전송이 회복 경로).
     */
    private fun handleAckResult(resp: LocalNotifyAckResponse, atMs: Long) {
        if (resp.code == 404) {
            val firstLog: Boolean
            synchronized(lock) {
                ackBackoffUntilMs = atMs + ackBackoffMs
                val cur = lastId
                val target = maxOf(cur ?: 0L, maxDeliveredId)
                if (cur == null || target > cur) lastId = target
                if (lastAckedId < target) lastAckedId = target
                firstLog = !ackNotFoundLogged
                ackNotFoundLogged = true
            }
            if (firstLog) safeLog(ACK_NOT_FOUND_LOG)
            return
        }
        if (resp.code in 200..299) {
            synchronized(lock) { ackNotFoundLogged = false }
        }
    }

    private fun safeLog(message: String) {
        try {
            onLog(message)
        } catch (t: Throwable) {
            // 무시
        }
    }
}

/**
 * v3.6.25-local-notify → v3.6.26-notify-ack: 서버 알림 낭독 대기열 (Android 의존 0).
 *  - 대화·녹음·STT·응답 중에는 보관만 하고, 호출어 대기(idle)일 때만 [takeIfIdle] 로 하나씩 꺼낸다.
 *  - 같은 id 는 두 번 넣지 않는다 — 대신 서버 재전송으로 attempt 가 올라온 항목은 최신 attempt 로 갱신한다.
 */
class LocalNotifyQueue {
    private val map = LinkedHashMap<Long, LocalNotifyAlert>()

    val size: Int
        get() = map.size

    fun isEmpty(): Boolean = map.isEmpty()

    /** 대기열 끝에 넣는다 — 이미 있는 id 면 새로 넣지 않고(returns false) attempt 가 올라온 경우에만 최신 attempt 로 바꾼다 */
    fun offer(alert: LocalNotifyAlert): Boolean {
        val cur = map[alert.id]
        if (cur != null) {
            if (alert.attempt > cur.attempt) map[alert.id] = alert
            return false
        }
        map[alert.id] = alert
        return true
    }

    /** idle(호출어 대기)이고 대기열이 비어 있지 않을 때만 가장 오래된 1건을 꺼낸다 — 아니면 null(보관 유지) */
    fun takeIfIdle(idle: Boolean): LocalNotifyAlert? {
        if (!idle || map.isEmpty()) return null
        val it = map.entries.iterator()
        val first = it.next().value
        it.remove()
        return first
    }

    fun peek(): LocalNotifyAlert? = map.values.firstOrNull()

    fun contains(id: Long): Boolean = map.containsKey(id)

    fun snapshot(): List<LocalNotifyAlert> = map.values.toList()

    fun clear() {
        map.clear()
    }
}
