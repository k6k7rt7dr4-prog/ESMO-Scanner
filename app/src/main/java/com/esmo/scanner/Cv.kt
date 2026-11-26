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
    MAGIC(R.string.f_magic, 0.7f),
    ENHANCE(R.string.f_enhance, 0.6f),
    LIGHTEN(R.string.f_lighten, 0.5f),
    GRAY(R.string.f_gray, 0.6f),
    BW(R.string.f_bw, 0.5f),
    ECO(R.string.f_eco, 0.6f),
    NO_INK(R.string.f_no_ink, 0.6f),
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
                val c = Mat(); src.convertTo(c, -1, 1.0 + 0.1 * s, 90.0 * s); c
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
            Filter.NO_INK -> {
                // Erases coloured ink (blue/red/green pen) and keeps black print.
                val sf = shadowFree(src)
                val hsv = Mat(); Imgproc.cvtColor(sf, hsv, Imgproc.COLOR_RGB2HSV)
                val mask = Mat()
                val minSat = 110.0 - 85.0 * s
                Core.inRange(hsv, Scalar(0.0, minSat, 30.0), Scalar(180.0, 255.0, 255.0), mask)
                Imgproc.dilate(mask, mask, Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(5.0, 5.0)))
                sf.setTo(Scalar(255.0, 255.0, 255.0), mask)
                hsv.release(); mask.release(); sf
            }
        }
        val out = toBmp(res)
        src.release(); res.release()
        return out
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
        val w = small.cols()
        val h = small.rows()
        val minArea = w * h * 0.12
        Imgproc.GaussianBlur(small, small, Size(5.0, 5.0), 0.0)
        val g = gray(small)
        val maps = ArrayList<Mat>()
        for ((lo, hi) in listOf(20.0 to 60.0, 40.0 to 120.0, 75.0 to 200.0)) {
            val e = Mat(); Imgproc.Canny(g, e, lo, hi); maps.add(e)
        }
        val ch = ArrayList<Mat>()
        Core.split(small, ch)
        val ce = Mat.zeros(h, w, org.opencv.core.CvType.CV_8UC1)
        for (c in ch) {
            val e = Mat(); Imgproc.Canny(c, e, 30.0, 100.0); Core.max(ce, e, ce); e.release(); c.release()
        }
        maps.add(ce)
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
        small.release(); g.release()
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
