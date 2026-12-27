package com.jini.voice

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Vosk 한국어 모델(vosk-model-small-ko-0.22.zip, 약 83MB → 압축 해제 약 252MB) 관리
 * - 다운로드: 공식 alphacephei.com 주소에서 받아 filesDir/vosk-model 로 압축 해제
 * - 수동 설치: 사용자가 고른 ZIP 파일도 같은 방식으로 설치
 * - v1.2 다운로드 방어:
 *   ① AtomicBoolean downloading 락 — 다운로드 중 재클릭은 즉시 무시
 *   ② 고유 임시 파일(vosk_model_download_<ts>.tmp)로 받고, Content-Length 일치 확인
 *   ③ ZipFile 정상 오픈(중앙 디렉터리) 검증 후에만 압축 해제
 *   ④ 실패 시 깨진 임시 파일만 지우고 "다운로드 중단: X / Y 바이트" 로 원인 표시
 */
object ModelManager {
    const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ko-0.22.zip"
    private const val MODEL_DIR_NAME = "vosk-model"
    private const val READY_MARKER = ".ready"
    private const val MIN_ZIP_BYTES = 10L * 1024 * 1024

    // v1.2: 다운로드 중복 실행 방지 락
    private val downloading = AtomicBoolean(false)

    fun isDownloading(): Boolean = downloading.get()

    fun modelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun isReady(context: Context): Boolean {
        val d = modelDir(context)
        return File(d, READY_MARKER).exists() &&
            File(d, "conf/model.conf").exists() &&
            File(d, "am/final.mdl").exists()
    }

