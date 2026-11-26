@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

@Composable
fun DocScreen(id: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val rev = Store.rev
    val d = remember(rev, id) { Store.load(id) }
    if (d == null) {
        LaunchedEffect(Unit) { a.back() }
        return
    }
    var menu by remember { mutableStateOf(false) }
    var reorder by remember { mutableStateOf(false) }
    var compress by remember { mutableStateOf(false) }
    var fileReady by remember { mutableStateOf<Pair<java.io.File, String>?>(null) }
    var dialog by remember { mutableStateOf("") }

    fun work(msg: String, block: suspend () -> Unit) {
        scope.launch {
            Busy.msg = msg
            try {
                block()
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_generic, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }

    fun ocrAll() = work(ctx.getString(R.string.busy_ocr)) {
        val t = Ocr.doc(ctx, d)
        d.ocr = t
        withContext(Dispatchers.IO) { Store.save(d, false) }
        a.go(Scr.TextS(d.id))
    }

    fun printDoc() = work(ctx.getString(R.string.busy_print)) {
        val f = withContext(Dispatchers.IO) { Pdf.export(ctx, d, Pdf.Q.MID, true, "") }
        Pdf.print(ctx, f, d.name)
    }

    fun saveImages() = work(ctx.getString(R.string.busy_gallery)) {
        val n = withContext(Dispatchers.IO) {
            Store.files(d).mapIndexed { i, f ->
                Share.saveToMedia(ctx, f, "${Pdf.safe(d.name)}_${i + 1}.jpg", "image/jpeg", true)
            }.count { it }
        }
        toast(ctx, ctx.getString(R.string.saved_n_images, n))
    }

    fun idCardMerge() {
        if (d.pages.size < 2) {
            toast(ctx, ctx.getString(R.string.need_two_pages)); return
        }
        work(ctx.getString(R.string.busy_id)) {
            withContext(Dispatchers.IO) {
                val p0 = d.pages[0]
                val p1 = d.pages[1]
                val x = Img.decode(Store.file(d, p0), 2400)
                val y = Img.decode(Store.file(d, p1), 2400)
                if (x != null && y != null) {
                    Store.addBitmap(d, Img.idCard(x, y), 0)
                    Store.removePage(d, p0)
                    Store.removePage(d, p1)
                }
            }
            toast(ctx, ctx.getString(R.string.id_done))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.back)) } },
                title = { Text(d.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    if (reorder) {
                        TextButton(onClick = { reorder = false }) { Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.done)) }
                        return@TopAppBar
                    }
                    IconButton(onClick = { reorder = true }, enabled = d.pages.size > 1) { Icon(Icons.Filled.SwapVert, stringResource(R.string.reorder)) }
                    IconButton(onClick = { dialog = "export" }) { Icon(Icons.Filled.PictureAsPdf, "PDF") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, stringResource(R.string.more)) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.rename)) }, leadingIcon = { Icon(Icons.Filled.Edit, null) },
                                onClick = { menu = false; dialog = "rename" },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.move_folder)) }, leadingIcon = { Icon(Icons.Filled.Folder, null) },
                                onClick = { menu = false; dialog = "folder" },
                            )
                            DropdownMenuItem(
                                text = { Text(if (d.fav) stringResource(R.string.fav_remove) else stringResource(R.string.fav_add)) },
                                leadingIcon = { Icon(Icons.Filled.Star, null) },
                                onClick = { menu = false; d.fav = !d.fav; Store.save(d, false) },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.merge_here)) }, leadingIcon = { Icon(Icons.Filled.MergeType, null) },
                                onClick = { menu = false; dialog = "merge" },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.convert_office)) }, leadingIcon = { Icon(Icons.Filled.Description, null) },
                                onClick = { menu = false; dialog = "convert" },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.split_pdf)) }, leadingIcon = { Icon(Icons.Filled.CallSplit, null) },
                                onClick = { menu = false; dialog = "split" },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.compress_pdf)) }, leadingIcon = { Icon(Icons.Filled.Compress, null) },
                                onClick = { menu = false; compress = true; dialog = "export" },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (d.locked) R.string.unlock_doc else R.string.lock_doc)) },
                                leadingIcon = { Icon(if (d.locked) Icons.Filled.LockOpen else Icons.Filled.Lock, null) },
                                onClick = {
                                    menu = false
                                    if (!d.locked && !canAuth(ctx)) {
                                        toast(ctx, ctx.getString(R.string.enable_screen_lock))
                                    } else {
                                        authenticate(ctx as androidx.fragment.app.FragmentActivity) {
                                            d.locked = !d.locked
                                            if (d.locked) Locks.openDocs.add(d.id)
                                            Store.save(d, false)
                                            toast(ctx, ctx.getString(if (d.locked) R.string.doc_locked else R.string.doc_unlocked))
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.delete_doc)) }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
                                onClick = { menu = false; dialog = "delete" },
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    Modifier.fillMaxWidth().navigationBarsPadding().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    ToolBtn(Icons.Filled.AddAPhoto, stringResource(R.string.add_page)) { a.go(Scr.Batch(d.id)) }
                    ToolBtn(Icons.Filled.AddPhotoAlternate, stringResource(R.string.from_gallery)) { a.pickImages(d.id) }
                    ToolBtn(Icons.Filled.TextFields, stringResource(R.string.extract_text)) { ocrAll() }
                    ToolBtn(Icons.Filled.Share, stringResource(R.string.share_images)) { Share.files(ctx, Store.files(d), "image/jpeg") }
                    ToolBtn(Icons.Filled.Download, stringResource(R.string.save_gallery)) { saveImages() }
                    ToolBtn(Icons.Filled.Print, stringResource(R.string.print)) { printDoc() }
                    ToolBtn(Icons.Filled.Draw, stringResource(R.string.sign)) { a.go(Scr.Sign(d.id)) }
                    ToolBtn(Icons.Filled.Badge, stringResource(R.string.t_id)) { idCardMerge() }
                }
            }
        },
    ) { pad ->
        if (reorder) {
            ReorderList(d, Modifier.padding(pad))
            return@Scaffold
        }
        LazyVerticalGrid(
            GridCells.Adaptive(150.dp),
            Modifier.padding(pad).fillMaxSize(),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            itemsIndexed(d.pages, key = { _, p -> p }) { i, p ->
                Card(onClick = { a.go(Scr.Edit(d.id, p)) }) {
                    Box {
                        Thumb(Store.file(d, p), 500, Modifier.fillMaxWidth().aspectRatio(0.72f))
                        Box(
                            Modifier.align(Alignment.TopStart).padding(6.dp)
                                .background(MaterialTheme.colorScheme.primary, CircleShape)
                                .padding(horizontal = 9.dp, vertical = 2.dp),
                        ) { Text("${i + 1}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelMedium) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconButton(enabled = i > 0, onClick = {
                            Collections.swap(d.pages, i, i - 1); Store.save(d)
                        }) { Icon(Icons.Filled.KeyboardArrowRight, stringResource(R.string.move_earlier)) }
                        IconButton(onClick = {
                            work(ctx.getString(R.string.busy_extract)) {
                                val nd = withContext(Dispatchers.IO) {
                                    val x = Store.create(d.name + " - " + ctx.getString(R.string.page_n, i + 1), d.folder)
                                    Store.copyPage(d, p, x); Store.save(x); x
                                }
                                toast(ctx, ctx.getString(R.string.new_doc_created, nd.name))
                            }
                        }) { Icon(Icons.Filled.ContentCut, stringResource(R.string.extract_page)) }
                        IconButton(onClick = { Store.removePage(d, p) }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete_page)) }
                        IconButton(enabled = i < d.pages.lastIndex, onClick = {
                            Collections.swap(d.pages, i, i + 1); Store.save(d)
                        }) { Icon(Icons.Filled.KeyboardArrowLeft, stringResource(R.string.move_later)) }
                    }
                }
            }
            item {
                Card(onClick = { a.go(Scr.Batch(d.id)) }) {
                    Column(
                        Modifier.fillMaxWidth().aspectRatio(0.72f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(Icons.Filled.Add, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.add_pages))
                    }
                }
            }
        }
    }

    when (dialog) {
        "rename" -> {
            var n by remember { mutableStateOf(d.name) }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.rename)) },
                text = { OutlinedTextField(n, { n = it }, singleLine = true) },
                confirmButton = {
                    TextButton(onClick = {
                        if (n.isNotBlank()) { d.name = n.trim(); Store.save(d) }; dialog = ""
                    }) { Text(stringResource(R.string.save)) }
                },
                dismissButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.cancel)) } },
            )
        }

        "folder" -> {
            var n by remember { mutableStateOf(d.folder) }
            val existing = remember { Store.folders() }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.move_folder)) },
                text = {
                    Column {
                        OutlinedTextField(n, { n = it }, singleLine = true, label = { Text(stringResource(R.string.folder_hint)) })
                        if (existing.isNotEmpty()) LazyRow(
                            Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) { items(existing) { f -> AssistChip(onClick = { n = f }, label = { Text(f) }) } }
                    }
                },
                confirmButton = { TextButton(onClick = { d.folder = n.trim(); Store.save(d); dialog = "" }) { Text(stringResource(R.string.move)) } },
                dismissButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.cancel)) } },
            )
        }

        "merge" -> {
            val others = remember { Store.all().filter { it.id != d.id } }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.merge_title)) },
                text = {
                    if (others.isEmpty()) Text(stringResource(R.string.no_other_docs))
                    else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(others) { o ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                                    dialog = ""
                                    work(ctx.getString(R.string.busy_merge)) {
                                        withContext(Dispatchers.IO) { o.pages.forEach { Store.copyPage(o, it, d) }; Store.save(d) }
                                        toast(ctx, ctx.getString(R.string.added_n_pages, o.pages.size))
                                    }
                                }.padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Thumb(o.pages.firstOrNull()?.let { Store.file(o, it) }, 160, Modifier.size(40.dp, 52.dp))
                                Spacer(Modifier.width(10.dp))
                                Text("${o.name} (${o.pages.size})", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.close)) } },
            )
        }

        "delete" -> AlertDialog(
            onDismissRequest = { dialog = "" },
            title = { Text(stringResource(R.string.delete_doc_q)) },
            text = { Text(stringResource(R.string.delete_doc_msg, d.name)) },
            confirmButton = { TextButton(onClick = { dialog = ""; Store.delete(d); a.back() }) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.cancel)) } },
        )

        "export" -> {
            var q by remember { mutableStateOf(if (compress) Pdf.Q.LOW else Pdf.Q.MID) }
            var a4 by remember { mutableStateOf(true) }
            var wm by remember { mutableStateOf("") }
            var pw by remember { mutableStateOf("") }
            fun run(action: String) {
                dialog = ""
                compress = false
                work(ctx.getString(R.string.busy_pdf)) {
                    val f = withContext(Dispatchers.IO) {
                        val plain = Pdf.export(ctx, d, q, a4, wm)
                        if (pw.isNotBlank()) Pdf.protect(ctx, plain, pw) else plain
                    }
                    toast(ctx, ctx.getString(R.string.pdf_size, Pdf.sizeLabel(f)))
                    when (action) {
                        "share" -> Share.files(ctx, listOf(f), "application/pdf")
                        "save" -> {
                            val ok = withContext(Dispatchers.IO) { Share.saveToMedia(ctx, f, f.name, "application/pdf", false) }
                            toast(ctx, if (ok) ctx.getString(R.string.saved_downloads) else ctx.getString(R.string.save_failed))
                        }
                        "print" -> Pdf.print(ctx, f, d.name)
                    }
                }
            }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.export_pdf)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.quality), style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Pdf.Q.entries.forEach { o -> FilterChip(q == o, { q = o }, label = { Text(stringResource(o.label)) }) }
                        }
                        Text(stringResource(R.string.page_size), style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(a4, { a4 = true }, label = { Text("A4") })
                            FilterChip(!a4, { a4 = false }, label = { Text(stringResource(R.string.image_size)) })
                        }
                        OutlinedTextField(
                            wm, { wm = it }, singleLine = true,
                            label = { Text(stringResource(R.string.watermark_hint)) },
                            leadingIcon = { Icon(Icons.Filled.WaterDrop, null) },
                        )
                        OutlinedTextField(
                            pw, { pw = it }, singleLine = true,
                            label = { Text(stringResource(R.string.pdf_password_hint)) },
                            leadingIcon = { Icon(Icons.Filled.Password, null) },
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Button(onClick = { run("share") }) { Text(stringResource(R.string.share)) }
                            OutlinedButton(onClick = { run("save") }) { Text(stringResource(R.string.save)) }
                            OutlinedButton(onClick = { run("print") }) { Text(stringResource(R.string.print)) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = ""; compress = false }) { Text(stringResource(R.string.close)) } },
            )
        }

        "split" -> {
            var mode by remember { mutableStateOf("each") }
            var ranges by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.split_pdf)) },
                text = {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(mode == "each", { mode = "each" }); Text(stringResource(R.string.split_each))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(mode == "ranges", { mode = "ranges" }); Text(stringResource(R.string.split_ranges))
                        }
                        if (mode == "ranges") OutlinedTextField(
                            ranges, { ranges = it }, singleLine = true,
                            placeholder = { Text("1-3, 4, 5-${d.pages.size}") },
                            supportingText = { Text(stringResource(R.string.split_ranges_hint, d.pages.size)) },
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val groups: List<IntRange>? = if (mode == "each") (1..d.pages.size).map { it..it } else parseRanges(ranges, d.pages.size)
                        if (groups.isNullOrEmpty()) { toast(ctx, ctx.getString(R.string.split_bad_ranges)); return@TextButton }
                        dialog = ""
                        work(ctx.getString(R.string.busy_extract)) {
                            withContext(Dispatchers.IO) {
                                for (g in groups) {
                                    val label = if (g.first == g.last) "${g.first}" else "${g.first}-${g.last}"
                                    val x = Store.create("${d.name} ($label)", d.folder)
                                    for (i in g) Store.copyPage(d, d.pages[i - 1], x)
                                    Store.save(x)
                                }
                            }
                            toast(ctx, ctx.getString(R.string.split_done, groups.size))
                        }
                    }) { Text(stringResource(R.string.split)) }
                },
                dismissButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.cancel)) } },
            )
        }

        "convert" -> {
            var withImages by remember { mutableStateOf(false) }
            fun convert(kind: String) {
                dialog = ""
                work(ctx.getString(R.string.busy_convert)) {
                    val f = withContext(Dispatchers.IO) {
                        val out = java.io.File(Pdf.exportDir(ctx), Pdf.safe(d.name) + "." + kind)
                        val files = Store.files(d)
                        fun pic(f: java.io.File): Office.Pic {
                            val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            android.graphics.BitmapFactory.decodeFile(f.path, o)
                            return Office.Pic(f.readBytes(), o.outWidth.coerceAtLeast(1), o.outHeight.coerceAtLeast(1))
                        }
                        when (kind) {
                            "docx" -> {
                                val pages = files.mapIndexed { i, f ->
                                    Busy.msg = ctx.getString(R.string.busy_ocr_page, i + 1, files.size)
                                    Office.Page(Ocr.rows(Ocr.lines(ctx, f)).map { it.joinToString("    ") }, if (withImages) pic(f) else null)
                                }
                                ctx.assets.open("template.docx").use { t -> out.outputStream().use { Office.docx(t, pages, it) } }
                            }
                            "xlsx" -> {
                                val sheets = files.mapIndexed { i, f ->
                                    Busy.msg = ctx.getString(R.string.busy_ocr_page, i + 1, files.size)
                                    ctx.getString(R.string.page_n, i + 1) to Ocr.rows(Ocr.lines(ctx, f))
                                }
                                out.outputStream().use { Office.xlsx(sheets, it) }
                            }
                            else -> ctx.assets.open("template.pptx").use { t -> out.outputStream().use { Office.pptx(t, files.map { pic(it) }, it) } }
                        }
                        out
                    }
                    fileReady = f to when (kind) {
                        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                        else -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
                    }
                }
            }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.convert_office)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.convert_note), style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { convert("docx") }, Modifier.fillMaxWidth()) { Text("Word (.docx)") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(withImages, { withImages = it }); Text(stringResource(R.string.word_with_images))
                        }
                        Button(onClick = { convert("xlsx") }, Modifier.fillMaxWidth()) { Text("Excel (.xlsx)") }
                        Button(onClick = { convert("pptx") }, Modifier.fillMaxWidth()) { Text("PowerPoint (.pptx)") }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.close)) } },
            )
        }
    }

    fileReady?.let { (f, mime) ->
        AlertDialog(
            onDismissRequest = { fileReady = null },
            icon = { Icon(Icons.Filled.Description, null) },
            title = { Text(f.name) },
            text = { Text(Pdf.sizeLabel(f)) },
            confirmButton = { TextButton(onClick = { Share.files(ctx, listOf(f), mime) }) { Text(stringResource(R.string.share)) } },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        val ok = Share.saveToMedia(ctx, f, f.name, mime, false)
                        toast(ctx, ctx.getString(if (ok) R.string.saved_downloads else R.string.save_failed))
                    }) { Text(stringResource(R.string.save)) }
                    TextButton(onClick = { fileReady = null }) { Text(stringResource(R.string.close)) }
                }
            },
        )
    }
}

