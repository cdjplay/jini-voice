package com.jini.voice

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * v3.1-kws: sherpa-onnx 전용 호출어 모델(KeywordSpotter) 관리자
 *   kairess/ko-kws-zipformer-tiny (int8 · 약 8.9MB · Apache 2.0 · 오프라인)
 *
 * - 저장 위치: filesDir/sherpa-kws  (기존 자유 받아쓰기 모델 filesDir/sherpa-korean 과 완전히 분리 — 모드를 바꿔도 서로 지우지 않음)
 * - 모델 파일 4개를 Hugging Face 에서 개별 파일로 순차 다운로드:
 *     encoder.int8.onnx  8,481,159 B
 *     decoder.int8.onnx    431,885 B
 *     joiner.int8.onnx     393,417 B
 *     tokens.txt            20,034 B
 * - 방어 장치 (v3.0 SherpaModelManager 와 동일 + 해시 검증):
 *     ① AtomicBoolean 락 — 다운로드 중 재클릭/재진입 무시
 *     ② 파일별 .part 임시 파일 + HTTP Range 이어받기 — 실패 후 다시 누르면 이어서 받는다
 *     ③ Content-Length · 최종 바이트 수 + SHA-256(Hugging Face LFS oid) 검증 — 다르면 그 파일을 지우고 오류
 *     ④ 성공 후 .ready 마커 + 호출어 keywords.txt 자동 생성
 * - 호출어(keywords.txt): 내장 assets/bpe.model 로 설정의 호출어 목록을 BPE 토큰으로 바꿔 쓴다.
 *      형식: "▁ 뚱 이 ▁대 답 :2.0 #0.247 @뚱이대답"  (@ 뒤에는 공백이 있으면 sherpa-onnx 가 거부)
 *      원자적 쓰기: keywords.txt.part → keywords.txt
 */
object KwsModelManager {
    private const val MODEL_DIR_NAME = "sherpa-kws"
    private const val READY_MARKER = ".ready"
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 30000
    private const val PROGRESS_STEP_BYTES = 256L * 1024L

    private val downloading = AtomicBoolean(false)

    /** 다운로드 진행 상태 (UI 표시용) */
    data class DownloadProgress(
        val fileIndex: Int,      // 1부터
        val fileCount: Int,
        val fileName: String,
        val filePct: Int,        // 0~100
        val overallPct: Int,     // 0~100
        val doneBytes: Long,     // 전체 기준 받은 바이트
        val totalBytes: Long,
        val skipped: Boolean = false // 이미 완료돼 건너뛴 파일
    )

    /** keywords.txt 생성 결과 */
    data class KeywordBuildResult(
        val lines: List<String>,      // keywords.txt 에 쓴 줄들
        val skipped: List<String>     // 모델 어휘로 바꿀 수 없어 건너뛴 호출어
    )

    fun isDownloading(): Boolean = downloading.get()

    fun modelDir(context: Context): File = File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun encoderPath(context: Context): String = File(modelDir(context), KwsModelConfig.ENCODER_FILE).absolutePath
    fun decoderPath(context: Context): String = File(modelDir(context), KwsModelConfig.DECODER_FILE).absolutePath
    fun joinerPath(context: Context): String = File(modelDir(context), KwsModelConfig.JOINER_FILE).absolutePath
    fun tokensPath(context: Context): String = File(modelDir(context), KwsModelConfig.TOKENS_FILE).absolutePath
    fun keywordsPath(context: Context): String = File(modelDir(context), KwsModelConfig.KEYWORDS_FILE).absolutePath

    /** v3.5.9-bargein-end: 답변 낭독 중 바지인(중단) 전용 호출어 파일 경로 */
    fun bargeInKeywordsPath(context: Context): String = File(modelDir(context), KwsModelConfig.BARGEIN_KEYWORDS_FILE).absolutePath

