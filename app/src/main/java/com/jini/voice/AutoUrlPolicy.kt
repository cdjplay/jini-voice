package com.jini.voice

/**
 * v3.5.5-wake114-eco: 자동 주소 전환(내부 LAN ↔ 외부 DuckDNS) 순수 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 *  - 자동 주소 전환 스위치가 꺼져 있으면 이 정책은 쓰이지 않고 기존 단일 '8095 주소' 그대로다.
 *    (v3.5.7부터 기본값은 켜짐 — 사용자가 설정에서 끈 경우에만 꺼진다.)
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
    /** 자동 주소 전환 스위치 기본값 — v3.5.7: 켜짐 (폰 구분 없이 집 Wi-Fi → 내부 주소, 밖 → 외부 주소 자동 선택) */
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
