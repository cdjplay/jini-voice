package com.jini.voice

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL

/**
 * v3.5.5-wake114-eco: 자동 주소 전환 실제 동작 (내부 LAN ↔ 외부 DuckDNS).
 *
 *  - v3.5.8부터 자동 주소 전환은 항상 켜짐(설정 스위치 없음) — 저장된 설정과 관계없이 집 Wi-Fi면 내부, 밖이면 외부 주소.
 *    (Settings.autoUrlEnabled 는 항상 true 를 돌려준다.)
 *  - 켜져 있으면 내부 /health 를 1초 제한으로 확인한다. 확인 시점은 앱 시작 · 서비스 시작 · 네트워크 변경 때만(계속 폴링 X).
 *  - 선택한 주소는 cached 에 둔다. 확인 전에는 외부 주소를 우선 사용한다 (밖에서도 접속 가능하므로 안전).
 *  - 메인 스레드에서는 네트워크 작업 없이 cached 값만 읽는다 ([effectiveBaseUrl]).
 */
object AutoUrl {
    @Volatile
    private var cached: String? = null

    @Volatile
    private var probeState: Int = AutoUrlPolicy.PROBE_UNKNOWN

    @Volatile
    private var refreshing: Boolean = false

    private val lock = Any()

    /** 지금 써야 할 8095 주소 (네트워크 작업 없음 — 어느 스레드에서 불러도 안전) */
    fun effectiveBaseUrl(context: Context): String {
        val settingsBase = Settings.baseUrl(context)
        if (!Settings.autoUrlEnabled(context)) return settingsBase
        val c = cached
        if (c != null) return c
        return AutoUrlPolicy.choose(Settings.internalUrl(context), Settings.externalUrl(context), settingsBase, false)
    }

    fun probeState(): Int = probeState

    /** 설정 화면 상태 문구 */
    fun describe(context: Context): String = AutoUrlPolicy.describe(
        Settings.autoUrlEnabled(context),
        Settings.internalUrl(context),
        Settings.externalUrl(context),
        probeState
    )

    /** v3.5.8-unified-url: 설정 화면 '현재 사용: ...' 줄 */
    fun activeAddressText(context: Context): String = AutoUrlPolicy.activeAddressLine(
        Settings.internalUrl(context),
        Settings.externalUrl(context),
        Settings.baseUrl(context),
        probeState == AutoUrlPolicy.PROBE_INTERNAL_OK
    )

    fun chosenLabel(context: Context): String = AutoUrlPolicy.chosenLabel(
        Settings.internalUrl(context),
        Settings.externalUrl(context),
        Settings.baseUrl(context),
        probeState == AutoUrlPolicy.PROBE_INTERNAL_OK
    )

    fun reset() {
        cached = null
        probeState = AutoUrlPolicy.PROBE_UNKNOWN
    }

    /** 동기 확인 — 반드시 백그라운드 스레드에서 부른다. */
    fun refresh(context: Context, reason: String) {
        val app = context.applicationContext
        if (!Settings.autoUrlEnabled(app)) {
            cached = null
            probeState = AutoUrlPolicy.PROBE_UNKNOWN
            return
        }
        val internal = AutoUrlPolicy.normalize(Settings.internalUrl(app))
        val external = AutoUrlPolicy.normalize(Settings.externalUrl(app))
        if (!AutoUrlPolicy.autoReady(internal, external)) {
            cached = null
            probeState = AutoUrlPolicy.PROBE_UNKNOWN
            LogBus.add("주소", "자동 주소 전환 · " + reason + " · 내부·외부 주소가 비어 있어 기존 8095 주소 사용")
            return
        }
        val internalValid = AutoUrlPolicy.isHttpUrl(internal)
        val ok = internalValid && probe(internal)
        val chosen = AutoUrlPolicy.choose(internal, external, Settings.baseUrl(app), ok)
        val prev = cached
        cached = chosen
        probeState = when {
            ok -> AutoUrlPolicy.PROBE_INTERNAL_OK
            internalValid -> AutoUrlPolicy.PROBE_INTERNAL_FAIL
            else -> AutoUrlPolicy.PROBE_UNKNOWN
        }
        if (prev != chosen) {
            val label = AutoUrlPolicy.chosenLabel(internal, external, Settings.baseUrl(app), ok)
            LogBus.add("주소", "자동 주소 전환 · " + reason + " → " + label + " 사용")
        }
    }

    /** 백그라운드에서 1회 확인 (동시 요청은 하나로 합친다). 설정이 꺼져 있으면 아무 일도 하지 않는다. */
    fun refreshAsync(context: Context, reason: String) {
        val app = context.applicationContext
        if (!Settings.autoUrlEnabled(app)) return
        synchronized(lock) {
            if (refreshing) return
            refreshing = true
        }
        try {
            Thread({
                try {
                    refresh(app, reason)
                } catch (t: Throwable) {
                    // 확인 실패는 무시 — 다음 확인 때 다시
                } finally {
                    synchronized(lock) { refreshing = false }
                }
            }, "jini-auto-url").start()
        } catch (t: Throwable) {
            synchronized(lock) { refreshing = false }
        }
    }

    private fun probe(base: String): Boolean {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(AutoUrlPolicy.healthUrl(base)).openConnection() as HttpURLConnection
            conn.connectTimeout = AutoUrlPolicy.PROBE_TIMEOUT_MS
            conn.readTimeout = AutoUrlPolicy.PROBE_TIMEOUT_MS
            conn.requestMethod = "GET"
            conn.useCaches = false
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            return code in 200..299
        } catch (t: Throwable) {
            return false
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }
}
