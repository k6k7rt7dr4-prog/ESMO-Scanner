@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.min

/** Camera modes, as in CamScanner's mode bar. */
enum class CamMode(@StringRes val label: Int) {
    DOCS(R.string.m_docs), BATCH(R.string.m_batch), BOOK(R.string.m_book), ID(R.string.m_id),
    PASSPORT(R.string.m_passport), IDPHOTO(R.string.m_idphoto), TEXT(R.string.m_text), TRANSLATE(R.string.m_translate),
    EXAM(R.string.m_exam), WHITEBOARD(R.string.m_whiteboard), SLIDE(R.string.m_slide), COUNT(R.string.m_count), QR(R.string.m_qr);

    /** Continuous modes: shoot many pages, then review and make a PDF. */
    val multi get() = this == BATCH || this == BOOK || this == EXAM || this == WHITEBOARD || this == SLIDE

    /** One shot then straight to the crop step. */
    val single get() = this == DOCS || this == PASSPORT || this == TEXT || this == TRANSLATE || this == COUNT

    /** Filter that suits the mode (null = the user's default). */
    val filter: Filter?
        get() = when (this) {
            EXAM -> Filter.NO_INK
            WHITEBOARD, SLIDE -> Filter.WHITEBOARD
            else -> null
        }
}

/** A captured photo and the page outline found in it (normalised tl,tr,br,bl) or null. */
/** One photo; [sure] = the automatic crop confirmed the paper's edges (false → the crop button gets a red dot). */
data class Shot(val file: File, val quad: FloatArray?, val sure: Boolean = true)

private enum class Stage { CAPTURE, SCAN, CROP, PAGES }

private val Red = Color(0xFFE3262F)
private val REVIEW_FILTERS = listOf(
    Filter.ORIGINAL, Filter.MAGIC, Filter.NO_SHADOW, Filter.LIGHTEN, Filter.GRAY, Filter.BW, Filter.WHITEBOARD, Filter.NO_INK,
)

private fun maxDist(a: FloatArray, b: FloatArray): Float {
    var m = 0f
    for (i in 0 until 4) m = maxOf(m, hypot(a[2 * i] - b[2 * i], a[2 * i + 1] - b[2 * i + 1]))
    return m
}

/**
 * Builds the AI input straight from the camera's YUV planes: samples a 256x256 grid in the upright
 * orientation and converts to BGR planar 0..1. No intermediate full-size bitmap is created.
 */
private fun yuvToInput(img: ImageProxy): Pair<FloatArray, Float> {
    val n = PageAi.N
    val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
    val yb = yP.buffer; val ub = uP.buffer; val vb = vP.buffer
    val yRs = yP.rowStride; val yPs = yP.pixelStride
    val uRs = uP.rowStride; val uPs = uP.pixelStride
    val vRs = vP.rowStride; val vPs = vP.pixelStride
    val w = img.width; val h = img.height
    val rot = img.imageInfo.rotationDegrees
    val plane = n * n
    val out = FloatArray(3 * plane)
    for (oy in 0 until n) {
        val fy = (oy + 0.5f) / n
        for (ox in 0 until n) {
            val fx = (ox + 0.5f) / n
            // upright (fx, fy) -> sensor (sx, sy)
            val (ux, uy) = when (rot) {
                90 -> fy to 1f - fx
                180 -> 1f - fx to 1f - fy
                270 -> 1f - fy to fx
                else -> fx to fy
            }
            val x = (ux * w).toInt().coerceIn(0, w - 1)
            val y = (uy * h).toInt().coerceIn(0, h - 1)
            val yy = (yb.get(y * yRs + x * yPs).toInt() and 255).toFloat()
            val u = (ub.get((y / 2) * uRs + (x / 2) * uPs).toInt() and 255) - 128f
            val v = (vb.get((y / 2) * vRs + (x / 2) * vPs).toInt() and 255) - 128f
            val r = (yy + 1.402f * v).coerceIn(0f, 255f)
            val g = (yy - 0.344136f * u - 0.714136f * v).coerceIn(0f, 255f)
            val b = (yy + 1.772f * u).coerceIn(0f, 255f)
            val i = oy * n + ox
            out[i] = b / 255f; out[plane + i] = g / 255f; out[2 * plane + i] = r / 255f
        }
    }
    val aspect = if (rot == 90 || rot == 270) h.toFloat() / w else w.toFloat() / h
    return out to aspect
}

