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

    /** Removes page borders (table, book edge, curled corner) after filtering. Set from Prefs. */
    @Volatile var cleanEdges = true

    private fun pct(g8: Mat, p: Double): Double {
        val sc = minOf(1.0, 400.0 / max(g8.cols(), g8.rows()))
        val s = Mat(); Imgproc.resize(g8, s, Size(), sc, sc, Imgproc.INTER_AREA)
        val buf = ByteArray((s.total() * s.channels()).toInt()); s.get(0, 0, buf); s.release()
        val h = IntArray(256); for (v in buf) h[v.toInt() and 255]++
        val target = p / 100.0 * buf.size
        var acc = 0
        for (i in 0 until 256) { acc += h[i]; if (acc >= target) return i.toDouble() }
        return 255.0
    }

    private fun f32(m: Mat): Mat { val o = Mat(); m.convertTo(o, org.opencv.core.CvType.CV_32F); return o }
    private fun c3(m1: Mat): Mat { val o = Mat(); Core.merge(listOf(m1, m1, m1), o); return o }
    /** clip(a*x+b, 0, 1) on a float mat. */
    private fun ramp(x: Mat, a: Double, b: Double): Mat {
        val o = Mat(); x.convertTo(o, -1, a, b)
        Core.min(o, Scalar(1.0), o); Core.max(o, Scalar(0.0), o); return o
    }
    /** a + w*(b-a), all CV_32FC3 (w may be 1-channel). Result 8U. */
    private fun mix(a: Mat, b: Mat, w1: Mat): Mat {
        val w = if (w1.channels() == 1) c3(w1) else w1
        val d = Mat(); Core.subtract(b, a, d); Core.multiply(d, w, d); Core.add(a, d, d)
        val o = Mat(); d.convertTo(o, org.opencv.core.CvType.CV_8U); d.release(); if (w !== w1) w.release(); return o
    }

    private fun ell(k: Int) = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(k.toDouble(), k.toDouble()))
    private fun ramp(v: Float, a: Float, b: Float) = (v * a + b).coerceIn(0f, 1f)
    private fun pctF(a: FloatArray, p: Double): Float {
        if (a.isEmpty()) return 0f
        val c = a.copyOf(); c.sort()
        return c[((c.size - 1) * p / 100.0).toInt()]
    }
    private fun bytes(m: Mat): ByteArray { val b = ByteArray((m.total() * m.channels()).toInt()); m.get(0, 0, b); return b }
    private fun floats(m: Mat): FloatArray { val b = FloatArray((m.total() * m.channels()).toInt()); m.get(0, 0, b); return b }
    private fun mask8(w: Int, h: Int, v: ByteArray): Mat { val m = Mat(h, w, org.opencv.core.CvType.CV_8U); m.put(0, 0, v); return m }
    private fun maskF(w: Int, h: Int, v: FloatArray): Mat { val m = Mat(h, w, org.opencv.core.CvType.CV_32F); m.put(0, 0, v); return m }

    /** out = a + (b - a) * w / 255, all 8-bit (w single channel). Keeps full-resolution work in 8 bits to save memory. */
    private fun lerp8(a: Mat, b: Mat, w1: Mat): Mat {
        val w = if (a.channels() == 3) c3(w1) else w1
        val full = Mat(w.size(), w.type(), Scalar.all(255.0))
        val inv = Mat(); Core.subtract(full, w, inv); full.release()
        val t1 = Mat(); Core.multiply(a, inv, t1, 1.0 / 255.0)
        val t2 = Mat(); Core.multiply(b, w, t2, 1.0 / 255.0)
        val o = Mat(); Core.add(t1, t2, o)
        inv.release(); t1.release(); t2.release(); if (w !== w1) w.release()
        return o
    }

    /**
     * Which parts of the lighting map are pictures (keep as they are) rather than shadows (remove).
     * Works on the text-free paper map [fine] at ~700 px. A picture is: very dark (black clothes, ink fills),
     * or a darker area closed off from the paper by sharp edges, or a darker area with a different colour
     * next to sharp edges. A shadow fades softly into the paper and keeps the paper's colour, so it stays
     * reachable from bright paper without crossing a sharp edge. Long, thin, weakly coloured blobs are the
     * edges of shadows and are dropped; highlighter marks are strongly coloured and kept.
     */
    private fun pictureMask(fine: Mat): Mat {
        val w = fine.cols(); val h = fine.rows(); val n = w * h
        val fb = bytes(fine)
        val gMat = gray(fine); val gb = bytes(gMat)
        val r = FloatArray(n)
        val P = max(1f, pctF(FloatArray(n) { (gb[it].toInt() and 255).toFloat() }, 85.0))
        for (i in 0 until n) r[i] = (gb[i].toInt() and 255) / P
        // paper colour (normalised RGB of bright areas)
        val cr = ArrayList<Float>(); val cg = ArrayList<Float>(); val cb = ArrayList<Float>()
        for (i in 0 until n step 3) if (r[i] >= 0.9f) {
            val R = (fb[i * 3].toInt() and 255).toFloat(); val G = (fb[i * 3 + 1].toInt() and 255).toFloat(); val B = (fb[i * 3 + 2].toInt() and 255).toFloat()
            val m = max(1f, (R + G + B) / 3f); cr.add(R / m); cg.add(G / m); cb.add(B / m)
        }
        val ref = floatArrayOf(
            if (cr.isEmpty()) 1f else pctF(cr.toFloatArray(), 50.0),
            if (cg.isEmpty()) 1f else pctF(cg.toFloatArray(), 50.0),
            if (cb.isEmpty()) 1f else pctF(cb.toFloatArray(), 50.0),
        )
        // sharp edges of the paper map
        val grad = Mat(); Imgproc.morphologyEx(gMat, grad, Imgproc.MORPH_GRADIENT, ell(5))
        val barrier = Mat(); Imgproc.threshold(grad, barrier, 0.10 * P, 1.0, Imgproc.THRESH_BINARY)
        Imgproc.dilate(barrier, barrier, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0)))
        val bb = bytes(barrier)
        val near = Mat(); Imgproc.dilate(barrier, near, ell(31)); val nb = bytes(near)
        // areas reachable from bright paper without crossing a sharp edge
        val one = Mat(barrier.size(), barrier.type(), Scalar(1.0))
        val free = Mat(); Core.subtract(one, barrier, free); one.release()
        val lab = Mat(); val nl = Imgproc.connectedComponents(free, lab, 4, org.opencv.core.CvType.CV_32S)
        val li = IntArray(n); lab.get(0, 0, li)
        val good = BooleanArray(nl)
        for (i in 0 until n) if (r[i] >= 0.9f && bb[i].toInt() == 0) good[li[i]] = true
        good[0] = false
        val pm = ByteArray(n)
        for (i in 0 until n) {
            val reach = bb[i].toInt() == 0 && good[li[i]]
            val R = (fb[i * 3].toInt() and 255).toFloat(); val G = (fb[i * 3 + 1].toInt() and 255).toFloat(); val B = (fb[i * 3 + 2].toInt() and 255).toFloat()
            val m = max(1f, (R + G + B) / 3f)
            val chd = maxOf(abs(R / m - ref[0]), abs(G / m - ref[1]), abs(B / m - ref[2]))
            val pic = r[i] < 0.33f || (!reach && r[i] < 0.85f) || (r[i] < 0.75f && chd > 0.08f && nb[i].toInt() != 0)
            if (pic) pm[i] = 1
        }
        val photo = mask8(w, h, pm)
        Imgproc.morphologyEx(photo, photo, Imgproc.MORPH_CLOSE, ell(5))
        Imgproc.dilate(photo, photo, ell(5))
        // drop long thin weakly coloured blobs (shadow edges)
        val st = Mat(); val cen = Mat(); val lab2 = Mat()
        val nc = Imgproc.connectedComponentsWithStats(photo, lab2, st, cen, 8, org.opencv.core.CvType.CV_32S)
        if (nc > 1) {
            val dist = Mat(); Imgproc.distanceTransform(photo, dist, Imgproc.DIST_L2, 3)
            val df = floats(dist)
            val hsv = Mat(); Imgproc.cvtColor(fine, hsv, Imgproc.COLOR_RGB2HSV); val hb = bytes(hsv)
            val l2 = IntArray(n); lab2.get(0, 0, l2)
            val mx = FloatArray(nc); val ss = DoubleArray(nc)
            for (i in 0 until n) { val l = l2[i]; if (l > 0) { if (df[i] > mx[l]) mx[l] = df[i]; ss[l] += (hb[i * 3 + 1].toInt() and 255).toDouble() } }
            val keep = BooleanArray(nc)
            for (l in 1 until nc) {
                val area = st.get(l, Imgproc.CC_STAT_AREA)[0]
                val elong = area / (Math.PI * max(1f, mx[l]).let { it * it })
                val sat = ss[l] / max(1.0, area)
                keep[l] = !(elong > 4.5 && sat < 45.0)
            }
            val out = ByteArray(n) { if (l2[it] > 0 && keep[l2[it]]) 1 else 0 }
            photo.put(0, 0, out)
            dist.release(); hsv.release()
        }
        listOf(gMat, grad, barrier, near, free, lab, st, cen, lab2).forEach { it.release() }
        return photo
    }

    /**
     * Shadow removal by background normalisation, built to leave no trace of the shadow:
     * 1. Noise is removed first (stronger inside shadows), so the brightening does not amplify it.
     * 2. The paper's lighting map is made by a closing (removes the ink without moving the edges of shadows,
     *    so there is no band along a shadow's edge).
     * 3. Pictures are told apart from shadows ([pictureMask]); under pictures the lighting is rebuilt from the
     *    surrounding paper, so photos and black clothes keep their real colours.
     * 4. The page is divided by the lighting map, the text inside former shadows is darkened back to the same
     *    black as the rest, and the colour that the shadow left on the paper is neutralised.
     */
    fun shadowFree(src: Mat): Mat {
        val W = src.cols(); val H = src.rows()
        val den = Mat(); Imgproc.bilateralFilter(src, den, 5, 12.0, 5.0)
        val sc = minOf(1.0, 700.0 / max(W, H))
        val small = Mat(); Imgproc.resize(den, small, Size(), sc, sc, Imgproc.INTER_AREA)
        val fine = Mat()
        Imgproc.morphologyEx(small, fine, Imgproc.MORPH_CLOSE, ell(13))
        Imgproc.medianBlur(fine, fine, 7)
        val w = fine.cols(); val h = fine.rows()
        val photo = pictureMask(fine)
        // lighting under pictures, from the surrounding paper (32-block grid, paper-only averages, inpainted)
        val portrait = h >= w
        val gw = if (portrait) max(4, Math.round(32.0 * w / h).toInt()) else 32
        val gh = if (portrait) 32 else max(4, Math.round(32.0 * h / w).toInt())
        val nonp = Mat(); photo.convertTo(nonp, org.opencv.core.CvType.CV_32F, -1.0, 1.0)
        val fineF = f32(fine)
        val nonp3 = c3(nonp)
        val weighted = Mat(); Core.multiply(fineF, nonp3, weighted)
        val num = Mat(); Imgproc.resize(weighted, num, Size(gw.toDouble(), gh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val dd = Mat(); Imgproc.resize(nonp, dd, Size(gw.toDouble(), gh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val ddc = Mat(); Core.max(dd, Scalar(1e-3), ddc)
        val dd3 = c3(ddc)
        val gridF = Mat(); Core.divide(num, dd3, gridF)
        val grid = Mat(); gridF.convertTo(grid, org.opencv.core.CvType.CV_8U)
        val ddv = floats(dd)
        val badB = ByteArray(gw * gh) { if (ddv[it] < 0.25f) 1 else 0 }
        val nBad = badB.count { it.toInt() == 1 }
        val coarseG = Mat()
        if (nBad > 0 && nBad < gw * gh * 0.9) {
            val mk = mask8(gw, gh, badB)
            org.opencv.photo.Photo.inpaint(grid, mk, coarseG, 3.0, org.opencv.photo.Photo.INPAINT_TELEA); mk.release()
        } else grid.copyTo(coarseG)
        val coarse = Mat(); Imgproc.resize(coarseG, coarse, fine.size(), 0.0, 0.0, Imgproc.INTER_CUBIC)
        Imgproc.GaussianBlur(coarse, coarse, Size(0.0, 0.0), 6.0)
        val coarseF = f32(coarse)
        val t = Mat(); photo.convertTo(t, org.opencv.core.CvType.CV_32F)
        Imgproc.GaussianBlur(t, t, Size(0.0, 0.0), 3.0)
        val t3 = c3(t)
        val bg = Mat(); Core.subtract(coarseF, fineF, bg); Core.multiply(bg, t3, bg); Core.add(fineF, bg, bg)
        Imgproc.GaussianBlur(bg, bg, Size(0.0, 0.0), 1.5)
        // how deep in shadow each place is: 0 = full light, 1 = deep shadow (never inside pictures)
        val bgg = Mat(); Imgproc.cvtColor(bg, bgg, Imgproc.COLOR_RGB2GRAY)
        val bv = floats(bgg); val tv = floats(t)
        val P2 = max(1f, pctF(bv, 85.0))
        val shadeV = FloatArray(bv.size) { ramp(bv[it] / P2, -1f / 0.45f, 0.92f / 0.45f) * (1f - tv[it]) * 255f }
        val shadeS = maskF(w, h, shadeV)
        listOf(small, fine, photo, nonp, fineF, nonp3, weighted, num, dd, ddc, dd3, gridF, grid, coarseG, coarse, coarseF, t, t3, bgg)
            .forEach { it.release() }
        // full resolution, 8-bit
        val bg8s = Mat(); bg.convertTo(bg8s, org.opencv.core.CvType.CV_8U); bg.release()
        val bgFull = Mat(); Imgproc.resize(bg8s, bgFull, src.size(), 0.0, 0.0, Imgproc.INTER_LINEAR); bg8s.release()
        Core.max(bgFull, Scalar(1.0, 1.0, 1.0), bgFull)
        val sh8s = Mat(); shadeS.convertTo(sh8s, org.opencv.core.CvType.CV_8U); shadeS.release()
        val shade = Mat(); Imgproc.resize(sh8s, shade, src.size(), 0.0, 0.0, Imgproc.INTER_LINEAR); sh8s.release()
        val hasShade = Core.countNonZero(shade) > 0
        // 1. stronger denoise where it was dark
        val d = if (hasShade) {
            val den2 = Mat(); Imgproc.bilateralFilter(src, den2, 7, 24.0, 7.0)
            lerp8(den, den2, shade).also { den2.release(); den.release() }
        } else den
        // 2. divide by the lighting
        val n = Mat(); Core.divide(d, bgFull, n, 255.0); d.release(); bgFull.release()
        if (!hasShade) { shade.release(); return n }
        // 3. darken text inside former shadows back to full black (gamma up to 1.7)
        val l17 = lut { 255.0 * Math.pow(it / 255.0, 1.7) }
        val dk = Mat(); Core.LUT(n, l17, dk); l17.release()
        val n2 = lerp8(n, dk, shade); n.release(); dk.release()
        // 4. neutralise the shadow's colour on near-paper pixels
        val hsv = Mat(); Imgproc.cvtColor(n2, hsv, Imgproc.COLOR_RGB2HSV)
        val hc = ArrayList<Mat>(); Core.split(hsv, hc); hsv.release()
        val lv = lut { 255.0 * ((it - 150) / 60.0).coerceIn(0.0, 1.0) }
        val ls = lut { 255.0 * ((120 - it) / 60.0).coerceIn(0.0, 1.0) }
        val kv = Mat(); Core.LUT(hc[2], lv, kv)
        val ks = Mat(); Core.LUT(hc[1], ls, ks)
        lv.release(); ls.release()
        hc.forEach { it.release() }
        val k = Mat(); Core.multiply(kv, ks, k, 1.0 / 255.0); Core.multiply(k, shade, k, 1.0 / 255.0)
        kv.release(); ks.release(); shade.release()
        val g1 = gray(n2); val g3 = c3(g1); g1.release()
        val out = lerp8(n2, g3, k)
        n2.release(); g3.release(); k.release()
        return out
    }

    /** Global white balance: the brightest 30% (the paper) becomes neutral white. For lighting with a colour cast. */
    private fun whiteBalance(m: Mat): Mat {
        val g = gray(m)
        val thr = pct(g, 70.0)
        val mask = Mat(); Imgproc.threshold(g, mask, thr, 255.0, Imgproc.THRESH_BINARY)
        mask.convertTo(mask, org.opencv.core.CvType.CV_8U)
        val mean = Core.mean(m, mask)
        val ch = ArrayList<Mat>(); Core.split(m, ch)
        for (i in 0 until 3) ch[i].convertTo(ch[i], -1, 245.0 / max(30.0, mean.`val`[i]), 0.0)
        val o = Mat(); Core.merge(ch, o)
        g.release(); mask.release(); ch.forEach { it.release() }
        return o
    }

    /** Colour noise ("blotches") removed: chroma is smoothed, brightness detail untouched. */
    private fun chromaClean(m: Mat): Mat {
        val y = Mat(); Imgproc.cvtColor(m, y, Imgproc.COLOR_RGB2YCrCb)
        val ch = ArrayList<Mat>(); Core.split(y, ch)
        val k = odd(max(3, max(m.cols(), m.rows()) / 300))
        for (i in 1..2) {
            Imgproc.medianBlur(ch[i], ch[i], k)
            Imgproc.GaussianBlur(ch[i], ch[i], Size(0.0, 0.0), k / 2.0)
        }
        Core.merge(ch, y)
        val o = Mat(); Imgproc.cvtColor(y, o, Imgproc.COLOR_YCrCb2RGB)
        y.release(); ch.forEach { it.release() }
        return o
    }

    private fun lut(f: (Int) -> Double): Mat {
        val l = Mat(1, 256, org.opencv.core.CvType.CV_8U)
        l.put(0, 0, ByteArray(256) { (f(it).coerceIn(0.0, 255.0) + 0.5).toInt().toByte() })
        return l
    }

    private fun sharpen(m: Mat, a: Double): Mat {
        val b = Mat(); Imgproc.GaussianBlur(m, b, Size(0.0, 0.0), 1.0)
        val o = Mat(); Core.addWeighted(m, 1 + a, b, -a, 0.0, o); b.release(); return o
    }

    /** Blurred saturation (0..255, 8-bit) at reduced size, scaled back: how "photo-like" each area is. */
    private fun colourfulness(m: Mat): Mat {
        val sc = minOf(1.0, 700.0 / max(m.cols(), m.rows()))
        val s = Mat(); Imgproc.resize(m, s, Size(), sc, sc, Imgproc.INTER_AREA)
        Imgproc.cvtColor(s, s, Imgproc.COLOR_RGB2HSV)
        val ch = ArrayList<Mat>(); Core.split(s, ch)
        val sat = ch[1]
        Imgproc.GaussianBlur(sat, sat, Size(0.0, 0.0), 7.0)
        val o = Mat(); Imgproc.resize(sat, o, m.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        s.release(); ch.forEach { it.release() }
        return o
    }

    /** Applies a 0..1 ramp to an 8-bit mask through a lookup table; result 0..255. */
    private fun rampLut(m: Mat, f: (Int) -> Double): Mat {
        val l = lut { 255.0 * f(it).coerceIn(0.0, 1.0) }
        val o = Mat(); Core.LUT(m, l, o); l.release(); return o
    }

    /**
     * Shared finishing for the colour document filters:
     * colour-noise removal, levels (paper to white, ink to black, mid-tones darkened by [gamma] so text is
     * bold), saturation, near-white paper pushed to pure white, and sharpening. Photos (colourful areas)
     * get a gentler version: no text darkening and no paper whitening, so they keep natural colours.
     * Everything runs in 8 bits at full resolution (fast, and little memory, so pages can be processed in parallel).
     */
    private fun finish(sf: Mat, gamma: Double, satK: Double, sharp: Double): Mat {
        val g = gray(sf)
        val lo = minOf(pct(g, 0.8), 150.0)
        g.release()
        val col = colourfulness(sf)
        // Text path
        val cc = chromaClean(sf)
        val lText = lut { 255.0 * Math.pow(((it - lo) / (240.0 - lo)).coerceIn(0.0, 1.0), gamma) }
        val t = Mat(); Core.LUT(cc, lText, t); cc.release(); lText.release()
        val ts = boostSaturation(t, satK); t.release()
        // paper whitening: bright and weakly coloured, away from photos
        val hsv = Mat(); Imgproc.cvtColor(ts, hsv, Imgproc.COLOR_RGB2HSV)
        val hc = ArrayList<Mat>(); Core.split(hsv, hc); hsv.release()
        val kv = rampLut(hc[2]) { (it - 222) / 22.0 }
        val ks = rampLut(hc[1]) { (80 - it) / 45.0 }
        hc.forEach { it.release() }
        val kc = rampLut(col) { 1.0 - it / 60.0 }
        val k = Mat(); Core.multiply(kv, ks, k, 1.0 / 255.0); Core.multiply(k, kc, k, 1.0 / 255.0)
        kv.release(); ks.release(); kc.release()
        val white = Mat(ts.size(), ts.type(), Scalar(255.0, 255.0, 255.0))
        val pw = lerp8(ts, white, k); ts.release(); white.release(); k.release()
        val text = sharpen(pw, sharp); pw.release()
        // Photo path
        val lPhoto = lut { 255.0 * (it - lo) / (245.0 - lo) }
        val p = Mat(); Core.LUT(sf, lPhoto, p); lPhoto.release()
        val ps = boostSaturation(p, 1.0 + (satK - 1.0) * 0.75); p.release()
        val photo = sharpen(ps, 0.3); ps.release()
        val w = rampLut(col) { it / 45.0 - 0.2 }; col.release()
        val out = lerp8(text, photo, w)
        text.release(); photo.release(); w.release()
        return out
    }

    /**
     * Border cleanup after filtering: (1) dark blobs touching the image border that stay within a thin band
     * (curled corner, book edge, table) and (2) whole strips along a side that are not paper. Both are
     * painted white. Content that reaches deeper into the page (photos, coloured bars) is kept.
     */
    fun cleanBorders(m: Mat): Mat {
        val out = m.clone()
        val sc = minOf(1.0, 1000.0 / max(m.cols(), m.rows()))
        val sm = Mat(); Imgproc.resize(m, sm, Size(), sc, sc, Imgproc.INTER_AREA)
        val g = if (sm.channels() == 1) sm.clone() else gray(sm)
        val w = g.cols(); val h = g.rows()
        val px = ByteArray(w * h); g.get(0, 0, px)
        fun at(x: Int, y: Int) = px[y * w + x].toInt() and 255
        val inner = g.submat(h / 4, 3 * h / 4, w / 4, 3 * w / 4)
        val paper = pct(inner, 90.0)
        val erase = Mat.zeros(h, w, org.opencv.core.CvType.CV_8U)
        // (1) thin dark blobs on the border
        val dark = Mat(); Imgproc.threshold(g, dark, 0.6 * paper, 255.0, Imgproc.THRESH_BINARY_INV)
        val lab = Mat(); val st = Mat(); val cen = Mat()
        val n = Imgproc.connectedComponentsWithStats(dark, lab, st, cen, 8, org.opencv.core.CvType.CV_32S)
        val depth = (0.035 * minOf(w, h)).toInt()
        val kill = BooleanArray(n)
        for (i in 1 until n) {
            val x = st.get(i, 0)[0].toInt(); val y = st.get(i, 1)[0].toInt()
            val bw = st.get(i, 2)[0].toInt(); val bh = st.get(i, 3)[0].toInt()
            var d = Int.MAX_VALUE
            if (x == 0) d = minOf(d, x + bw)
            if (y == 0) d = minOf(d, y + bh)
            if (x + bw == w) d = minOf(d, w - x)
            if (y + bh == h) d = minOf(d, h - y)
            if (d <= depth) kill[i] = true
        }
        if (kill.any { it }) {
            val li = IntArray(w * h); lab.get(0, 0, li)
            val eb = ByteArray(w * h) { if (kill[li[it]]) (-1).toByte() else 0.toByte() }
            erase.put(0, 0, eb)
        }
        // (2) non-paper strips along each side (up to 4% inward)
        fun strip(len: Int, depthMax: Int, value: (Int, Int) -> Int): Int {
            val a = (len * 0.04).toInt(); val b = (len * 0.96).toInt()
            var cut = 0
            val col = IntArray(b - a)
            for (i in 0 until depthMax) {
                var darkN = 0
                for (j in a until b) { val v = value(i, j); col[j - a] = v; if (v < 200) darkN++ }
                col.sort()
                if (col[col.size / 2] < 215 || darkN > 0.35 * col.size) cut = i + 1 else break
            }
            return cut
        }
        val dw = (w * 0.04).toInt(); val dh = (h * 0.04).toInt()
        val l = strip(h, dw) { i, j -> at(i, j) }
        val r = strip(h, dw) { i, j -> at(w - 1 - i, j) }
        val t = strip(w, dh) { i, j -> at(j, i) }
        val b = strip(w, dh) { i, j -> at(j, h - 1 - i) }
        val one = Scalar(255.0)
        if (l > 0) erase.submat(0, h, 0, minOf(w, l + 1)).setTo(one)
        if (r > 0) erase.submat(0, h, maxOf(0, w - r - 1), w).setTo(one)
        if (t > 0) erase.submat(0, minOf(h, t + 1), 0, w).setTo(one)
        if (b > 0) erase.submat(maxOf(0, h - b - 1), h, 0, w).setTo(one)
        if (Core.countNonZero(erase) > 0) {
            Imgproc.dilate(erase, erase, Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0)))
            val big = Mat(); Imgproc.resize(erase, big, m.size(), 0.0, 0.0, Imgproc.INTER_NEAREST)
            out.setTo(if (m.channels() == 1) Scalar(255.0) else Scalar(255.0, 255.0, 255.0), big)
            big.release()
        }
        listOf(sm, g, inner, erase, dark, lab, st, cen).forEach { it.release() }
        return out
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
        val s = strength.coerceIn(0f, 1f).toDouble()
        val src = toMat(b)
        val res: Mat = when (f) {
            Filter.ORIGINAL -> src.clone()
            Filter.NO_SHADOW -> {
                // Even, neutral paper; strength = how dark and crisp the text gets.
                val sf = shadowFree(src); val r = finish(sf, 1.0 + 0.3 * s, 1.0, 0.2 + 0.3 * s); sf.release(); r
            }
            Filter.AI_SHADOW -> {
                val ai = toMat(AiShadow.run(b)); val wb = whiteBalance(ai)
                val r = finish(wb, 1.0 + 0.35 * s, 1.05, 0.3 + 0.3 * s); ai.release(); wb.release(); r
            }
            Filter.MAGIC -> {
                val sf = shadowFree(src); val r = finish(sf, 1.0 + 0.5 * s, 1.0 + 0.25 * s, 0.4 + 0.6 * s); sf.release(); r
            }
            Filter.ENHANCE -> {
                // Keeps the page's natural light, fixes the colour cast and contrast.
                val wb = whiteBalance(src); val r = finish(wb, 1.0 + 0.35 * s, 1.0 + 0.2 * s, 0.3 + 0.4 * s); wb.release(); r
            }
            Filter.LIGHTEN -> {
                val sf = shadowFree(src)
                val c = Mat(); sf.convertTo(c, -1, 1.0, 18.0 * s)
                val wb = whiteBalance(src)
                val r = blend(wb, c, s.toFloat()); sf.release(); c.release(); wb.release(); r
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
            Filter.NO_INK -> removeHandwriting(src, s.toFloat())
            Filter.WHITEBOARD -> {
                // Whiteboards, slides and screens: flat white background, vivid marker colours, less glare.
                val sf = shadowFree(src)
                val c = Mat(); sf.convertTo(c, -1, 1.0 + 0.5 * s, -60.0 * s)
                val r = boostSaturation(c, 1.0 + 0.9 * s)
                sf.release(); c.release(); r
            }
        }
        val fin = if (cleanEdges && f != Filter.LIGHTEN) cleanBorders(res).also { res.release() } else res
        val out = toBmp(fin)
        src.release(); fin.release()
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
     * Corner from one heatmap: the blob above 0.3 with the most total heat (not just the biggest),
     * refined to its heat-weighted centre. Returns [x, y, confidence] (normalised 0..1; confidence is the
     * blob's peak heat). Busy, colourful pages can produce weak secondary blobs; the true corner carries the
     * most heat.
     */
    fun heatPeak(heat: FloatArray, offset: Int, w: Int, h: Int): FloatArray? {
        val m = Mat(h, w, org.opencv.core.CvType.CV_8UC1)
        val bin = ByteArray(w * h)
        for (i in 0 until w * h) if (heat[offset + i] >= 0.3f) bin[i] = 1
        m.put(0, 0, bin)
        val lab = Mat()
        val n = Imgproc.connectedComponents(m, lab)
        m.release()
        if (n <= 1) { lab.release(); return null }
        val la = IntArray(w * h); lab.get(0, 0, la); lab.release()
        val sum = DoubleArray(n); val sx = DoubleArray(n); val sy = DoubleArray(n); val pk = FloatArray(n)
        for (i in 0 until w * h) {
            val l = la[i]
            if (l > 0) {
                val v = heat[offset + i]
                sum[l] += v; sx[l] += v.toDouble() * (i % w); sy[l] += v.toDouble() * (i / w)
                if (v > pk[l]) pk[l] = v
            }
        }
        var best = 1
        for (l in 2 until n) if (sum[l] > sum[best]) best = l
        if (sum[best] <= 0) return null
        return floatArrayOf(((sx[best] / sum[best] + 0.5) / w).toFloat(), ((sy[best] / sum[best] + 0.5) / h).toFloat(), pk[best])
    }

    /**
     * Builds the page outline from the four corner detections (TL, TR, BR, BL, each [x, y, confidence]).
     * If one corner is missing, weak or makes an impossible shape (a glare spot, a hand, the table edge),
     * it is rebuilt from the other three (the page's opposite sides are close to parallel), so the outline
     * never collapses into a triangle or a crossed shape.
     */
    fun assembleQuad(pts: Array<FloatArray?>, aspect: Float): FloatArray? {
        val minConf = 0.35f
        fun quadOf(ps: Array<FloatArray?>) = FloatArray(8) { ps[it / 2]!![it % 2] }
        if (pts.all { it != null } && pts.all { it!![2] >= minConf }) {
            val q = quadOf(pts)
            if (validQuad(q, aspect)) return q
        }
        // try rebuilding one corner, weakest first
        val order = (0 until 4).sortedBy { pts[it]?.get(2) ?: -1f }
        for (k in order) {
            val o = (0 until 4).filter { it != k }
            if (o.any { pts[it] == null || pts[it]!![2] < minConf }) continue
            val a = pts[(k + 3) % 4]!!; val b = pts[(k + 1) % 4]!!; val c = pts[(k + 2) % 4]!!
            val rebuilt = floatArrayOf(a[0] + b[0] - c[0], a[1] + b[1] - c[1], minConf)
            val ps = pts.copyOf(); ps[k] = rebuilt
            val q = quadOf(ps)
            if (validQuad(q, aspect)) return q
        }
        return null
    }

    /**
     * A usable page outline: convex, every corner angle between 35° and 150° (measured in real pixels,
     * [aspect] = width / height), opposite sides not wildly different, covering at least 5% of the frame.
     * Rejects the triangles and slivers that appear when one corner jumps to the wrong place.
     */
    fun validQuad(q: FloatArray, aspect: Float = 1f): Boolean {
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
        if (kotlin.math.abs(area) / 2 < 0.05f) return false
        val px = FloatArray(8) { if (it % 2 == 0) q[it] * aspect else q[it] }
        val len = FloatArray(4)
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            len[i] = hypot((px[2 * j] - px[2 * i]).toDouble(), (px[2 * j + 1] - px[2 * i + 1]).toDouble()).toFloat()
            if (len[i] < 0.02f) return false
        }
        if (minOf(len[0], len[2]) / max(len[0], len[2]) < 0.3f) return false
        if (minOf(len[1], len[3]) / max(len[1], len[3]) < 0.3f) return false
        for (i in 0 until 4) {
            val p = (i + 3) % 4; val n = (i + 1) % 4
            val ux = px[2 * p] - px[2 * i]; val uy = px[2 * p + 1] - px[2 * i + 1]
            val vx = px[2 * n] - px[2 * i]; val vy = px[2 * n + 1] - px[2 * i + 1]
            val cos = (ux * vx + uy * vy) / (len[p] * len[i])
            val deg = Math.toDegrees(kotlin.math.acos(cos.coerceIn(-1f, 1f).toDouble()))
            if (deg < 35.0 || deg > 150.0) return false
        }
        return true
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
            if (validQuad(out, w.toFloat() / h)) out else q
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
    fun detect(b: Bitmap): FloatArray? = detectS(b).first

    /**
     * Page outline plus how sure it is. Sure = real paper edges were confirmed, or the page clearly fills
     * the whole picture (then the outline is null: keep everything). Not sure = the outline was guessed
     * from the paper's colour or nothing reliable was found; the app then asks the user to check the crop.
     */
    fun detectS(b: Bitmap): Pair<FloatArray?, Boolean> {
        val q = PageAi.detect(b)?.let { refineQuad(b, it) }
            ?: if (ready) try { detectInner(b) } catch (e: Throwable) { null } else null
        return if (ready) try { checkQuadS(b, q) } catch (e: Throwable) { q to false } else q to false
    }

    /** Paper map of a photo (~600 px): 1 where the page is (paper, plus the ink and pictures it surrounds). */
    private class PageMap(val w: Int, val h: Int, val pg: ByteArray, val gray: ByteArray)

    private fun pageMap(b: Bitmap): PageMap? {
        val src = toMat(b)
        val sc = minOf(1.0, 600.0 / max(src.cols(), src.rows()))
        val sm = Mat(); Imgproc.resize(src, sm, Size(), sc, sc, Imgproc.INTER_AREA); src.release()
        Imgproc.GaussianBlur(sm, sm, Size(3.0, 3.0), 0.0)
        val w = sm.cols(); val h = sm.rows(); val n = w * h
        val rgb = bytes(sm)
        val gm = gray(sm); val gb = bytes(gm); gm.release()
        val hsv = Mat(); Imgproc.cvtColor(sm, hsv, Imgproc.COLOR_RGB2HSV); val hb = bytes(hsv); hsv.release()
        val vHist = IntArray(256); for (i in 0 until n) vHist[hb[i * 3 + 2].toInt() and 255]++
        var acc = 0; var v70 = 255
        for (v in 0 until 256) { acc += vHist[v]; if (acc >= n * 0.7) { v70 = v; break } }
        // paper colour = median colour of bright, weakly coloured pixels
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        for (i in 0 until n step 2) {
            if ((hb[i * 3 + 2].toInt() and 255) >= v70 && (hb[i * 3 + 1].toInt() and 255) < 60) {
                rs.add(rgb[i * 3].toInt() and 255); gs.add(rgb[i * 3 + 1].toInt() and 255); bs.add(rgb[i * 3 + 2].toInt() and 255)
            }
        }
        if (rs.size < 50) { sm.release(); return null }
        rs.sort(); gs.sort(); bs.sort()
        val pr = rs[rs.size / 2]; val pgc = gs[gs.size / 2]; val pb = bs[bs.size / 2]
        val paper = ByteArray(n)
        for (i in 0 until n) {
            val d = maxOf(abs((rgb[i * 3].toInt() and 255) - pr), abs((rgb[i * 3 + 1].toInt() and 255) - pgc), abs((rgb[i * 3 + 2].toInt() and 255) - pb))
            if (d < 45) paper[i] = 1
        }
        sm.release()
        val pm = mask8(w, h, paper)
        Imgproc.morphologyEx(pm, pm, Imgproc.MORPH_CLOSE, ell(max(9, (0.04 * max(w, h)).toInt() or 1)))
        val lab = Mat(); val st = Mat(); val cen = Mat()
        val nc = Imgproc.connectedComponentsWithStats(pm, lab, st, cen, 4, org.opencv.core.CvType.CV_32S)
        pm.release()
        if (nc <= 1) { lab.release(); st.release(); cen.release(); return null }
        var best = 1
        for (l in 2 until nc) if (st.get(l, Imgproc.CC_STAT_AREA)[0] > st.get(best, Imgproc.CC_STAT_AREA)[0]) best = l
        val li = IntArray(n); lab.get(0, 0, li)
        lab.release(); st.release(); cen.release()
        return PageMap(w, h, ByteArray(n) { if (li[it] == best) 1 else 0 }, gb)
    }

    /**
     * Makes sure an automatic crop follows the paper's real edges and never cuts into the page:
     * - if the picture's own border is paper (a screenshot, a scan, or a close-up), the page already fills
     *   the picture: nothing is cropped;
     * - a side is accepted only if what lies just outside it is not paper; a side that runs through the
     *   page (along text or a picture) is rejected and the outline is rebuilt from the paper itself;
     * - when nothing reliable is found, the whole picture is kept rather than losing any text.
     */
    fun checkQuad(b: Bitmap, q: FloatArray?): FloatArray? = checkQuadS(b, q).first

    fun checkQuadS(b: Bitmap, q: FloatArray?): Pair<FloatArray?, Boolean> {
        val pm = pageMap(b) ?: return q to false
        val w = pm.w; val h = pm.h
        // 0. a detected outline whose every side separates two different surfaces (page | table) is real,
        //    even on a white desk where the table looks almost like paper
        if (q != null && contrastOk(pm, q)) return q to true
        // 1. page fills the picture?
        val r = max(2, (0.02 * minOf(w, h)).toInt())
        var ringN = 0; var ringP = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (x < r || y < r || x >= w - r || y >= h - r) { ringN++; ringP += pm.pg[y * w + x] }
        }
        if (ringP >= 0.85 * ringN) return null to true
        // 2. every side must have something other than paper just outside it
        if (q != null && sidesOk(pm, q)) return q to true
        // 3. outline of the paper region itself
        val fromPaper = quadFromPaper(pm)
        if (fromPaper != null && sidesOk(pm, fromPaper)) return fromPaper to false
        return null to false
    }

    private fun sidesOk(pm: PageMap, q: FloatArray): Boolean {
        val w = pm.w; val h = pm.h
        val px = DoubleArray(8) { if (it % 2 == 0) q[it] * w.toDouble() else q[it] * h.toDouble() }
        val cx = (px[0] + px[2] + px[4] + px[6]) / 4; val cy = (px[1] + px[3] + px[5] + px[7]) / 4
        val off = 0.025 * minOf(w, h)
        for (i in 0 until 4) {
            val ax = px[2 * i]; val ay = px[2 * i + 1]
            val bx = px[2 * ((i + 1) % 4)]; val by = px[2 * ((i + 1) % 4) + 1]
            val tx = bx - ax; val ty = by - ay
            val len = hypot(tx, ty); if (len < 1) return false
            var nx = ty / len; var ny = -tx / len
            if (((ax + bx) / 2 - cx) * nx + ((ay + by) / 2 - cy) * ny < 0) { nx = -nx; ny = -ny }
            var pap = 0
            for (k in 0 until 40) {
                val u = 0.1 + 0.8 * k / 39.0
                val x = Math.round(ax + tx * u + nx * off).toInt(); val y = Math.round(ay + ty * u + ny * off).toInt()
                if (x in 0 until w && y in 0 until h) pap += pm.pg[y * w + x]
            }
            // samples falling outside the picture count as "not paper"
            if (pap > 0.5 * 40) return false
        }
        return true
    }

    /** Each side has a clear brightness step between just inside and just outside it (or lies on the picture's edge). */
    private fun contrastOk(pm: PageMap, q: FloatArray): Boolean {
        val w = pm.w; val h = pm.h
        val px = DoubleArray(8) { if (it % 2 == 0) q[it] * w.toDouble() else q[it] * h.toDouble() }
        val cx = (px[0] + px[2] + px[4] + px[6]) / 4; val cy = (px[1] + px[3] + px[5] + px[7]) / 4
        val off = 0.025 * minOf(w, h)
        for (i in 0 until 4) {
            val ax = px[2 * i]; val ay = px[2 * i + 1]
            val bx = px[2 * ((i + 1) % 4)]; val by = px[2 * ((i + 1) % 4) + 1]
            val tx = bx - ax; val ty = by - ay
            val len = hypot(tx, ty); if (len < 1) return false
            var nx = ty / len; var ny = -tx / len
            if (((ax + bx) / 2 - cx) * nx + ((ay + by) / 2 - cy) * ny < 0) { nx = -nx; ny = -ny }
            val diffs = ArrayList<Int>(); var outside = 0
            for (k in 0 until 40) {
                val u = 0.1 + 0.8 * k / 39.0
                val mx = ax + tx * u; val my = ay + ty * u
                val ox = Math.round(mx + nx * off).toInt(); val oy = Math.round(my + ny * off).toInt()
                val ix = Math.round(mx - nx * off).toInt(); val iy = Math.round(my - ny * off).toInt()
                if (ox !in 0 until w || oy !in 0 until h) { outside++; continue }
                if (ix !in 0 until w || iy !in 0 until h) continue
                diffs.add(abs((pm.gray[oy * w + ox].toInt() and 255) - (pm.gray[iy * w + ix].toInt() and 255)))
            }
            if (outside >= 20) continue
            if (diffs.size < 10) return false
            diffs.sort()
            if (diffs[diffs.size / 2] < 12) return false
        }
        return true
    }

    private fun quadFromPaper(pm: PageMap): FloatArray? {
        val m = mask8(pm.w, pm.h, pm.pg)
        val cs = ArrayList<MatOfPoint>()
        Imgproc.findContours(m, cs, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        m.release()
        val c = cs.maxByOrNull { Imgproc.contourArea(it) } ?: return null
        if (Imgproc.contourArea(c) < 0.15 * pm.w * pm.h) return null
        val hull = hullOf(c)
        val c2 = MatOfPoint2f(*hull.toArray())
        val peri = Imgproc.arcLength(c2, true)
        var pts: Array<Point>? = null
        for (eps in doubleArrayOf(0.01, 0.02, 0.03, 0.05, 0.08)) {
            val ap = MatOfPoint2f(); Imgproc.approxPolyDP(c2, ap, eps * peri, true)
            if (ap.total() == 4L) { pts = ap.toArray(); ap.release(); break }
            ap.release()
        }
        if (pts == null) {
            val rr = Imgproc.minAreaRect(c2)
            pts = arrayOf(Point(), Point(), Point(), Point()); rr.points(pts)
        }
        c2.release(); hull.release()
        val o = order(pts!!.toList())
        val q = FloatArray(8) { if (it % 2 == 0) (o[it / 2].x / pm.w).toFloat() else (o[it / 2].y / pm.h).toFloat() }
        return if (validQuad(q, pm.w.toFloat() / pm.h)) q else null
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
