package com.jini.voice

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * v3.1-kws: 마이크 입력 시 화면 위쪽에 실시간 글자 + RMS/dB 레벨 + 호출어 배지를 띄우는 오버레이.
 *  - SYSTEM_ALERT_WINDOW('다른 앱 위에 표시') 권한이 있어야 표시된다.
 *  - 권한이 없거나 창 추가가 거부돼도 예외를 삼키고 조용히 표시만 생략한다 (앱이 죽지 않음).
 *  - v3.1-kws: 원본 모듈의 coroutines collectLatest 대신 LiveTranscriptBus 리스너로 동작한다.
 */
class LiveMicOverlay(private val context: Context) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var rootView: LinearLayout? = null
    private var textView: TextView? = null
    private var metaView: TextView? = null

    private val listener: (LiveMicSnapshot) -> Unit = { snap -> render(snap) }

    /** 오버레이 권한이 있는지 (Android 6.0 미만은 항상 허용) */
    fun canShow(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return try {
            AndroidSettings.canDrawOverlays(context)
        } catch (t: Throwable) {
            false
        }
    }

    fun isShowing(): Boolean = rootView != null

    fun show() {
        if (rootView != null) return
        if (!canShow()) return
        try {
            val bg = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(Color.parseColor("#CC1A1D24"))
            }
            val maxW = (context.resources.displayMetrics.widthPixels * 0.9f).toInt()
            val tv = TextView(context).apply {
                setTextColor(Color.WHITE)
                textSize = 18f
                text = "마이크 대기 중…"
                maxWidth = maxW
            }
            val mv = TextView(context).apply {
                setTextColor(Color.parseColor("#A8E6CF"))
                textSize = 12f
                text = "RMS 0  |  +0.0 dB"
            }
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = bg
                setPadding(36, 20, 36, 20)
                addView(tv)
                addView(mv)
            }

            @Suppress("DEPRECATION")
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = 140
            }

            wm.addView(container, params)
            rootView = container
            textView = tv
            metaView = mv
            LiveTranscriptBus.addListener(listener)
        } catch (t: Throwable) {
            // 권한이 막 풀렸거나 다른 오버레이 제한에 걸린 경우 — 앱은 계속 동작해야 한다
            rootView = null
            textView = null
            metaView = null
        }
    }

    fun hide() {
        val v = rootView
        rootView = null
        textView = null
        metaView = null
        LiveTranscriptBus.removeListener(listener)
        if (v != null) {
            try {
                wm.removeView(v)
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    private fun render(snap: LiveMicSnapshot) {
        val tv = textView ?: return
        val mv = metaView ?: return
        val label = when {
            snap.detectedKeyword != null -> "호출 감지: " + snap.detectedKeyword
            snap.liveText.isNotBlank() -> snap.liveText
            else -> "마이크 대기 중…"
        }
        tv.text = label
        tv.setTextColor(if (snap.detectedKeyword != null) Color.parseColor("#FFD93D") else Color.WHITE)
        mv.text = "RMS " + snap.rms.toInt() + "  |  " + String.format(Locale.US, "%+.1f", snap.dbDelta) + " dB"
    }
}
