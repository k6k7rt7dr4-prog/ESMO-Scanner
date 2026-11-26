@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import android.speech.tts.TextToSpeech
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun TextScreen(id: String, initial: String?, a: Actions) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clip = LocalClipboardManager.current
    val d = remember { Store.load(id) }
    var text by remember { mutableStateOf(initial ?: d?.ocr ?: "") }
    var translated by remember { mutableStateOf("") }
    var src by remember { mutableIntStateOf(1) }
    var tgt by remember { mutableIntStateOf(0) }
    val tts = remember { mutableStateOf<TextToSpeech?>(null) }
    DisposableEffect(Unit) {
        val t = TextToSpeech(ctx) { }
        tts.value = t
        onDispose { t.stop(); t.shutdown() }
    }

    fun speak(s: String) {
        tts.value?.let { t ->
            val ar = s.any { it in '؀'..'ۿ' }
            t.setLanguage(if (ar) Locale("ar") else Locale.ENGLISH)
            t.speak(s.take(3900), TextToSpeech.QUEUE_FLUSH, null, "esmo")
        }
    }

    fun copy(s: String) {
        clip.setText(AnnotatedString(s)); toast(ctx, "تم النسخ")
    }

    fun shareTxt(s: String) {
        val f = File(Pdf.exportDir(ctx), Pdf.safe(d?.name ?: "نص") + ".txt")
        f.writeText(s)
        Share.files(ctx, listOf(f), "text/plain")
    }

    fun translate() {
        if (text.isBlank()) return
        scope.launch {
            Busy.msg = "جاري الترجمة… (تحميل اللغة لأول مرة يحتاج إنترنت)"
            try {
                translated = Ocr.translate(text, Ocr.langs[src].second, Ocr.langs[tgt].second)
            } catch (e: Exception) {
                toast(ctx, "تعذرت الترجمة: ${e.message}")
            } finally {
                Busy.msg = null
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, "رجوع") } },
                title = { Text("النص المستخرج") },
                actions = {
                    if (d != null) IconButton(onClick = {
                        scope.launch {
                            d.ocr = text
                            withContext(Dispatchers.IO) { Store.save(d, false) }
                            toast(ctx, "تم حفظ النص مع المستند (قابل للبحث)")
                        }
                    }) { Icon(Icons.Filled.Save, "حفظ") }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 220.dp), label = { Text("يمكنك تعديل النص") })
            if (text.isBlank()) Text(
                "لم يُعثر على نص. ملاحظة: التعرف على النص يدعم الحروف اللاتينية (الإنجليزية، الفرنسية، الألمانية…).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { copy(text) }, label = { Text("نسخ") }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                AssistChip(onClick = { Share.text(ctx, text) }, label = { Text("مشاركة") }, leadingIcon = { Icon(Icons.Filled.Share, null) })
                AssistChip(onClick = { shareTxt(text) }, label = { Text("ملف TXT") }, leadingIcon = { Icon(Icons.Filled.Description, null) })
                AssistChip(onClick = { speak(text) }, label = { Text("قراءة بصوت") }, leadingIcon = { Icon(Icons.Filled.VolumeUp, null) })
                AssistChip(onClick = { tts.value?.stop() }, label = { Text("إيقاف") }, leadingIcon = { Icon(Icons.Filled.Stop, null) })
            }
            HorizontalDivider()
            Text("ترجمة على الجهاز", style = MaterialTheme.typography.titleMedium)
            Text("من:", style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(Ocr.langs.size) { i -> FilterChip(src == i, { src = i }, label = { Text(Ocr.langs[i].first) }) }
            }
            Text("إلى:", style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(Ocr.langs.size) { i -> FilterChip(tgt == i, { tgt = i }, label = { Text(Ocr.langs[i].first) }) }
            }
            Button(onClick = { translate() }, enabled = text.isNotBlank() && src != tgt) {
                Icon(Icons.Filled.Translate, null); Spacer(Modifier.width(6.dp)); Text("ترجمة")
            }
            if (translated.isNotBlank()) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    SelectionContainer { Text(translated) }
                    Row {
                        TextButton(onClick = { copy(translated) }) { Text("نسخ الترجمة") }
                        TextButton(onClick = { speak(translated) }) { Text("قراءة") }
                        TextButton(onClick = { Share.text(ctx, translated) }) { Text("مشاركة") }
                    }
                }
            }
        }
    }
}