/** Greyscale page detection on a camera preview frame (Y plane, downsampled, rotated upright). */
private fun liveFrame(img: ImageProxy): Pair<FloatArray?, Float> {
    if (PageAi.ready) {
        val (input, aspect) = yuvToInput(img)
        return PageAi.detectLive(input, aspect) to aspect
    }
    val p = img.planes[0]
    val buf = p.buffer
    val rs = p.rowStride
    val ps = p.pixelStride
    val w = img.width
    val h = img.height
    val step = maxOf(1, maxOf(w, h) / 360)
    val sw = w / step
    val sh = h / step
    val bytes = ByteArray(sw * sh)
    for (y in 0 until sh) {
        val row = y * step * rs
        for (x in 0 until sw) bytes[y * sw + x] = buf.get(row + x * step * ps)
    }
    val m = Mat(sh, sw, CvType.CV_8UC1)
    m.put(0, 0, bytes)
    val rot = img.imageInfo.rotationDegrees
    val up = Mat()
    when (rot) {
        90 -> Core.rotate(m, up, Core.ROTATE_90_CLOCKWISE)
        180 -> Core.rotate(m, up, Core.ROTATE_180)
        270 -> Core.rotate(m, up, Core.ROTATE_90_COUNTERCLOCKWISE)
        else -> m.copyTo(up)
    }
    m.release()
    val aspect = up.cols().toFloat() / up.rows()
    val q = Cv.detectGray(up)
    up.release()
    return q to aspect
}

/** Live outline tracking state that does not need to redraw the screen. */
private class LiveTrack {
    var pending: FloatArray? = null
    var rejects = 0
}

