package com.esmo.scanner

import android.graphics.Bitmap
import androidx.annotation.StringRes
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Filters. Each has a strength (0..1) controlled by a slider.
 * For most filters strength blends the effect over the original; for B&W it is ink darkness,
 * for ink removal it is how aggressively coloured ink is erased.
 */
enum class Filter(@StringRes val label: Int, val defaultStrength: Float) {
    ORIGINAL(R.string.f_original, 0f),
    NO_SHADOW(R.string.f_no_shadow, 1f),
    AI_SHADOW(R.string.f_ai_shadow, 1f),
    MAGIC(R.string.f_magic, 0.7f),
    ENHANCE(R.string.f_enhance, 0.6f),
    LIGHTEN(R.string.f_lighten, 0.5f),
    GRAY(R.string.f_gray, 0.6f),
    BW(R.string.f_bw, 0.5f),
    ECO(R.string.f_eco, 0.6f),
    NO_INK(R.string.f_no_ink, 0.6f),
    WHITEBOARD(R.string.f_whiteboard, 0.8f),
}

object Cv {
    var ready = false
        private set

    fun init() {
        ready = try {
            OpenCVLoader.initLocal()
        } catch (e: Throwable) {
            false
        }
    }

    private fun toMat(b: Bitmap): Mat {
        val src = if (b.config == Bitmap.Config.ARGB_8888) b else b.copy(Bitmap.Config.ARGB_8888, false)
        val m = Mat()
        Utils.bitmapToMat(src, m)
        Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2RGB)
        return m
    }

    private fun toBmp(m: Mat): Bitmap {
        val rgba = Mat()
        Imgproc.cvtColor(m, rgba, if (m.channels() == 1) Imgproc.COLOR_GRAY2RGBA else Imgproc.COLOR_RGB2RGBA)
        val b = Bitmap.createBitmap(m.cols(), m.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, b)
        rgba.release()
        return b
    }

    private fun odd(v: Int) = if (v % 2 == 0) v + 1 else v

    /**
     * Shadow removal by background normalisation: the paper's lighting is estimated at low resolution
     * (dilate removes the text, median blur smooths it), then every pixel is divided by it.
     * Shadows and uneven light become flat white paper while ink keeps its colour.
     */
    fun shadowFree(src: Mat): Mat {
        val sc = minOf(1.0, 700.0 / max(src.cols(), src.rows()))
        val small = Mat()
        Imgproc.resize(src, small, Size(), sc, sc, Imgproc.INTER_AREA)
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(7.0, 7.0))
        val planes = ArrayList<Mat>()
        val smallPlanes = ArrayList<Mat>()
        Core.split(src, planes)
        Core.split(small, smallPlanes)
        val out = ArrayList<Mat>()
        for (i in planes.indices) {
            val bg = Mat()
            Imgproc.dilate(smallPlanes[i], bg, kernel)
            Imgproc.medianBlur(bg, bg, 21)
            val bgFull = Mat()
            Imgproc.resize(bg, bgFull, planes[i].size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
            val d = Mat()
            Core.divide(planes[i], bgFull, d, 255.0)
            out.add(d)
            bg.release(); bgFull.release(); planes[i].release(); smallPlanes[i].release()
        }
        val res = Mat()
        Core.merge(out, res)
        out.forEach { it.release() }
        small.release()
        return res
    }

    private fun blend(a: Mat, b: Mat, s: Float): Mat {
        val o = Mat()
        Core.addWeighted(a, 1.0 - s, b, s.toDouble(), 0.0, o)
        return o
    }

    private fun gray(m: Mat): Mat {
        val g = Mat()
        Imgproc.cvtColor(m, g, Imgproc.COLOR_RGB2GRAY)
        return g
    }

    private fun boostSaturation(m: Mat, k: Double): Mat {
        val hsv = Mat()
        Imgproc.cvtColor(m, hsv, Imgproc.COLOR_RGB2HSV)
        val ch = ArrayList<Mat>()
        Core.split(hsv, ch)
        ch[1].convertTo(ch[1], -1, k, 0.0)
        Core.merge(ch, hsv)
        val out = Mat()
        Imgproc.cvtColor(hsv, out, Imgproc.COLOR_HSV2RGB)
        hsv.release(); ch.forEach { it.release() }
        return out
    }

    fun apply(b: Bitmap, f: Filter, strength: Float): Bitmap {
        if (f == Filter.ORIGINAL || !ready) return b
        val s = strength.coerceIn(0f, 1f)
        val src = toMat(b)
        val res: Mat = when (f) {
            Filter.ORIGINAL -> src.clone()
            Filter.NO_SHADOW -> {
                val sf = shadowFree(src); val r = blend(src, sf, s); sf.release(); r
            }
            Filter.AI_SHADOW -> {
                val ai = toMat(AiShadow.run(b)); val r = blend(src, ai, s); ai.release(); r
            }
            Filter.MAGIC -> {
                val sf = shadowFree(src)
                val c = Mat()
                sf.convertTo(c, -1, 1.0 + 0.6 * s, -60.0 * s)
                val r = boostSaturation(c, 1.0 + 0.6 * s)
                sf.release(); c.release(); r
            }
            Filter.ENHANCE -> {
                val c = Mat(); src.convertTo(c, -1, 1.0 + 0.6 * s, -35.0 * s); c
            }
            Filter.LIGHTEN -> {
                // Lifts dim light and grey shadows while keeping the colours (shadow-free + gentle brighten).
                val sf = shadowFree(src)
                val c = Mat(); sf.convertTo(c, -1, 1.0, 18.0 * s)
                val r = blend(src, c, s); sf.release(); c.release(); r
            }
            Filter.GRAY -> {
                val sf = shadowFree(src); val g = gray(sf)
                val c = Mat(); g.convertTo(c, -1, 1.0 + 0.5 * s, -40.0 * s)
                sf.release(); g.release(); c
            }
            Filter.BW -> {
                val sf = shadowFree(src); val g = gray(sf)
                val block = odd(max(15, src.cols() / 40))
                val c = Mat()
                // Higher strength = lower C = more ink kept (darker, bolder text)
                Imgproc.adaptiveThreshold(
                    g, c, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY,
                    block, 4.0 + 26.0 * (1.0 - s),
                )
                sf.release(); g.release(); c
            }
            Filter.ECO -> {
                val sf = shadowFree(src); val g = gray(sf)
                val c = Mat(); g.convertTo(c, -1, 1.0 - 0.35 * s, 110.0 * s)
                sf.release(); g.release(); c
            }
            Filter.NO_INK -> removeHandwriting(src, s)
            Filter.WHITEBOARD -> {
                // Whiteboards, slides and screens: flat white background, vivid marker colours, less glare.
                val sf = shadowFree(src)
                val c = Mat(); sf.convertTo(c, -1, 1.0 + 0.5 * s, -60.0 * s)
                val r = boostSaturation(c, 1.0 + 0.9 * s)
                sf.release(); c.release(); r
            }
        }
        val out = toBmp(res)
        src.release(); res.release()
        return out
    }

    /**
     * Handwriting removal. Coloured pen is found by saturation. Dark pen is found per connected
     * shape: printed glyphs are small and similar in height, handwriting forms big or sparse shapes
     * (circles, ticks, scribbles). Long straight horizontal/vertical runs (tables, underlines) are
     * protected. Strength = how aggressive.
     */
    private fun removeHandwriting(src: Mat, s: Float): Mat {
        val sf = shadowFree(src)
        val hsv = Mat()
        Imgproc.cvtColor(sf, hsv, Imgproc.COLOR_RGB2HSV)
        val color = Mat()
        Core.inRange(hsv, Scalar(0.0, 110.0 - 85.0 * s, 30.0), Scalar(180.0, 255.0, 255.0), color)
        hsv.release()

        val sc = minOf(1.0, 1800.0 / max(sf.cols(), sf.rows()))
        val g = gray(sf)
        val gs = Mat()
        Imgproc.resize(g, gs, Size(), sc, sc, Imgproc.INTER_AREA)
        g.release()
        val cs = Mat()
        Imgproc.resize(color, cs, gs.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
        val ink = Mat()
        Imgproc.threshold(gs, ink, 0.0, 255.0, Imgproc.THRESH_BINARY_INV or Imgproc.THRESH_OTSU)
        gs.release()
        ink.setTo(Scalar(0.0), cs)
        cs.release()

        val len = max(40, ink.cols() / 12).toDouble()
        val hl = Mat(); val vl = Mat()
        Imgproc.morphologyEx(ink, hl, Imgproc.MORPH_OPEN, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(len, 1.0)))
        Imgproc.morphologyEx(ink, vl, Imgproc.MORPH_OPEN, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, len)))
        val lines = Mat()
        Core.bitwise_or(hl, vl, lines)
        hl.release(); vl.release()
        Imgproc.dilate(lines, lines, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
        val notLines = Mat()
        Core.bitwise_not(lines, notLines)
        Core.bitwise_and(ink, notLines, ink)
        notLines.release()

        val lab = Mat(); val st = Mat(); val cen = Mat()
        val n = Imgproc.connectedComponentsWithStats(ink, lab, st, cen, 8, org.opencv.core.CvType.CV_32S)
        val dt = Mat()
        Imgproc.distanceTransform(ink, dt, Imgproc.DIST_L2, 3)
        val w = ink.cols(); val h = ink.rows()
        val labA = IntArray(w * h); lab.get(0, 0, labA)
        val dtA = FloatArray(w * h); dt.get(0, 0, dtA)
        val stA = IntArray(n * 5); st.get(0, 0, stA)
        lab.release(); st.release(); cen.release(); dt.release(); ink.release()

        val maxDt = FloatArray(n)
        for (p in labA.indices) { val l = labA[p]; if (l > 0 && dtA[p] > maxDt[l]) maxDt[l] = dtA[p] }
        val heights = (1 until n).filter { stA[it * 5 + 4] > 15 }.map { stA[it * 5 + 3] }.sorted()
        val med = if (heights.isEmpty()) 20.0 else heights[heights.size / 2].toDouble()
        val remove = BooleanArray(n)
        for (i in 1 until n) {
            val cw = stA[i * 5 + 2]; val ch = stA[i * 5 + 3]; val a = stA[i * 5 + 4]
            if (a < 15) continue
            val sw = maxOf(1.0, 2.0 * maxDt[i])
            val fill = a.toDouble() / (cw * ch)
            val straight = (ch <= 3 * sw && cw > 8 * sw) || (cw <= 3 * sw && ch > 8 * sw)
            if (straight) continue
            val big = ch > (2.6 - 1.2 * s) * med || cw > (9.0 - 4.0 * s) * med
            val sparse = fill < 0.12 + 0.08 * s && maxOf(cw, ch) > 1.5 * med
            if (big || sparse) remove[i] = true
        }
        val mb = ByteArray(w * h)
        for (p in labA.indices) if (remove[labA[p]]) mb[p] = -1
        val maskS = Mat(h, w, org.opencv.core.CvType.CV_8UC1)
        maskS.put(0, 0, mb)
        val mask = Mat()
        Imgproc.resize(maskS, mask, sf.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
        val linesF = Mat()
        Imgproc.resize(lines, linesF, sf.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
        maskS.release(); lines.release()
        Core.bitwise_or(mask, color, mask)
        val k = odd((5 / sc).toInt())
        Imgproc.dilate(mask, mask, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(k.toDouble(), k.toDouble())))
        mask.setTo(Scalar(0.0), linesF)
        sf.setTo(Scalar(255.0, 255.0, 255.0), mask)
        mask.release(); linesF.release(); color.release()
        return sf
    }

    /** Multiplies the page by a smooth per-pixel RGB gain map computed at low resolution (HWC floats). */
    fun applyGain(b: Bitmap, gain: FloatArray, w: Int, h: Int): Bitmap {
        if (!ready) return b
        val g = Mat(h, w, org.opencv.core.CvType.CV_32FC3)
        g.put(0, 0, gain)
        Imgproc.GaussianBlur(g, g, Size(0.0, 0.0), 1.5)
        val src = toMat(b)
        val gf = Mat()
        Imgproc.resize(g, gf, src.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        val f = Mat()
        src.convertTo(f, org.opencv.core.CvType.CV_32FC3)
        Core.multiply(f, gf, f)
        val out = Mat()
        f.convertTo(out, org.opencv.core.CvType.CV_8UC3)
        val r = toBmp(out)
        g.release(); src.release(); gf.release(); f.release(); out.release()
        return r
    }

    private fun smooth(a: FloatArray, k: Int): FloatArray {
        val r = k / 2
        val med = FloatArray(a.size) { i ->
            val lo = maxOf(0, i - r); val hi = minOf(a.size - 1, i + r)
            val w = a.copyOfRange(lo, hi + 1); w.sort(); w[w.size / 2]
        }
        return FloatArray(a.size) { i ->
            var s = 0f; var n = 0
            for (j in i - r..i + r) { val jj = j.coerceIn(0, a.size - 1); s += med[jj]; n++ }
            s / n
        }
    }

    /**
     * Book page flattening: finds the curved top and bottom edges of the paper (pages bulge near
     * the fold) and remaps every column so both edges become straight. Text lines straighten with them.
     */
    fun flattenBook(b: Bitmap): Bitmap {
        if (!ready) return b
        return try {
            val src = toMat(b)
            val w = src.cols(); val h = src.rows()
            val sc = minOf(1.0, 800.0 / max(w, h))
            val small = Mat()
            Imgproc.resize(src, small, Size(), sc, sc, Imgproc.INTER_AREA)
            val g = gray(small); small.release()
            Imgproc.GaussianBlur(g, g, Size(0.0, 0.0), 3.0)
            val m = Mat()
            Imgproc.threshold(g, m, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            g.release()
            Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(15.0, 15.0)))
            val sw = m.cols(); val sh = m.rows()
            val arr = ByteArray(sw * sh); m.get(0, 0, arr); m.release()
            val lim = (sh * 0.3).toInt()
            val top = FloatArray(sw); val bot = FloatArray(sw)
            for (x in 0 until sw) {
                var t = 0
                for (y in 0 until lim) if (arr[y * sw + x].toInt() != 0) { t = y; break }
                var bt = sh - 1
                for (y in sh - 1 downTo sh - lim) if (arr[y * sw + x].toInt() != 0) { bt = y; break }
                top[x] = t.toFloat(); bot[x] = bt.toFloat()
            }
            val k = (maxOf(5, sw / 60)) or 1
            val ts = smooth(top, k); val bs = smooth(bot, k)
            if (ts.max() - ts.min() < 0.01f * sh && bs.max() - bs.min() < 0.01f * sh) { src.release(); return b }
            val heights = FloatArray(sw) { bs[it] - ts[it] }.sorted()
            val ohS = heights[heights.size / 2].toInt().coerceAtLeast(10)
            // Maps at analysis size (in full-resolution pixel units), then resized natively.
            val mx = FloatArray(ohS * sw); val my = FloatArray(ohS * sw)
            for (yy in 0 until ohS) {
                val t = yy.toFloat() / (ohS - 1)
                for (x in 0 until sw) {
                    mx[yy * sw + x] = (x / sc).toFloat()
                    my[yy * sw + x] = ((ts[x] + t * (bs[x] - ts[x])) / sc).toFloat()
                }
            }
            val mapXs = Mat(ohS, sw, org.opencv.core.CvType.CV_32FC1); mapXs.put(0, 0, mx)
            val mapYs = Mat(ohS, sw, org.opencv.core.CvType.CV_32FC1); mapYs.put(0, 0, my)
            val oh = (ohS / sc).toInt()
            val mapX = Mat(); val mapY = Mat()
            Imgproc.resize(mapXs, mapX, Size(w.toDouble(), oh.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
            Imgproc.resize(mapYs, mapY, Size(w.toDouble(), oh.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
            mapXs.release(); mapYs.release()
            val out = Mat()
            Imgproc.remap(src, out, mapX, mapY, Imgproc.INTER_CUBIC, org.opencv.core.Core.BORDER_REPLICATE)
            val r = toBmp(out)
            src.release(); out.release(); mapX.release(); mapY.release()
            r
        } catch (e: Throwable) {
            b
        }
    }

    /** Column (x in pixels) of a book's centre fold: the darkest smoothed column in the middle third. */
    fun gutterX(b: Bitmap): Int {
        if (!ready) return b.width / 2
        return try {
            val m = toMat(b)
            val g = gray(m); m.release()
            val col = Mat()
            Core.reduce(g, col, 0, Core.REDUCE_AVG, org.opencv.core.CvType.CV_32F)
            g.release()
            val arr = FloatArray(col.cols()); col.get(0, 0, arr); col.release()
            val win = maxOf(3, arr.size / 100)
            val lo = (arr.size * 0.38).toInt(); val hi = (arr.size * 0.62).toInt()
            var bestX = arr.size / 2; var bestV = Float.MAX_VALUE
            for (x in lo..hi) {
                var sum = 0f; var cnt = 0
                for (k in x - win..x + win) if (k in arr.indices) { sum += arr[k]; cnt++ }
                val v = sum / cnt
                if (v < bestV) { bestV = v; bestX = x }
            }
            bestX
        } catch (e: Throwable) {
            b.width / 2
        }
    }

    /** Smart erase: fills the given rectangles (pixels) from the surrounding paper. */
    fun inpaint(b: Bitmap, rects: List<android.graphics.Rect>): Bitmap {
        if (!ready || rects.isEmpty()) return b
        val m = toMat(b)
        val mask = Mat.zeros(m.rows(), m.cols(), org.opencv.core.CvType.CV_8UC1)
        for (r in rects) Imgproc.rectangle(mask, Point(r.left.toDouble(), r.top.toDouble()), Point(r.right.toDouble(), r.bottom.toDouble()), Scalar(255.0), -1)
        val out = Mat()
        org.opencv.photo.Photo.inpaint(m, mask, out, 7.0, org.opencv.photo.Photo.INPAINT_TELEA)
        val r = toBmp(out)
        m.release(); mask.release(); out.release()
        return r
    }

    /**
     * Corner position (normalised 0..1) from one heatmap: the blob above 0.3 with the most total
     * heat (not just the biggest), refined to its heat-weighted centre. Busy, colourful pages can
     * produce weak secondary blobs; the true corner carries the most heat.
     */
    fun heatPeak(heat: FloatArray, offset: Int, w: Int, h: Int): Pair<Float, Float>? {
        val m = Mat(h, w, org.opencv.core.CvType.CV_8UC1)
        val bin = ByteArray(w * h)
        for (i in 0 until w * h) if (heat[offset + i] >= 0.3f) bin[i] = 1
        m.put(0, 0, bin)
        val lab = Mat()
        val n = Imgproc.connectedComponents(m, lab)
        m.release()
        if (n <= 1) { lab.release(); return null }
        val la = IntArray(w * h); lab.get(0, 0, la); lab.release()
        val sum = DoubleArray(n); val sx = DoubleArray(n); val sy = DoubleArray(n)
        for (i in 0 until w * h) {
            val l = la[i]
            if (l > 0) {
                val v = heat[offset + i].toDouble()
                sum[l] += v; sx[l] += v * (i % w); sy[l] += v * (i / w)
            }
        }
        var best = 1
        for (l in 2 until n) if (sum[l] > sum[best]) best = l
        if (sum[best] <= 0) return null
        return Pair(((sx[best] / sum[best] + 0.5) / w).toFloat(), ((sy[best] / sum[best] + 0.5) / h).toFloat())
    }

    /** A usable page outline: convex, clockwise-ish, and covering at least 5% of the frame. */
    fun validQuad(q: FloatArray): Boolean {
        if (q.size != 8 || q.any { it < -0.05f || it > 1.05f || it.isNaN() }) return false
        for (i in q.indices) q[i] = q[i].coerceIn(0f, 1f)
        var sign = 0
        var area = 0f
        for (i in 0 until 4) {
            val ax = q[2 * i]; val ay = q[2 * i + 1]
            val bx = q[2 * ((i + 1) % 4)]; val by = q[2 * ((i + 1) % 4) + 1]
            val cx = q[2 * ((i + 2) % 4)]; val cy = q[2 * ((i + 2) % 4) + 1]
            val cross = (bx - ax) * (cy - by) - (by - ay) * (cx - bx)
            val s = if (cross > 0) 1 else if (cross < 0) -1 else 0
            if (s != 0) { if (sign == 0) sign = s else if (s != sign) return false }
            area += ax * by - bx * ay
        }
        return kotlin.math.abs(area) / 2 >= 0.05f
    }

    /** Applies a UVDoc sampling grid ([2, gh, gw], values -1..1) to flatten the page at full resolution. */
    fun remapGrid(b: Bitmap, grid: FloatArray, gw: Int, gh: Int): Bitmap {
        if (!ready) return b
        val src = toMat(b)
        val w = src.cols(); val h = src.rows()
        val gx = Mat(gh, gw, org.opencv.core.CvType.CV_32FC1); gx.put(0, 0, grid.copyOfRange(0, gw * gh))
        val gy = Mat(gh, gw, org.opencv.core.CvType.CV_32FC1); gy.put(0, 0, grid.copyOfRange(gw * gh, 2 * gw * gh))
        val mx = Mat(); val my = Mat()
        Imgproc.resize(gx, mx, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Imgproc.resize(gy, my, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Core.add(mx, Scalar(1.0), mx); Core.multiply(mx, Scalar((w - 1) / 2.0), mx)
        Core.add(my, Scalar(1.0), my); Core.multiply(my, Scalar((h - 1) / 2.0), my)
        val out = Mat()
        Imgproc.remap(src, out, mx, my, Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        val r = toBmp(out)
        src.release(); gx.release(); gy.release(); mx.release(); my.release(); out.release()
        return r
    }

    /**
     * Counts similar round-ish objects (pipes, coins, boxes seen end-on...). Objects are separated from
     * the background (Otsu, both polarities considered), holes filled, then each object is found as a
     * peak of the distance transform so touching objects are still counted separately.
     * Returns centres normalised 0..1. Sensitivity 0..1 (higher = more objects).
     */
    fun countObjects(b: Bitmap, sens: Float): List<Pair<Float, Float>> {
        if (!ready) return emptyList()
        return try {
            val src = toMat(b)
            val sc = minOf(1.0, 1400.0 / max(src.cols(), src.rows()))
            val small = Mat(); Imgproc.resize(src, small, Size(), sc, sc, Imgproc.INTER_AREA); src.release()
            val g = gray(small); small.release()
            Imgproc.GaussianBlur(g, g, Size(0.0, 0.0), 2.0)
            val m = Mat()
            Imgproc.threshold(g, m, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            g.release()
            if (Core.countNonZero(m) > m.total() / 2) Core.bitwise_not(m, m)
            Imgproc.morphologyEx(m, m, Imgproc.MORPH_CLOSE, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
            // fill holes (rings become discs)
            val ff = m.clone()
            val fm = Mat.zeros(m.rows() + 2, m.cols() + 2, org.opencv.core.CvType.CV_8UC1)
            Imgproc.floodFill(ff, fm, Point(0.0, 0.0), Scalar(255.0))
            Core.bitwise_not(ff, ff); Core.bitwise_or(m, ff, m); ff.release(); fm.release()
            Imgproc.morphologyEx(m, m, Imgproc.MORPH_OPEN, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
            val dt = Mat(); Imgproc.distanceTransform(m, dt, Imgproc.DIST_L2, 5)
            val lab = Mat(); val st = Mat(); val cen = Mat()
            val n = Imgproc.connectedComponentsWithStats(m, lab, st, cen)
            val areas = (1 until n).map { st.get(it, Imgproc.CC_STAT_AREA)[0] }.filter { it > 30 }.sorted()
            lab.release(); st.release(); cen.release(); m.release()
            if (areas.isEmpty()) { dt.release(); return emptyList() }
            val r = kotlin.math.sqrt(areas[areas.size / 2] / Math.PI)
            val k = odd(maxOf(3, (r * (1.4 - 0.6 * sens)).toInt())).toDouble()
            val dil = Mat(); Imgproc.dilate(dt, dil, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(k, k)))
            val w = dt.cols(); val h = dt.rows()
            val dA = FloatArray(w * h); dt.get(0, 0, dA)
            val mA = FloatArray(w * h); dil.get(0, 0, mA)
            dt.release(); dil.release()
            val minV = (r * (0.55 - 0.3 * sens)).toFloat()
            val peaks = Mat.zeros(h, w, org.opencv.core.CvType.CV_8UC1)
            val pb = ByteArray(w * h)
            for (i in dA.indices) if (dA[i] >= mA[i] - 1e-3f && dA[i] > minV) pb[i] = 1
            peaks.put(0, 0, pb)
            val l2 = Mat(); val s2 = Mat(); val c2 = Mat()
            val n2 = Imgproc.connectedComponentsWithStats(peaks, l2, s2, c2)
            val pts = ArrayList<Pair<Double, Double>>()
            val minD = (0.8 * r) * (0.8 * r)
            for (i in 1 until n2) {
                val x = c2.get(i, 0)[0]; val y = c2.get(i, 1)[0]
                if (pts.all { (it.first - x) * (it.first - x) + (it.second - y) * (it.second - y) > minD }) pts.add(x to y)
            }
            peaks.release(); l2.release(); s2.release(); c2.release()
            pts.map { (it.first / w).toFloat() to (it.second / h).toFloat() }
        } catch (e: Throwable) {
            emptyList()
        }
    }

    /**
     * Snaps an approximate page outline (from the AI) onto the real paper edges. Each side is moved
     * within a small band to the position that maximises edge strength x colour difference between
     * just-inside and just-outside the line (so printed lines, tables and pictures inside the page are
     * ignored: both of their sides are "page"). Corners are the intersections of the refined sides.
     * A side only moves if it is clearly better; a corner never jumps outside the search band.
     */
    fun refineQuad(b: Bitmap, q: FloatArray): FloatArray {
        if (!ready) return q
        return try {
            val src = toMat(b)
            val sc = minOf(1.0, 1000.0 / max(src.cols(), src.rows()))
            val small = Mat(); Imgproc.resize(src, small, Size(), sc, sc, Imgproc.INTER_AREA); src.release()
            val w = small.cols(); val h = small.rows()
            val g = gray(small); val gf = Mat(); g.convertTo(gf, org.opencv.core.CvType.CV_32F); g.release()
            Imgproc.GaussianBlur(gf, gf, Size(0.0, 0.0), 1.2)
            val col = Mat(); small.convertTo(col, org.opencv.core.CvType.CV_32FC3); small.release()
            Imgproc.GaussianBlur(col, col, Size(0.0, 0.0), 1.5)
            val gxM = Mat(); val gyM = Mat()
            Imgproc.Sobel(gf, gxM, org.opencv.core.CvType.CV_32F, 1, 0, 3)
            Imgproc.Sobel(gf, gyM, org.opencv.core.CvType.CV_32F, 0, 1, 3)
            val gx = FloatArray(w * h); gxM.get(0, 0, gx)
            val gy = FloatArray(w * h); gyM.get(0, 0, gy)
            val ca = FloatArray(w * h * 3); col.get(0, 0, ca)
            gf.release(); col.release(); gxM.release(); gyM.release()

            fun bil(a: FloatArray, x: Float, y: Float): Float {
                val x0 = x.toInt().coerceIn(0, w - 2); val y0 = y.toInt().coerceIn(0, h - 2)
                val fx = (x - x0).coerceIn(0f, 1f); val fy = (y - y0).coerceIn(0f, 1f)
                val i = y0 * w + x0
                return a[i] * (1 - fx) * (1 - fy) + a[i + 1] * fx * (1 - fy) + a[i + w] * (1 - fx) * fy + a[i + w + 1] * fx * fy
            }
            fun bilC(x: Float, y: Float, ch: Int): Float {
                val x0 = x.toInt().coerceIn(0, w - 2); val y0 = y.toInt().coerceIn(0, h - 2)
                val fx = (x - x0).coerceIn(0f, 1f); val fy = (y - y0).coerceIn(0f, 1f)
                val i = (y0 * w + x0) * 3 + ch
                return ca[i] * (1 - fx) * (1 - fy) + ca[i + 3] * fx * (1 - fy) + ca[i + 3 * w] * (1 - fx) * fy + ca[i + 3 * w + 3] * fx * fy
            }
            val kk = maxOf(4f, 0.008f * minOf(w, h))
            val n = 48
            fun score(ax: Float, ay: Float, bx: Float, by: Float): Float {
                val dx = bx - ax; val dy = by - ay
                val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
                val nx = -dy / len; val ny = dx / len
                var grad = 0f
                val diff = FloatArray(3)
                for (k in 0 until n) {
                    val t = 0.08f + 0.84f * k / (n - 1)
                    val x = ax + dx * t; val y = ay + dy * t
                    grad += kotlin.math.abs(bil(gx, x, y) * nx + bil(gy, x, y) * ny)
                    for (ch in 0 until 3) diff[ch] += bilC(x + nx * kk, y + ny * kk, ch) - bilC(x - nx * kk, y - ny * kk, ch)
                }
                val con = kotlin.math.sqrt(diff[0] * diff[0] + diff[1] * diff[1] + diff[2] * diff[2]) / n
                return grad / n * con
            }
            val px = FloatArray(8) { if (it % 2 == 0) q[it] * w else q[it] * h }
            val r = maxOf(4, (0.04f * minOf(w, h)).toInt())
            val lines = Array(4) { FloatArray(4) }
            for (i in 0 until 4) {
                val ax = px[2 * i]; val ay = px[2 * i + 1]
                val bx = px[2 * ((i + 1) % 4)]; val by = px[2 * ((i + 1) % 4) + 1]
                val dx = bx - ax; val dy = by - ay
                val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1e-3f)
                val nx = -dy / len; val ny = dx / len
                val base = score(ax, ay, bx, by)
                var best = base; var b0 = 0f; var b1 = 0f
                var d0 = -r
                while (d0 <= r) {
                    var d1 = -r
                    while (d1 <= r) {
                        val v = score(ax + nx * d0, ay + ny * d0, bx + nx * d1, by + ny * d1)
                        if (v > best) { best = v; b0 = d0.toFloat(); b1 = d1.toFloat() }
                        d1 += 2
                    }
                    d0 += 2
                }
                val c0 = b0; val c1 = b1
                var f0 = c0 - 2f
                while (f0 <= c0 + 2f) {
                    var f1 = c1 - 2f
                    while (f1 <= c1 + 2f) {
                        val v = score(ax + nx * f0, ay + ny * f0, bx + nx * f1, by + ny * f1)
                        if (v > best) { best = v; b0 = f0; b1 = f1 }
                        f1 += 0.5f
                    }
                    f0 += 0.5f
                }
                if (best < base * 1.15f) { b0 = 0f; b1 = 0f }
                lines[i] = floatArrayOf(ax + nx * b0, ay + ny * b0, bx + nx * b1, by + ny * b1)
            }
            val out = FloatArray(8)
            for (i in 0 until 4) {
                val l1 = lines[(i + 3) % 4]; val l2 = lines[i]
                val rx = l1[2] - l1[0]; val ry = l1[3] - l1[1]
                val sx = l2[2] - l2[0]; val sy = l2[3] - l2[1]
                val den = rx * sy - ry * sx
                var cx = px[2 * i]; var cy = px[2 * i + 1]
                if (kotlin.math.abs(den) > 1e-6f) {
                    val t = ((l2[0] - l1[0]) * sy - (l2[1] - l1[1]) * sx) / den
                    val ix = l1[0] + t * rx; val iy = l1[1] + t * ry
                    if (kotlin.math.hypot(ix - cx, iy - cy) <= r * 1.5f) { cx = ix; cy = iy }
                }
                out[2 * i] = (cx / w).coerceIn(0f, 1f); out[2 * i + 1] = (cy / h).coerceIn(0f, 1f)
            }
            if (validQuad(out)) out else q
        } catch (e: Throwable) {
            q
        }
    }

    private fun hullOf(c: MatOfPoint): MatOfPoint {
        val idx = MatOfInt()
        Imgproc.convexHull(c, idx)
        val pts = c.toArray()
        val h = MatOfPoint(*idx.toArray().map { pts[it] }.toTypedArray())
        idx.release()
        return h
    }

    /** Fraction of the quad's perimeter that lies on detected edges (rejects "shortcut" shapes). */
    private fun support(q: Array<Point>, edge: ByteArray, w: Int, h: Int): Double {
        var tot = 0
        var hit = 0
        for (i in 0 until 4) {
            val a = q[i]
            val b = q[(i + 1) % 4]
            val n = maxOf(8, (maxOf(abs(b.x - a.x), abs(b.y - a.y)) / 3).toInt())
            for (k in 0 until n) {
                val t = 0.05 + 0.9 * k / (n - 1)
                val x = (a.x + (b.x - a.x) * t).toInt()
                val y = (a.y + (b.y - a.y) * t).toInt()
                tot++
                if (x in 0 until w && y in 0 until h && edge[y * w + x].toInt() != 0) hit++
            }
        }
        return if (tot == 0) 0.0 else hit.toDouble() / tot
    }

    /**
     * Finds the paper's four corners. Several edge maps (grey at 3 sensitivities + per-colour) are
     * searched; every convex 4-sided candidate is scored by area x edge-support so the outline must
     * follow real edges. Returns tl,tr,br,bl normalised 0..1, or null.
     */
    fun detect(b: Bitmap): FloatArray? {
        PageAi.detect(b)?.let { return refineQuad(b, it) }
        if (!ready) return null
        return try {
            detectInner(b)
        } catch (e: Throwable) {
            null
        }
    }

    private fun detectInner(b: Bitmap): FloatArray? {
        val src = toMat(b)
        val sc = 640.0 / max(src.cols(), src.rows())
        val small = Mat()
        Imgproc.resize(src, small, Size(), sc, sc, Imgproc.INTER_AREA)
        src.release()
        return detectSmall(small).also { small.release() }
    }

    /**
     * Live detection on a small greyscale camera frame (already upright). Cheaper than [detect]:
     * grey edges only. Returns tl,tr,br,bl normalised, or null.
     */
    fun detectGray(g: Mat): FloatArray? {
        if (!ready) return null
        return try {
            detectSmall(g)
        } catch (e: Throwable) {
            null
        }
    }

    private fun detectSmall(small: Mat): FloatArray? {
        val w = small.cols()
        val h = small.rows()
        val minArea = w * h * 0.12
        val blurred = Mat()
        Imgproc.GaussianBlur(small, blurred, Size(5.0, 5.0), 0.0)
        val g = if (blurred.channels() == 1) blurred.clone() else gray(blurred)
        val maps = ArrayList<Mat>()
        for ((lo, hi) in listOf(20.0 to 60.0, 40.0 to 120.0, 75.0 to 200.0)) {
            val e = Mat(); Imgproc.Canny(g, e, lo, hi); maps.add(e)
        }
        if (blurred.channels() == 3) {
            val ch = ArrayList<Mat>()
            Core.split(blurred, ch)
            val ce = Mat.zeros(h, w, org.opencv.core.CvType.CV_8UC1)
            for (c in ch) {
                val e = Mat(); Imgproc.Canny(c, e, 30.0, 100.0); Core.max(ce, e, ce); e.release(); c.release()
            }
            maps.add(ce)
        }
        blurred.release()
        val all = Mat.zeros(h, w, org.opencv.core.CvType.CV_8UC1)
        for (m in maps) Core.max(all, m, all)
        Imgproc.dilate(all, all, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
        val edgeBytes = ByteArray(w * h)
        all.get(0, 0, edgeBytes)
        all.release()

        val k = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        val k3 = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        var best: Array<Point>? = null
        var bestScore = -1.0
        for (e in maps) {
            Imgproc.morphologyEx(e, e, Imgproc.MORPH_CLOSE, k)
            Imgproc.dilate(e, e, k3)
            val contours = ArrayList<MatOfPoint>()
            Imgproc.findContours(e, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours) {
                val hull = hullOf(c)
                if (Imgproc.contourArea(hull) < minArea) { hull.release(); continue }
                for (shape in listOf(c, hull)) {
                    val c2 = MatOfPoint2f(*shape.toArray())
                    val peri = Imgproc.arcLength(c2, true)
                    for (eps in doubleArrayOf(0.01, 0.015, 0.02, 0.03, 0.04, 0.05)) {
                        val ap = MatOfPoint2f()
                        Imgproc.approxPolyDP(c2, ap, eps * peri, true)
                        if (ap.total() == 4L) {
                            val pts = ap.toArray()
                            if (Imgproc.isContourConvex(MatOfPoint(*pts))) {
                                val area = Imgproc.contourArea(ap)
                                val m = 3
                                val onBorder = pts.count { it.x <= m || it.y <= m || it.x >= w - 1 - m || it.y >= h - 1 - m }
                                if (area >= minArea && onBorder < 3) {
                                    val sp = support(pts, edgeBytes, w, h)
                                    if (sp >= 0.75) {
                                        val score = area * sp * sp * sp * sp
                                        if (score > bestScore) { bestScore = score; best = pts }
                                    }
                                }
                            }
                            ap.release()
                            break
                        }
                        ap.release()
                    }
                    c2.release()
                }
                hull.release()
            }
        }
        maps.forEach { it.release() }
        g.release()
        val p = best ?: return null
        val o = order(p.toList())
        return floatArrayOf(
            (o[0].x / w).toFloat(), (o[0].y / h).toFloat(), (o[1].x / w).toFloat(), (o[1].y / h).toFloat(),
            (o[2].x / w).toFloat(), (o[2].y / h).toFloat(), (o[3].x / w).toFloat(), (o[3].y / h).toFloat(),
        ).map { it.coerceIn(0f, 1f) }.toFloatArray()
    }

    val FULL = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

    private fun order(p: List<Point>): List<Point> {
        val tl = p.minBy { it.x + it.y }
        val br = p.maxBy { it.x + it.y }
        val tr = p.minBy { it.y - it.x }
        val bl = p.maxBy { it.y - it.x }
        return listOf(tl, tr, br, bl)
    }

    private fun dist(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

    /** Perspective-crops [b] to the quad (tl,tr,br,bl normalised 0..1, in the given order). */
    fun warpNorm(b: Bitmap, q: FloatArray): Bitmap {
        if (!ready || q.size != 8 || q.contentEquals(FULL)) return b
        val o = (0 until 4).map { Point(q[2 * it] * b.width.toDouble(), q[2 * it + 1] * b.height.toDouble()) }
        val w = max(dist(o[0], o[1]), dist(o[3], o[2]))
        val h = max(dist(o[0], o[3]), dist(o[1], o[2]))
        if (w < 50 || h < 50) return b
        val srcPts = MatOfPoint2f(*o.toTypedArray())
        val dstPts = MatOfPoint2f(Point(0.0, 0.0), Point(w - 1, 0.0), Point(w - 1, h - 1), Point(0.0, h - 1))
        val m = Imgproc.getPerspectiveTransform(srcPts, dstPts)
        val src = toMat(b)
        val out = Mat()
        Imgproc.warpPerspective(src, out, m, Size(w, h), Imgproc.INTER_CUBIC)
        val r = toBmp(out)
        src.release(); out.release(); m.release()
        return r
    }

    /** Detect + crop; returns the original if no page edges are found. */
    fun autoCrop(b: Bitmap): Bitmap = try {
        detect(b)?.let { warpNorm(b, it) } ?: b
    } catch (e: Throwable) {
        b
    }
}