    fun missingFiles(context: Context): List<String> {
        val d = modelDir(context)
        return KwsModelConfig.FILES.filter { f ->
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
        for (f in KwsModelConfig.FILES) {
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
     * - 각 파일은 크기 + SHA-256 을 검증하고, 모두 끝나면 `.ready` 마커를 기록한다.
     */
    fun downloadAndInstall(context: Context, onProgress: (DownloadProgress) -> Unit): String {
        if (!downloading.compareAndSet(false, true)) {
            throw RuntimeException("이미 전용 호출어 모델을 다운로드 중이에요 — 끝날 때까지 기다려 주세요")
        }
        val app = context.applicationContext
        try {
            val dir = modelDir(app)
            if (!dir.exists() && !dir.mkdirs()) {
                throw RuntimeException("모델 폴더를 만들 수 없어요 (저장 공간을 확인해 주세요)")
            }
            File(dir, READY_MARKER).delete()
            var doneBefore = 0L
            for ((idx, f) in KwsModelConfig.FILES.withIndex()) {
                val dest = File(dir, f.name)
                val part = File(dir, f.name + ".part")
                if (dest.exists() && dest.length() == f.bytes &&
                    sha256File(dest).equals(f.sha256, ignoreCase = true)
                ) {
                    if (part.exists()) part.delete()
                    onProgress(
                        DownloadProgress(
                            idx + 1, KwsModelConfig.FILES.size, f.name, 100,
                            ((doneBefore + f.bytes) * 100 / KwsModelConfig.TOTAL_BYTES).toInt(),
                            doneBefore + f.bytes, KwsModelConfig.TOTAL_BYTES, skipped = true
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
                val sha = sha256File(part)
                if (!sha.equals(f.sha256, ignoreCase = true)) {
                    part.delete()
                    throw RuntimeException(
                        "다운로드 검증 실패: " + f.name + " — SHA-256 이 예상과 달라요 (" + sha.take(12) +
                            "…). 파일이 손상됐어요. 다시 시도해 주세요"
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
        f: KwsModelConfig.ModelFile,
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
                    fileIndex, KwsModelConfig.FILES.size, f.name, 100,
                    ((doneBefore + f.bytes) * 100 / KwsModelConfig.TOTAL_BYTES).toInt(),
                    doneBefore + f.bytes, KwsModelConfig.TOTAL_BYTES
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
            c.setRequestProperty("User-Agent", "JiniVoice/3.1-kws (Android)")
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
        f: KwsModelConfig.ModelFile,
        doneBefore: Long,
        fileDone: Long
    ) {
        val clamped = fileDone.coerceIn(0L, f.bytes)
        val filePct = if (f.bytes > 0) ((clamped * 100) / f.bytes).toInt().coerceIn(0, 100) else 0
        val overall = doneBefore + clamped
        val overallPct = ((overall * 100) / KwsModelConfig.TOTAL_BYTES).toInt().coerceIn(0, 100)
        onProgress(
            DownloadProgress(fileIndex, KwsModelConfig.FILES.size, f.name, filePct, overallPct, overall, KwsModelConfig.TOTAL_BYTES)
        )
    }

    /**
     * 폰에 직접 고른 파일로 설치 — 아래 어느 방식이든 허용:
     *  - 모델 파일 1~4개 (여러 개 한 번에 선택하거나, 한 개씩 여러 번 선택)
     *  - 같은 파일들을 담은 `.zip`
     *  각 파일은 크기 + SHA-256 을 검증한다.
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
            if (lower.endsWith(".zip")) {
                onStep("ZIP 압축 해제 중… (" + name + ")")
                handled += extractZip(app, uri, dir, onStep)
            } else {
                val target = KwsModelConfig.FILES.firstOrNull { f -> f.name == name || name.endsWith("/" + f.name) }
                if (target == null) {
                    onStep("건너뜀: " + name + " (전용 호출어 모델 파일 4개와 이름이 달라요)")
                    continue
                }
                onStep("복사 중… (" + target.name + ")")
                copyToModelFile(app, uri, dir, target, onStep)
                handled++
            }
        }
        if (handled == 0) {
            throw RuntimeException(
                "전용 호출어 모델 파일을 찾지 못했어요 — " + KwsModelConfig.FILES.joinToString(", ") { it.name } +
                    " 중 하나 이상, 또는 같은 파일들을 담은 .zip 을 골라 주세요"
            )
        }
        return completeIfReady(app)
    }

    private fun copyToModelFile(
        app: Context,
        uri: Uri,
        dir: File,
        target: KwsModelConfig.ModelFile,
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
                        if (done - lastReport >= 512 * 1024) {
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
        val sha = sha256File(part)
        if (!sha.equals(target.sha256, ignoreCase = true)) {
            part.delete()
            throw RuntimeException("파일이 올바르지 않아요: " + target.name + " — SHA-256 이 예상과 달라요")
        }
        replaceWithPart(dir, target, part)
    }

    private fun replaceWithPart(dir: File, target: KwsModelConfig.ModelFile, part: File) {
        val dest = File(dir, target.name)
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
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
                        val target = KwsModelConfig.FILES.firstOrNull { it.name == base } ?: continue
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
                        val sha = sha256File(part)
                        if (!sha.equals(target.sha256, ignoreCase = true)) {
                            part.delete()
                            throw RuntimeException("ZIP 안의 " + target.name + " — SHA-256 이 예상과 달라요")
                        }
                        replaceWithPart(dir, target, part)
                        count++
                    }
                }
            }
        } ?: throw RuntimeException("선택한 ZIP 파일을 열 수 없어요")
        if (count == 0) {
            throw RuntimeException(
                "ZIP 안에 전용 호출어 모델 파일 4개가 없어요 — " + KwsModelConfig.MODEL_NAME + " 파일인지 확인해 주세요"
            )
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
        val tokens = File(dir, KwsModelConfig.TOKENS_FILE)
        if (tokens.length() < 1000L || !tokens.readText(Charsets.UTF_8).contains("<blk>")) {
            tokens.delete()
            throw RuntimeException("tokens.txt 가 올바른 sherpa-onnx 단어 사전이 아니에요 — 다시 받아 주세요")
        }
        File(dir, READY_MARKER).writeText("ready " + KwsModelConfig.MODEL_NAME, Charsets.UTF_8)
        return "전용 호출어 모델 준비 완료 (약 8.9MB · " + KwsModelConfig.MODEL_NAME + ")"
    }

    /**
     * 설정의 호출어 목록 + 현재 민감도(threshold)로 keywords.txt 를 다시 만든다.
     * 모델 폴더가 준비되지 않았거나 등록할 호출어가 하나도 없으면 예외를 던진다.
     *
     * v3.5.5-wake114-eco: boost 추가 — 호출 감도 '작은 목소리'면 2.4(1.14 soft.txt), '기존'이면 2.0.
     */
    @Synchronized
    fun ensureKeywords(
        context: Context,
        wakeWords: List<String>,
        threshold: Float,
        boostValue: Float = KwsModelConfig.KEYWORD_BOOST,
        keywordsFileName: String = KwsModelConfig.KEYWORDS_FILE
    ): KeywordBuildResult {
        val app = context.applicationContext
        val dir = modelDir(app)
        if (!isReady(app)) {
            throw IllegalStateException("전용 호출어 모델이 아직 없어요 — 설정에서 '전용 호출어 모델 다운로드'를 눌러 주세요")
        }
        val tokenizer = KwsTokenizer.fromAssets(app)
        val lines = ArrayList<String>()
        val skipped = ArrayList<String>()
        val seen = HashSet<String>()
        val thr = KwsModelConfig.formatThreshold(threshold)
        val boost = String.format(Locale.US, "%.1f", boostValue)
        for (raw in wakeWords) {
            val word = raw.trim()
            if (word.isEmpty()) continue
            val name = KwsModelConfig.keywordName(word)
            if (name.isEmpty()) {
                skipped.add(word)
                continue
            }
            if (!seen.add(name)) continue
            val pieces = try {
                tokenizer.encode(word)
            } catch (t: Throwable) {
                emptyList()
            }
            if (!tokenizer.isValid(pieces)) {
                skipped.add(word)
                continue
            }
            lines.add(pieces.joinToString(" ") + " :" + boost + " #" + thr + " @" + name)
        }
        if (lines.isEmpty()) {
            throw IllegalStateException(
                "호출어를 전용 호출어 모델이 아는 한글로 바꿀 수 없어요 — 설정의 호출어를 한글 위주로 입력해 주세요" +
                    (if (skipped.isNotEmpty()) " (건너뜀: " + skipped.joinToString(", ") + ")" else "")
            )
        }
        val text = lines.joinToString("\n") + "\n"
        val dest = File(dir, keywordsFileName)
        val part = File(dir, keywordsFileName + ".part")
        try {
            FileOutputStream(part).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                try {
                    out.fd.sync()
                } catch (t: Throwable) {
                    // 무시
                }
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
        } catch (t: Throwable) {
            try {
                part.delete()
            } catch (t2: Throwable) {
                // 무시
            }
            throw RuntimeException("호출어 파일(keywords.txt)을 쓰지 못했어요: " + (t.message ?: t.javaClass.simpleName))
        }
        return KeywordBuildResult(lines, skipped)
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

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        val d = md.digest()
        val sb = StringBuilder(d.size * 2)
        for (b in d) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }
}
