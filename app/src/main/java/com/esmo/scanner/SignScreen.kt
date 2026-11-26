@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.BitmapFactory
import android.graphics.PointF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun SignScreen(id: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val d = remember { Store.load(id) }
    if (d == null || d.pages.isEmpty()) {
        LaunchedEffect(Unit) { toast(ctx, "أضف صفحة أولاً"); a.back() }
        return
    }
    val savedFile = remember { File(ctx.filesDir, "signature.png") }
    val saved = remember { if (savedFile.exists()) BitmapFactory.decodeFile(savedFile.path) else null }
    val strokes = remember { mutableStateListOf<List<Offset>>() }
    var cur by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var pageIdx by remember { mutableIntStateOf(d.pages.lastIndex) } // -1 = all pages
    var corner by remember { mutableIntStateOf(0) }
    var scale by remember { mutableFloatStateOf(0.3f) }
    val inks = listOf(Color.Black, Color(0xFF1A3D9C), Color(0xFFB3261E))
    var ink by remember { mutableStateOf(inks[1]) }
    val strokePx = with(LocalDensity.current) { 4.dp.toPx() }

    fun apply() {
        scope.launch {
            Busy.msg = "جاري إضافة التوقيع…"
            try {
                withContext(Dispatchers.IO) {
                    val pts = strokes.map { s -> s.map { PointF(it.x, it.y) } }
                    val sig = if (pts.isNotEmpty()) {
                        Img.signature(pts, ink.toArgb(), strokePx)?.also { Img.savePng(it, savedFile) }
                    } else saved
                    if (sig == null) throw Exception("ارسم توقيعك أولاً")
                    val targets = if (pageIdx < 0) d.pages.toList() else listOf(d.pages[pageIdx])
                    for (p in targets) {
                        val full = Img.decode(Store.file(d, p), 3000) ?: continue
                        Store.replacePage(d, p, Img.stamp(full, sig, corner, scale))
                    }
                }
                toast(ctx, "تمت إضافة التوقيع")
                a.back()
            } catch (e: Exception) {
                toast(ctx, e.message ?: "حدث خطأ")
            } finally {
                Busy.msg = null
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, "رجوع") } },
                title = { Text("التوقيع الإلكتروني") },
                actions = { TextButton(onClick = { apply() }) { Text("تطبيق") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("ارسم توقيعك داخل المربع", style = MaterialTheme.typography.titleSmall)
            Canvas(
                Modifier.fillMaxWidth().height(220.dp)
                    .background(Color.White, RoundedCornerShape(12.dp))
                    .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { cur = listOf(it) },
                            onDrag = { change, _ -> change.consume(); cur = cur + change.position },
                            onDragEnd = { if (cur.size > 1) strokes.add(cur); cur = emptyList() },
                        )
                    },
            ) {
                (strokes + listOf(cur)).forEach { s ->
                    if (s.size > 1) {
                        val path = Path().apply {
                            moveTo(s[0].x, s[0].y)
                            for (i in 1 until s.size) lineTo(s[i].x, s[i].y)
                        }
                        drawPath(path, ink, style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                inks.forEach { c ->
                    FilterChip(ink == c, { ink = c }, label = {
                        Box(Modifier.size(18.dp).background(c, RoundedCornerShape(9.dp)))
                    })
                }
                Spacer(Modifier.weight(1f))
                OutlinedButton(onClick = { strokes.clear() }) { Text("مسح الرسم") }
            }
            if (saved != null) {
                Text("توقيعك المحفوظ (يُستخدم إذا لم ترسم توقيعًا جديدًا):", style = MaterialTheme.typography.bodySmall)
                Image(saved.asImageBitmap(), null, Modifier.height(60.dp))
            }
            HorizontalDivider()
            Text("الصفحة", style = MaterialTheme.typography.titleSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item { FilterChip(pageIdx == -1, { pageIdx = -1 }, label = { Text("كل الصفحات") }) }
                items(d.pages.size) { i -> FilterChip(pageIdx == i, { pageIdx = i }, label = { Text("صفحة ${i + 1}") }) }
            }
            Text("المكان", style = MaterialTheme.typography.titleSmall)
            val corners = listOf("أسفل يمين", "أسفل يسار", "أعلى يمين", "أعلى يسار")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(corners.size) { i -> FilterChip(corner == i, { corner = i }, label = { Text(corners[i]) }) }
            }
            Text("الحجم: ${(scale * 100).toInt()}% من عرض الصفحة", style = MaterialTheme.typography.titleSmall)
            Slider(scale, { scale = it }, valueRange = 0.12f..0.6f)
        }
    }
}