@Composable
fun CameraScreen(target: String?, startMode: String?, a: Actions) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = Bg.scope
    val main = remember { ContextCompat.getMainExecutor(ctx) }
    val worker = remember { Executors.newSingleThreadExecutor() }
    val analyzer = remember { Executors.newSingleThreadExecutor() }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) toast(ctx, ctx.getString(R.string.camera_denied))
    }
    LaunchedEffect(Unit) { if (!granted) permL.launch(Manifest.permission.CAMERA) }

    var mode by remember {
        mutableStateOf(
            if (target != null) CamMode.BATCH
            else runCatching { CamMode.valueOf(startMode ?: Prefs.camMode(ctx)) }.getOrDefault(CamMode.DOCS)
                .let { if (it == CamMode.QR) CamMode.DOCS else it }
        )
    }
    val shots = remember { mutableStateListOf<Shot>() }
    val tmpDir = remember { File(ctx.cacheDir, "camera").apply { deleteRecursively(); mkdirs() } }
    var stage by remember { mutableStateOf(Stage.CAPTURE) }
    var cropIdx by remember { mutableIntStateOf(0) }
    var flash by remember { mutableStateOf(false) }
    var autoCap by remember { mutableStateOf(Prefs.autoCapture(ctx)) }
    var autoCrop by remember { mutableStateOf(true) }
    var filter by remember { mutableStateOf(Prefs.lastFilter(ctx)) }
    var front by remember { mutableStateOf(false) }
    LaunchedEffect(mode) { filter = mode.filter ?: Prefs.lastFilter(ctx); if (mode != CamMode.IDPHOTO) front = false }
    var busyShot by remember { mutableStateOf(false) }
    var blink by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf<Pair<Doc, File>?>(null) }

    // Live detection state
    var liveQuad by remember { mutableStateOf<FloatArray?>(null) }
    var frameAspect by remember { mutableFloatStateOf(0.75f) }
    var misses by remember { mutableIntStateOf(0) }
    var stableSince by remember { mutableLongStateOf(0L) }
    var armed by remember { mutableStateOf(true) }
    var armQuad by remember { mutableStateOf<FloatArray?>(null) }
    var stableProgress by remember { mutableFloatStateOf(0f) }
    val track = remember { LiveTrack() }
    // set by startReview (declared before finish) to run finish once the pages are checked
    var pendingFinish by remember { mutableStateOf(false) }

    val sel43 = remember {
        ResolutionSelector.Builder().setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY).build()
    }
    val capture = remember {
        ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).setResolutionSelector(sel43).build()
    }
    val analysis = remember {
        ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
    }
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }

    fun onLive(q: FloatArray?, aspect: Float) {
        frameAspect = aspect
        val now = SystemClock.uptimeMillis()
        if (q == null) {
            misses++
            if (misses > 6) { liveQuad = null; stableSince = now; armed = true; track.pending = null }
            return
        }
        misses = 0
        val prev = liveQuad
        if (prev == null) {
            // A new outline is shown only once two frames agree, so a one-frame false detection never flashes.
            val p = track.pending
            if (p != null && maxDist(p, q) < 0.05f) { liveQuad = q; stableSince = now; track.pending = null }
            else track.pending = q
        } else {
            val moved = maxDist(prev, q)
            if (moved > 0.06f) {
                // A big jump is believed only when the next frame confirms it (or the phone keeps moving):
                // single-frame jumps of one corner are what made the outline flicker.
                val p = track.pending
                track.rejects++
                if ((p != null && maxDist(p, q) < 0.04f) || track.rejects >= 4) {
                    liveQuad = q; track.pending = null; track.rejects = 0; stableSince = now
                } else track.pending = q
            } else {
                track.pending = null; track.rejects = 0
                // Smooth: steady hands get a heavy filter (no tremor), small real moves follow quickly.
                val k = if (moved < 0.012f) 0.25f else 0.5f
                liveQuad = FloatArray(8) { prev[it] * (1 - k) + q[it] * k }
                if (moved > 0.025f) stableSince = now
            }
        }
        val aq = armQuad
        if (!armed && (aq == null || maxDist(aq, q) > 0.08f)) { armed = true; stableSince = now }
    }

    LaunchedEffect(flash) { capture.flashMode = if (flash) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF }

    DisposableEffect(granted, stage, front) {
        var provider: ProcessCameraProvider? = null
        if (granted && stage == Stage.CAPTURE) {
            analysis.setAnalyzer(analyzer) { img ->
                val r = try { liveFrame(img) } catch (e: Throwable) { null to 0.75f } finally { img.close() }
                main.execute { onLive(r.first, r.second) }
            }
            val fut = ProcessCameraProvider.getInstance(ctx)
            fut.addListener({
                try {
                    val p = fut.get()
                    provider = p
                    val preview = Preview.Builder().setResolutionSelector(sel43).build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    p.unbindAll()
                    p.bindToLifecycle(
                        owner, if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA,
                        preview, capture, analysis,
                    )
                } catch (e: Exception) {
                    errToast(ctx, e)
                }
            }, main)
        }
        onDispose {
            analysis.clearAnalyzer()
            provider?.unbindAll()
            liveQuad = null
        }
    }
    DisposableEffect(Unit) { onDispose { worker.shutdown(); analyzer.shutdown() } }

    /**
     * Like CamScanner: no crop screen after shooting. The page outline of every shot is found and checked
     * on the full photo while a scan animation plays; single-page modes then go straight to the finished
     * page, multi-page modes to the page list. The crop can still be changed from there (red dot = not sure).
     */
    fun startReview() {
        val list = shots.toList()
        if (list.isEmpty()) return
        // Counting looks at objects, not a sheet of paper: keep the whole frame.
        val detectEdges = autoCrop && mode != CamMode.COUNT
        val goFinish = !mode.multi || mode == CamMode.ID
        stage = Stage.SCAN
        Busy.overlay = true
        scope.launch {
            try {
                val refined = withContext(Dispatchers.Default) {
                    list.mapIndexed { i, s ->
                        Busy.msg = ctx.getString(R.string.busy_detect, i + 1, list.size)
                        if (!detectEdges) return@mapIndexed s.copy(quad = Cv.FULL, sure = true)
                        val img = Img.decode(s.file, 1200) ?: return@mapIndexed s.copy(quad = s.quad ?: Cv.FULL, sure = false)
                        val (fq, fs) = Cv.detectS(img)
                        // the live outline gets the same check: it must follow the paper's real edges
                        val (lq, ls) = s.quad?.let { Cv.checkQuadS(img, it.copyOf()) } ?: (null to false)
                        val (q, sure) = when {
                            fq != null && lq != null -> when {
                                maxDist(fq, lq) < 0.1f -> fq to (fs || ls)
                                fs -> fq to true
                                ls -> lq to true
                                else -> fq to false
                            }
                            fq != null -> fq to fs
                            lq != null -> lq to ls
                            else -> Cv.FULL to (fs || ls) // sure = the page fills the whole photo
                        }
                        s.copy(quad = q, sure = sure)
                    }
                }
                shots.clear(); shots.addAll(refined)
                cropIdx = 0
                if (goFinish) pendingFinish = true else { stage = Stage.PAGES; Busy.overlay = false }
            } catch (e: Exception) {
                Busy.overlay = false
                stage = Stage.CROP
                errToast(ctx, e)
            } finally {
                if (!goFinish) Busy.msg = null
            }
        }
    }

    fun shoot() {
        if (busyShot || !granted || stage != Stage.CAPTURE) return
        if (mode == CamMode.QR) { a.qr(); return }
        busyShot = true
        blink = true
        val lq = liveQuad?.copyOf()
        armed = false
        armQuad = lq
        capture.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val rot = image.imageInfo.rotationDegrees
                    var b = image.toBitmap()
                    image.close()
                    if (rot != 0) b = Img.rotate(b, rot.toFloat())
                    val f = File(tmpDir, "s_${System.currentTimeMillis()}.jpg")
                    Img.saveJpeg(b, f, 92)
                    main.execute {
                        busyShot = false
                        if (mode == CamMode.IDPHOTO) {
                            val keep = File(ctx.cacheDir, "idphoto_${System.currentTimeMillis()}.jpg")
                            f.copyTo(keep, true)
                            a.back(); a.go(Scr.IdPhoto(keep.path))
                            return@execute
                        }
                        shots.add(Shot(f, lq))
                        if (mode.single || (mode == CamMode.ID && shots.size >= 2)) startReview()
                    }
                } catch (e: Exception) {
                    main.execute { busyShot = false }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                main.execute { busyShot = false; toast(ctx, ctx.getString(R.string.err_generic, exception.message ?: "")) }
            }
        })
    }

    LaunchedEffect(blink) { if (blink) { delay(110); blink = false } }
    // Auto-capture: shoot when a page has been found and held steady.
    LaunchedEffect(autoCap, stage, granted) {
        while (autoCap && stage == Stage.CAPTURE && granted) {
            delay(100)
            val q = liveQuad
            val held = SystemClock.uptimeMillis() - stableSince
            stableProgress = if (q != null && armed && !busyShot) (held / 900f).coerceIn(0f, 1f) else 0f
            if (q != null && armed && !busyShot && held >= 900) shoot()
        }
        stableProgress = 0f
    }

    fun finish() {
        val list = shots.toList()
        val f = filter
        val m = mode
        val back = stage.takeIf { it != Stage.SCAN } ?: if (m.multi && m != CamMode.ID) Stage.PAGES else Stage.CROP
        stage = Stage.SCAN
        Busy.overlay = true
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) {
                    val doc = target?.let { Store.load(it) } ?: Store.create(
                        ctx.getString(
                            when (m) {
                                CamMode.ID -> R.string.name_id_card
                                CamMode.PASSPORT -> R.string.name_passport
                                CamMode.TEXT -> R.string.name_text
                                else -> R.string.name_doc
                            }, nowStamp(),
                        )
                    )
                    fun cropped(s: Shot): android.graphics.Bitmap? {
                        val o = Img.decode(s.file, 3000) ?: return null
                        val q = s.quad
                        return if (q != null && !q.contentEquals(Cv.FULL)) Cv.warpNorm(o, q) else o
                    }
                    val st = if (f == Filter.ORIGINAL) 0f else if (f == Filter.NO_INK && m == CamMode.EXAM) 0.85f else f.defaultStrength
                    when (m) {
                        CamMode.ID -> {
                            Busy.msg = ctx.getString(R.string.busy_id)
                            val x = cropped(list[0]); val y = list.getOrNull(1)?.let { cropped(it) }
                            if (x != null) Store.addOriginal(doc, if (y != null) Img.idCard(x, y) else x, PageSrc("", null, 0, f, st))
                        }
                        CamMode.PASSPORT -> cropped(list[0])?.let { Store.addOriginal(doc, Img.passport(it), PageSrc("", null, 0, f, st)) }
                        CamMode.BOOK -> list.forEachIndexed { i, s ->
                            Busy.msg = ctx.getString(R.string.busy_processing, i + 1, list.size)
                            val ai = Dewarp.ready()
                            // AI flattening works page by page; without it the whole spread is flattened geometrically.
                            val page = cropped(s)?.let { if (ai) it else Cv.flattenBook(it) } ?: return@forEachIndexed
                            val gx = Cv.gutterX(page).coerceIn(1, page.width - 1)
                            var left = android.graphics.Bitmap.createBitmap(page, 0, 0, gx, page.height)
                            var right = android.graphics.Bitmap.createBitmap(page, gx, 0, page.width - gx, page.height)
                            if (ai) { left = Dewarp.run(left); right = Dewarp.run(right) }
                            for (half in if (rtl) listOf(right, left) else listOf(left, right)) {
                                Store.addOriginal(doc, half, PageSrc("", null, 0, f, st))
                            }
                        }
                        CamMode.COUNT -> {}
                        else -> {
                            // Two pages processed at a time; pages are added in order.
                            Busy.msg = ctx.getString(R.string.busy_processing, 1, list.size)
                            inPairs(list, w@{ s ->
                                val orig = Img.decode(s.file, 3000) ?: return@w null
                                val q = s.quad?.takeIf { !it.contentEquals(Cv.FULL) }
                                val ps = PageSrc("", q, 0, f, st)
                                Triple(orig, ps, Store.renderFrom(orig, ps))
                            }) { i, s, r ->
                                Busy.msg = ctx.getString(R.string.busy_processing, minOf(i + 2, list.size), list.size)
                                if (r != null) {
                                    val n = Store.addRendered(doc, r.first, r.second, r.third)
                                    if (!s.sure) CropHints.unsure[CropHints.key(doc.id, n)] = true
                                }
                            }
                        }
                    }
                    Store.save(doc)
                    tmpDir.deleteRecursively()
                    if (m == CamMode.COUNT) {
                        val bmp = cropped(list[0]) ?: throw Exception("image")
                        val keep = File(ctx.cacheDir, "count_${System.currentTimeMillis()}.jpg")
                        Img.saveJpeg(bmp, keep, 92)
                        Store.delete(doc)
                        tmpDir.deleteRecursively()
                        return@withContext doc to keep
                    }
                    val pdf = if (target == null && m.multi) {
                        Busy.msg = ctx.getString(R.string.busy_pdf)
                        Pdf.export(ctx, doc, Pdf.Q.MID, true, "")
                    } else null
                    doc to pdf
                }
                val (doc, pdf) = res
                when {
                    m == CamMode.COUNT -> { a.back(); a.go(Scr.Count(pdf!!.path)) }
                    target != null -> { toast(ctx, ctx.getString(R.string.added_n_pages, list.size)); a.back() }
                    pdf != null -> { stage = Stage.PAGES; ready = doc to pdf }
                    m == CamMode.DOCS -> { a.back(); a.go(Scr.DocS(doc.id)); doc.pages.firstOrNull()?.let { a.go(Scr.Edit(doc.id, it)) } }
                    m == CamMode.TEXT || m == CamMode.TRANSLATE -> {
                        Busy.msg = ctx.getString(R.string.busy_ocr)
                        doc.ocr = Ocr.doc(ctx, doc)
                        withContext(Dispatchers.IO) { Store.save(doc, false) }
                        a.back(); a.go(Scr.DocS(doc.id)); a.go(Scr.TextS(doc.id, translate = m == CamMode.TRANSLATE))
                    }
                    else -> { a.back(); a.go(Scr.DocS(doc.id)) }
                }
            } catch (e: Exception) {
                stage = back
                errToast(ctx, e)
            } finally {
                Busy.msg = null
                Busy.overlay = false
            }
        }
    }

    DisposableEffect(Unit) { onDispose { Busy.overlay = false } }
    LaunchedEffect(pendingFinish) { if (pendingFinish) { pendingFinish = false; finish() } }

    // ------------------------------------------------------------------ SCAN animation (while the pages are prepared)
    if (stage == Stage.SCAN && shots.isNotEmpty()) {
        BackHandler {} // the work is short and must not be interrupted half-way
        ScanSweep(shots.last(), Busy.msg)
        ready?.let { (d, pdf) -> PdfReadyDialog(d, pdf, a) { ready = null } }
        return
    }

    // ------------------------------------------------------------------ CROP step
    if (stage == Stage.CROP && shots.isNotEmpty()) {
        val multi = mode.multi
        BackHandler { if (multi) stage = Stage.PAGES else { shots.clear(); stage = Stage.CAPTURE } }
        val i = cropIdx.coerceIn(0, shots.lastIndex)
        val shot = shots[i]
        // the user has looked at this crop: no more red dot
        LaunchedEffect(i, shot.sure) { if (!shot.sure) shots[i] = shot.copy(sure = true) }
        val img by produceState<ImageBitmap?>(null, shot.file) {
            value = withContext(Dispatchers.IO) { Img.decode(shot.file, 1600)?.asImageBitmap() }
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { if (multi) stage = Stage.PAGES else { shots.clear(); stage = Stage.CAPTURE } }) {
                            Icon(Icons.Filled.ArrowBack, stringResource(R.string.retake))
                        }
                    },
                    title = { Text(if (shots.size > 1) stringResource(R.string.review_n, i + 1, shots.size) else stringResource(R.string.crop)) },
                    actions = {
                        if (shots.size > 1) IconButton(onClick = {
                            shots.removeAt(i)
                            if (shots.isEmpty()) stage = Stage.CAPTURE else cropIdx = i.coerceAtMost(shots.lastIndex)
                        }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete_page)) }
                    },
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val ib = img
                    val q = shot.quad ?: Cv.FULL
                    if (ib == null) CircularProgressIndicator()
                    else CropEditor(ib, q, { nq -> shots[i] = shot.copy(quad = nq) }, Modifier.fillMaxSize())
                }
                CropTools(
                    onAuto = {
                        scope.launch {
                            val q = withContext(Dispatchers.Default) { Img.decode(shot.file, 1200)?.let { Cv.detect(it) } }
                            if (q == null) toast(ctx, ctx.getString(R.string.crop_not_found)) else shots[i] = shot.copy(quad = q)
                        }
                    },
                    onFull = { shots[i] = shot.copy(quad = Cv.FULL) },
                )
                if (mode != CamMode.DOCS && !multi) LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { items(REVIEW_FILTERS) { fl -> FilterChip(filter == fl, { filter = fl }, label = { Text(stringResource(fl.label)) }) } }
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (shots.size > 1) OutlinedButton(onClick = { cropIdx = i - 1 }, enabled = i > 0) { Text(stringResource(R.string.prev)) }
                    Spacer(Modifier.weight(1f))
                    if (i < shots.lastIndex) Button(onClick = { cropIdx = i + 1 }) { Text(stringResource(R.string.next)) }
                    else Button(onClick = { if (multi) stage = Stage.PAGES else finish() }) {
                        Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp))
                        Text(stringResource(if (multi) R.string.next else R.string.done))
                    }
                }
            }
        }
        return
    }

    // ------------------------------------------------------------------ PAGES step (batch / book)
    if (stage == Stage.PAGES && shots.isNotEmpty()) {
        BackHandler { stage = Stage.CAPTURE }
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = { stage = Stage.CAPTURE }) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.back)) } },
                    title = { Text(stringResource(R.string.n_pages, shots.size)) },
                    actions = {
                        TextButton(onClick = { stage = Stage.CAPTURE }) { Icon(Icons.Filled.AddAPhoto, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.add_more)) }
                    },
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                Text(
                    stringResource(R.string.pages_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                ReorderGrid(
                    items = shots, key = { it.file.name },
                    onMove = { from, to -> shots.add(to, shots.removeAt(from)) },
                    onMoved = {},
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) { s, idx, _ ->
                    Card(onClick = { cropIdx = idx; stage = Stage.CROP }) {
                        Box {
                            ShotThumb(s, Modifier.fillMaxWidth().aspectRatio(0.72f))
                            // crop shortcut; red dot when the automatic crop was not sure
                            Box(
                                Modifier.align(Alignment.BottomEnd).padding(6.dp)
                                    .background(Color.Black.copy(alpha = 0.55f), CircleShape).padding(6.dp),
                            ) {
                                Icon(Icons.Filled.Crop, stringResource(R.string.crop), tint = Color.White, modifier = Modifier.size(18.dp))
                                if (!s.sure) Box(Modifier.align(Alignment.TopEnd).size(8.dp).background(Color(0xFFE53935), CircleShape))
                            }
                            Box(
                                Modifier.align(Alignment.TopStart).padding(6.dp).background(MaterialTheme.colorScheme.primary, CircleShape)
                                    .padding(horizontal = 9.dp, vertical = 2.dp),
                            ) { Text("${idx + 1}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium) }
                            IconButton(onClick = { shots.remove(s); if (shots.isEmpty()) stage = Stage.CAPTURE }, Modifier.align(Alignment.TopEnd)) {
                                Icon(Icons.Filled.Close, stringResource(R.string.delete_page), tint = Color.White,
                                    modifier = Modifier.background(Color.Black.copy(alpha = 0.5f), CircleShape).padding(2.dp))
                            }
                        }
                    }
                }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) { items(REVIEW_FILTERS) { fl -> FilterChip(filter == fl, { filter = fl }, label = { Text(stringResource(fl.label)) }) } }
                Button(
                    onClick = { finish() },
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
                ) {
                    Icon(Icons.Filled.Check, null); Spacer(Modifier.width(6.dp))
                    Text(stringResource(if (target != null) R.string.add_pages else R.string.make_pdf))
                }
            }
        }
        ready?.let { (d, pdf) -> PdfReadyDialog(d, pdf, a) { ready = null } }
        return
    }

    // ------------------------------------------------------------------ CAPTURE step
    BackHandler(enabled = shots.isNotEmpty()) { confirmExit = true }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (granted) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            // Live page outline over the preview (the preview is letter-boxed to the frame's aspect).
            Canvas(Modifier.fillMaxSize()) {
                val q = liveQuad ?: return@Canvas
                val cw = min(size.width, size.height * frameAspect)
                val ch = cw / frameAspect
                val ox = (size.width - cw) / 2
                val oy = (size.height - ch) / 2
                val pts = (0 until 4).map { Offset(ox + q[2 * it] * cw, oy + q[2 * it + 1] * ch) }
                val path = Path().apply { moveTo(pts[0].x, pts[0].y); for (k in 1 until 4) lineTo(pts[k].x, pts[k].y); close() }
                // light and thin: shows the page was found without covering it
                drawPath(path, Red.copy(alpha = 0.07f))
                drawPath(path, Red.copy(alpha = 0.75f), style = Stroke(1.6.dp.toPx()))
            }
        } else {
            Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.camera_needed), color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permL.launch(Manifest.permission.CAMERA) }) { Text(stringResource(R.string.allow_camera)) }
            }
        }
        if (blink) Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.45f)))

        // Top bar
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp).align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (shots.isNotEmpty()) confirmExit = true else a.back() }) {
                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White)
            }
            Spacer(Modifier.weight(1f))
            CamToggle(if (flash) Icons.Filled.FlashOn else Icons.Filled.FlashOff, stringResource(R.string.flash), flash) { flash = !flash }
            CamToggle(Icons.Filled.MotionPhotosAuto, stringResource(R.string.auto_capture), autoCap) { autoCap = !autoCap; Prefs.setAutoCapture(ctx, autoCap) }
            CamToggle(Icons.Filled.Crop, stringResource(R.string.auto_crop), autoCrop) { autoCrop = !autoCrop }
            CamToggle(Icons.Filled.Cameraswitch, stringResource(R.string.flip_camera), front) { front = !front }
        }

        // Status line
        val status = when {
            mode == CamMode.QR -> stringResource(R.string.hint_qr)
            mode == CamMode.ID -> stringResource(if (shots.isEmpty()) R.string.hint_id_front else R.string.hint_id_back)
            mode == CamMode.IDPHOTO -> stringResource(R.string.hint_idphoto)
            mode == CamMode.COUNT -> stringResource(R.string.hint_count)
            liveQuad == null -> stringResource(R.string.hint_looking)
            autoCap && armed -> stringResource(R.string.hint_hold)
            autoCap -> stringResource(R.string.hint_next_page)
            else -> stringResource(R.string.hint_found)
        }
        Text(
            status, color = Color.White, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 6.dp),
        )

        // Bottom: mode bar + shutter row
        Column(
            Modifier.fillMaxWidth().align(Alignment.BottomCenter).background(Color.Black.copy(alpha = 0.55f))
                .navigationBarsPadding().padding(bottom = 12.dp),
        ) {
            if (target == null) Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                CamMode.entries.forEach { m ->
                    val sel = m == mode
                    Text(
                        stringResource(m.label),
                        color = if (sel) Color(0xFFFFD54F) else if (shots.isEmpty()) Color.White else Color.Gray,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(enabled = shots.isEmpty()) {
                            if (m == CamMode.QR) a.qr() else { mode = m; Prefs.setCamMode(ctx, m.name) }
                        }.padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    shots.lastOrNull()?.let { last ->
                        Box(Modifier.clickable { if (mode.multi) startReview() }) {
                            Thumb(last.file, 200, Modifier.size(56.dp, 72.dp).clip(RoundedCornerShape(6.dp)))
                            Box(
                                Modifier.align(Alignment.TopEnd).offset(x = 8.dp, y = (-8).dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape).padding(horizontal = 7.dp, vertical = 1.dp),
                            ) { Text("${shots.size}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
                // Shutter with a progress ring while a steady page is about to be auto-captured
                Box(contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(86.dp)) {
                        drawCircle(Color.White, size.minDimension / 2 - 3.dp.toPx(), style = Stroke(5.dp.toPx()))
                        if (stableProgress > 0f) drawArc(
                            Red, -90f, 360f * stableProgress, false,
                            topLeft = Offset(3.dp.toPx(), 3.dp.toPx()),
                            size = androidx.compose.ui.geometry.Size(size.width - 6.dp.toPx(), size.height - 6.dp.toPx()),
                            style = Stroke(5.dp.toPx()),
                        )
                    }
                    Box(
                        Modifier.size(66.dp).clip(CircleShape).background(if (busyShot) Color.Gray else Color.White)
                            .clickable(enabled = granted) { shoot() },
                    )
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    if (mode.multi) Button(onClick = { startReview() }, enabled = shots.isNotEmpty() && !busyShot) {
                        Icon(Icons.Filled.Check, null)
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.done_n, shots.size))
                    }
                }
            }
        }
    }

    if (confirmExit) AlertDialog(
        onDismissRequest = { confirmExit = false },
        title = { Text(stringResource(R.string.discard_q)) },
        text = { Text(stringResource(R.string.discard_msg, shots.size)) },
        confirmButton = {
            TextButton(onClick = { confirmExit = false; tmpDir.deleteRecursively(); a.back() }) { Text(stringResource(R.string.discard)) }
        },
        dismissButton = { TextButton(onClick = { confirmExit = false }) { Text(stringResource(R.string.keep_scanning)) } },
    )
    ready?.let { (d, pdf) -> PdfReadyDialog(d, pdf, a) { ready = null } }
}

