package com.jini.voice

import org.json.JSONObject

/**
 * v3.6.17-url-loc: /voice 요청에 함께 보내는 기기 정보(네트워크 종류 · 선택 위치) 순수 정책 (Android 의존 없음 · JVM 시험 가능).
 *
 *  - client_net: 실제로 고른 주소가 사설 LAN 주소면 "internal", 그 밖(외부 도메인·공인 주소)이면 "external".
 *    (서버가 같은 질문이라도 집 안/밖을 구분해 대략적인 위치 단서로 쓴다)
 *  - client_lat · client_lon: 설정 '현재 위치 같이 보내기' 가 켜져 있고 위치 권한이 있을 때만 들어온다.
 *    개인정보 보호를 위해 소수 3자리(~110m)로 반올림해 보낸다. 값이 없거나 범위를 벗어나면 조용히 생략한다.
 */
object ClientInfoPolicy {
    const val NET_INTERNAL = "internal"
    const val NET_EXTERNAL = "external"

    /** 좌표 반올림 자리수 (3자리 ≈ 110m · 날씨·길찾기에는 충분하고 위치는 흐리게) */
    const val COORD_DECIMALS = 3
    private const val COORD_SCALE = 1000.0

    /** 실제로 고른 주소가 사설 LAN 이면 internal, 그 밖이면 external */
    fun clientNet(chosenBaseUrl: String): String =
        if (AutoUrlPolicy.isPrivateLanUrl(chosenBaseUrl)) NET_INTERNAL else NET_EXTERNAL

    /** 위치를 붙여도 되는가 — 설정이 켜져 있고 위치 권한이 있을 때만 */
    fun shouldAttachLocation(enabled: Boolean, permissionGranted: Boolean): Boolean = enabled && permissionGranted

    /**
     * 좌표를 소수 3자리로 반올림한다.
     * 위도는 -90~90 · 경도는 -180~180 이어야 하며, 하나라도 없거나 NaN·무한대·범위 밖이면 null.
     */
    fun roundedCoord(lat: Double?, lon: Double?): Pair<Double, Double>? {
        if (lat == null || lon == null) return null
        if (lat.isNaN() || lon.isNaN() || lat.isInfinite() || lon.isInfinite()) return null
        if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
        val rLat = Math.round(lat * COORD_SCALE) / COORD_SCALE
        val rLon = Math.round(lon * COORD_SCALE) / COORD_SCALE
        return rLat to rLon
    }

    /**
     * /voice POST JSON 본문.
     *  - 항상: text · session_id · client_net
     *  - 위치가 있을 때만: client_lat · client_lon (반올림 · 없으면 키 자체를 넣지 않는다)
     */
    fun buildVoicePayload(
        text: String,
        sessionId: String,
        chosenBaseUrl: String,
        lat: Double? = null,
        lon: Double? = null
    ): JSONObject {
        val o = JSONObject()
        o.put("text", text)
        o.put("session_id", sessionId)
        o.put("client_net", clientNet(chosenBaseUrl))
        val c = roundedCoord(lat, lon)
        if (c != null) {
            o.put("client_lat", c.first)
            o.put("client_lon", c.second)
        }
        return o
    }
}
