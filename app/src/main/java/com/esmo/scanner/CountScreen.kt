@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/** Count mode: finds and numbers similar objects; tap to add a missed one or remove a wrong one. */
@Composable
fun CountScreen(path: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    val pts = remember { mutableStateListOf<Offset>() }
    var sens by remember { mutableFloatStateOf(0.5f) }
    var box by remember { mutableStateOf(IntSize.Zero) }
    LaunchedEffect(path) { bmp = withContext(Dispatchers.IO) { Img.decode(File(path), 2000) } }
    LaunchedEffect(bmp, sens) {
        val b = bmp ?: return@LaunchedEffect
        delay(150)
        val r = withContext(Dispatchers.Default) { Cv.countObjects(b, sens) }
        pts.clear(); pts.addAll(r.map { Offset(it.first, it.second) })
    }
    val ib: ImageBitmap? = remember(bmp) { bmp?.asImageBitmap() }

    fun save() {
        val b = bmp ?: return
        val list = pts.toList()
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_processing, 1, 1)
            try {
                val d = withContext(Dispatchers.IO) {
                    val out = b.copy(Bitmap.Config.ARGB_8888, true)
                    val c = android.graphics.Canvas(out)
                    val r = out.width / 70f
                    val dot = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.rgb(227, 38, 47) }
                    val txt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                        color = android.graphics.Color.WHITE; textSize = r * 1.1f; textAlign = android.graphics.Paint.Align.CENTER; isFakeBoldText = true
                    }
                    list.forEachIndexed { i, p ->
                        val x = p.x * out.width; val y = p.y * out.height
                        c.drawCircle(x, y, r, dot)
                        c.drawText("${i + 1}", x, y + txt.textSize / 3, txt)
                    }
                    val banner = android.graphics.Paint().apply { color = android.graphics.Color.argb(200, 0, 0, 0) }
                    c.drawRect(0f, 0f, out.width.toFloat(), r * 4, banner)
                    val big = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE; textSize = r * 2.4f; isFakeBoldText = true }
                    c.drawText(ctx.getString(R.string.count_total, list.size), r, r * 2.9f, big)
                    val doc = Store.create(ctx.getString(R.string.name_count, list.size, nowStamp()))
                    Store.addOriginal(doc, out, PageSrc(""))
                    Store.save(doc)
                    doc
                }
                a.back(); a.go(Scr.DocS(d.id))
            } finally {
                Busy.msg = null
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                title = { Text(stringResource(R.string.count_total, pts.size), fontWeight = FontWeight.Bold) },
                actions = { TextButton(onClick = { save() }, enabled = bmp != null) { Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.save)) } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().onSizeChanged { box = it }, contentAlignment = Alignment.Center) {
                val img = ib
                if (img == null) CircularProgressIndicator()
                else {
                    val sc = if (box.width > 0) min(box.width.toFloat() / img.width, box.height.toFloat() / img.height) else 1f
                    val dw = img.width * sc; val dh = img.height * sc
                    val ox = (box.width - dw) / 2; val oy = (box.height - dh) / 2
                    Canvas(Modifier.fillMaxSize().pointerInput(ox, oy, dw) {
                        detectTapGestures { t ->
                            val n = Offset((t.x - ox) / dw, (t.y - oy) / dh)
                            if (n.x !in 0f..1f || n.y !in 0f..1f) return@detectTapGestures
                            val near = pts.indexOfFirst { hypot((it.x - n.x) * dw, (it.y - n.y) * dh) < 24.dp.toPx() }
                            if (near >= 0) pts.removeAt(near) else pts.add(n)
                        }
                    }) {
                        drawImage(img, dstOffset = IntOffset(ox.roundToInt(), oy.roundToInt()), dstSize = IntSize(dw.roundToInt(), dh.roundToInt()))
                        val r = 11.dp.toPx()
                        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                            color = android.graphics.Color.WHITE; textSize = 11.sp.toPx(); textAlign = android.graphics.Paint.Align.CENTER; isFakeBoldText = true
                        }
                        pts.forEachIndexed { i, p ->
                            val c = Offset(ox + p.x * dw, oy + p.y * dh)
                            drawCircle(Color(0xFFE3262F), r, c)
                            drawCircle(Color.White, r, c, style = Stroke(1.5.dp.toPx()))
                            drawIntoCanvas { it.nativeCanvas.drawText("${i + 1}", c.x, c.y + paint.textSize / 3, paint) }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.sensitivity), style = MaterialTheme.typography.labelLarge)
                Slider(sens, { sens = it }, Modifier.weight(1f).padding(horizontal = 8.dp))
            }
            Text(
                stringResource(R.string.count_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}
