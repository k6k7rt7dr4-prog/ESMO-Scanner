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
import androidx.compose.ui.text.style.TextOverflow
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
    var dialog by remember { mutableStateOf("") }

    fun work(msg: String, block: suspend () -> Unit) {
        scope.launch {
            Busy.msg = msg
            try {
                block()
            } catch (e: Exception) {
                toast(ctx, "حدث خطأ: ${e.message}")
            } finally {
                Busy.msg = null
            }
        }
    }

    fun ocrAll() = work("جاري استخراج النص…") {
        val t = Ocr.doc(d)
        d.ocr = t
        withContext(Dispatchers.IO) { Store.save(d, false) }
        a.go(Scr.TextS(d.id))
    }

    fun printDoc() = work("جاري التحضير للطباعة…") {
        val f = withContext(Dispatchers.IO) { Pdf.export(ctx, d, Pdf.Q.MID, true, "") }
        Pdf.print(ctx, f, d.name)
    }

    fun saveImages() = work("جاري الحفظ في المعرض…") {
        val n = withContext(Dispatchers.IO) {
            Store.files(d).mapIndexed { i, f ->
                Share.saveToMedia(ctx, f, "${Pdf.safe(d.name)}_${i + 1}.jpg", "image/jpeg", true)
            }.count { it }
        }
        toast(ctx, "تم حفظ $n صورة في المعرض (Pictures/ESMO-Scanner)")
    }

    fun idCardMerge() {
        if (d.pages.size < 2) {
            toast(ctx, "تحتاج صفحتين على الأقل (الوجه والظهر)"); return
        }
        work("جاري تجهيز بطاقة الهوية…") {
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
            toast(ctx, "تم دمج الوجهين في صفحة واحدة")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, "رجوع") } },
                title = { Text(d.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    IconButton(onClick = { dialog = "export" }) { Icon(Icons.Filled.PictureAsPdf, "PDF") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "المزيد") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("إعادة تسمية") }, leadingIcon = { Icon(Icons.Filled.Edit, null) },
                                onClick = { menu = false; dialog = "rename" },
                            )
                            DropdownMenuItem(
                                text = { Text("نقل إلى مجلد") }, leadingIcon = { Icon(Icons.Filled.Folder, null) },
                                onClick = { menu = false; dialog = "folder" },
                            )
                            DropdownMenuItem(
                                text = { Text(if (d.fav) "إزالة من المفضلة" else "إضافة للمفضلة") },
                                leadingIcon = { Icon(Icons.Filled.Star, null) },
                                onClick = { menu = false; d.fav = !d.fav; Store.save(d, false) },
                            )
                            DropdownMenuItem(
                                text = { Text("دمج مستند آخر هنا") }, leadingIcon = { Icon(Icons.Filled.MergeType, null) },
                                onClick = { menu = false; dialog = "merge" },
                            )
                            DropdownMenuItem(
                                text = { Text("حذف المستند") }, leadingIcon = { Icon(Icons.Filled.Delete, null) },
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
                    ToolBtn(Icons.Filled.AddAPhoto, "إضافة صفحة") { a.scan(d.id, ScanMode.NORMAL) }
                    ToolBtn(Icons.Filled.AddPhotoAlternate, "من المعرض") { a.pickImages(d.id) }
                    ToolBtn(Icons.Filled.TextFields, "استخراج النص") { ocrAll() }
                    ToolBtn(Icons.Filled.Share, "مشاركة صور") { Share.files(ctx, Store.files(d), "image/jpeg") }
                    ToolBtn(Icons.Filled.Download, "حفظ بالمعرض") { saveImages() }
                    ToolBtn(Icons.Filled.Print, "طباعة") { printDoc() }
                    ToolBtn(Icons.Filled.Draw, "توقيع") { a.go(Scr.Sign(d.id)) }
                    ToolBtn(Icons.Filled.Badge, "بطاقة هوية") { idCardMerge() }
                }
            }
        },
    ) { pad ->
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
                        }) { Icon(Icons.Filled.KeyboardArrowRight, "تقديم") }
                        IconButton(onClick = {
                            work("جاري الاستخراج…") {
                                val nd = withContext(Dispatchers.IO) {
                                    val x = Store.create("${d.name} - صفحة ${i + 1}", d.folder)
                                    Store.copyPage(d, p, x); Store.save(x); x
                                }
                                toast(ctx, "تم إنشاء مستند جديد: ${nd.name}")
                            }
                        }) { Icon(Icons.Filled.ContentCut, "استخراج لمستند جديد") }
                        IconButton(onClick = { Store.removePage(d, p) }) { Icon(Icons.Filled.Delete, "حذف الصفحة") }
                        IconButton(enabled = i < d.pages.lastIndex, onClick = {
                            Collections.swap(d.pages, i, i + 1); Store.save(d)
                        }) { Icon(Icons.Filled.KeyboardArrowLeft, "تأخير") }
                    }
                }
            }
            item {
                Card(onClick = { a.scan(d.id, ScanMode.NORMAL) }) {
                    Column(
                        Modifier.fillMaxWidth().aspectRatio(0.72f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Icon(Icons.Filled.Add, null, Modifier.size(40.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("إضافة صفحات")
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
                title = { Text("إعادة تسمية") },
                text = { OutlinedTextField(n, { n = it }, singleLine = true) },
                confirmButton = {
                    TextButton(onClick = {
                        if (n.isNotBlank()) { d.name = n.trim(); Store.save(d) }; dialog = ""
                    }) { Text("حفظ") }
                },
                dismissButton = { TextButton(onClick = { dialog = "" }) { Text("إلغاء") } },
            )
        }

        "folder" -> {
            var n by remember { mutableStateOf(d.folder) }
            val existing = remember { Store.folders() }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text("نقل إلى مجلد") },
                text = {
                    Column {
                        OutlinedTextField(n, { n = it }, singleLine = true, label = { Text("اسم المجلد (فارغ = بدون مجلد)") })
                        if (existing.isNotEmpty()) LazyRow(
                            Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) { items(existing) { f -> AssistChip(onClick = { n = f }, label = { Text(f) }) } }
                    }
                },
                confirmButton = { TextButton(onClick = { d.folder = n.trim(); Store.save(d); dialog = "" }) { Text("نقل") } },
                dismissButton = { TextButton(onClick = { dialog = "" }) { Text("إلغاء") } },
            )
        }

        "merge" -> {
            val others = remember { Store.all().filter { it.id != d.id } }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text("اختر مستندًا لدمج صفحاته هنا") },
                text = {
                    if (others.isEmpty()) Text("لا توجد مستندات أخرى.")
                    else LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(others) { o ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
                                    dialog = ""
                                    work("جاري الدمج…") {
                                        withContext(Dispatchers.IO) { o.pages.forEach { Store.copyPage(o, it, d) }; Store.save(d) }
                                        toast(ctx, "تمت إضافة ${o.pages.size} صفحة")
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
                confirmButton = { TextButton(onClick = { dialog = "" }) { Text("إغلاق") } },
            )
        }

        "delete" -> AlertDialog(
            onDismissRequest = { dialog = "" },
            title = { Text("حذف المستند؟") },
            text = { Text("سيتم حذف «${d.name}» وكل صفحاته نهائيًا.") },
            confirmButton = { TextButton(onClick = { dialog = ""; Store.delete(d); a.back() }) { Text("حذف") } },
            dismissButton = { TextButton(onClick = { dialog = "" }) { Text("إلغاء") } },
        )

        "export" -> {
            var q by remember { mutableStateOf(Pdf.Q.MID) }
            var a4 by remember { mutableStateOf(true) }
            var wm by remember { mutableStateOf("") }
            fun run(action: String) {
                dialog = ""
                work("جاري إنشاء PDF…") {
                    val f = withContext(Dispatchers.IO) { Pdf.export(ctx, d, q, a4, wm) }
                    when (action) {
                        "share" -> Share.files(ctx, listOf(f), "application/pdf")
                        "save" -> {
                            val ok = withContext(Dispatchers.IO) { Share.saveToMedia(ctx, f, f.name, "application/pdf", false) }
                            toast(ctx, if (ok) "تم الحفظ في التنزيلات/ESMO-Scanner" else "تعذر الحفظ")
                        }
                        "print" -> Pdf.print(ctx, f, d.name)
                    }
                }
            }
            AlertDialog(
                onDismissRequest = { dialog = "" },
                title = { Text("تصدير PDF") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("الجودة / الضغط", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Pdf.Q.entries.forEach { o -> FilterChip(q == o, { q = o }, label = { Text(o.label) }) }
                        }
                        Text("حجم الصفحة", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(a4, { a4 = true }, label = { Text("A4") })
                            FilterChip(!a4, { a4 = false }, label = { Text("حجم الصورة") })
                        }
                        OutlinedTextField(
                            wm, { wm = it }, singleLine = true,
                            label = { Text("علامة مائية (اختياري)") },
                            leadingIcon = { Icon(Icons.Filled.WaterDrop, null) },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Button(onClick = { run("share") }) { Text("مشاركة") }
                            OutlinedButton(onClick = { run("save") }) { Text("حفظ") }
                            OutlinedButton(onClick = { run("print") }) { Text("طباعة") }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { dialog = "" }) { Text("إغلاق") } },
            )
        }
    }
}
