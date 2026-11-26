@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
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
fun ToolBtn(icon: ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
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
        ) { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) }
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, textAlign = TextAlign.Center)
    }
}

class Tool(val icon: ImageVector, val label: String, val onClick: () -> Unit)

fun fmtDate(t: Long): String = SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.getDefault()).format(Date(t))

@Composable
fun HomeScreen(a: Actions) {
    val rev = Store.rev
    var q by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("__all") }
    val docs = remember(rev) { Store.all() }
    val folders = remember(rev) { Store.folders() }
    val shown = docs.filter { d ->
        (folder == "__all" || (folder == "__fav" && d.fav) || d.folder == folder) &&
            (q.isBlank() || d.name.contains(q, true) || d.ocr.contains(q, true))
    }

    val tools = listOf(
        Tool(Icons.Filled.AutoStories, stringResource(R.string.t_book)) { a.go(Scr.Batch()) },
        Tool(Icons.Filled.DocumentScanner, stringResource(R.string.t_smart)) { a.scan(null, ScanMode.NORMAL) },
        Tool(Icons.Filled.Badge, stringResource(R.string.t_id)) { a.scan(null, ScanMode.ID) },
        Tool(Icons.Filled.TravelExplore, stringResource(R.string.t_passport)) { a.scan(null, ScanMode.PASSPORT) },
        Tool(Icons.Filled.TextFields, stringResource(R.string.t_ocr)) { a.scan(null, ScanMode.OCR) },
        Tool(Icons.Filled.Collections, stringResource(R.string.t_images)) { a.pickImages(null) },
        Tool(Icons.Filled.PictureAsPdf, stringResource(R.string.t_pdf)) { a.pickPdf() },
        Tool(Icons.Filled.QrCodeScanner, stringResource(R.string.t_qr)) { a.qr() },
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ESMO-Scanner", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(onClick = a.qr) { Icon(Icons.Filled.QrCodeScanner, "QR") }
                    IconButton(onClick = { a.go(Scr.Settings) }) { Icon(Icons.Filled.Settings, stringResource(R.string.settings)) }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { a.go(Scr.Batch()) },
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
            item {
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        tools.chunked(4).forEach { row ->
                            Row(Modifier.fillMaxWidth()) {
                                row.forEach { t -> ToolBtn(t.icon, t.label, Modifier.weight(1f), t.onClick) }
                                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item { FilterChip(folder == "__all", { folder = "__all" }, label = { Text(stringResource(R.string.all_n, docs.size)) }) }
                    item {
                        FilterChip(
                            folder == "__fav", { folder = "__fav" }, label = { Text(stringResource(R.string.favorites)) },
                            leadingIcon = { Icon(Icons.Filled.Star, null, Modifier.size(18.dp)) },
                        )
                    }
                    items(folders) { f ->
                        FilterChip(
                            folder == f, { folder = f }, label = { Text(f) },
                            leadingIcon = { Icon(Icons.Filled.Folder, null, Modifier.size(18.dp)) },
                        )
                    }
                }
            }
            if (shown.isEmpty()) item {
                Column(
                    Modifier.fillMaxWidth().padding(48.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Filled.DocumentScanner, null, Modifier.size(72.dp), tint = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        if (docs.isEmpty()) stringResource(R.string.empty_docs)
                        else stringResource(R.string.no_results),
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(shown, key = { it.id }) { d -> DocRow(d, { a.go(Scr.DocS(d.id)) }) { d.fav = !d.fav; Store.save(d, false) } }
        }
    }
}

@Composable
fun DocRow(d: Doc, onClick: () -> Unit, onFav: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Thumb(
                d.pages.firstOrNull()?.let { Store.file(d, it) }, 220,
                Modifier.size(width = 60.dp, height = 80.dp).clip(RoundedCornerShape(8.dp)),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.pages_date, d.pages.size, fmtDate(d.updated)),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (d.folder.isNotBlank()) Text(d.folder, style = MaterialTheme.typography.labelSmall)
                if (d.ocr.isNotBlank()) Text(
                    stringResource(R.string.has_text), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            IconButton(onClick = onFav) {
                Icon(
                    if (d.fav) Icons.Filled.Star else Icons.Filled.StarBorder, stringResource(R.string.favorite),
                    tint = if (d.fav) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline,
                )
            }
        }
    }
}
