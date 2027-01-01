package com.jini.voice

import java.util.Locale

/**
 * v3.5.5-wake114-eco: 자동 주소 전환(내부 LAN ↔ 외부 DuckDNS) 순수 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  - v3.5.8부터 자동 주소 전환은 항상 켜짐(설정 스위치 없음) — 집 Wi-Fi면 내부 주소, 밖이거나 연결이 안 되면 외부 주소.
 *    (v3.5.7까지는 설정 스위치가 있었고 기본값이 켜짐이었다.)
 *  - 켜져 있으면 내부 /health 확인 결과에 따라
 *      성공 → 내부 주소, 실패(또는 내부 주소 없음/잘못됨) → 외부 주소, 외부도 없으면 기존 8095 주소.
 *  - 확인은 앱 시작 · 서비스 시작 · 네트워크 변경 때만 1초 제한으로 1회 (계속 폴링하지 않는다).
 */
object AutoUrlPolicy {
    // ── v3.5.7-simple-gpt: 자동 주소 전환 기본값 고정 ──
    /** 내부 주소 기본값 — 집 Wi-Fi 안 8095 서버 LAN 주소 (비어 있거나 없으면 이 값으로 채운다) */
    const val DEFAULT_INTERNAL_URL = "http://192.168.75.130:8095"
    /** 외부 주소 기본값 — 밖에서 쓰는 DuckDNS HTTPS 주소 (비어 있거나 없으면 이 값으로 채운다) */
    const val DEFAULT_EXTERNAL_URL = "https://myhome8095.duckdns.org"
    /** 자동 주소 전환 — v3.5.8부터 항상 켜짐 (폰 구분 없이 집 Wi-Fi → 내부 주소, 밖 → 외부 주소 자동 선택) */
    const val DEFAULT_AUTO_URL_ENABLED = true

    /** 내부 주소 — 비어 있거나 저장된 값이 없으면 기본 내부 주소로 채운다 */
    fun internalUrlOrDefault(raw: String?): String = raw?.trim().orEmpty().ifEmpty { DEFAULT_INTERNAL_URL }

    /** 외부 주소 — 비어 있거나 저장된 값이 없으면 기본 외부 주소로 채운다 */
    fun externalUrlOrDefault(raw: String?): String = raw?.trim().orEmpty().ifEmpty { DEFAULT_EXTERNAL_URL }

    /** 내부 /health 확인 제한 시간 (ms) */
    const val PROBE_TIMEOUT_MS = 1000

    /** 아직 확인 전 */
    const val PROBE_UNKNOWN = 0
    /** 내부 /health 성공 — 내부 주소 사용 */
    const val PROBE_INTERNAL_OK = 1
    /** 내부 /health 실패 — 외부 주소 사용 */
    const val PROBE_INTERNAL_FAIL = 2

    /** 내부 확인 경로 */
    const val HEALTH_PATH = "/health"

    fun normalize(url: String): String = url.trim().trimEnd('/')

    /** http:// 또는 https:// 로 시작하고 호스트가 있는가 */
    fun isHttpUrl(url: String): Boolean {
        val u = normalize(url)
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false
        val rest = u.substringAfter("://")
        return rest.isNotEmpty() && !rest.startsWith("/")
    }

    fun healthUrl(base: String): String = normalize(base) + HEALTH_PATH

    /** 내부·외부 주소 중 하나라도 올바른 http(s) 주소인가 */
    fun autoReady(internalUrl: String, externalUrl: String): Boolean = isHttpUrl(internalUrl) || isHttpUrl(externalUrl)

    /**
     * 자동 전환 켜짐일 때 쓸 주소.
     * 1) 내부 주소가 올바르고 /health 성공 → 내부 주소
     * 2) 아니면 외부 주소 (올바를 때)
     * 3) 그것도 없으면 기존 '8095 주소'
     */
    fun choose(internalUrl: String, externalUrl: String, settingsBaseUrl: String, internalProbeOk: Boolean): String {
        val internal = normalize(internalUrl)
        if (internalProbeOk && isHttpUrl(internal)) return internal
        val external = normalize(externalUrl)
        if (isHttpUrl(external)) return external
        return normalize(settingsBaseUrl)
    }

    /** 설정 화면·로그용 상태 문구 */
    fun describe(autoEnabled: Boolean, internalUrl: String, externalUrl: String, probeState: Int): String {
        if (!autoEnabled) return "꺼짐 — 위 '8095 주소'를 그대로 사용해요"
        val hasInternal = isHttpUrl(internalUrl)
        val hasExternal = isHttpUrl(externalUrl)
        if (!hasInternal && !hasExternal) return "켜짐 — 내부·외부 주소를 입력해 주세요 (지금은 '8095 주소' 사용)"
        return when {
            !hasInternal -> "켜짐 — 외부 주소 사용 중"
            probeState == PROBE_INTERNAL_OK -> "켜짐 — 집 Wi-Fi 내부 주소로 연결됨 (내부 주소 사용 중)"
            probeState == PROBE_INTERNAL_FAIL -> "켜짐 — 내부 연결 안 됨 → 외부 주소 사용 중"
            else -> "켜짐 — 내부 연결 확인 전 (우선 외부 주소 사용)"
        }
    }