/** Parses "1-3, 5, 7-9" into page ranges (1-based). Returns null if anything is invalid. */
fun parseRanges(s: String, max: Int): List<IntRange>? {
    val out = ArrayList<IntRange>()
    for (part in s.split(',', '،', ';').map { it.trim() }.filter { it.isNotEmpty() }) {
        val bits = part.split('-', '–').map { it.trim().toIntOrNull() ?: return null }
        val r = when (bits.size) {
            1 -> bits[0]..bits[0]
            2 -> bits[0]..bits[1]
            else -> return null
        }
        if (r.first < 1 || r.last > max || r.first > r.last) return null
        out.add(r)
    }
    return out
}

/** Long-press and drag a row to move the page; the new order is saved when the drag ends. */
@Composable
private fun ReorderList(d: Doc, modifier: Modifier) {
    val list = remember(d.pages.joinToString()) { d.pages.toMutableStateList() }
    var dragKey by remember { mutableStateOf<String?>(null) }
    var dragOff by remember { mutableFloatStateOf(0f) }
    val itemH = with(LocalDensity.current) { 104.dp.toPx() }
    Column(modifier.fillMaxSize()) {
        Text(
            stringResource(R.string.reorder_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp, 8.dp),
        )
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(list, key = { it }) { p ->
                val dragging = dragKey == p
                Row(
                    Modifier.fillMaxWidth().height(104.dp)
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer { translationY = if (dragging) dragOff else 0f; shadowElevation = if (dragging) 16f else 0f }
                        .background(if (dragging) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)
                        .pointerInput(p) {
                            detectDragGesturesAfterLongPress(
                                onDragStart = { dragKey = p; dragOff = 0f },
                                onDrag = { ch, amt ->
                                    ch.consume()
                                    dragOff += amt.y
                                    val i = list.indexOf(p)
                                    if (dragOff > itemH / 2 && i < list.lastIndex) {
                                        list.add(i + 1, list.removeAt(i)); dragOff -= itemH
                                    } else if (dragOff < -itemH / 2 && i > 0) {
                                        list.add(i - 1, list.removeAt(i)); dragOff += itemH
                                    }
                                },
                                onDragEnd = {
                                    dragKey = null; dragOff = 0f
                                    d.pages.clear(); d.pages.addAll(list); Store.save(d)
                                },
                                onDragCancel = { dragKey = null; dragOff = 0f },
                            )
                        }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${list.indexOf(p) + 1}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(36.dp))
                    Thumb(Store.file(d, p), 240, Modifier.size(64.dp, 88.dp).clip(RoundedCornerShape(6.dp)))
                    Spacer(Modifier.weight(1f))
                    Icon(Icons.Filled.DragHandle, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
