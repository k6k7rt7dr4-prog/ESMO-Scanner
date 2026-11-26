package com.esmo.scanner

import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Downloads a file once, with progress (0..100), via a temporary .part file. */
object Net {
    fun download(url: String, dest: File, progress: (Int) -> Unit) {
        dest.parentFile?.mkdirs()
        val part = File(dest.path + ".part")
        var link = url
        var conn: HttpURLConnection
        var hops = 0
        while (true) {
            conn = URL(link).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            val code = conn.responseCode
            if (code in 300..399 && hops < 6) {
                link = conn.getHeaderField("Location") ?: break
                conn.disconnect(); hops++; continue
            }
            if (code != 200) throw Exception("HTTP $code")
            break
        }
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                var last = -1
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val p = (done * 100 / total).toInt()
                        if (p != last) { last = p; progress(p) }
                    }
                }
            }
        }
        conn.disconnect()
        if (total > 0 && part.length() != total) { part.delete(); throw Exception("incomplete download") }
        if (!part.renameTo(dest)) { part.copyTo(dest, true); part.delete() }
    }
}

/**
 * Arabic (+English) text recognition with Tesseract. Language data is downloaded once from the
 * official tesseract-ocr repositories (Apache-2.0).
 */
object ArabicOcr {
    private const val ARA = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_best/main/ara.traineddata"
    private const val ENG = "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/eng.traineddata"

    private fun base(c: Context) = File(c.filesDir, "tess")
    private fun data(c: Context) = File(base(c), "tessdata")

    fun ready(c: Context) =
        File(data(c), "ara.traineddata").length() > 500_000 && File(data(c), "eng.traineddata").length() > 500_000

    fun download(c: Context, progress: (Int) -> Unit) {
        val ara = File(data(c), "ara.traineddata")
        val eng = File(data(c), "eng.traineddata")
        if (ara.length() <= 500_000) Net.download(ARA, ara) { progress(it * 8 / 10) }
        if (eng.length() <= 500_000) Net.download(ENG, eng) { progress(80 + it * 2 / 10) }
        progress(100)
    }

    private fun prep(b: Bitmap): Bitmap = Cv.apply(b, Filter.GRAY, 0.6f)

    fun text(c: Context, b: Bitmap): String {
        val t = com.googlecode.tesseract.android.TessBaseAPI()
        try {
            if (!t.init(base(c).absolutePath, "ara+eng")) return ""
            t.setPageSegMode(com.googlecode.tesseract.android.TessBaseAPI.PageSegMode.PSM_AUTO)
            t.setImage(prep(b))
            return t.getUTF8Text() ?: ""
        } finally {
            t.recycle()
        }
    }

    fun lines(c: Context, b: Bitmap): List<Ocr.Line> {
        val t = com.googlecode.tesseract.android.TessBaseAPI()
        val out = ArrayList<Ocr.Line>()
        try {
            if (!t.init(base(c).absolutePath, "ara+eng")) return out
            t.setPageSegMode(com.googlecode.tesseract.android.TessBaseAPI.PageSegMode.PSM_AUTO)
            t.setImage(prep(b))
            t.getUTF8Text()
            val it = t.getResultIterator() ?: return out
            val level = com.googlecode.tesseract.android.TessBaseAPI.PageIteratorLevel.RIL_TEXTLINE
            it.begin()
            do {
                val s = it.getUTF8Text(level)?.trim().orEmpty()
                val r = it.getBoundingRect(level)
                if (s.isNotEmpty()) out.add(Ocr.Line(s, r.left, r.top, r.right, r.bottom))
            } while (it.next(level))
            it.delete()
        } finally {
            t.recycle()
        }
        return out
    }
}

/**
 * AI shadow removal with DocShadow (MIT licence, ICCV 2023, model exported to ONNX by fabio-sim).
 * The network runs on a reduced copy of the page; the lighting correction it produces is then
 * applied to the full-resolution page so text stays sharp. The 120 MB model downloads once.
 */
object AiShadow {
    private const val URL_MODEL = "https://github.com/fabio-sim/DocShadow-ONNX-TensorRT/releases/download/v1.0.0/docshadow_sd7k.onnx"
    private const val SIZE = 120041674L
    private var dir: File? = null
    private var session: ai.onnxruntime.OrtSession? = null

    fun init(c: Context) { dir = File(c.filesDir, "models") }
    private fun file() = File(dir ?: File("/"), "docshadow_sd7k.onnx")
    fun ready() = file().length() == SIZE

    fun download(progress: (Int) -> Unit) {
        Net.download(URL_MODEL, file(), progress)
        if (!ready()) { file().delete(); throw Exception("model size mismatch") }
    }

    @Synchronized
    private fun session(): ai.onnxruntime.OrtSession {
        session?.let { return it }
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val opts = ai.onnxruntime.OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(maxOf(1, Runtime.getRuntime().availableProcessors() - 1))
        return env.createSession(file().path, opts).also { session = it }
    }

    /** Returns the shadow-free page, or the input unchanged if the model is not available. */
    @Synchronized
    fun run(b: Bitmap): Bitmap {
        if (!ready()) return b
        val s = session()
        val info = s.inputInfo["image"]?.info as? ai.onnxruntime.TensorInfo
        val shape = info?.shape ?: longArrayOf(1, 3, -1, -1)
        var w: Int
        var h: Int
        if (shape.size == 4 && shape[2] > 0 && shape[3] > 0) {
            h = shape[2].toInt(); w = shape[3].toInt()
        } else {
            val sc = 768f / maxOf(b.width, b.height)
            w = ((b.width * sc / 64).toInt().coerceAtLeast(1)) * 64
            h = ((b.height * sc / 64).toInt().coerceAtLeast(1)) * 64
        }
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
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        val out = FloatArray(3 * plane)
        ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(input), longArrayOf(1, 3, h.toLong(), w.toLong())).use { t ->
            s.run(mapOf("image" to t)).use { res ->
                val o = res[0] as ai.onnxruntime.OnnxTensor
                o.floatBuffer.get(out)
            }
        }
        // Per-pixel gain = output / input (HWC), applied to the full-resolution page.
        val gain = FloatArray(3 * plane)
        for (i in 0 until plane) for (ch in 0 until 3) {
            val inn = input[ch * plane + i]
            val o = out[ch * plane + i].coerceIn(0f, 1f)
            gain[i * 3 + ch] = ((o + 0.03f) / (inn + 0.03f)).coerceIn(0.5f, 4f)
        }
        return Cv.applyGain(b, gain, w, h)
    }
}
