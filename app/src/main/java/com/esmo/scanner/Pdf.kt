package com.esmo.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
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
    /** Quality presets: longest image side in pixels and JPEG quality. */
    enum class Q(@androidx.annotation.StringRes val label: Int, val max: Int, val jpeg: Int) {
        LOW(R.string.q_low, 1200, 55),
        MID(R.string.q_mid, 1800, 75),
        HIGH(R.string.q_high, 2800, 90),
    }

    /** Size ladder used to reach a target file size (longest side, JPEG quality). */
    private val LADDER = listOf(
        2800 to 88, 2400 to 82, 2000 to 78, 1700 to 72, 1500 to 66, 1300 to 60,
        1150 to 54, 1000 to 48, 880 to 42, 760 to 36, 640 to 32,
    )

    fun safe(n: String) = n.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "ESMO" }

    fun exportDir(c: Context) = File(c.cacheDir, "exports").apply { mkdirs() }

    private fun jpegBytes(b: Bitmap, q: Int): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, q, bos)
        return bos.toByteArray()
    }

    private fun pageBitmap(f: File, maxDim: Int, watermark: String): Bitmap? {
        val b = Img.decode(f, maxDim) ?: return null
        if (watermark.isBlank()) return b
        return Img.watermarked(b, watermark)
    }

    /** Builds the PDF with JPEG-compressed page images (small files, like CamScanner). */
    private fun build(c: Context, d: Doc, out: File, maxDim: Int, jpegQ: Int, a4: Boolean, watermark: String) {
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(c.applicationContext)
        com.tom_roush.pdfbox.pdmodel.PDDocument().use { doc ->
            for (f in Store.files(d)) {
                val b = pageBitmap(f, maxDim, watermark) ?: continue
                val land = b.width > b.height
                val pw = if (a4 && land) 842f else 595f
                val ph = if (a4) (if (land) 595f else 842f) else 595f * b.height / b.width
                val page = com.tom_roush.pdfbox.pdmodel.PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle(pw, ph))
                doc.addPage(page)
                val img = com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory.createFromByteArray(doc, jpegBytes(b, jpegQ))
                val m = if (a4) 18f else 0f
                val s = min((pw - 2 * m) / b.width, (ph - 2 * m) / b.height)
                val w = b.width * s
                val h = b.height * s
                com.tom_roush.pdfbox.pdmodel.PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(img, (pw - w) / 2, (ph - h) / 2, w, h)
                }
                b.recycle()
            }
            doc.save(out)
        }
    }

    fun export(c: Context, d: Doc, q: Q, a4: Boolean, watermark: String): File {
        val out = File(exportDir(c), safe(d.name) + ".pdf")
        build(c, d, out, q.max, q.jpeg, a4, watermark)
        return out
    }

    /**
     * Compresses to at most [maxBytes]: estimates the size of each step of the ladder on a few
     * sample pages, builds the PDF at the best step that fits, and steps down if it is still too big.
     */
    fun exportTarget(c: Context, d: Doc, maxBytes: Long, a4: Boolean, watermark: String): File {
        val out = File(exportDir(c), safe(d.name) + ".pdf")
        val files = Store.files(d)
        if (files.isEmpty()) { build(c, d, out, 1000, 60, a4, watermark); return out }
        val sample = listOf(files.first(), files[files.size / 2], files.last()).distinct()
        var start = LADDER.lastIndex
        for ((i, step) in LADDER.withIndex()) {
            val avg = sample.sumOf { f -> pageBitmap(f, step.first, watermark)?.let { jpegBytes(it, step.second).size.toLong() } ?: 0L } / sample.size
            if (avg * files.size + 4000L * files.size <= maxBytes * 0.95) { start = i; break }
        }
        for (i in start..LADDER.lastIndex) {
            build(c, d, out, LADDER[i].first, LADDER[i].second, a4, watermark)
            if (out.length() <= maxBytes) return out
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
