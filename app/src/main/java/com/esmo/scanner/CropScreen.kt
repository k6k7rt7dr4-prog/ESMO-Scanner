@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

private val CropRed = Color(0xFFE3262F)

/**
 * Four-corner crop editor drawn over the photo. Corners and edge midpoints can be dragged;
 * while dragging, a magnifier shows the area under the finger so the corner can be placed exactly.
 * [quad] is tl,tr,br,bl normalised 0..1.
 */
@Composable
fun CropEditor(img: ImageBitmap, quad: FloatArray, onQuad: (FloatArray) -> Unit, modifier: Modifier = Modifier) {
    var box by remember { mutableStateOf(IntSize.Zero) }
    var drag by remember { mutableIntStateOf(-1) }
    var finger by remember { mutableStateOf<Offset?>(null) }
    val q by rememberUpdatedState(quad)
    val setQ by rememberUpdatedState(onQuad)

    val bw = box.width.toFloat()
    val bh = box.height.toFloat()
    val pad = 28f
    val sc = if (bw > 0 && bh > 0) min((bw - 2 * pad) / img.width, (bh - 2 * pad) / img.height) else 1f
    val dw = img.width * sc
    val dh = img.height * sc
    val ox = (bw - dw) / 2
    val oy = (bh - dh) / 2

    Canvas(
        modifier.onSizeChanged { box = it }.pointerInput(ox, oy, dw, dh) {
            val grab = 44.dp.toPx()
            fun pt(i: Int) = Offset(ox + q[2 * i] * dw, oy + q[2 * i + 1] * dh)
            fun mid(i: Int) = (pt(i) + pt((i + 1) % 4)) / 2f
            detectDragGestures(
                onDragStart = { p ->
                    var bestI = -1
                    var bestD = grab
                    for (i in 0 until 4) {
                        val dc = (pt(i) - p).getDistance()
                        if (dc < bestD) { bestD = dc; bestI = i }
                    }
                    if (bestI < 0) for (i in 0 until 4) {
                        val dm = (mid(i) - p).getDistance()
                        if (dm < bestD) { bestD = dm; bestI = 4 + i }
                    }
                    drag = bestI
                    finger = p
                },
                onDrag = { change, amount ->
                    change.consume()
                    finger = change.position
                    if (drag >= 0 && dw > 0) {
                        val n = q.copyOf()
                        val dx = amount.x / dw
                        val dy = amount.y / dh
                        val idx = if (drag < 4) listOf(drag) else listOf(drag - 4, (drag - 3) % 4)
                        for (i in idx) {
                            n[2 * i] = (n[2 * i] + dx).coerceIn(0f, 1f)
                            n[2 * i + 1] = (n[2 * i + 1] + dy).coerceIn(0f, 1f)
                        }
                        setQ(n)
                    }
                },
                onDragEnd = { drag = -1; finger = null },
                onDragCancel = { drag = -1; finger = null },
            )
        },
    ) {
        if (dw <= 0f) return@Canvas
        drawImage(img, dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()), dstSize = IntSize(dw.roundToInt(), dh.roundToInt()))
        fun pt(i: Int) = Offset(ox + quad[2 * i] * dw, oy + quad[2 * i + 1] * dh)
        val pts = (0 until 4).map { pt(it) }
        val outline = Path().apply {
            moveTo(pts[0].x, pts[0].y); for (i in 1 until 4) lineTo(pts[i].x, pts[i].y); close()
        }
        // Dim everything outside the page
        val shade = Path().apply {
            fillType = PathFillType.EvenOdd
            addRect(androidx.compose.ui.geometry.Rect(ox, oy, ox + dw, oy + dh))
            addPath(outline)
        }
        drawPath(shade, Color.Black.copy(alpha = 0.45f))
        drawPath(outline, CropRed, style = Stroke(width = 2.5.dp.toPx()))
        val r = 11.dp.toPx()
        for (i in 0 until 4) {
            drawCircle(Color.White, r, pts[i])
            drawCircle(CropRed, r, pts[i], style = Stroke(3.dp.toPx()))
            val m = (pts[i] + pts[(i + 1) % 4]) / 2f
            drawCircle(Color.White, r * 0.6f, m)
            drawCircle(CropRed, r * 0.6f, m, style = Stroke(2.dp.toPx()))
        }
        // Magnifier
        val f = finger
        if (f != null && drag >= 0) {
            val target = if (drag < 4) pts[drag] else (pts[drag - 4] + pts[(drag - 3) % 4]) / 2f
            val mr = 58.dp.toPx()
            val zoom = 2.5f
            val center = if (target.x < size.width / 2) Offset(size.width - mr - 12.dp.toPx(), mr + 12.dp.toPx())
            else Offset(mr + 12.dp.toPx(), mr + 12.dp.toPx())
            val ix = (target.x - ox) / sc
            val iy = (target.y - oy) / sc
            val srcHalf = mr / (sc * zoom)
            val circle = Path().apply { addOval(androidx.compose.ui.geometry.Rect(center, mr)) }
            clipPath(circle) {
                drawRect(Color.Black, center - Offset(mr, mr), androidx.compose.ui.geometry.Size(2 * mr, 2 * mr))
                val sx = (ix - srcHalf).roundToInt()
                val sy = (iy - srcHalf).roundToInt()
                val sSize = (2 * srcHalf).roundToInt().coerceAtLeast(1)
                val cx = sx.coerceIn(0, (img.width - 1).coerceAtLeast(0))
                val cy = sy.coerceIn(0, (img.height - 1).coerceAtLeast(0))
                val cw = min(sSize - (cx - sx), img.width - cx).coerceAtLeast(1)
                val chh = min(sSize - (cy - sy), img.height - cy).coerceAtLeast(1)
                val k = (2 * mr) / sSize
                drawImage(
                    img, srcOffset = IntOffset(cx, cy), srcSize = IntSize(cw, chh),
                    dstOffset = IntOffset((center.x - mr + (cx - sx) * k).roundToInt(), (center.y - mr + (cy - sy) * k).roundToInt()),
                    dstSize = IntSize((cw * k).roundToInt(), (chh * k).roundToInt()),
                )
            }
            drawCircle(Color.White, mr, center, style = Stroke(3.dp.toPx()))
            drawLine(CropRed, center - Offset(12.dp.toPx(), 0f), center + Offset(12.dp.toPx(), 0f), 2.dp.toPx())
            drawLine(CropRed, center - Offset(0f, 12.dp.toPx()), center + Offset(0f, 12.dp.toPx()), 2.dp.toPx())
        }
    }
}