/** Thumbnail of a shot, perspective-cropped to its outline. */
@Composable
private fun ShotThumb(s: Shot, modifier: Modifier) {
    val bmp by produceState<ImageBitmap?>(null, s.file, s.quad?.contentHashCode()) {
        value = withContext(Dispatchers.Default) {
            val b = Img.decode(s.file, 500) ?: return@withContext null
            val q = s.quad
            (if (q != null && !q.contentEquals(Cv.FULL)) Cv.warpNorm(b, q) else b).asImageBitmap()
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
    }
}

/**
 * The scan animation: the photo, cropped to the page found, with a bright line sweeping over it while the
 * pages are being prepared in the background (it never adds waiting time).
 */
@Composable
private fun ScanSweep(s: Shot, msg: String?) {
    val bmp by produceState<ImageBitmap?>(null, s.file, s.quad?.contentHashCode()) {
        value = withContext(Dispatchers.Default) {
            val b = Img.decode(s.file, 1000) ?: return@withContext null
            val q = s.quad
            (if (q != null && !q.contentEquals(Cv.FULL)) Cv.warpNorm(b, q) else b).asImageBitmap()
        }
    }
    val t = rememberInfiniteTransition(label = "scan")
    val y by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Reverse), label = "y")
    Box(Modifier.fillMaxSize().background(Color(0xFF101010)), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) {
            val ar = b.width.toFloat() / b.height
            Box(Modifier.padding(28.dp).fillMaxWidth().aspectRatio(ar, matchHeightConstraintsFirst = ar < 0.8f)) {
                Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                Canvas(Modifier.fillMaxSize()) {
                    val ly = y * size.height
                    // glow above the line, then the line itself
                    drawRect(
                        Brush.verticalGradient(listOf(Color.Transparent, Red.copy(alpha = 0.35f)), startY = ly - 90.dp.toPx(), endY = ly),
                        topLeft = Offset(0f, ly - 90.dp.toPx()), size = androidx.compose.ui.geometry.Size(size.width, 90.dp.toPx()),
                    )
                    drawLine(Red, Offset(0f, ly), Offset(size.width, ly), strokeWidth = 3.dp.toPx())
                }
            }
        } else CircularProgressIndicator(color = Red)
        if (msg != null) Text(
            msg, color = Color.White, style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(24.dp),
        )
    }
}

@Composable
private fun PdfReadyDialog(d: Doc, pdf: File, a: Actions, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = Bg.scope
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Filled.PictureAsPdf, null) },
        title = { Text(stringResource(R.string.pdf_ready)) },
        text = { Text(stringResource(R.string.pdf_ready_msg, d.pages.size, pdf.name) + "\n" + Pdf.sizeLabel(pdf)) },
        confirmButton = {
            TextButton(onClick = { Share.files(ctx, listOf(pdf), "application/pdf") }) { Text(stringResource(R.string.share)) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) { Share.saveToMedia(ctx, pdf, pdf.name, "application/pdf", false) }
                        toast(ctx, ctx.getString(if (ok) R.string.saved_downloads else R.string.save_failed))
                    }
                }) { Text(stringResource(R.string.save)) }
                TextButton(onClick = { onDone(); a.back(); a.go(Scr.DocS(d.id)) }) { Text(stringResource(R.string.open)) }
            }
        },
    )
}

@Composable
private fun CamToggle(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = if (on) Color(0xFFFFD54F) else Color.White)
        Text(label, color = if (on) Color(0xFFFFD54F) else Color.White, style = MaterialTheme.typography.labelSmall)
    }
}
