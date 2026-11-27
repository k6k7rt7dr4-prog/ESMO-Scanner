package com.esmo.scanner

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.FloatBuffer

/**
 * ESMO on-device page AI.
 *
 * Corner detection: DocAligner heatmap models (Apache-2.0, DocsaidLab), bundled in the app.
 *  - "live" (LCNet, 4.8 MB) runs on every camera frame for the red outline.
 *  - "accurate" (FastViT-T8, 13 MB) runs on the captured photo.
 * Each model predicts one heatmap per corner (TL, TR, BR, BL); the corner is the centroid of the
 * strongest blob. Results are checked (convex, large enough) before use; otherwise the classic
 * OpenCV detector is used.
 *
 * Page flattening: UVDoc (MIT, Tanguy Magne) predicts a 2D sampling grid that maps the curved page
 * onto a flat one; it is downloaded once (about 32 MB).
 */
object PageAi {
    @Volatile private var live: ai.onnxruntime.OrtSession? = null
    @Volatile private var accurate: ai.onnxruntime.OrtSession? = null
    private val env by lazy { ai.onnxruntime.OrtEnvironment.getEnvironment() }

    val ready get() = live != null || accurate != null

    fun init(c: Context) {
        fun load(name: String, threads: Int): ai.onnxruntime.OrtSession? {
            val bytes = try { c.assets.open(name).use { it.readBytes() } } catch (e: Throwable) { return null }
            // XNNPACK: optimised mobile CPU kernels; falls back to the default CPU engine if unavailable.
            return try {
                val o = ai.onnxruntime.OrtSession.SessionOptions()
                o.setIntraOpNumThreads(1)
                o.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                env.createSession(bytes, o)
            } catch (e: Throwable) {
                try {
                    val o = ai.onnxruntime.OrtSession.SessionOptions()
                    o.setIntraOpNumThreads(threads)
                    env.createSession(bytes, o)
                } catch (e2: Throwable) {
                    null
                }
            }
        }
        val cores = Runtime.getRuntime().availableProcessors()
        live = load("docaligner_lcnet100.onnx", minOf(2, cores))
        accurate = load("docaligner_fastvit_t8.onnx", minOf(4, cores)) ?: live
        if (live == null) live = accurate
    }

    const val N = 256

    @Volatile private var lastAccurate = 0L

    /**
     * Corners for a camera frame from a ready BGR 256x256 planar input ([aspect] = frame width / height).
     * The fast model runs on every frame; when it cannot produce a sensible outline (glare, busy table,
     * hand over the page) the accurate model gets a try, at most about three times a second.
     */
    fun detectLive(input: FloatArray, aspect: Float): FloatArray? {
        live?.let { s -> run(s, input, aspect)?.let { return it } }
        val acc = accurate ?: return null
        if (acc === live) return null
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastAccurate < 300) return null
        lastAccurate = now
        return run(acc, input, aspect)
    }

    /** Corners for a captured photo (accurate model). */
    fun detect(b: Bitmap): FloatArray? = (accurate ?: live)?.let { run(it, toInput(b), b.width.toFloat() / b.height) }

    /** The authors feed OpenCV BGR images scaled to 0..1, planar (CHW). */
    private fun toInput(b: Bitmap): FloatArray {
        val small = Bitmap.createScaledBitmap(b, N, N, true)
        val px = IntArray(N * N)
        small.getPixels(px, 0, N, 0, 0, N, N)
        val plane = N * N
        val input = FloatArray(3 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            input[i] = (c and 255) / 255f
            input[plane + i] = ((c shr 8) and 255) / 255f
            input[2 * plane + i] = ((c shr 16) and 255) / 255f
        }
        return input
    }

    // One lock per model, so the live model never waits for the accurate one.
    private fun run(s: ai.onnxruntime.OrtSession, input: FloatArray, aspect: Float): FloatArray? = synchronized(s) { runLocked(s, input, aspect) }

    private fun runLocked(s: ai.onnxruntime.OrtSession, input: FloatArray, aspect: Float): FloatArray? = try {
        val n = N
        val name = s.inputNames.first()
        ai.onnxruntime.OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, n.toLong(), n.toLong())).use { t ->
            s.run(mapOf(name to t)).use { res ->
                val o = res[0] as ai.onnxruntime.OnnxTensor
                val shape = o.info.shape
                val hh = shape[2].toInt()
                val ww = shape[3].toInt()
                val heat = FloatArray(4 * hh * ww)
                o.floatBuffer.get(heat)
                val pts = Array(4) { k -> Cv.heatPeak(heat, k * hh * ww, ww, hh) }
                Cv.assembleQuad(pts, aspect)
            }
        }
    } catch (e: Throwable) {
        null
    }
}

object Dewarp {
    private const val URL_MODEL = "https://github.com/k6k7rt7dr4-prog/ESMO-Scanner/releases/download/models-v1/uvdoc.onnx"
    private var dir: File? = null
    private var session: ai.onnxruntime.OrtSession? = null

    fun init(c: Context) { dir = File(c.filesDir, "models") }
    private fun file() = File(dir ?: File("/"), "uvdoc.onnx")
    fun ready() = file().length() > 10_000_000

    fun download(progress: (Int) -> Unit) {
        Net.download(URL_MODEL, file(), progress)
        if (!ready()) { file().delete(); throw Exception("model download incomplete") }
    }

    /** Flattens a (cropped) curved page. Returns the input if the model is not available. */
    @Synchronized
    fun run(b: Bitmap): Bitmap {
        if (!ready()) return b
        return try {
            val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
            val s = session ?: env.createSession(file().path, ai.onnxruntime.OrtSession.SessionOptions()).also { session = it }
            val w = 488
            val h = 712
            val small = Bitmap.createScaledBitmap(b, w, h, true)
            val px = IntArray(w * h)
            small.getPixels(px, 0, w, 0, 0, w, h)
            val plane = w * h
            val input = FloatArray(3 * plane)
            for (i in 0 until plane) {
                val c = px[i]
                input[i] = ((c shr 16) and 255) / 255f
                input[plane + i] = ((c shr 8) and 255) / 255f
                input[2 * plane + i] = (c and 255) / 255f
            }
            ai.onnxruntime.OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
                s.run(mapOf("image" to t)).use { res ->
                    val o = res[0] as ai.onnxruntime.OnnxTensor
                    val shape = o.info.shape
                    val gh = shape[2].toInt()
                    val gw = shape[3].toInt()
                    val grid = FloatArray(2 * gh * gw)
                    o.floatBuffer.get(grid)
                    Cv.remapGrid(b, grid, gw, gh)
                }
            }
        } catch (e: Throwable) {
            b
        }
    }
}
