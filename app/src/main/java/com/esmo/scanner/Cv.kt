package com.esmo.scanner

import android.graphics.Bitmap
import androidx.annotation.StringRes
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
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

    /** Finds the paper's four corners (largest convex quadrilateral). Returns null if none found. */
    fun detect(b: Bitmap): List<Point>? {
        if (!ready) return null
        val src = toMat(b)
        val sc = 500.0 / max(src.cols(), src.rows())
        val small = Mat()
        Imgproc.resize(src, small, Size(), sc, sc, Imgproc.INTER_AREA)
        val g = gray(small)
        Imgproc.GaussianBlur(g, g, Size(5.0, 5.0), 0.0)
        val edges = Mat()
        Imgproc.Canny(g, edges, 40.0, 140.0)
        Imgproc.dilate(edges, edges, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(edges, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        val minArea = small.cols() * small.rows() * 0.2
        var best: List<Point>? = null
        var bestArea = 0.0
        for (c in contours) {
            val area = Imgproc.contourArea(c)
            if (area < minArea || area <= bestArea) continue
            val c2 = MatOfPoint2f(*c.toArray())
            val ap = MatOfPoint2f()
            Imgproc.approxPolyDP(c2, ap, 0.02 * Imgproc.arcLength(c2, true), true)
            if (ap.total() == 4L && Imgproc.isContourConvex(MatOfPoint(*ap.toArray()))) {
                best = ap.toArray().map { Point(it.x / sc, it.y / sc) }
                bestArea = area
            }
        }
        src.release(); small.release(); g.release(); edges.release()
        return best
    }

    private fun order(p: List<Point>): List<Point> {
        val tl = p.minBy { it.x + it.y }
        val br = p.maxBy { it.x + it.y }
        val tr = p.minBy { it.y - it.x }
        val bl = p.maxBy { it.y - it.x }
        return listOf(tl, tr, br, bl)
    }

    private fun dist(a: Point, b: Point) = hypot(a.x - b.x, a.y - b.y)

    fun warp(b: Bitmap, pts: List<Point>): Bitmap {
        val o = order(pts)
        val w = max(dist(o[0], o[1]), dist(o[3], o[2]))
        val h = max(dist(o[0], o[3]), dist(o[1], o[2]))
        if (w < 50 || h < 50) return b
        val srcPts = MatOfPoint2f(*o.toTypedArray())
        val dstPts = MatOfPoint2f(Point(0.0, 0.0), Point(w - 1, 0.0), Point(w - 1, h - 1), Point(0.0, h - 1))
        val m = Imgproc.getPerspectiveTransform(srcPts, dstPts)
        val src = toMat(b)
        val out = Mat()
        Imgproc.warpPerspective(src, out, m, Size(w, h), Imgproc.INTER_LINEAR)
        val r = toBmp(out)
        src.release(); out.release(); m.release()
        return r
    }

    /** Detect + crop; returns the original if no page edges are found. */
    fun autoCrop(b: Bitmap): Bitmap = try {
        detect(b)?.let { warp(b, it) } ?: b
    } catch (e: Throwable) {
        b
    }
}
