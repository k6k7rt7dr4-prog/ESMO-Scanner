package com.esmo.scanner

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

object Share {
    fun uri(c: Context, f: File): Uri = FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", f)

    fun files(c: Context, files: List<File>, mime: String) {
        if (files.isEmpty()) return
        val i = if (files.size == 1) {
            Intent(Intent.ACTION_SEND).apply { type = mime; putExtra(Intent.EXTRA_STREAM, uri(c, files[0])) }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files.map { uri(c, it) }))
            }
        }
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        c.startActivity(Intent.createChooser(i, c.getString(R.string.share_via)))
    }

    fun text(c: Context, t: String) {
        val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, t) }
        c.startActivity(Intent.createChooser(i, c.getString(R.string.share_text)))
    }

    /** Saves to Pictures/ESMO-Scanner (images) or Download/ESMO-Scanner (PDF, TXT). */
    fun saveToMedia(c: Context, f: File, name: String, mime: String, image: Boolean): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    (if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/ESMO-Scanner"
                )
            }
            val col = if (image) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val u = c.contentResolver.insert(col, v) ?: throw Exception("insert failed")
            c.contentResolver.openOutputStream(u)?.use { o -> f.inputStream().use { it.copyTo(o) } }
            true
        } else {
            @Suppress("DEPRECATION")
            val base = Environment.getExternalStoragePublicDirectory(
                if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS
            )
            val dir = File(base, "ESMO-Scanner").apply { mkdirs() }
            val out = File(dir, name)
            f.copyTo(out, true)
            MediaScannerConnection.scanFile(c, arrayOf(out.path), arrayOf(mime), null)
            true
        }
    } catch (e: Exception) {
        false
    }
}
