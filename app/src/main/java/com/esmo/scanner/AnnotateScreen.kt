@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.Bitmap
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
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
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class ATool { PEN, HIGHLIGHT, TEXT, ERASE }

/** All coordinates are normalised to the page (0..1); widths and text sizes are fractions of page width. */
private sealed interface Mark {
    data class Line(val pts: List<Offset>, val color: Color, val width: Float, val highlight: Boolean) : Mark
    data class Txt(val at: Offset, val text: String, val color: Color, val size: Float) : Mark
    data class Erase(val a: Offset, val b: Offset) : Mark
}

private val INKS = listOf(Color.Black, Color(0xFFD7141F), Color(0xFF1A3D9C), Color(0xFF1B7F3A), Color(0xFFFFEB3B))

@Composable
fun AnnotateScreen(id: String, page: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val d = remember { Store.load(id) }
    if (d == null || page !in d.pages) {
        LaunchedEffect(Unit) { a.back() }
        return
    }
    val img by produceState<ImageBitmap?>(null, page) {
        value = withContext(Dispatchers.IO) { Img.decode(Store.file(d, page), 2000)?.asImageBitmap() }
    }
    val marks = remember { mutableStateListOf<Mark>() }
    var tool by remember { mutableStateOf(ATool.PEN) }
    var color by remember { mutableStateOf(INKS[2]) }
    var width by remember { mutableFloatStateOf(0.004f) }
    var cur by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var eraseStart by remember { mutableStateOf<Offset?>(null) }
    var eraseEnd by remember { mutableStateOf<Offset?>(null) }
    var textAt by remember { mutableStateOf<Offset?>(null) }
    var box by remember { mutableStateOf(IntSize.Zero) }

    fun save() {
        if (marks.isEmpty()) { a.back(); return }
        val list = marks.toList()
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_processing, 1, 1)
            try {
                withContext(Dispatchers.IO) {
                    var b = Img.decode(Store.file(d, page), 3000) ?: return@withContext
                    val W = b.width.toFloat()
                    val H = b.height.toFloat()
                    val erase = list.filterIsInstance<Mark.Erase>().map {
                        android.graphics.Rect(
                            (min(it.a.x, it.b.x) * W).toInt(), (min(it.a.y, it.b.y) * H).toInt(),
                            (max(it.a.x, it.b.x) * W).toInt(), (max(it.a.y, it.b.y) * H).toInt(),
                        )
                    }
                    if (erase.isNotEmpty()) b = Cv.inpaint(b, erase)
                    val out = b.copy(Bitmap.Config.ARGB_8888, true)
                    val c = android.graphics.Canvas(out)
                    for (m in list) when (m) {
                        is Mark.Line -> {
                            if (m.pts.size < 2) continue
                            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                style = android.graphics.Paint.Style.STROKE
                                strokeWidth = m.width * W
                                strokeCap = if (m.highlight) android.graphics.Paint.Cap.SQUARE else android.graphics.Paint.Cap.ROUND
                                strokeJoin = android.graphics.Paint.Join.ROUND
                                this.color = m.color.toArgb()
                                if (m.highlight) { alpha = 110; xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) }
                            }
                            val path = android.graphics.Path()
                            path.moveTo(m.pts[0].x * W, m.pts[0].y * H)
                            for (i in 1 until m.pts.size) path.lineTo(m.pts[i].x * W, m.pts[i].y * H)
                            c.drawPath(path, p)
                        }
                        is Mark.Txt -> {
                            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                this.color = m.color.toArgb(); textSize = m.size * W
                            }
                            c.drawText(m.text, m.at.x * W, m.at.y * H, p)
                        }
                        is Mark.Erase -> {}
                    }
                    Store.replacePage(d, page, out)
                }
                a.back()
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
                title = { Text(stringResource(R.string.annotate)) },
                actions = {
                    IconButton(onClick = { if (marks.isNotEmpty()) marks.removeAt(marks.lastIndex) }, enabled = marks.isNotEmpty()) {
                        Icon(Icons.Filled.Undo, stringResource(R.string.undo))
                    }
                    TextButton(onClick = { save() }) { Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.save)) }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            val ib = img
            Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { box = it }, contentAlignment = Alignment.Center) {
                if (ib == null) CircularProgressIndicator()
                else {
                    val bw = box.width.toFloat(); val bh = box.height.toFloat()
                    val sc = if (bw > 0) min((bw - 16f) / ib.width, (bh - 16f) / ib.height) else 1f
                    val dw = ib.width * sc; val dh = ib.height * sc
                    val ox = (bw - dw) / 2; val oy = (bh - dh) / 2
                    fun toImg(p: Offset) = Offset(((p.x - ox) / dw).coerceIn(0f, 1f), ((p.y - oy) / dh).coerceIn(0f, 1f))
                    fun toView(p: Offset) = Offset(ox + p.x * dw, oy + p.y * dh)
                    val gestures = when (tool) {
                        ATool.TEXT -> Modifier.pointerInput(tool, ox, oy, dw) { detectTapGestures { textAt = toImg(it) } }
                        ATool.ERASE -> Modifier.pointerInput(tool, ox, oy, dw) {
                            detectDragGestures(
                                onDragStart = { eraseStart = toImg(it); eraseEnd = eraseStart },
                                onDrag = { ch, _ -> ch.consume(); eraseEnd = toImg(ch.position) },
                                onDragEnd = {
                                    val s0 = eraseStart; val e0 = eraseEnd
                                    if (s0 != null && e0 != null) marks.add(Mark.Erase(s0, e0))
                                    eraseStart = null; eraseEnd = null
                                },
                            )
                        }
                        else -> Modifier.pointerInput(tool, ox, oy, dw) {
                            detectDragGestures(
                                onDragStart = { cur = listOf(toImg(it)) },
                                onDrag = { ch, _ -> ch.consume(); cur = cur + toImg(ch.position) },
                                onDragEnd = {
                                    val hl = tool == ATool.HIGHLIGHT
                                    if (cur.size > 1) marks.add(Mark.Line(cur, color, if (hl) width * 4 else width, hl))
                                    cur = emptyList()
                                },
                            )
                        }
                    }
                    Canvas(Modifier.fillMaxSize().then(gestures)) {
                        drawImage(ib, dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()), dstSize = IntSize(dw.roundToInt(), dh.roundToInt()))
                        fun line(pts: List<Offset>, c: Color, w: Float, hl: Boolean) {
                            if (pts.size < 2) return
                            val path = Path().apply {
                                val p0 = toView(pts[0]); moveTo(p0.x, p0.y)
                                for (i in 1 until pts.size) { val p = toView(pts[i]); lineTo(p.x, p.y) }
                            }
                            drawPath(
                                path, if (hl) c.copy(alpha = 0.4f) else c,
                                style = Stroke(w * dw, cap = if (hl) StrokeCap.Square else StrokeCap.Round, join = StrokeJoin.Round),
                            )
                        }
                        fun eraseRect(p: Offset, q: Offset) {
                            val tl = toView(Offset(min(p.x, q.x), min(p.y, q.y)))
                            val br = toView(Offset(max(p.x, q.x), max(p.y, q.y)))
                            drawRect(Color.White.copy(alpha = 0.85f), tl, Size(br.x - tl.x, br.y - tl.y))
                            drawRect(Color(0xFFD7141F), tl, Size(br.x - tl.x, br.y - tl.y), style = Stroke(1.5.dp.toPx()))
                        }
                        for (m in marks) when (m) {
                            is Mark.Line -> line(m.pts, m.color, m.width, m.highlight)
                            is Mark.Erase -> eraseRect(m.a, m.b)
                            is Mark.Txt -> drawIntoCanvas {
                                val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    this.color = m.color.toArgb(); textSize = m.size * dw
                                }
                                val v = toView(m.at)
                                it.nativeCanvas.drawText(m.text, v.x, v.y, p)
                            }
                        }
                        val hl = tool == ATool.HIGHLIGHT
                        line(cur, color, if (hl) width * 4 else width, hl)
                        val es = eraseStart; val ee = eraseEnd
                        if (es != null && ee != null) eraseRect(es, ee)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
                ToolBtnSel(Icons.Filled.Edit, stringResource(R.string.pen), tool == ATool.PEN) { tool = ATool.PEN }
                ToolBtnSel(Icons.Filled.BorderColor, stringResource(R.string.highlighter), tool == ATool.HIGHLIGHT) {
                    tool = ATool.HIGHLIGHT; if (color != INKS[4]) color = INKS[4]
                }
                ToolBtnSel(Icons.Filled.TextFields, stringResource(R.string.text_tool), tool == ATool.TEXT) { tool = ATool.TEXT }
                ToolBtnSel(Icons.Filled.AutoFixNormal, stringResource(R.string.smart_erase), tool == ATool.ERASE) { tool = ATool.ERASE }
            }
            if (tool != ATool.ERASE) Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                INKS.forEach { c ->
                    Box(
                        Modifier.padding(end = 10.dp).size(30.dp).clip(CircleShape).background(c)
                            .border(if (c == color) 3.dp else 1.dp, if (c == color) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                            .clickable { color = c },
                    )
                }
                Slider(width, { width = it }, Modifier.weight(1f), valueRange = 0.0015f..0.012f)
            }
            Text(
                stringResource(
                    when (tool) {
                        ATool.TEXT -> R.string.hint_text
                        ATool.ERASE -> R.string.hint_erase
                        else -> R.string.hint_draw
                    }
                ),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
    }

    textAt?.let { at ->
        var t by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { textAt = null },
            title = { Text(stringResource(R.string.add_text)) },
            text = { OutlinedTextField(t, { t = it }, singleLine = false) },
            confirmButton = {
                TextButton(onClick = {
                    if (t.isNotBlank()) marks.add(Mark.Txt(at, t, color, width * 9f))
                    textAt = null
                }) { Text(stringResource(R.string.apply)) }
            },
            dismissButton = { TextButton(onClick = { textAt = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun ToolBtnSel(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.padding(2.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(14.dp))
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent),
    ) { ToolBtn(icon, label) { onClick() } }
}
