package com.jini.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet

/** 최근 대화·시스템 로그 (메모리 500줄 + 파일 백업 · v1.8: 200→500줄) */
object LogBus {
    private const val TAG = "JiniVoice"
    private const val MAX_LINES = 500
    private const val MAX_FILE_BYTES = 256 * 1024 // v1.8: 500줄(≈180KB)이 통째로 들어가도록 64KB → 256KB

    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.KOREA)

    private var logFile: File? = null

    fun init(context: Context) {
        if (logFile != null) return
        val f = File(context.applicationContext.filesDir, "jini_log.txt")
        logFile = f
        try {
            if (f.exists()) {
                val saved = f.readLines(Charsets.UTF_8).takeLast(MAX_LINES)
                synchronized(lines) {
                    lines.clear()
                    lines.addAll(saved)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "log load failed", t)
        }
    }

    fun add(tag: String, message: String) {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val safeMessage = VoicePrivacy.safe(message)
        val line = stamp + " [" + tag + "] " + safeMessage
        Log.i(TAG, tag + ": " + safeMessage)
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        val f = logFile
        if (f != null) {
            try {
                f.appendText(line + "\n", Charsets.UTF_8)
                if (f.length() > MAX_FILE_BYTES) {
                    val keep = synchronized(lines) { lines.joinToString("\n") + "\n" }
                    f.writeText(keep, Charsets.UTF_8)
                }
            } catch (t: Throwable) {
                // 파일 기록 실패는 무시 (메모리 로그는 유지)
            }
        }
        notifyListeners()
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    /** v1.8: 지금 메모리에 있는 로그 전체(최대 500줄)를 한 덩어리 텍스트로 — [복사] 버튼이 클립보드로 복사 */
    fun getAllText(): String = synchronized(lines) { lines.joinToString("\n") }

    fun clear() {
        synchronized(lines) { lines.clear() }
        try {
            logFile?.writeText("", Charsets.UTF_8)
        } catch (t: Throwable) {
            // 무시
        }
        notifyListeners()
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyListeners() {
        main.post {
            for (l in listeners) {
                try {
                    l()
                } catch (t: Throwable) {
                    // 무시
                }
            }
        }
    }
}
