package com.esmo.scanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

enum class Filter(val label: String) {
    ORIGINAL("الأصلي"),
    MAGIC("ألوان سحرية"),
    ENHANCE("تحسين تلقائي"),
    LIGHTEN("تفتيح"),
    GRAY("رمادي"),
    BW("أبيض وأسود"),
    ECO("توفير الحبر"),
}

object Img {
    private fun sample(w: Int, h: Int, maxDim: Int): Int {
        var s = 1
        while (w / (s * 2) >= maxDim || h / (s * 2) >= maxDim) s *= 2
        return s
    }

    fun decode(f: File, maxDim: Int): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = sample(o.outWidth, o.outHeight, maxDim) }
        return BitmapFactory.decodeFile(f.path, opts)
    }

    fun loadUri(c: Context, u: Uri, maxDim: Int = 3000): Bitmap? {
        val cr = c.contentResolver
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = sample(o.outWidth, o.outHeight, maxDim) }
        var b = cr.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val rot = try {
            cr.openInputStream(u)?.use { ExifInterface(it).rotationDegrees } ?: 0
        } catch (e: Exception) {
            0
        }
        if (rot != 0) b = rotate(b, rot.toFloat())
        return b
    }

    fun rotate(b: Bitmap, deg: Float): Bitmap =
        Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg) }, true)

    fun saveJpeg(b: Bitmap, f: File, q: Int = 90) {
        f.parentFile?.mkdirs()
        FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.JPEG, q, it) }
    }

    fun savePng(b: Bitmap, f: File) {
        f.parentFile?.mkdirs()
        FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun withMatrix(b: Bitmap, m: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(m) }
        Canvas(out).drawBitmap(b, 0f, 0f, p)
        return out
    }

    private fun contrast(c: Float, br: Float) = ColorMatrix(
        floatArrayOf(
            c, 0f, 0f, 0f, br,
            0f, c, 0f, 0f, br,
            0f, 0f, c, 0f, br,
            0f, 0f, 0f, 1f, 0f,
        )
    )

    private fun sat(s: Float, then: ColorMatrix) = ColorMatrix().apply {
        setSaturation(s)
        postConcat(then)
    }

    fun apply(b: Bitmap, f: Filter): Bitmap = when (f) {
        Filter.ORIGINAL -> b
        Filter.MAGIC -> withMatrix(b, sat(1.45f, contrast(1.45f, -28f)))
        Filter.ENHANCE -> withMatrix(b, contrast(1.3f, -18f))
        Filter.LIGHTEN -> withMatrix(b, contrast(1.1f, 35f))
        Filter.GRAY -> withMatrix(b, sat(0f, contrast(1.25f, -12f)))
        Filter.BW -> threshold(b)
        Filter.ECO -> withMatrix(b, sat(0f, contrast(0.7f, 95f)))
    }

    private fun lum(c: Int) =
        ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f

    /** Adaptive black & white: compares each pixel with a blurred background estimate, so shadows don't turn black. */
    fun threshold(b: Bitmap): Bitmap {
        val w = b.width
        val h = b.height
        val small = Bitmap.createScaledBitmap(b, max(1, w / 24), max(1, h / 24), true)
        val bg = Bitmap.createScaledBitmap(small, w, h, true)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        val brow = IntArray(w)
        for (y in 0 until h) {
            b.getPixels(row, 0, w, 0, y, w, 1)
            bg.getPixels(brow, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                row[x] = if (lum(row[x]) < lum(brow[x]) * 0.82f) Color.BLACK else Color.WHITE
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        small.recycle()
        bg.recycle()
        return out
    }

    /** Puts the front and back of an ID card on one A4 page. */
    fun idCard(a: Bitmap, b: Bitmap): Bitmap {
        val W = 2480
        val H = 3508
        val out = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        val p = Paint(Paint.FILTER_BITMAP_FLAG)
        fun place(x: Bitmap, top: Int) {
            val s = min(W * 0.7f / x.width, H * 0.4f / x.height)
            val w = x.width * s
            val h = x.height * s
            val l = (W - w) / 2
            val t = top + (H / 2 - h) / 2
            c.drawBitmap(x, null, RectF(l, t, l + w, t + h), p)
        }
        place(a, 0)
        place(b, H / 2)
        return out
    }

    /** corner: 0 bottom-right, 1 bottom-left, 2 top-right, 3 top-left. scale = signature width / page width. */
    fun stamp(page: Bitmap, sig: Bitmap, corner: Int, scale: Float): Bitmap {
        val out = page.copy(Bitmap.Config.ARGB_8888, true)
        val c = Canvas(out)
        val w = page.width * scale
        val h = w * sig.height / sig.width
        val m = page.width * 0.05f
        val l = if (corner % 2 == 0) page.width - m - w else m
        val t = if (corner < 2) page.height - m - h else m
        c.drawBitmap(sig, null, RectF(l, t, l + w, t + h), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    fun signature(strokes: List<List<PointF>>, color: Int, width: Float): Bitmap? {
        val pts = strokes.flatten()
        if (pts.isEmpty()) return null
        val pad = width * 2
        val minX = pts.minOf { it.x } - pad
        val minY = pts.minOf { it.y } - pad
        val w = (pts.maxOf { it.x } + pad - minX).toInt().coerceAtLeast(1)
        val h = (pts.maxOf { it.y } + pad - minY).toInt().coerceAtLeast(1)
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.translate(-minX, -minY)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = width
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (s in strokes) {
            if (s.size < 2) continue
            val path = Path()
            path.moveTo(s[0].x, s[0].y)
            for (i in 1 until s.size) path.lineTo(s[i].x, s[i].y)
            c.drawPath(path, p)
        }
        return b
    }

    fun drawWatermark(c: Canvas, w: Float, h: Float, text: String) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 110, 110, 110)
            textSize = w / 14f
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        c.save()
        c.rotate(-35f, w / 2, h / 2)
        var y = -h * 0.2f
        while (y < h * 1.2f) {
            c.drawText(text, w / 2, y, p)
            y += p.textSize * 3
        }
        c.restore()
    }
}
