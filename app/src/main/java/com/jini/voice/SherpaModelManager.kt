package com.jini.voice

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * v3.0: sherpa-onnx 한국어 스트리밍 모델
 *   sherpa-onnx-streaming-zipformer-korean-2024-06-16 (int8 · Apache 2.0 · 약 132MB)
 *
 * - 모델 파일 4개를 Hugging Face 에서 **개별 파일로 순차 다운로드**한다 (tar.bz2 압축 해제 불필요):
 *     encoder-epoch-99-avg-1.int8.onnx  126,968,852 B
 *     decoder-epoch-99-avg-1.int8.onnx    2,844,692 B
 *     joiner-epoch-99-avg-1.int8.onnx     2,581,421 B
 *     tokens.txt                              60,246 B
 * - 방어 장치:
 *     ① AtomicBoolean 락 — 다운로드 중 재클릭/재진입 무시
 *     ② 파일별 `.part` 임시 파일 + HTTP Range 이어받기 — 실패 후 다시 누르면 이미 받은 파일은 건너뛰고
 *        받다 만 파일은 이어서 받는다
 *     ③ Content-Length · 최종 파일 크기 정확히 검증 (예상 바이트와 다르면 그 파일만 지우고 오류 표시)
 *     ④ 7일 지난 임시 파일 정리 없음 — 성공 후 모델 폴더에 `.ready` 마커 기록
 * - `모델 파일 직접 선택`: 폰에 이미 받아 둔 파일(1개씩 여러 번 선택 가능 · 4개 한 번에 선택 가능) 또는
 *   공식 배포본 `sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2` 를 골라 설치할 수 있다.
 * - 설치가 끝나면 예전 Vosk 모델 폴더(filesDir/vosk-model, 약 250MB)를 정리해 저장 공간을 돌려준다.
 */
object SherpaModelManager {
    const val MODEL_NAME = "sherpa-onnx-streaming-zipformer-korean-2024-06-16"
    const val HF_BASE = "https://huggingface.co/k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16/resolve/main/"
    const val RELEASE_TAR_BZ2_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2"

    const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
    const val DECODER = "decoder-epoch-99-avg-1.int8.onnx"
    const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"
    const val TOKENS = "tokens.txt"

    data class ModelFile(val name: String, val bytes: Long) {
        val url: String get() = HF_BASE + name
    }

    /** 순서 중요: 용량이 큰 encoder 를 먼저 받고, 마지막에 tokens.txt (작아서 빨리 끝남) */
    val FILES: List<ModelFile> = listOf(
        ModelFile(ENCODER, 126_968_852L),
        ModelFile(DECODER, 2_844_692L),
        ModelFile(JOINER, 2_581_421L),
        ModelFile(TOKENS, 60_246L),
    )

    val TOTAL_BYTES: Long = FILES.sumOf { it.bytes } // 132,455,211 B (약 126MB)

    private const val MODEL_DIR_NAME = "sherpa-korean"
    private const val READY_MARKER = ".ready"
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 30000
    private const val PROGRESS_STEP_BYTES = 512L * 1024L

    private val downloading = AtomicBoolean(false)

    /** 다운로드 진행 상태 (UI 표시용) */
    data class DownloadProgress(
        val fileIndex: Int,      // 1부터
        val fileCount: Int,
        val fileName: String,
        val filePct: Int,        // 0~100 (모르면 -1)
        val overallPct: Int,     // 0~100
        val doneBytes: Long,     // 전체 기준 받은 바이트
        val totalBytes: Long,
        val skipped: Boolean = false // 이미 완료돼 건너뛴 파일
    )

    fun isDownloading(): Boolean = downloading.get()

    fun modelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun encoderPath(context: Context): String = File(modelDir(context), ENCODER).absolutePath
    fun decoderPath(context: Context): String = File(modelDir(context), DECODER).absolutePath
    fun joinerPath(context: Context): String = File(modelDir(context), JOINER).absolutePath
    fun tokensPath(context: Context): String = File(modelDir(context), TOKENS).absolutePath

