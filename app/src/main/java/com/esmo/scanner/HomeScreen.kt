@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.esmo.scanner

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.launch
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Decodes a page thumbnail off the main thread. Page file names are unique, so the path is a safe cache key. */
@Composable
fun Thumb(file: File?, maxDim: Int, modifier: Modifier = Modifier) {
    val bmp by produceState<ImageBitmap?>(null, file?.path) {
        value = file?.let { f -> withContext(Dispatchers.IO) { Img.decode(f, maxDim)?.asImageBitmap() } }
    }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Icon(Icons.Filled.Description, null, tint = MaterialTheme.colorScheme.outline)
    }
}

@Composable
fun ToolBtn(icon: ImageVector, label: String, modifier: Modifier = Modifier, dot: Boolean = false, onClick: () -> Unit) {
    Column(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 10.dp)
            .widthIn(min = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            // red dot = "please check this" (e.g. the automatic crop was not sure)
            if (dot) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(10.dp).background(Color(0xFFE53935), CircleShape))
        }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, textAlign = TextAlign.Center)
    }
}

class Tool(val icon: ImageVector, val label: String, val onClick: () -> Unit)

fun fmtDate(t: Long): String = SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.getDefault()).format(Date(t))

@Composable
fun HomeScreen(a: Actions) {
    val ctx = LocalContext.current
    val act = ctx as FragmentActivity
    val scope = Bg.scope
    val rev = Store.rev
    var q by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("__all") }
    val docs = remember(rev) { Store.all() }
    val folders = remember(rev) { Store.folders() }
    val tags = remember(rev) { Store.tags() }
    val lockedFolders = Locks.folders
    fun folderOpen(f: String) = f.isBlank() || f !in lockedFolders || f in Locks.openFolders
    val folderLockedView = folder != "__all" && folder != "__fav" && !folder.startsWith("#") && !folderOpen(folder)
    val shown = if (folderLockedView) emptyList() else docs.filter { d ->
        folderOpen(d.folder) &&
            (folder == "__all" || (folder == "__fav" && d.fav) || d.folder == folder || (folder.startsWith("#") && folder.drop(1) in d.tags)) &&
            (q.isBlank() || d.name.contains(q, true) || (!d.locked && d.ocr.contains(q, true)))
    }
    val sel = remember { mutableStateListOf<String>() }
    var dialog by remember { mutableStateOf("") }

    fun openDoc(d: Doc) {
        if (d.locked && d.id !in Locks.openDocs) authenticate(act) { Locks.openDocs.add(d.id); a.go(Scr.DocS(d.id)) }
        else a.go(Scr.DocS(d.id))
    }

    val tools = listOf(
        Tool(Icons.Filled.AutoStories, stringResource(R.string.t_book)) { a.go(Scr.Camera(mode = CamMode.BOOK.name)) },
        Tool(Icons.Filled.DocumentScanner, stringResource(R.string.t_smart)) { a.scan(null, ScanMode.NORMAL) },
        Tool(Icons.Filled.Badge, stringResource(R.string.t_id)) { a.go(Scr.Camera(mode = CamMode.ID.name)) },
        Tool(Icons.Filled.TravelExplore, stringResource(R.string.t_passport)) { a.go(Scr.Camera(mode = CamMode.PASSPORT.name)) },
        Tool(Icons.Filled.Face, stringResource(R.string.t_id_photo)) { a.go(Scr.Camera(mode = CamMode.IDPHOTO.name)) },
        Tool(Icons.Filled.TextFields, stringResource(R.string.t_ocr)) { a.go(Scr.Camera(mode = CamMode.TEXT.name)) },
        Tool(Icons.Filled.Translate, stringResource(R.string.m_translate)) { a.go(Scr.Camera(mode = CamMode.TRANSLATE.name)) },
        Tool(Icons.Filled.Quiz, stringResource(R.string.m_exam)) { a.go(Scr.Camera(mode = CamMode.EXAM.name)) },
        Tool(Icons.Filled.CoPresent, stringResource(R.string.m_whiteboard)) { a.go(Scr.Camera(mode = CamMode.WHITEBOARD.name)) },
        Tool(Icons.Filled.Numbers, stringResource(R.string.m_count)) { a.go(Scr.Camera(mode = CamMode.COUNT.name)) },
        Tool(Icons.Filled.Collections, stringResource(R.string.t_images)) { a.pickImages(null) },
        Tool(Icons.Filled.UploadFile, stringResource(R.string.t_import_file)) { a.pickPdf() },
        Tool(Icons.Filled.MergeType, stringResource(R.string.t_merge_pdfs)) { a.mergePdfs() },
        Tool(Icons.Filled.QrCodeScanner, stringResource(R.string.t_qr)) { a.qr() },
    )

    Scaffold(
        topBar = {
            if (sel.isNotEmpty()) {
                TopAppBar(
                    navigationIcon = { IconButton(onClick = { sel.clear() }) { Icon(Icons.Filled.Close, stringResource(R.string.cancel)) } },
                    title = { Text(stringResource(R.string.n_selected, sel.size)) },
                    actions = {
                        IconButton(onClick = { sel.clear(); sel.addAll(shown.map { it.id }) }) { Icon(Icons.Filled.SelectAll, stringResource(R.string.select_all)) }
                        IconButton(onClick = { dialog = "merge" }, enabled = sel.size >= 2) { Icon(Icons.Filled.MergeType, stringResource(R.string.merge)) }
                        IconButton(onClick = { dialog = "delete" }) { Icon(Icons.Filled.Delete, stringResource(R.string.delete)) }
                    },
                )
            } else {
                TopAppBar(
                    title = { Text("ESMO-Scanner", fontWeight = FontWeight.Bold) },
                    actions = {
                        IconButton(onClick = a.qr) { Icon(Icons.Filled.QrCodeScanner, "QR") }
                        IconButton(onClick = { a.go(Scr.Settings) }) { Icon(Icons.Filled.Settings, stringResource(R.string.settings)) }
                    },
                )
            }
        },
        floatingActionButton = {
            if (sel.isEmpty()) ExtendedFloatingActionButton(
                onClick = { a.go(Scr.Camera()) },
                icon = { Icon(Icons.Filled.CameraAlt, null) },
                text = { Text(stringResource(R.string.scan)) },
            )
        },
    ) { pad ->
        LazyColumn(Modifier.padding(pad).fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
            item {
                OutlinedTextField(
                    q, { q = it },
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    placeholder = { Text(stringResource(R.string.search_hint)) },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    trailingIcon = { if (q.isNotEmpty()) IconButton(onClick = { q = "" }) { Icon(Icons.Filled.Close, stringResource(R.string.clear)) } },
                    singleLine = true,
                    shape = RoundedCornerShape(28.dp),
                )
            }
            if (sel.isEmpty()) item {
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        tools.chunked(4).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { t -> ToolBtn(t.icon, t.label, Modifier.weight(1f), onClick = t.onClick) }
                                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LazyRow(
                        Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        item { FilterChip(folder == "__all", { folder = "__all" }, label = { Text(stringResource(R.string.all_n, docs.count { folderOpen(it.folder) })) }) }
                        item {
                            FilterChip(
                                folder == "__fav", { folder = "__fav" }, label = { Text(stringResource(R.string.favorites)) },
                                leadingIcon = { Icon(Icons.Filled.Star, null, Modifier.size(18.dp)) },
                            )
                        }
                        items(folders) { f ->
                            FilterChip(
                                folder == f, { folder = f }, label = { Text(f) },
                                leadingIcon = { Icon(if (f in lockedFolders) Icons.Filled.Lock else Icons.Filled.Folder, null, Modifier.size(18.dp)) },
                            )
                        }
                        items(tags) { t ->
                            FilterChip(folder == "#$t", { folder = "#$t" }, label = { Text("#$t") })
                        }
                    }
                    if (folder != "__all" && folder != "__fav" && !folder.startsWith("#")) {
                        val locked = folder in lockedFolders
                        IconButton(onClick = {
                            if (!canAuth(ctx)) { toast(ctx, ctx.getString(R.string.enable_screen_lock)); return@IconButton }
                            val f = folder
                            authenticate(act) { Locks.setFolder(ctx, f, !locked); if (locked) Locks.openFolders.add(f) }
                        }) { Icon(if (locked) Icons.Filled.LockOpen else Icons.Filled.Lock, stringResource(if (locked) R.string.unlock_folder else R.string.lock_folder)) }
                    }
                }
            }
            if (folderLockedView) item {
                Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.folder_locked))
                    Spacer(Modifier.height(12.dp))
                    val f = folder
                    Button(onClick = { authenticate(act) { Locks.openFolders.add(f) } }) { Text(stringResource(R.string.unlock)) }
                }
            } else if (shown.isEmpty()) item {
                Column(
                    Modifier.fillMaxWidth().padding(48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Filled.DocumentScanner, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        if (docs.isEmpty()) stringResource(R.string.empty_docs) else stringResource(R.string.no_results),
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(shown, key = { it.id }) { d ->
                DocRow(
                    d, selected = d.id in sel, selecting = sel.isNotEmpty(),
                    onClick = { if (sel.isNotEmpty()) { if (d.id in sel) sel.remove(d.id) else sel.add(d.id) } else openDoc(d) },
                    onLong = { if (d.id !in sel) sel.add(d.id) },
                ) { d.fav = !d.fav; Store.save(d, false) }
            }
        }
    }

    when (dialog) {
        "merge" -> {
            val order = remember { mutableStateListOf<String>().apply { addAll(sel) } }
            val byId = remember(rev) { docs.associateBy { it.id } }
            var name by remember { mutableStateOf(ctx.getString(R.string.name_merged, nowStamp())) }
            var keep by remember { mutableStateOf(true) }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text(stringResource(R.string.merge_docs)) },
                text = {
                    Column {
                        OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.new_name)) })
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.merge_order), style = MaterialTheme.typography.labelLarge)
                        LazyColumn(Modifier.heightIn(max = 240.dp)) {
                            items(order.size) { i ->
                                val d = byId[order[i]]
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("${i + 1}. ${d?.name ?: ""} (${d?.pages?.size ?: 0})", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    IconButton(onClick = { order.add(i - 1, order.removeAt(i)) }, enabled = i > 0) { Icon(Icons.Filled.KeyboardArrowUp, null) }
                                    IconButton(onClick = { order.add(i + 1, order.removeAt(i)) }, enabled = i < order.lastIndex) { Icon(Icons.Filled.KeyboardArrowDown, null) }
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(keep, { keep = true }); Text(stringResource(R.string.merge_keep))
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(!keep, { keep = false }); Text(stringResource(R.string.merge_delete))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        dialog = ""
                        val ids = order.toList()
                        val k = keep
                        val nm = name.ifBlank { ctx.getString(R.string.name_merged, nowStamp()) }
                        scope.launch {
                            Busy.msg = ctx.getString(R.string.busy_merge)
                            try {
                                val nd = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    val out = Store.create(nm)
                                    val srcs = ids.mapNotNull { Store.load(it) }
                                    srcs.forEach { s -> s.pages.forEach { p -> Store.copyPage(s, p, out) } }
                                    out.ocr = srcs.joinToString("\n\n") { it.ocr }.trim()
                                    Store.save(out)
                                    if (!k) srcs.forEach { Store.delete(it) }
                                    out
                                }
                                sel.clear()
                                a.go(Scr.DocS(nd.id))
                            } catch (e: Exception) {
                                errToast(ctx, e)
                            } finally {
                                Busy.msg = null
                            }
                        }
                    }) { Text(stringResource(R.string.merge)) }
                },
                dismissButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.cancel)) } },
            )
        }
        "delete" -> AlertDialog(
            onDismissRequest = { dialog = "" },
            title = { Text(stringResource(R.string.delete_n_q, sel.size)) },
            confirmButton = {
                TextButton(onClick = {
                    sel.mapNotNull { Store.load(it) }.forEach { Store.delete(it) }
                    sel.clear(); dialog = ""
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { TextButton(onClick = { dialog = "" }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
fun DocRow(d: Doc, selected: Boolean, selecting: Boolean, onClick: () -> Unit, onLong: () -> Unit, onFav: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
            .clip(CardDefaults.shape).combinedClickable(onClick = onClick, onLongClick = onLong),
        colors = if (selected) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (selecting) Checkbox(selected, { onClick() })
            if (d.locked) {
                Box(
                    Modifier.size(width = 60.dp, height = 80.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary) }
            } else {
                Thumb(
                    d.pages.firstOrNull()?.let { Store.file(d, it) }, 220,
                    Modifier.size(width = 60.dp, height = 80.dp).clip(RoundedCornerShape(8.dp)),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.pages_date, d.pages.size, fmtDate(d.updated)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (d.folder.isNotBlank() || d.tags.isNotEmpty()) Text(
                    (listOf(d.folder).filter { it.isNotBlank() } + d.tags.map { "#$it" }).joinToString("  "),
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (d.ocr.isNotBlank() && !d.locked) Text(
                    stringResource(R.string.has_text), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (!selecting) IconButton(onClick = onFav) {
                Icon(
                    if (d.fav) Icons.Filled.Star else Icons.Filled.StarBorder, stringResource(R.string.favorite),
                    tint = if (d.fav) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}
