@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun EditScreen(id: String, page: String, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val d = remember { Store.load(id) }
    if (d == null || page !in d.pages) {
        LaunchedEffect(Unit) { a.back() }
        return
    }
    val file = Store.file(d, page)
    val idx = d.pages.indexOf(page)
    var filter by remember { mutableStateOf(Filter.ORIGINAL) }
    var rot by remember { mutableIntStateOf(0) }
    val base by produceState<Bitmap?>(null, page) { value = withContext(Dispatchers.IO) { Img.decode(file, 1400) } }
    val preview by produceState<ImageBitmap?>(null, base, filter, rot) {
        val b = base
        value = if (b == null) null else withContext(Dispatchers.Default) {
            var x = Img.apply(b, filter)
            if (rot % 360 != 0) x = Img.rotate(x, rot.toFloat())
            x.asImageBitmap()
        }
    }

    fun save() {
        scope.launch {
            Busy.msg = "جاري الحفظ…"
            try {
                withContext(Dispatchers.IO) {
                    val full = Img.decode(file, 3000) ?: throw Exception("تعذر قراءة الصفحة")
                    var x = Img.apply(full, filter)
                    if (rot % 360 != 0) x = Img.rotate(x, rot.toFloat())
                    Store.replacePage(d, page, x)
                }
                a.back()
            } catch (e: Exception) {
                toast(ctx, "حدث خطأ: ${e.message}")
            } finally {
                Busy.msg = null
            }
        }
    }

    fun ocrPage() {
        scope.launch {
            Busy.msg = "جاري التعرف على النص…"
            try {
                val t = Ocr.file(file)
                a.go(Scr.TextS(d.id, t))
            } catch (e: Exception) {
                toast(ctx, "حدث خطأ: ${e.message}")
            } finally {
                Busy.msg = null
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.Close, "إلغاء") } },
                title = { Text("تعديل الصفحة ${idx + 1}") },
                actions = {
                    TextButton(onClick = { save() }, enabled = filter != Filter.ORIGINAL || rot % 360 != 0) {
                        Icon(Icons.Filled.Check, null); Spacer(Modifier.width(4.dp)); Text("حفظ")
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
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                ToolBtn(Icons.Filled.RotateRight, "تدوير يمين") { rot += 90 }
                ToolBtn(Icons.Filled.RotateLeft, "تدوير يسار") { rot -= 90 }
                ToolBtn(Icons.Filled.TextFields, "نص الصفحة") { ocrPage() }
                ToolBtn(Icons.Filled.Share, "مشاركة") { Share.files(ctx, listOf(file), "image/jpeg") }
                ToolBtn(Icons.Filled.Delete, "حذف") { Store.removePage(d, page); a.back() }
            }
            LazyRow(
                contentPadding = PaddingValues(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.navigationBarsPadding(),
            ) {
                items(Filter.entries) { f -> FilterChip(filter == f, { filter = f }, label = { Text(f.label) }) }
            }
        }
    }
}
