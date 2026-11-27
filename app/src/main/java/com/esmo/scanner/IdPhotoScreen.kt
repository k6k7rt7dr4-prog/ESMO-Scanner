@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min

/** Photo sizes (mm) and how much of the height the head (crown to chin) should fill. */
enum class PhotoSpec(@StringRes val label: Int, val wMm: Float, val hMm: Float, val head: Float) {
    P35x45(R.string.ps_35x45, 35f, 45f, 0.72f),
    P40x60(R.string.ps_40x60, 40f, 60f, 0.62f),
    P30x40(R.string.ps_30x40, 30f, 40f, 0.70f),
    P25x35(R.string.ps_25x35, 25f, 35f, 0.70f),
    P51x51(R.string.ps_51x51, 51f, 51f, 0.60f),
}

private val BACKGROUNDS = listOf(Color.White, Color(0xFFEDEDED), Color(0xFF3B82C4), Color(0xFFD7141F))

/**
 * Passport / visa / ID photo maker: removes the background (on-device person segmentation),
 * centres and scales the head with face detection, and lays copies out on a printable 4x6" sheet.
 */
@Composable
fun IdPhotoScreen(path: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var spec by remember { mutableStateOf(PhotoSpec.P35x45) }
    var bg by remember { mutableStateOf(BACKGROUNDS[0]) }
    // person photo (working size), its foreground mask (0..1) and the face box
    var src by remember { mutableStateOf<Bitmap?>(null) }
    var mask by remember { mutableStateOf<FloatArray?>(null) }
    var face by remember { mutableStateOf<android.graphics.Rect?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(path) {
        try {
            val b = withContext(Dispatchers.IO) { Img.decode(File(path), 1600) } ?: throw Exception("image")
            val img = InputImage.fromBitmap(b, 0)
            val faces = FaceDetection.getClient(
                FaceDetectorOptions.Builder().setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE).build()
            ).process(img).await()
            val seg = Segmentation.getClient(
                SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).enableRawSizeMask().build()
            ).process(img).await()
            val buf = seg.buffer
            buf.rewind()
            val mw = seg.width
            val mh = seg.height
            val raw = FloatArray(mw * mh)
            buf.asFloatBuffer().get(raw)
            val m = if (mw == b.width && mh == b.height) raw else withContext(Dispatchers.Default) {
                FloatArray(b.width * b.height) { i ->
                    val x = (i % b.width) * mw / b.width
                    val y = (i / b.width) * mh / b.height
                    raw[y * mw + x]
                }
            }
            src = b
            mask = m
            face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }?.boundingBox
            if (face == null) error = ctx.getString(R.string.no_face)
        } catch (e: Exception) {
            error = ctx.getString(R.string.err_generic, e.message ?: "")
        }
    }

    val photo by produceState<Bitmap?>(null, src, mask, face, spec, bg) {
        val b = src; val m = mask
        value = if (b == null || m == null) null else withContext(Dispatchers.Default) { compose(b, m, face, spec, bg.toArgb()) }
    }
    val sheet by produceState<Bitmap?>(null, photo) {
        val p = photo
        value = if (p == null) null else withContext(Dispatchers.Default) { sheet4x6(p, spec) }
    }

    fun save() {
        val p = photo ?: return
        val s = sheet ?: return
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_processing, 1, 1)
            try {
                val d = withContext(Dispatchers.IO) {
                    val doc = Store.create(ctx.getString(R.string.name_id_photo, nowStamp()))
                    Store.addOriginal(doc, p, PageSrc(""))
                    Store.addOriginal(doc, s, PageSrc(""))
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
                title = { Text(stringResource(R.string.t_id_photo)) },
                actions = {
                    TextButton(onClick = { save() }, enabled = photo != null) {
                        Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.save))
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val p = photo
            if (p == null && error == null) CircularProgressIndicator()
            if (p != null) Image(
                p.asImageBitmap(), null,
                Modifier.height(240.dp).aspectRatio(spec.wMm / spec.hMm).border(1.dp, MaterialTheme.colorScheme.outline),
                contentScale = ContentScale.Fit,
            )
            Text(stringResource(R.string.photo_size), style = MaterialTheme.typography.titleSmall, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PhotoSpec.entries.forEach { s -> FilterChip(spec == s, { spec = s }, label = { Text(stringResource(s.label)) }) }
            }
            Text(stringResource(R.string.background), style = MaterialTheme.typography.titleSmall, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BACKGROUNDS.forEach { c ->
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).background(c)
                            .border(if (c == bg) 3.dp else 1.dp, if (c == bg) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                            .clickable { bg = c },
                    )
                }
            }
            sheet?.let {
                Text(stringResource(R.string.print_sheet), style = MaterialTheme.typography.titleSmall, modifier = Modifier.fillMaxWidth())
                Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(1.5f).border(1.dp, MaterialTheme.colorScheme.outline))
            }
            Text(stringResource(R.string.id_photo_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Background replacement + head-centred crop at 300 dpi. */
private fun compose(b: Bitmap, m: FloatArray, face: android.graphics.Rect?, spec: PhotoSpec, bgColor: Int): Bitmap {
    val w = b.width; val h = b.height
    val px = IntArray(w * h)
    b.getPixels(px, 0, w, 0, 0, w, h)
    val br = (bgColor shr 16) and 255; val bgG = (bgColor shr 8) and 255; val bb = bgColor and 255
    for (i in px.indices) {
        val a = ((m[i] - 0.25f) / 0.5f).coerceIn(0f, 1f)
        val c = px[i]
        val r = (((c shr 16) and 255) * a + br * (1 - a)).toInt()
        val g = (((c shr 8) and 255) * a + bgG * (1 - a)).toInt()
        val bl = ((c and 255) * a + bb * (1 - a)).toInt()
        px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }
    val cut = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    val outW = (spec.wMm / 25.4f * 300).toInt()
    val outH = (spec.hMm / 25.4f * 300).toInt()
    // Head = from the top of the hair (about 45% of the face box above it) to the chin.
    val f = face ?: android.graphics.Rect(w / 4, h / 5, w * 3 / 4, h * 3 / 5)
    val headTop = f.top - 0.45f * f.height()
    val chin = f.bottom + 0.05f * f.height()
    val headH = chin - headTop
    val cropH = headH / spec.head
    val cropW = cropH * spec.wMm / spec.hMm
    val left = f.exactCenterX() - cropW / 2
    val top = headTop - (cropH - headH) * 0.40f
    val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    c.drawColor(bgColor)
    val s = outW / cropW
    c.drawBitmap(cut, null, RectF(-left * s, -top * s, (w - left) * s, (h - top) * s), Paint(Paint.FILTER_BITMAP_FLAG))
    return out
}

/** Copies of the photo on a 6x4 inch print sheet (300 dpi) with thin cut lines. */
private fun sheet4x6(p: Bitmap, spec: PhotoSpec): Bitmap {
    val sw = 1800; val sh = 1200; val gap = 30
    val out = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
    val c = Canvas(out)
    c.drawColor(android.graphics.Color.WHITE)
    val cols = max(1, (sw - gap) / (p.width + gap))
    val rows = max(1, (sh - gap) / (p.height + gap))
    val totalW = cols * p.width + (cols - 1) * gap
    val totalH = rows * p.height + (rows - 1) * gap
    val x0 = (sw - totalW) / 2f; val y0 = (sh - totalH) / 2f
    val line = Paint().apply { color = android.graphics.Color.LTGRAY; strokeWidth = 2f; style = Paint.Style.STROKE }
    for (r in 0 until rows) for (k in 0 until cols) {
        val x = x0 + k * (p.width + gap); val y = y0 + r * (p.height + gap)
        c.drawBitmap(p, x, y, null)
        c.drawRect(x - 1, y - 1, x + p.width + 1, y + p.height + 1, line)
    }
    return out
}
