package com.jini.voice

import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

internal fun MainActivity.attachmentName(uri: Uri): String {
    val display = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null
        }
    }.getOrNull().orEmpty().substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() }.trim()
    val ext = when (runCatching { contentResolver.getType(uri) }.getOrNull()?.substringBefore(";")?.trim()?.lowercase()) {
        "application/pdf" -> "pdf"
        "text/csv","application/csv","application/vnd.ms-excel","text/comma-separated-values" -> "csv"
        "text/tab-separated-values" -> "tsv"
        else -> "txt"
    }
    return DocumentName.select(display, uri.lastPathSegment.orEmpty(), ext)

}

@Suppress("DEPRECATION")
internal fun sharedStreams(source: Intent): List<Uri> {
    val streams = linkedSetOf<Uri>()
    when (source.action) {
        Intent.ACTION_SEND -> source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { streams.add(it) }
        Intent.ACTION_SEND_MULTIPLE -> source.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { streams.addAll(it) }
        else -> return emptyList()
    }
    source.clipData?.let { clip ->
        require(clip.itemCount <= 6)
        repeat(clip.itemCount) { i -> clip.getItemAt(i).uri?.let { streams.add(it) } }
    }
    require(streams.size in 1..6 && streams.all { it.scheme=="content" })
    return streams.toList()
}

internal fun MainActivity.shareScreen() {
    val root = findViewById<android.view.View>(android.R.id.content)
    if (root.width<=0 || root.height<=0) return
    val ratio = minOf(1f,2400f/maxOf(root.width,root.height))
    val image = Bitmap.createBitmap((ratio*root.width).toInt().coerceAtLeast(1),
        (ratio*root.height).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
    val canvas=Canvas(image)
    canvas.drawColor(android.graphics.Color.WHITE)
    canvas.scale(ratio,ratio)
    root.draw(canvas)
    Thread {
        val uri = try {
            val dir=File(cacheDir,"shared_screens").apply { mkdirs() }
            dir.listFiles()?.filter { System.currentTimeMillis()-it.lastModified()>86400000L }?.forEach { it.delete() }
            val file=File.createTempFile("Jini-", ".png",dir)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
            FileProvider.getUriForFile(this,packageName+".screens",file)
        } catch (_:Exception) { null } finally { image.recycle() }
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                try {
                    val send=Intent(Intent.ACTION_SEND).apply {
                        type="image/png"
                        putExtra(Intent.EXTRA_STREAM,requireNotNull(uri))
                        clipData=ClipData.newUri(contentResolver,"지니 화면",requireNotNull(uri))
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(send,"지니 화면 공유"))
                } catch (_:Exception) { Toast.makeText(this,"화면을 공유할 수 없어요.",Toast.LENGTH_SHORT).show() }
            }
        }
    }.start()
}
