@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun EditScreen(id: String, page: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = Bg.scope
    val d = remember { Store.load(id) }
    if (d == null || page !in d.pages) {
        LaunchedEffect(Unit) { a.back() }
        return
    }
    val file = Store.file(d, page)
    val idx = d.pages.indexOf(page)
    var filter by remember { mutableStateOf(Filter.ORIGINAL) }
    val strengths = remember { mutableStateMapOf<Filter, Float>() }
    val strength = strengths[filter] ?: filter.defaultStrength
    var rot by remember { mutableIntStateOf(0) }
    var allPages by remember { mutableStateOf(false) }
    var src by remember { mutableStateOf<PageSrc?>(null) }
    // The untouched original, perspective-cropped but not rotated or filtered.
    var base by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val s = Store.ensureSrc(d, page)
            Store.save(d, false)
            var b = Img.decode(Store.file(d, s.orig), 1400)
            if (b != null && s.quad != null) b = Cv.warpNorm(b, s.quad)
            filter = s.filter
            if (s.filter != Filter.ORIGINAL) strengths[s.filter] = s.strength
            rot = s.rot
            src = s
            base = b
        }
    }

    var edges by remember { mutableStateOf(Cv.cleanEdges) }
    val edges0 = remember { Cv.cleanEdges }
    var aiReady by remember { mutableStateOf(AiShadow.ready()) }
    var askAi by remember { mutableStateOf(false) }
    // Small copy of the page rendered with every filter, for the filter strip.
    val thumbs by produceState<Map<Filter, ImageBitmap>>(emptyMap(), base, aiReady, edges) {
        val b = base ?: return@produceState
        val small = withContext(Dispatchers.Default) {
            val sc = 220f / maxOf(b.width, b.height)
            Bitmap.createScaledBitmap(b, (b.width * sc).toInt().coerceAtLeast(1), (b.height * sc).toInt().coerceAtLeast(1), true)
        }
        val m = mutableMapOf<Filter, ImageBitmap>()
        for (f in Filter.entries) {
            if (f == Filter.AI_SHADOW && !aiReady) continue
            m[f] = withContext(Dispatchers.Default) { Cv.apply(small, f, f.defaultStrength).asImageBitmap() }
            value = m.toMap()
        }
    }
    val preview by produceState<ImageBitmap?>(null, base, filter, strength, rot, edges) {
        val b = base
        value = if (b == null) null else withContext(Dispatchers.Default) {
            var x = Cv.apply(b, filter, strength)
            if (rot % 360 != 0) x = Img.rotate(x, rot.toFloat())
            x.asImageBitmap()
        }
    }
    val changed = src?.let { it.filter != filter || (filter != Filter.ORIGINAL && it.strength != strength) || it.rot != rot } ?: false || edges != edges0

    fun save() {
        val s0 = src ?: return
        val f = filter
        val st = strength
        val r = rot
        val others = if (allPages) d.pages.filter { it != page } else emptyList()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    Busy.msg = ctx.getString(R.string.busy_processing, 1, others.size + 1)
                    Store.reRender(d, page, s0.copy(rot = r, filter = f, strength = st))
                    // Other pages: two rendered at a time, saved one by one.
                    val jobs = others.map { p -> p to Store.ensureSrc(d, p).copy(filter = f, strength = st) }
                    inPairs(jobs, { (p, s) -> Store.render(Store.file(d, s.orig), s) }) { i, (p, s), out ->
                        Busy.msg = ctx.getString(R.string.busy_processing, minOf(i + 3, others.size + 1), others.size + 1)
                        if (out != null) Store.commitRender(d, p, s, out)
                    }
                }
                a.back()
            } catch (e: Exception) {
                errToast(ctx, e)
            } finally {
                Busy.msg = null
            }
        }
    }

    var askSplit by remember { mutableStateOf(false) }
    var askFlat by remember { mutableStateOf(false) }
    fun flattenAi() {
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_flatten)
            try {
                withContext(Dispatchers.IO) {
                    val b = Img.decode(file, 3000) ?: return@withContext
                    Store.replacePage(d, page, Dewarp.run(b))
                }
                a.back()
            } catch (e: Exception) {
                errToast(ctx, e)
            } finally {
                Busy.msg = null
            }
        }
    }
    fun splitBook(rightFirst: Boolean) {
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_processing, 1, 1)
            try {
                withContext(Dispatchers.IO) {
                    val b = Cv.flattenBook(Img.decode(file, 3000) ?: return@withContext)
                    val gx = Cv.gutterX(b).coerceIn(1, b.width - 1)
                    val left = Bitmap.createBitmap(b, 0, 0, gx, b.height)
                    val right = Bitmap.createBitmap(b, gx, 0, b.width - gx, b.height)
                    val n = Store.replacePage(d, page, if (rightFirst) right else left) ?: return@withContext
                    Store.addOriginal(d, if (rightFirst) left else right, PageSrc(""), d.pages.indexOf(n) + 1)
                    Store.save(d)
                }
                a.back()
            } catch (e: Exception) {
                errToast(ctx, e)
            } finally {
                Busy.msg = null
            }
        }
    }

    fun ocrPage() {
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_ocr)
            try {
                val t = Ocr.file(ctx, file)
                a.go(Scr.TextS(d.id, t))
            } catch (e: Exception) {
                errToast(ctx, e)
            } finally {
                Busy.msg = null
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                title = { Text(stringResource(R.string.edit_page_n, idx + 1)) },
                actions = {
                    TextButton(onClick = { save() }, enabled = changed || allPages) {
                        Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.save))
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                val p = preview
                if (p != null) Image(p, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                else CircularProgressIndicator()
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp)) {
                ToolBtn(Icons.Filled.Crop, stringResource(R.string.crop), dot = CropHints.has(d.id, page)) {
                    CropHints.clear(d.id, page); a.back(); a.go(Scr.Crop(d.id, page))
                }
                ToolBtn(Icons.Filled.RotateLeft, stringResource(R.string.rotate_left)) { rot -= 90 }
                ToolBtn(Icons.Filled.RotateRight, stringResource(R.string.rotate_right)) { rot += 90 }
                ToolBtnSel(Icons.Filled.BorderClear, stringResource(R.string.clean_edges), edges) {
                    edges = !edges; Prefs.setCleanEdges(ctx, edges)
                }
                ToolBtn(Icons.Filled.Draw, stringResource(R.string.annotate)) { a.back(); a.go(Scr.Annotate(d.id, page)) }
                ToolBtn(Icons.Filled.AutoStories, stringResource(R.string.split_book)) { askSplit = true }
                ToolBtn(Icons.Filled.AutoFixHigh, stringResource(R.string.ai_flatten)) { if (Dewarp.ready()) flattenAi() else askFlat = true }
                ToolBtn(Icons.Filled.TextFields, stringResource(R.string.page_text)) { ocrPage() }
                ToolBtn(Icons.Filled.Share, stringResource(R.string.share)) { Share.files(ctx, listOf(file), "image/jpeg") }
                ToolBtn(Icons.Filled.Delete, stringResource(R.string.delete)) { Store.removePage(d, page); a.back() }
            }
            if (filter != Filter.ORIGINAL) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(filter.label), style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(96.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Slider(strength, { strengths[filter] = it }, Modifier.weight(1f))
                    Text("${(strength * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(44.dp), textAlign = TextAlign.End)
                }
            }
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(Filter.entries) { f ->
                    val sel = filter == f
                    Column(
                        Modifier.width(76.dp).clip(RoundedCornerShape(10.dp)).clickable {
                            if (f == Filter.AI_SHADOW && !aiReady) askAi = true else filter = f
                        },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.size(70.dp, 92.dp).clip(RoundedCornerShape(8.dp))
                                .border(
                                    if (sel) BorderStroke(3.dp, MaterialTheme.colorScheme.primary)
                                    else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    RoundedCornerShape(8.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            val t = thumbs[f]
                            if (t != null) Image(t, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            else if (f == Filter.AI_SHADOW && !aiReady) Icon(Icons.Filled.CloudDownload, null, tint = MaterialTheme.colorScheme.primary)
                            else CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        }
                        Text(
                            stringResource(f.label), style = MaterialTheme.typography.labelSmall, maxLines = 2,
                            textAlign = TextAlign.Center,
                            color = if (sel) MaterialTheme.colorScheme.primary else Color.Unspecified,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(allPages, { allPages = it })
                Text(stringResource(R.string.apply_all_pages, d.pages.size))
            }
        }
    }
    if (askAi) AlertDialog(
        onDismissRequest = { askAi = false },
        icon = { Icon(Icons.Filled.AutoAwesome, null) },
        title = { Text(stringResource(R.string.f_ai_shadow)) },
        text = { Text(stringResource(R.string.ai_download_msg)) },
        confirmButton = {
            TextButton(onClick = {
                askAi = false
                scope.launch {
                    try {
                        Busy.msg = ctx.getString(R.string.busy_download, 0)
                        withContext(Dispatchers.IO) { AiShadow.download { p -> Busy.msg = ctx.getString(R.string.busy_download, p) } }
                        aiReady = true
                        filter = Filter.AI_SHADOW
                    } catch (e: Exception) {
                        toast(ctx, ctx.getString(R.string.err_download, e.message ?: ""))
                    } finally {
                        Busy.msg = null
                    }
                }
            }) { Text(stringResource(R.string.download)) }
        },
        dismissButton = { TextButton(onClick = { askAi = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (askFlat) AlertDialog(
        onDismissRequest = { askFlat = false },
        icon = { Icon(Icons.Filled.AutoFixHigh, null) },
        title = { Text(stringResource(R.string.ai_flatten)) },
        text = { Text(stringResource(R.string.ai_flatten_msg)) },
        confirmButton = {
            TextButton(onClick = {
                askFlat = false
                scope.launch {
                    try {
                        Busy.msg = ctx.getString(R.string.busy_download, 0)
                        withContext(Dispatchers.IO) { Dewarp.download { p -> Busy.msg = ctx.getString(R.string.busy_download, p) } }
                        Busy.msg = null
                        flattenAi()
                    } catch (e: Exception) {
                        Busy.msg = null
                        toast(ctx, ctx.getString(R.string.err_download, e.message ?: ""))
                    }
                }
            }) { Text(stringResource(R.string.download)) }
        },
        dismissButton = { TextButton(onClick = { askFlat = false }) { Text(stringResource(R.string.cancel)) } },
    )
    if (askSplit) AlertDialog(
        onDismissRequest = { askSplit = false },
        title = { Text(stringResource(R.string.split_book)) },
        text = { Text(stringResource(R.string.split_book_msg)) },
        confirmButton = { TextButton(onClick = { askSplit = false; splitBook(true) }) { Text(stringResource(R.string.right_first)) } },
        dismissButton = { TextButton(onClick = { askSplit = false; splitBook(false) }) { Text(stringResource(R.string.left_first)) } },
    )
}
