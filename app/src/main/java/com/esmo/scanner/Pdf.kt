package com.esmo.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.min

object Pdf {
    enum class Q(@androidx.annotation.StringRes val label: Int, val max: Int) {
        LOW(R.string.q_low, 1100),
        MID(R.string.q_mid, 1800),
        HIGH(R.string.q_high, 2800),
    }

    fun safe(n: String) = n.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "ESMO" }

    fun exportDir(c: Context) = File(c.cacheDir, "exports").apply { mkdirs() }

    fun export(c: Context, d: Doc, q: Q, a4: Boolean, watermark: String): File {
        val out = File(exportDir(c), safe(d.name) + ".pdf")
        val pdf = PdfDocument()
        try {
            Store.files(d).forEachIndexed { i, f ->
                val b = Img.decode(f, q.max) ?: return@forEachIndexed
                val land = b.width > b.height
                val pw = if (a4 && land) 842 else 595
                val ph = if (a4) (if (land) 595 else 842) else (595f * b.height / b.width).toInt().coerceAtLeast(1)
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(pw, ph, i + 1).create())
                val cv = page.canvas
                val m = if (a4) 18f else 0f
                val s = min((pw - 2 * m) / b.width, (ph - 2 * m) / b.height)
                val w = b.width * s
                val h = b.height * s
                val l = (pw - w) / 2
                val t = (ph - h) / 2
                cv.drawColor(Color.WHITE)
                cv.drawBitmap(b, null, RectF(l, t, l + w, t + h), Paint(Paint.FILTER_BITMAP_FLAG))
                if (watermark.isNotBlank()) Img.drawWatermark(cv, pw.toFloat(), ph.toFloat(), watermark)
                pdf.finishPage(page)
                b.recycle()
            }
            FileOutputStream(out).use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        return out
    }

    private fun displayName(c: Context, u: Uri): String? = try {
        c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    } catch (e: Exception) {
        null
    }

    /** PDF → images: every page becomes an editable scanned page. */
    fun import(c: Context, u: Uri): Doc {
        val name = displayName(c, u)?.removeSuffix(".pdf")?.removeSuffix(".PDF") ?: c.getString(R.string.imported_pdf)
        val d = Store.create(name)
        try {
            importInto(c, u, d)
        } catch (e: Exception) {
            Store.delete(d)
            throw e
        }
        Store.save(d)
        return d
    }

    /** Appends every page of the PDF at [u] to [d]. */
    fun importInto(c: Context, u: Uri, d: Doc) {
        val pfd = c.contentResolver.openFileDescriptor(u, "r") ?: throw Exception(c.getString(R.string.err_open_file))
        pfd.use { fd ->
            val r = try {
                PdfRenderer(fd)
            } catch (e: SecurityException) {
                throw Exception(c.getString(R.string.err_pdf_protected))
            }
            try {
                for (i in 0 until r.pageCount) {
                    val p = r.openPage(i)
                    try {
                        val sc = 2.2f
                        val b = Bitmap.createBitmap((p.width * sc).toInt(), (p.height * sc).toInt(), Bitmap.Config.ARGB_8888)
                        b.eraseColor(Color.WHITE)
                        p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        Store.addBitmap(d, b)
                        b.recycle()
                    } finally {
                        p.close()
                    }
                }
            } finally {
                r.close()
            }
        }
    }

    /** Password-protects a PDF (AES-128). The same password opens and edits it. */
    fun protect(c: Context, f: File, password: String): File {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(c.applicationContext)
        val out = File(f.parentFile, f.nameWithoutExtension + " (locked).pdf")
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(f).use { doc ->
            val policy = com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy(
                password, password, com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission(),
            )
            policy.encryptionKeyLength = 128
            doc.protect(policy)
            doc.save(out)
        }
        return out
    }

    fun sizeLabel(f: File): String {
        val kb = f.length() / 1024.0
        return if (kb < 1024) "%.0f KB".format(kb) else "%.1f MB".format(kb / 1024)
    }

    fun print(c: Context, f: File, name: String) {
        val pm = c.getSystemService(Context.PRINT_SERVICE) as PrintManager
        pm.print(name, object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?, newAttributes: PrintAttributes?,
                cancellationSignal: CancellationSignal?, callback: PrintDocumentAdapter.LayoutResultCallback?, extras: Bundle?,
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback?.onLayoutCancelled(); return
                }
                val info = PrintDocumentInfo.Builder("${safe(name)}.pdf")
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).build()
                callback?.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>?, destination: ParcelFileDescriptor?,
                cancellationSignal: CancellationSignal?, callback: PrintDocumentAdapter.WriteResultCallback?,
            ) {
                try {
                    FileInputStream(f).use { i -> FileOutputStream(destination!!.fileDescriptor).use { o -> i.copyTo(o) } }
                    callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback?.onWriteFailed(e.message)
                }
            }
        }, null)
    }
}