    // ── v3.6.17-url-loc: 사설 LAN 주소 판별 · 외부 주소 자동 복구 ──
    /**
     * v3.6.17-url-loc: 집·사무실 안에서만 통하는 사설 LAN 주소인가.
     *  - 192.168.x.x · 10.x.x.x · 172.16~31.x.x · 127.x.x.x (루프백)
     *  - localhost · *.local 호스트 · ::1
     * 스킴(http:// 등) · 사용자정보 · 포트 · 경로가 붙어 있어도 호스트만 뽑아서 판별한다.
     * (예전 버그로 '외부 주소'에 사설 LAN 주소가 복사된 것을 찾아내는 데 쓴다)
     */
    fun isPrivateLanUrl(url: String?): Boolean {
        val h = hostOf(url ?: return false)
        if (h.isEmpty()) return false
        val host = h.lowercase(Locale.US).trimEnd('.')
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return true
        if (host == "::1" || host == "[::1]") return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        val o = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return false
            if (!p.all { it in '0'..'9' }) return false
            val n = p.toIntOrNull() ?: return false
            if (n !in 0..255) return false
            o[i] = n
        }
        return when (o[0]) {
            10 -> true
            127 -> true
            192 -> o[1] == 168
            172 -> o[1] in 16..31
            else -> false
        }
    }

    /** v3.6.17-url-loc: URL 문자열에서 호스트만 뽑는다 (스킴 · 사용자정보 · 포트 · 경로 제거 · IPv6 대괄호 유지) */
    fun hostOf(rawUrl: String): String {
        var s = rawUrl.trim()
        if (s.isEmpty()) return ""
        val scheme = s.indexOf("://")
        if (scheme >= 0) s = s.substring(scheme + 3)
        val at = s.indexOf('@')
        if (at >= 0) s = s.substring(at + 1)
        var end = s.length
        for (i in s.indices) {
            val c = s[i]
            if (c == '/' || c == '?' || c == '#') {
                end = i
                break
            }
        }
        s = s.substring(0, end)
        if (s.startsWith("[")) {
            val close = s.indexOf(']')
            return if (close >= 0) s.substring(0, close + 1) else s
        }
        val colon = s.indexOf(':')
        if (colon >= 0) s = s.substring(0, colon)
        return s.trim()
    }

    // ── v3.5.8-unified-url: 통합 '서버 주소' 저장 정책 ──
    /**
     * v3.5.8-unified-url: 외부 주소 결정 (저장값 우선 · 업그레이드 이전).
     * 1) 저장된 외부 주소가 있으면 그 값을 쓴다(공백 정리).
     * 2) 외부 주소가 없거나 비어 있으면: 예전 '8095 주소'(base_url)를 사용자가 기본값이 아닌 값으로 직접 바꿔 두었을 때
     *    그 값을 외부 주소로 이어받는다(덮어쓰지 않음).
     * 3) 아니면 기본 외부 주소.
     *
     * v3.6.17-url-loc: 사설 LAN 주소(192.168.x.x · 10.x.x.x · 172.16~31.x.x · localhost · 127.x.x.x · .local)는
     * 외부 주소로 쓰지 않는다.
     * 1) 저장된 외부 주소가 사설 LAN 주소면(예전 버그가 내부 주소를 복사해 둔 상태) 기본 외부 주소로 자동 복구한다.
     *    정상적인 공개 HTTPS/도메인 사용자 값은 그대로 둔다.
     * 2) 외부 주소가 없으면 예전 base_url 을 이어받되, 그것도 사설 LAN 주소면 이어받지 않고 기본 외부 주소로 간다.
     * 3) 그 밖에는 기본 외부 주소.
     */
    fun resolveExternalUrl(rawExternal: String?, rawBaseUrl: String?): String {
        val ext = rawExternal?.trim().orEmpty()
        if (ext.isNotEmpty()) {
            if (isPrivateLanUrl(ext)) return DEFAULT_EXTERNAL_URL
            return ext
        }
        val base = rawBaseUrl?.trim().orEmpty()
        if (base.isNotEmpty() && !isPrivateLanUrl(base) && normalize(base) != normalize(DEFAULT_EXTERNAL_URL)) return base
        return DEFAULT_EXTERNAL_URL
    }

    /** v3.5.8-unified-url: 설정 화면 '현재 사용' 상태 줄 — 지금 실제로 쓰는 주소를 그대로 보여 준다 */
    fun activeAddressLine(internalUrl: String, externalUrl: String, settingsBaseUrl: String, internalProbeOk: Boolean): String =
        "현재 사용: " + choose(internalUrl, externalUrl, settingsBaseUrl, internalProbeOk)

    /** 로그에 남길 사용 주소 종류 (실제 주소 문자열은 개인정보 마스킹 대상이라 쓰지 않는다) */
    fun chosenLabel(internalUrl: String, externalUrl: String, settingsBaseUrl: String, internalProbeOk: Boolean): String {
        val chosen = choose(internalUrl, externalUrl, settingsBaseUrl, internalProbeOk)
        return when {
            chosen.isNotEmpty() && chosen == normalize(internalUrl) && internalProbeOk -> "내부(집 Wi-Fi) 주소"
            chosen.isNotEmpty() && chosen == normalize(externalUrl) -> "외부(DuckDNS) 주소"
            else -> "기존 8095 주소"
        }
    }
}
