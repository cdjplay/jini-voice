package com.jini.voice

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.ArrayDeque

/** v3.6.25-local-notify: 8095 HOTFIX9.5 알림 1건 — id(단조 증가) · event · text(낭독 문구) · ts */
data class LocalNotifyAlert(
    val id: Long,
    val event: String,
    val text: String,
    val ts: Long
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

/** v3.6.25-local-notify: /voice/notify/poll 응답 파싱 결과 */
data class LocalNotifyPollPayload(
    val ok: Boolean,
    val latestId: Long,
    val alerts: List<LocalNotifyAlert>
)

/**
 * v3.6.25-local-notify: 8095 HOTFIX9.5 인메모리 알림 대기열(GET /voice/notify/poll) 폴러.
 *
 *  - Android 의존 0 (java.net.HttpURLConnection + org.json) — JVM 단위시험 가능.
 *  - 첫 폴링은 `?since=` 없이 호출해 서버의 현재 `latest_id` 만 기억한다 (옛 알림 재낭독 방지).
 *  - 이후 7초 간격으로 `?since=<lastId>` 를 호출해 `id > lastId` 인 새 알림만 오름차순으로 onAlert 에 넘긴다.
 *  - 404(HOTFIX9.4 이하 · 미지원) 는 로그 1회만 남기고 60초 백오프, 그 밖의 네트워크/HTTP 오류는 조용히 무시한다.
 *  - 서버 재시작으로 `latest_id < lastId` 가 되면 `lastId = latest_id` 로 자동 재동기화한다.
 *  - start()/stop() 은 백그라운드 데몬 스레드 1개만 쓰고 stop() 에서 즉시 정리한다 (누수 0).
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
    private val sleep: (Long) -> Unit = { ms -> Thread.sleep(ms) }
) {
    companion object {
        const val POLL_PATH = "/voice/notify/poll"
        const val INTERVAL_MS = 7000L
        const val CONNECT_TIMEOUT_MS = 3000
        const val READ_TIMEOUT_MS = 4000
        const val NOT_FOUND_BACKOFF_MS = 60000L
        const val NOT_FOUND_LOG =
            "서버(8095)가 아직 알림 대기열을 지원하지 않아요 (HOTFIX9.5 필요) · 60초 뒤 다시 확인합니다"
        const val RESTART_LOG_PREFIX = "서버 재시작 감지 — 알림 기준 재동기화"

        /** 화면·로그 표시용 낭독 줄 — "[알림] 서버 알림 낭독 · id=… · event=… · text=…" (태그는 LogBus 가 붙인다) */
        fun announceLog(alert: LocalNotifyAlert): String =
            "서버 알림 낭독 · id=" + alert.id + " · event=" + alert.event + " · text=" + alert.text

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

        /** HOTFIX9.5 응답 JSON: {"ok":true,"latest_id":N,"alerts":[{"id":..,"event":..,"text":..,"ts":..}]} */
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
                    alerts.add(
                        LocalNotifyAlert(
                            id = id,
                            event = a.optString("event", ""),
                            text = a.optString("text", ""),
                            ts = a.optLong("ts", 0L)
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
    }

    /** null = 아직 첫 동기화 전(?since 없이 latest_id 만 기억) */
    @Volatile
    private var lastId: Long? = null

    /** 404 를 이미 한 번 로그했는지 — 성공 응답이 오면 다시 로그할 수 있게 되돌린다 */
    private var notFoundLogged = false

    /** 이 시각까지는 요청하지 않는다 (404 백오프) */
    private var backoffUntilMs = 0L

    @Volatile
    private var running = false

    private var thread: Thread? = null
    private val lock = Any()

    /** 지금까지 받은 마지막 알림 id (null = 첫 동기화 전) */
    val lastSyncedId: Long?
        get() = lastId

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
     *  - 정상·조용한 오류: [intervalMs](7000) · 404: [notFoundBackoffMs](60000) · 백오프 중: 남은 시간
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
        val cur: Long = since ?: run {
            // 첫 폴링 — 현재 latest_id 만 기억한다 (서버에 남아 있던 옛 알림은 낭독하지 않는다)
            lastId = payload.latestId
            return intervalMs
        }
        if (payload.latestId < cur) {
            // 서버 재시작으로 id 가 1 부터 다시 시작 — 기준을 맞춰 이후 새 알림을 놓치지 않게 한다
            lastId = payload.latestId
            safeLog(RESTART_LOG_PREFIX + " (id " + cur + " → " + payload.latestId + ")")
            return intervalMs
        }
        val fresh = payload.alerts.filter { it.id > cur }.sortedBy { it.id }
        var cursor = cur
        for (a in fresh) {
            if (a.id <= cursor) continue // 중복 id 무시
            cursor = a.id
            lastId = cursor
            try {
                onAlert(a)
            } catch (t: Throwable) {
                // 낭독 처리 오류가 폴러를 멈추지 않는다
            }
        }
        return intervalMs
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
 * v3.6.25-local-notify: 서버 알림 낭독 대기열 (Android 의존 0).
 *  - 대화·녹음·STT·응답 중에는 보관만 하고, 호출어 대기(idle)일 때만 [takeIfIdle] 로 하나씩 꺼낸다.
 *  - 같은 id 는 두 번 넣지 않는다.
 */
class LocalNotifyQueue {
    private val items = ArrayDeque<LocalNotifyAlert>()
    private val ids = HashSet<Long>()

    val size: Int
        get() = items.size

    fun isEmpty(): Boolean = items.isEmpty()

    /** 대기열 끝에 넣는다 — 이미 있는 id 면 false */
    fun offer(alert: LocalNotifyAlert): Boolean {
        if (!ids.add(alert.id)) return false
        items.addLast(alert)
        return true
    }

    /** idle(호출어 대기)이고 대기열이 비어 있지 않을 때만 가장 오래된 1건을 꺼낸다 — 아니면 null(보관 유지) */
    fun takeIfIdle(idle: Boolean): LocalNotifyAlert? {
        if (!idle || items.isEmpty()) return null
        val a = items.removeFirst()
        ids.remove(a.id)
        return a
    }

    fun peek(): LocalNotifyAlert? = items.peekFirst()

    fun snapshot(): List<LocalNotifyAlert> = items.toList()

    fun clear() {
        items.clear()
        ids.clear()
    }
}