    fun missingFiles(context: Context): List<String> {
        val d = modelDir(context)
        return FILES.filter { f ->
            val file = File(d, f.name)
            !(file.exists() && file.length() == f.bytes)
        }.map { it.name }
    }

    fun isReady(context: Context): Boolean {
        val d = modelDir(context)
        if (!File(d, READY_MARKER).exists()) return false
        return missingFiles(context).isEmpty()
    }

    /** 지금까지 받아 둔 용량 (완료된 파일 + 받다 만 .part) */
    fun installedBytes(context: Context): Long {
        val d = modelDir(context)
        var sum = 0L
        for (f in FILES) {
            val file = File(d, f.name)
            val part = File(d, f.name + ".part")
            sum += when {
                file.exists() -> file.length().coerceAtMost(f.bytes)
                part.exists() -> part.length().coerceAtMost(f.bytes)
                else -> 0L
            }
        }
        return sum
    }

    /**
     * Hugging Face 에서 4개 파일을 순차 다운로드한다.
     * - 이미 완료된 파일은 건너뛰고, `.part` 가 있으면 Range 로 이어받는다.
     * - 성공 시 `.ready` 마커 기록 + 옛 Vosk 모델 폴더 정리.
     */
    fun downloadAndInstall(context: Context, onProgress: (DownloadProgress) -> Unit): String {
        if (!downloading.compareAndSet(false, true)) {
            throw RuntimeException("이미 한국어 모델을 다운로드 중이에요 — 끝날 때까지 기다려 주세요")
        }
        val app = context.applicationContext
        try {
            val dir = modelDir(app)
            if (!dir.exists() && !dir.mkdirs()) {
                throw RuntimeException("모델 폴더를 만들 수 없어요 (저장 공간을 확인해 주세요)")
            }
            File(dir, READY_MARKER).delete()
            var doneBefore = 0L
            for ((idx, f) in FILES.withIndex()) {
                val dest = File(dir, f.name)
                val part = File(dir, f.name + ".part")
                if (dest.exists() && dest.length() == f.bytes) {
                    if (part.exists()) part.delete()
                    onProgress(
                        DownloadProgress(
                            idx + 1, FILES.size, f.name, 100,
                            ((doneBefore + f.bytes) * 100 / TOTAL_BYTES).toInt(),
                            doneBefore + f.bytes, TOTAL_BYTES, skipped = true
                        )
                    )
                    doneBefore += f.bytes
                    continue
                }
                if (dest.exists()) dest.delete()
                downloadOne(f, part, idx + 1, doneBefore, onProgress)
                if (part.length() != f.bytes) {
                    throw RuntimeException(
                        "다운로드 중단: " + f.name + " " + part.length() + " / " + f.bytes +
                            " 바이트 — 파일 크기가 맞지 않아요. 다시 시도해 주세요"
                    )
                }
                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) {
                    part.copyTo(dest, overwrite = true)
                    part.delete()
                }
                doneBefore += f.bytes
            }
            return completeIfReady(app)
        } finally {
            downloading.set(false)
        }
    }

    private fun downloadOne(
        f: ModelFile,
        part: File,
        fileIndex: Int,
        doneBefore: Long,
        onProgress: (DownloadProgress) -> Unit
    ) {
        var startAt = if (part.exists()) part.length() else 0L
        if (startAt > f.bytes) {
            part.delete()
            startAt = 0L
        }
        if (startAt == f.bytes) {
            onProgress(
                DownloadProgress(
                    fileIndex, FILES.size, f.name, 100,
                    ((doneBefore + f.bytes) * 100 / TOTAL_BYTES).toInt(),
                    doneBefore + f.bytes, TOTAL_BYTES
                )
            )
            return
        }
        var conn: HttpURLConnection? = null
        try {
            val c = URL(f.url).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "GET"
            c.connectTimeout = CONNECT_TIMEOUT_MS
            c.readTimeout = READ_TIMEOUT_MS
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "JiniVoice/3.0 (Android)")
            c.setRequestProperty("Accept", "*/*")
            if (startAt > 0L) c.setRequestProperty("Range", "bytes=" + startAt + "-")
            val code = c.responseCode
            if (code != HttpURLConnection.HTTP_OK && code != 206) {
                throw RuntimeException("서버 응답 오류 (HTTP " + code + ")")
            }
            val append = startAt > 0L && code == 206
            if (!append) startAt = 0L
            val remaining = c.contentLengthLong
            if (remaining > 0 && startAt + remaining != f.bytes) {
                throw RuntimeException(
                    "서버 파일 크기가 예상과 달라요 (받기 " + (startAt + remaining) + " B, 예상 " + f.bytes + " B)"
                )
            }
            var done = startAt
            var lastReport = done
            reportProgress(onProgress, fileIndex, f, doneBefore, done)
            c.inputStream.use { raw ->
                BufferedInputStream(raw, 64 * 1024).use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (done + n > f.bytes) {
                                throw RuntimeException("받은 데이터가 예상 크기보다 커요")
                            }
                            out.write(buf, 0, n)
                            done += n
                            if (done - lastReport >= PROGRESS_STEP_BYTES) {
                                lastReport = done
                                reportProgress(onProgress, fileIndex, f, doneBefore, done)
                            }
                        }
                        out.flush()
                    }
                }
            }
            reportProgress(onProgress, fileIndex, f, doneBefore, done)
        } catch (e: Exception) {
            val got = if (part.exists()) part.length() else 0L
            if (got > f.bytes) part.delete() // 망가진 .part 는 버린다
            val why = when (e) {
                is SocketTimeoutException -> "시간 초과 (" + (e.message ?: "응답 없음") + ")"
                else -> (e.message ?: e.javaClass.simpleName)
            }
            throw RuntimeException(
                "다운로드 중단: " + f.name + " " + got + " / " + f.bytes + " 바이트 — " + why +
                    " (다시 누르면 받은 곳부터 이어서 받아요)"
            )
        } finally {
            try {
                conn?.disconnect()
            } catch (t: Throwable) {
                // 무시
            }
        }
    }

    private fun reportProgress(
        onProgress: (DownloadProgress) -> Unit,
        fileIndex: Int,
        f: ModelFile,
        doneBefore: Long,
        fileDone: Long
    ) {
        val clamped = fileDone.coerceIn(0L, f.bytes)
        val filePct = if (f.bytes > 0) ((clamped * 100) / f.bytes).toInt().coerceIn(0, 100) else 0
        val overall = doneBefore + clamped
        val overallPct = ((overall * 100) / TOTAL_BYTES).toInt().coerceIn(0, 100)
        onProgress(
            DownloadProgress(fileIndex, FILES.size, f.name, filePct, overallPct, overall, TOTAL_BYTES)
        )
    }

    /**
     * v3.0: 폰에 직접 고른 파일로 설치 — 아래 어느 방식이든 허용:
     *  - 모델 파일 1~4개 (여러 개 한 번에 선택하거나, 한 개씩 여러 번 선택)
     *  - 공식 배포본 `sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2` (또는 .tbz2)
     *  - 같은 파일들을 담은 `.zip`
     */
    fun installFromUris(context: Context, uris: List<Uri>, onStep: (String) -> Unit): String {
        if (downloading.get()) {
            throw RuntimeException("이미 다운로드 중이에요 — 끝나면 다시 시도해 주세요")
        }
        val app = context.applicationContext
        if (uris.isEmpty()) throw RuntimeException("선택한 파일이 없어요")
        val dir = modelDir(app)
        if (!dir.exists() && !dir.mkdirs()) {
            throw RuntimeException("모델 폴더를 만들 수 없어요 (저장 공간을 확인해 주세요)")
        }
        File(dir, READY_MARKER).delete()
        var handled = 0
        for (uri in uris) {
            val name = displayName(app, uri)
            val lower = name.lowercase(Locale.US)
            when {
                lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".tbz") -> {
                    onStep("압축 해제 중… (" + name + ")")
                    handled += extractTarBz2(app, uri, dir, onStep)
                }
                lower.endsWith(".zip") -> {
                    onStep("ZIP 압축 해제 중… (" + name + ")")
                    handled += extractZip(app, uri, dir, onStep)
                }
                else -> {
                    val target = FILES.firstOrNull { f -> f.name == name || name.endsWith("/" + f.name) }
                    if (target == null) {
                        onStep("건너뜀: " + name + " (모델 파일 4개와 이름이 달라요)")
                        continue
                    }
                    onStep("복사 중… (" + target.name + ")")
                    copyToModelFile(app, uri, dir, target, onStep)
                    handled++
                }
            }
        }
        if (handled == 0) {
            throw RuntimeException(
                "모델 파일을 찾지 못했어요 — " + FILES.joinToString(", ") { it.name } +
                    " 중 하나 이상, 또는 sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2 를 골라 주세요"
            )
        }
        return completeIfReady(app)
    }

    private fun copyToModelFile(
        app: Context,
        uri: Uri,
        dir: File,
        target: ModelFile,
        onStep: (String) -> Unit
    ) {
        val part = File(dir, target.name + ".part")
        part.delete()
        var done = 0L
        var lastReport = 0L
        var tooBig = false
        app.contentResolver.openInputStream(uri)?.use { raw ->
            BufferedInputStream(raw, 64 * 1024).use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done > target.bytes) {
                            tooBig = true
                            break
                        }
                        if (done - lastReport >= 1024 * 1024) {
                            lastReport = done
                            val pct = ((done * 100) / target.bytes).toInt().coerceIn(0, 100)
                            onStep("복사 중… " + target.name + " " + pct + "%")
                        }
                    }
                    out.flush()
                }
            }
        } ?: throw RuntimeException("선택한 파일을 열 수 없어요: " + target.name)
        if (tooBig) {
            part.delete()
            throw RuntimeException("파일이 예상 크기보다 커요: " + target.name + " (예상 " + target.bytes + " B)")
        }
        if (done != target.bytes) {
            part.delete()
            throw RuntimeException(
                "파일 크기가 달라요: " + target.name + " (" + done + " / " + target.bytes +
                    " B) — 올바른 모델 파일인지 확인해 주세요"
            )
        }
        replaceWithPart(dir, target, part)
    }

    private fun replaceWithPart(dir: File, target: ModelFile, part: File) {
        val dest = File(dir, target.name)
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
    }

    private fun extractTarBz2(app: Context, uri: Uri, dir: File, onStep: (String) -> Unit): Int {
        var count = 0
        app.contentResolver.openInputStream(uri)?.use { raw ->
            BufferedInputStream(raw, 64 * 1024).use { bin ->
                BZip2CompressorInputStream(bin, true).use { bz ->
                    TarArchiveInputStream(bz).use { tar ->
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val base = entry.name.substringAfterLast('/')
                            val target = FILES.firstOrNull { it.name == base } ?: continue
                            onStep("압축 해제 중… " + target.name)
                            val part = File(dir, target.name + ".part")
                            part.delete()
                            var done = 0L
                            var tooBig = false
                            FileOutputStream(part).use { out ->
                                val buf = ByteArray(64 * 1024)
                                while (true) {
                                    val n = tar.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                    if (done > target.bytes) {
                                        tooBig = true
                                        break
                                    }
                                }
                                out.flush()
                            }
                            if (tooBig || done != target.bytes) {
                                part.delete()
                                throw RuntimeException(
                                    "압축 안의 " + target.name + " 크기가 달라요 (" + done + " / " + target.bytes + " B)"
                                )
                            }
                            replaceWithPart(dir, target, part)
                            count++
                        }
                    }
                }
            }
        } ?: throw RuntimeException("선택한 압축 파일을 열 수 없어요")
        if (count == 0) {
            throw RuntimeException(
                "압축 안에 모델 파일 4개가 없어요 — sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2 인지 확인해 주세요"
            )
        }
        return count
    }

    private fun extractZip(app: Context, uri: Uri, dir: File, onStep: (String) -> Unit): Int {
        var count = 0
        app.contentResolver.openInputStream(uri)?.use { raw ->
            BufferedInputStream(raw, 64 * 1024).use { bin ->
                ZipInputStream(bin).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val base = entry.name.substringAfterLast('/')
                        val target = FILES.firstOrNull { it.name == base } ?: continue
                        onStep("압축 해제 중… " + target.name)
                        val part = File(dir, target.name + ".part")
                        part.delete()
                        var done = 0L
                        var tooBig = false
                        FileOutputStream(part).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = zip.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (done > target.bytes) {
                                    tooBig = true
                                    break
                                }
                            }
                            out.flush()
                        }
                        if (tooBig || done != target.bytes) {
                            part.delete()
                            throw RuntimeException(
                                "ZIP 안의 " + target.name + " 크기가 달라요 (" + done + " / " + target.bytes + " B)"
                            )
                        }
                        replaceWithPart(dir, target, part)
                        count++
                    }
                }
            }
        } ?: throw RuntimeException("선택한 ZIP 파일을 열 수 없어요")
        if (count == 0) {
            throw RuntimeException("ZIP 안에 모델 파일 4개가 없어요 — 다른 파일인지 확인해 주세요")
        }
        return count
    }

    private fun completeIfReady(app: Context): String {
        val dir = modelDir(app)
        val missing = missingFiles(app)
        if (missing.isNotEmpty()) {
            throw RuntimeException(
                "아직 필요한 파일이 있어요: " + missing.joinToString(", ") +
                    " — 나머지 파일을 다시 선택해 주세요 (이미 받은 파일은 그대로 남아 있어요)"
            )
        }
        val tokens = File(dir, TOKENS)
        if (tokens.length() < 1000L || !tokens.readText(Charsets.UTF_8).contains("<blk>")) {
            tokens.delete()
            throw RuntimeException("tokens.txt 가 올바른 sherpa-onnx 단어 사전이 아니에요 — 다시 받아 주세요")
        }
        File(dir, READY_MARKER).writeText("ready " + MODEL_NAME, Charsets.UTF_8)
        cleanupOldVosk(app, log = true)
        return "한국어 모델 준비 완료 (약 126MB · " + MODEL_NAME + ")"
    }

    /** v3.0: 예전 Vosk 모델 폴더(filesDir/vosk-model, 약 250MB)가 남아 있으면 정리한다. */
    fun cleanupOldVosk(context: Context, log: Boolean = true): Long {
        val old = File(context.applicationContext.filesDir, "vosk-model")
        if (!old.exists()) return 0L
        val bytes = dirSize(old)
        val ok = deleteRecursively(old)
        if (log && ok) {
            LogBus.add("모델", "옛 Vosk 모델 폴더 정리 (" + (bytes / (1024 * 1024)) + "MB 확보)")
        }
        return bytes
    }

    private fun displayName(app: Context, uri: Uri): String {
        try {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    if (!name.isNullOrBlank()) return name
                }
            }
        } catch (t: Throwable) {
            // 무시하고 URI 마지막 조각 사용
        }
        val last = uri.lastPathSegment ?: ""
        return last.substringAfterLast('/')
    }

    private fun deleteRecursively(f: File): Boolean {
        if (!f.exists()) return true
        var ok = true
        if (f.isDirectory) {
            val children = f.listFiles()
            if (children != null) {
                for (c in children) ok = deleteRecursively(c) && ok
            }
        }
        return f.delete() && ok
    }

    private fun dirSize(dir: File): Long {
        var total = 0L
        dir.walkTopDown().forEach { f -> if (f.isFile) total += f.length() }
        return total
    }
}
