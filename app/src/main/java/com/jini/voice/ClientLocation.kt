package com.jini.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat

/**
 * v3.6.17-url-loc: 설정 '현재 위치 같이 보내기' 가 켜져 있고 위치 권한(대략 · ACCESS_COARSE_LOCATION)이 있을 때만
 * 마지막으로 알려진 위치를 짧게 돌려준다.
 *  - GPS 를 새로 켜거나 위치가 올 때까지 기다리지 않는다(블로킹 없음 · 백그라운드 스레드에서 호출).
 *  - 권한이 없거나 · 값이 없거나 · 너무 오래됐으면 조용히 null → 요청은 그대로 진행(위치만 생략).
 *  - 백그라운드 위치 권한은 쓰지 않는다.
 */
object ClientLocation {
    /** 마지막 위치가 이보다 오래되면 다른 장소일 수 있어 보내지 않는다 (30분) */
    const val MAX_AGE_MS = 30 * 60 * 1000L

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

    /** 설정이 켜져 있고 권한이 있을 때만 마지막 위치(lat, lon) — 그 밖에는 null */
    fun lastKnownIfAllowed(context: Context, nowMs: Long = System.currentTimeMillis()): Pair<Double, Double>? {
        val allowed = ClientInfoPolicy.shouldAttachLocation(Settings.shareLocation(context), hasPermission(context))
        if (!allowed) return null
        return lastKnown(context, nowMs)
    }

    private fun lastKnown(context: Context, nowMs: Long): Pair<Double, Double>? {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            var best: Location? = null
            for (provider in lm.allProviders) {
                val loc = try {
                    lm.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } catch (_: Throwable) {
                    null
                } ?: continue
                if (loc.latitude.isNaN() || loc.longitude.isNaN()) continue
                val cur = best
                if (cur == null || loc.time > cur.time) best = loc
            }
            val loc = best ?: return null
            if (loc.time > 0L && nowMs - loc.time > MAX_AGE_MS) return null
            loc.latitude to loc.longitude
        } catch (_: Throwable) {
            null
        }
    }
}