    /**
     * 공식 주소에서 내려받아 설치한다.
     * @param onProgress (percent: -1 이면 길이 모름, downloadedBytes)
     */
    fun downloadAndInstall(context: Context, onProgress: (Int, Long) -> Unit): String {
        if (!downloading.compareAndSet(false, true)) {
            throw RuntimeException("이미 한국어 모델을 다운로드 중이에요 — 끝날 때까지 기다려 주세요")
        }
        val app = context.applicationContext
        // ② 고유 임시 파일 (같은 이름을 다시 쓰지 않는다)
        val tmpZip = File(app.cacheDir, "vosk_model_download_" + System.currentTimeMillis() + ".tmp")
        var conn: HttpURLConnection? = null
        var total = -1L
        var done = 0L
        try {
            val c = (URL(MODEL_URL).openConnection() as? HttpURLConnection)
                ?: throw RuntimeException("다운로드 주소를 열 수 없어요")
            conn = c
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.instanceFollowRedirects = true
            val code = try {
                c.responseCode
            } catch (t: Throwable) {
                throw RuntimeException(
                    "다운로드 중단: " + done + " / " + totalLabel(total) + " 바이트 — 서버에 연결하지 못했어요 (" +
                        (t.message ?: t.javaClass.simpleName) + ")"
                )
            }
            if (code != HttpURLConnection.HTTP_OK) {
                throw RuntimeException("모델 서버 응답 오류 (HTTP " + code + ")")
            }
            total = c.contentLengthLong
            try {
                c.inputStream.use { rawInput ->
                    BufferedInputStream(rawInput).use { input ->
                        FileOutputStream(tmpZip).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var lastReport = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done - lastReport >= 512 * 1024) {
                                    lastReport = done
                                    val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else -1
                                    onProgress(pct, done)
                                }
                            }
                            out.flush()
                            val pct = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 100
                            onProgress(pct, done)
                        }
                    }
                }
            } catch (t: Throwable) {
                throw RuntimeException(
                    "다운로드 중단: " + done + " / " + totalLabel(total) + " 바이트 — " +
                        (t.message ?: t.javaClass.simpleName) + " (네트워크를 확인하고 다시 시도해 주세요)"
                )
            }

            // ② Content-Length 와 받은 길이 일치 확인
            if (total > 0 && done != total) {
                throw RuntimeException("다운로드 중단: " + done + " / " + total + " 바이트 — 연결이 중간에 끊겼어요")
            }
            if (done < MIN_ZIP_BYTES) {
                throw RuntimeException("내려받은 파일이 너무 작아요 (다운로드 중단: " + done + " / " + totalLabel(total) + " 바이트). 잠시 후 다시 시도해 주세요")
            }

            // ③ ZipFile 정상 오픈 검증 — 통과한 경우에만 압축 해제
            verifyZip(tmpZip, done, total)

            return installFromZip(app, tmpZip, null)
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // 무시
            }
            // ④ 성공·실패와 무관하게 이번에 받은 임시 파일만 정리 (원본 모델 폴더는 건드리지 않음)
            try {
                if (tmpZip.exists()) tmpZip.delete()
            } catch (t: Throwable) {
                // 무시
            }
            downloading.set(false)
        }
    }

    private fun verifyZip(zip: File, done: Long, total: Long) {
        try {
            ZipFile(zip).use { zf ->
                if (zf.size() <= 0) {
                    throw RuntimeException(
                        "받은 ZIP 파일이 비어 있어요 (다운로드 중단: " + done + " / " + totalLabel(total) + " 바이트)"
                    )
                }
            }
        } catch (e: RuntimeException) {
            throw e
        } catch (t: Throwable) {
            throw RuntimeException(
                "받은 ZIP 파일이 손상됐어요 (다운로드 중단: " + done + " / " + totalLabel(total) + " 바이트) — " +
                    (t.message ?: t.javaClass.simpleName)
            )
        }
    }

    private fun totalLabel(total: Long): String = if (total > 0) total.toString() else "?"

    /** ZIP 파일을 임시 폴더에 풀고 모델 폴더로 옮긴다. 성공 시 결과 문구를 돌려준다. */
    fun installFromZip(context: Context, zipFile: File, onStep: ((String) -> Unit)?): String {
        val app = context.applicationContext
        val staging = File(app.filesDir, "vosk-model-new")
        deleteRecursively(staging)
        if (!staging.mkdirs()) throw RuntimeException("임시 폴더를 만들 수 없어요 (저장 공간을 확인해 주세요)")
        try {
            onStep?.invoke("압축을 푸는 중… (약 250MB, 잠시 걸려요)")
            var count = 0
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                val stagingPath = staging.canonicalPath + File.separator
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val target = File(staging, entry.name)
                    if (!target.canonicalPath.startsWith(stagingPath)) {
                        throw RuntimeException("압축 파일 안의 경로가 올바르지 않아요")
                    }
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out ->
                        zis.copyTo(out, 64 * 1024)
                    }
                    count++
                }
            }
            if (count == 0) throw RuntimeException("ZIP 파일 안에 모델 파일이 없어요")
            val root = findModelRoot(staging)
                ?: throw RuntimeException("모델 폴더 구조가 아니에요 (conf/model.conf 없음). vosk-model-small-ko-0.22.zip 파일인지 확인해 주세요")
            val dest = modelDir(app)
            deleteRecursively(dest)
            if (root.absolutePath != staging.absolutePath) {
                if (!root.renameTo(dest)) copyRecursively(root, dest)
            } else {
                if (!staging.renameTo(dest)) copyRecursively(staging, dest)
            }
            if (!File(dest, "conf/model.conf").exists()) throw RuntimeException("모델 설치 후 파일이 보이지 않아요")
            File(dest, READY_MARKER).writeText("ok", Charsets.UTF_8)
            if (staging.exists()) deleteRecursively(staging)
            onStep?.invoke("압축 해제 완료")
            return "한국어 모델 준비 완료 (" + dirSizeMb(dest) + "MB)"
        } catch (t: Throwable) {
            deleteRecursively(staging)
            if (t is RuntimeException) throw t
            throw RuntimeException("압축 해제 실패: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    private fun findModelRoot(staging: File): File? {
        if (File(staging, "conf/model.conf").exists()) return staging
        val children = staging.listFiles()
        if (children != null) {
            for (c in children) {
                if (c.isDirectory && File(c, "conf/model.conf").exists()) return c
            }
        }
        return null
    }

    private fun copyRecursively(src: File, dst: File) {
        if (src.isDirectory) {
            if (!dst.exists() && !dst.mkdirs()) throw RuntimeException("폴더를 만들 수 없어요: " + dst.name)
            val children = src.listFiles() ?: return
            for (c in children) copyRecursively(c, File(dst, c.name))
        } else {
            dst.parentFile?.mkdirs()
            src.inputStream().use { input ->
                dst.outputStream().use { out ->
                    input.copyTo(out, 64 * 1024)
                }
            }
        }
    }

    fun deleteRecursively(f: File) {
        if (!f.exists()) return
        if (f.isDirectory) {
            val children = f.listFiles()
            if (children != null) {
                for (c in children) deleteRecursively(c)
            }
        }
        f.delete()
    }

    private fun dirSizeMb(dir: File): Long {
        var totalBytes = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) totalBytes += f.length()
        }
        return totalBytes / (1024 * 1024)
    }
}