/** Shared crop toolbar: auto-detect / full page. */
@Composable
fun CropTools(onAuto: () -> Unit, onFull: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        ToolBtn(Icons.Filled.AutoFixHigh, stringResource(R.string.crop_auto)) { onAuto() }
        ToolBtn(Icons.Filled.Fullscreen, stringResource(R.string.crop_full)) { onFull() }
    }
}

/** Re-crop an existing page from its original photo. */
@Composable
fun CropScreen(id: String, page: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val d = remember { Store.load(id) }
    if (d == null || page !in d.pages) {
        LaunchedEffect(Unit) { a.back() }
        return
    }
    var src by remember { mutableStateOf<PageSrc?>(null) }
    var img by remember { mutableStateOf<Bitmap?>(null) }
    var quad by remember { mutableStateOf(Cv.FULL) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val s = Store.ensureSrc(d, page)
            Store.save(d, false)
            val b = Img.decode(Store.file(d, s.orig), 1600)
            src = s
            img = b
            quad = s.quad ?: (b?.let { Cv.detect(it) } ?: Cv.FULL)
        }
    }

    fun save() {
        val s = src ?: return
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_processing, 1, 1)
            try {
                val n = withContext(Dispatchers.IO) { Store.reRender(d, page, s.copy(quad = quad)) }
                a.back()
                if (n != null) a.go(Scr.Edit(d.id, n))
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_generic, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                title = { Text(stringResource(R.string.crop)) },
                actions = {
                    TextButton(onClick = { save() }, enabled = src != null) {
                        Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.save))
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            val b = img
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (b == null) CircularProgressIndicator()
                else {
                    val ib = remember(b) { b.asImageBitmap() }
                    CropEditor(ib, quad, { quad = it }, Modifier.fillMaxSize())
                }
            }
            CropTools(
                onAuto = { img?.let { bb -> scope.launch { quad = withContext(Dispatchers.Default) { Cv.detect(bb) } ?: Cv.FULL.also { toast(ctx, ctx.getString(R.string.crop_not_found)) } } } },
                onFull = { quad = Cv.FULL },
            )
            Spacer(Modifier.navigationBarsPadding().height(8.dp))
        }
    }
}

