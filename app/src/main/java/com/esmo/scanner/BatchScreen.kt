@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

private val BATCH_FILTERS = listOf(Filter.ORIGINAL, Filter.MAGIC, Filter.NO_SHADOW, Filter.BW, Filter.GRAY)

/**
 * Continuous scanner: tap the shutter (or turn on auto-capture) page after page with no review step.
 * On "Done" every page is auto-cropped, filtered and saved, and a ready PDF is offered.
 * With a target document the pages are appended to it instead.
 */
@Composable
fun BatchScreen(target: String?, a: Actions) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val main = remember { ContextCompat.getMainExecutor(ctx) }
    val worker = remember { Executors.newSingleThreadExecutor() }
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
        if (!it) toast(ctx, ctx.getString(R.string.camera_denied))
    }
    LaunchedEffect(Unit) { if (!granted) permL.launch(Manifest.permission.CAMERA) }

    val shots = remember { mutableStateListOf<File>() }
    val tmpDir = remember { File(ctx.cacheDir, "batch").apply { deleteRecursively(); mkdirs() } }
    var flash by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    var crop by remember { mutableStateOf(true) }
    var bookSplit by remember { mutableStateOf(false) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var filter by remember { mutableStateOf(Prefs.lastFilter(ctx)) }
    var review by remember { mutableStateOf(false) }
    var reviewIdx by remember { mutableIntStateOf(0) }
    val quads = remember { mutableStateListOf<FloatArray>() }
    var busyShot by remember { mutableStateOf(false) }
    var blink by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf<Pair<Doc, File>?>(null) }

    val capture = remember {
        ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
    }
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FIT_CENTER } }

    LaunchedEffect(flash) { capture.flashMode = if (flash) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF }

    DisposableEffect(granted, review) {
        var provider: ProcessCameraProvider? = null
        if (granted && !review) {
            val fut = ProcessCameraProvider.getInstance(ctx)
            fut.addListener({
                try {
                    val p = fut.get()
                    provider = p
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    p.unbindAll()
                    p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                } catch (e: Exception) {
                    toast(ctx, ctx.getString(R.string.err_generic, e.message ?: ""))
                }
            }, main)
        }
        onDispose {
            provider?.unbindAll()
        }
    }
    DisposableEffect(Unit) { onDispose { worker.shutdown() } }

    fun shoot() {
        if (busyShot || !granted) return
        busyShot = true
        blink = true
        capture.takePicture(worker, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try {
                    val rot = image.imageInfo.rotationDegrees
                    var b = image.toBitmap()
                    image.close()
                    if (rot != 0) b = Img.rotate(b, rot.toFloat())
                    val f = File(tmpDir, "s_${System.currentTimeMillis()}.jpg")
                    Img.saveJpeg(b, f, 92)
                    main.execute { shots.add(f); busyShot = false }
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
    LaunchedEffect(auto, granted) {
        while (auto && granted) {
            for (i in 3 downTo 1) { countdown = i; delay(1000) }
            countdown = 0
            shoot()
            delay(400)
        }
        countdown = 0
    }

    /** Step 1 of finishing: detect page edges on every shot, then open the crop review. */
    fun startReview() {
        auto = false
        if (shots.isEmpty()) { a.back(); return }
        val list = shots.toList()
        val detectEdges = crop
        scope.launch {
            try {
                val qs = withContext(Dispatchers.Default) {
                    list.mapIndexed { i, f ->
                        Busy.msg = ctx.getString(R.string.busy_detect, i + 1, list.size)
                        if (!detectEdges) Cv.FULL
                        else Img.decode(f, 1200)?.let { Cv.detect(it) } ?: Cv.FULL
                    }
                }
                quads.clear(); quads.addAll(qs)
                reviewIdx = 0
                review = true
            } finally {
                Busy.msg = null
            }
        }
    }

    /** Step 2: build the document from the originals with the reviewed crops and the chosen filter. */
    fun finish() {
        val list = shots.toList()
        val qs = quads.toList()
        val f = filter
        val split = bookSplit
        Prefs.setLastFilter(ctx, f)
        scope.launch {
            try {
                val d = withContext(Dispatchers.IO) {
                    val doc = target?.let { Store.load(it) } ?: Store.create(ctx.getString(R.string.name_doc, nowStamp()))
                    list.forEachIndexed { i, file ->
                        Busy.msg = ctx.getString(R.string.busy_processing, i + 1, list.size)
                        val orig = Img.decode(file, 3000) ?: return@forEachIndexed
                        val q = qs.getOrNull(i)?.takeIf { !it.contentEquals(Cv.FULL) }
                        if (split) {
                            // Book spread: crop, then cut at the fold into two pages (right page first for RTL books)
                            val page = if (q != null) Cv.warpNorm(orig, q) else orig
                            val gx = Cv.gutterX(page).coerceIn(1, page.width - 1)
                            val left = android.graphics.Bitmap.createBitmap(page, 0, 0, gx, page.height)
                            val right = android.graphics.Bitmap.createBitmap(page, gx, 0, page.width - gx, page.height)
                            for (half in if (rtl) listOf(right, left) else listOf(left, right)) {
                                Store.addOriginal(doc, half, PageSrc("", null, 0, f, f.defaultStrength))
                            }
                        } else {
                            Store.addOriginal(doc, orig, PageSrc("", q, 0, f, f.defaultStrength))
                        }
                    }
                    Store.save(doc)
                    tmpDir.deleteRecursively()
                    doc
                }
                if (target != null) {
                    toast(ctx, ctx.getString(R.string.added_n_pages, list.size))
                    a.back()
                } else {
                    Busy.msg = ctx.getString(R.string.busy_pdf)
                    val pdf = withContext(Dispatchers.IO) { Pdf.export(ctx, d, Pdf.Q.MID, true, "") }
                    ready = d to pdf
                }
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_generic, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }

    if (review && shots.isNotEmpty()) {
        BackHandler { review = false }
        val i = reviewIdx.coerceIn(0, shots.lastIndex)
        val shot = shots[i]
        val img by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, shot) {
            value = withContext(Dispatchers.IO) { Img.decode(shot, 1600)?.asImageBitmap() }
        }
        Scaffold(
            topBar = {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = { review = false }) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.back)) } },
                    title = { Text(stringResource(R.string.review_n, i + 1, shots.size)) },
                    actions = {
                        IconButton(onClick = {
                            shots.removeAt(i); quads.removeAt(i)
                            if (shots.isEmpty()) review = false else reviewIdx = i.coerceAtMost(shots.lastIndex)
                        }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete_page)) }
                    },
                )
            },
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val ib = img
                    if (ib == null || i >= quads.size) CircularProgressIndicator()
                    else CropEditor(ib, quads[i], { quads[i] = it }, Modifier.fillMaxSize())
                }
                CropTools(
                    onAuto = {
                        scope.launch {
                            val q = withContext(Dispatchers.Default) { Img.decode(shot, 1200)?.let { Cv.detect(it) } }
                            if (q == null) toast(ctx, ctx.getString(R.string.crop_not_found)) else quads[i] = q
                        }
                    },
                    onFull = { quads[i] = Cv.FULL },
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(BATCH_FILTERS) { f -> FilterChip(filter == f, { filter = f }, label = { Text(stringResource(f.label)) }) }
                }
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(onClick = { reviewIdx = i - 1 }, enabled = i > 0) { Text(stringResource(R.string.prev)) }
                    Spacer(Modifier.weight(1f))
                    if (i < shots.lastIndex) {
                        Button(onClick = { reviewIdx = i + 1 }) { Text(stringResource(R.string.next)) }
                    } else {
                        Button(onClick = { finish() }) {
                            Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp))
                            Text(stringResource(if (target != null) R.string.add_pages else R.string.make_pdf))
                        }
                    }
                }
            }
        }
        ready?.let { (d, pdf) -> PdfReadyDialog(d, pdf, a) { ready = null } }
        return
    }

    BackHandler(enabled = shots.isNotEmpty()) { confirmExit = true }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (granted) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        } else {
            Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(stringResource(R.string.camera_needed), color = Color.White)
                Spacer(Modifier.height(12.dp))
                Button(onClick = { permL.launch(Manifest.permission.CAMERA) }) { Text(stringResource(R.string.allow_camera)) }
            }
        }
        if (blink) Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = 0.45f)))
        if (countdown > 0) Text(
            "$countdown", color = Color.White, fontSize = 96.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.Center),
        )

        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(8.dp).align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { if (shots.isNotEmpty()) confirmExit = true else a.back() }) {
                Icon(Icons.Filled.Close, stringResource(R.string.close), tint = Color.White)
            }
            Spacer(Modifier.weight(1f))
            CamToggle(if (flash) Icons.Filled.FlashOn else Icons.Filled.FlashOff, stringResource(R.string.flash), flash) { flash = !flash }
            CamToggle(Icons.Filled.Timer, stringResource(R.string.auto_capture), auto) { auto = !auto }
            CamToggle(Icons.Filled.Crop, stringResource(R.string.auto_crop), crop) { crop = !crop }
            CamToggle(Icons.Filled.MenuBook, stringResource(R.string.two_pages), bookSplit) { bookSplit = !bookSplit }
        }

        Column(
            Modifier.fillMaxWidth().align(Alignment.BottomCenter).background(Color.Black.copy(alpha = 0.55f))
                .navigationBarsPadding().padding(bottom = 12.dp),
        ) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(BATCH_FILTERS) { f ->
                    FilterChip(
                        filter == f, { filter = f }, label = { Text(stringResource(f.label)) },
                        colors = FilterChipDefaults.filterChipColors(
                            labelColor = Color.White, selectedContainerColor = Color.White, selectedLabelColor = Color.Black,
                        ),
                    )
                }
            }
            Text(
                if (auto) stringResource(R.string.auto_hint) else stringResource(R.string.batch_hint),
                color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(bottom = 8.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    shots.lastOrNull()?.let { last ->
                        Box {
                            Thumb(last, 200, Modifier.size(56.dp, 72.dp).clip(RoundedCornerShape(6.dp)))
                            Box(
                                Modifier.align(Alignment.TopEnd).offset(x = 8.dp, y = (-8).dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                                    .padding(horizontal = 7.dp, vertical = 1.dp),
                            ) { Text("${shots.size}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium) }
                        }
                    }
                }
                Box(
                    Modifier.size(78.dp).clip(CircleShape).border(5.dp, Color.White, CircleShape).padding(8.dp)
                        .clip(CircleShape).background(if (busyShot) Color.Gray else Color.White)
                        .clickable(enabled = granted) { shoot() },
                )
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    Button(onClick = { startReview() }, enabled = shots.isNotEmpty() && !busyShot) {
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

@Composable
private fun PdfReadyDialog(d: Doc, pdf: File, a: Actions, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Filled.PictureAsPdf, null) },
        title = { Text(stringResource(R.string.pdf_ready)) },
        text = { Text(stringResource(R.string.pdf_ready_msg, d.pages.size, pdf.name)) },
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
