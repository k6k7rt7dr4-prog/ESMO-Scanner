package com.esmo.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint

/**
 * Lays out imported Word/Excel/text content on A4 pages (150 dpi) with proper Arabic shaping and
 * right-to-left paragraphs (Android's text engine), so the result becomes a normal ESMO document.
 */
object DocRender {
    private const val PW = 1240
    private const val PH = 1754
    private const val M = 90

    private class Pager {
        val pages = ArrayList<Bitmap>()
        lateinit var c: Canvas
        var y = 0f
        init { newPage() }
        fun newPage() {
            val b = Bitmap.createBitmap(PW, PH, Bitmap.Config.ARGB_8888)
            b.eraseColor(Color.WHITE)
            pages.add(b); c = Canvas(b); y = M.toFloat()
        }
        val bottom get() = (PH - M).toFloat()
    }

    private fun layout(text: CharSequence, paint: TextPaint, width: Int): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, width.coerceAtLeast(20))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setLineSpacing(0f, 1.15f)
            .build()

    /** Draws a laid-out paragraph line by line so long paragraphs flow across pages. */
    private fun drawFlow(p: Pager, l: StaticLayout, x: Float) {
        for (i in 0 until l.lineCount) {
            val top = l.getLineTop(i).toFloat()
            val bot = l.getLineBottom(i).toFloat()
            if (p.y + (bot - top) > p.bottom) p.newPage()
            p.c.save()
            p.c.translate(x, p.y - top)
            p.c.clipRect(0f, top, l.width.toFloat(), bot)
            l.draw(p.c)
            p.c.restore()
            p.y += bot - top
        }
    }

    private fun drawTable(p: Pager, rows: List<List<String>>, paint: TextPaint) {
        val cols = rows.maxOfOrNull { it.size } ?: return
        if (cols == 0) return
        val avail = PW - 2 * M
        val weight = FloatArray(cols) { c -> rows.maxOf { (it.getOrNull(c) ?: "").length.coerceIn(3, 40) }.toFloat() }
        val total = weight.sum()
        val widths = IntArray(cols) { (avail * weight[it] / total).toInt().coerceAtLeast(40) }
        val border = Paint().apply { color = Color.rgb(150, 150, 150); style = Paint.Style.STROKE; strokeWidth = 1.5f }
        val pad = 8
        for (row in rows) {
            val ls = (0 until cols).map { layout(row.getOrNull(it) ?: "", paint, widths[it] - 2 * pad) }
            val h = (ls.maxOf { it.height } + 2 * pad).toFloat().coerceAtMost(p.bottom - M)
            if (p.y + h > p.bottom) p.newPage()
            var x = M.toFloat()
            for (i in 0 until cols) {
                p.c.drawRect(x, p.y, x + widths[i], p.y + h, border)
                p.c.save()
                p.c.translate(x + pad, p.y + pad)
                p.c.clipRect(0f, 0f, (widths[i] - 2 * pad).toFloat(), h - 2 * pad)
                ls[i].draw(p.c)
                p.c.restore()
                x += widths[i]
            }
            p.y += h
        }
        p.y += 16
    }

    fun blocks(blocks: List<OfficeImport.Block>): List<Bitmap> {
        val p = Pager()
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 27f }
        val cell = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 23f }
        for (b in blocks) when (b) {
            is OfficeImport.Para -> {
                if (b.text.isBlank()) { p.y += 18; if (p.y > p.bottom) p.newPage(); continue }
                drawFlow(p, layout(b.text, body, PW - 2 * M), M.toFloat())
                p.y += 10
            }
            is OfficeImport.Table -> drawTable(p, b.rows, cell)
        }
        return p.pages
    }

    fun sheets(sheets: List<Pair<String, List<List<String>>>>): List<Bitmap> {
        val p = Pager()
        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 34f; typeface = Typeface.DEFAULT_BOLD }
        val cell = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 21f }
        sheets.forEachIndexed { i, (name, rows) ->
            if (i > 0) p.newPage()
            drawFlow(p, layout(name, title, PW - 2 * M), M.toFloat())
            p.y += 12
            drawTable(p, rows.take(3000), cell)
        }
        return p.pages
    }

    /** All pages stacked into one tall image (for chat apps), JPEG-friendly RGB_565, height-capped. */
    fun longImage(files: List<java.io.File>): Bitmap? {
        val maxH = 16000
        val dims = files.mapNotNull { f ->
            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.path, o)
            if (o.outWidth > 0) Triple(f, o.outWidth, o.outHeight) else null
        }
        if (dims.isEmpty()) return null
        val gap = 16
        var w = 1080
        fun totalH(width: Int) = dims.sumOf { (_, ow, oh) -> (oh.toLong() * width / ow).toInt() } + gap * (dims.size - 1)
        while (totalH(w) > maxH && w > 300) w -= 60
        val out = Bitmap.createBitmap(w, totalH(w).coerceAtMost(maxH), Bitmap.Config.RGB_565)
        val c = Canvas(out)
        c.drawColor(Color.rgb(230, 230, 230))
        var y = 0f
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for ((f, ow, oh) in dims) {
            val h = oh.toFloat() * w / ow
            val b = Img.decode(f, w * 2) ?: continue
            c.drawBitmap(b, null, android.graphics.RectF(0f, y, w.toFloat(), y + h), paint)
            b.recycle()
            y += h + gap
            if (y >= out.height) break
        }
        return out
    }
}
