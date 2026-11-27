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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun TextScreen(id: String, initial: String?, a: Actions, autoTranslate: Boolean = false) {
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
        clip.setText(AnnotatedString(s)); toast(ctx, ctx.getString(R.string.copied))
    }

    fun shareTxt(s: String) {
        val f = File(Pdf.exportDir(ctx), Pdf.safe(d?.name ?: "text") + ".txt")
        f.writeText(s)
        Share.files(ctx, listOf(f), "text/plain")
    }

    /** Re-runs text recognition on the whole document with the chosen language. */
    fun rescan(lang: String) {
        val doc = d ?: return
        scope.launch {
            try {
                if (lang == "ar" && !ArabicOcr.ready(ctx)) {
                    Busy.msg = ctx.getString(R.string.busy_download, 0)
                    withContext(Dispatchers.IO) { ArabicOcr.download(ctx) { p -> Busy.msg = ctx.getString(R.string.busy_download, p) } }
                }
                Prefs.setOcrLang(ctx, lang)
                Busy.msg = ctx.getString(R.string.busy_ocr)
                val r = Ocr.doc(ctx, doc)
                text = r
                doc.ocr = r
                withContext(Dispatchers.IO) { Store.save(doc, false) }
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_generic, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }

    fun translate() {
        if (text.isBlank()) return
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_translate)
            try {
                translated = Ocr.translate(text, Ocr.langs[src].second, Ocr.langs[tgt].second)
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_translate, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }

    // Camera "Translate" mode: translate straight away into the other language.
    LaunchedEffect(autoTranslate) {
        if (autoTranslate && text.isNotBlank()) {
            val arabicText = text.count { it in '\u0600'..'\u06FF' } > text.length / 4
            val phoneAr = ctx.resources.configuration.locales[0].language == "ar"
            src = if (arabicText) 0 else 1
            tgt = if (arabicText) 1 else if (phoneAr) 0 else 1
            if (src == tgt) tgt = 0
            translate()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.back)) } },
                title = { Text(stringResource(R.string.extracted_text)) },
                actions = {
                    if (d != null) IconButton(onClick = {
                        scope.launch {
                            d.ocr = text
                            withContext(Dispatchers.IO) { Store.save(d, false) }
                            toast(ctx, ctx.getString(R.string.text_saved))
                        }
                    }) { Icon(Icons.Filled.Save, stringResource(R.string.save)) }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (d != null && initial == null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.rescan_as), style = MaterialTheme.typography.labelLarge)
                AssistChip(onClick = { rescan("latin") }, label = { Text(stringResource(R.string.ocr_latin)) })
                AssistChip(onClick = { rescan("ar") }, label = { Text(stringResource(R.string.ocr_arabic)) })
            }
            OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().heightIn(min = 220.dp), label = { Text(stringResource(R.string.edit_text_hint)) })
            if (text.isBlank()) Text(
                stringResource(R.string.no_text_found),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = { copy(text) }, label = { Text(stringResource(R.string.copy)) }, leadingIcon = { Icon(Icons.Filled.ContentCopy, null) })
                AssistChip(onClick = { Share.text(ctx, text) }, label = { Text(stringResource(R.string.share)) }, leadingIcon = { Icon(Icons.Filled.Share, null) })
                AssistChip(onClick = { shareTxt(text) }, label = { Text(stringResource(R.string.txt_file)) }, leadingIcon = { Icon(Icons.Filled.Description, null) })
                AssistChip(onClick = { speak(text) }, label = { Text(stringResource(R.string.read_aloud)) }, leadingIcon = { Icon(Icons.Filled.VolumeUp, null) })
                AssistChip(onClick = { tts.value?.stop() }, label = { Text(stringResource(R.string.stop)) }, leadingIcon = { Icon(Icons.Filled.Stop, null) })
            }
            HorizontalDivider()
            Text(stringResource(R.string.translate_device), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.from), style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(Ocr.langs.size) { i -> FilterChip(src == i, { src = i }, label = { Text(Ocr.langs[i].first) }) }
            }
            Text(stringResource(R.string.to), style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(Ocr.langs.size) { i -> FilterChip(tgt == i, { tgt = i }, label = { Text(Ocr.langs[i].first) }) }
            }
            Button(onClick = { translate() }, enabled = text.isNotBlank() && src != tgt) {
                Icon(Icons.Filled.Translate, null); Spacer(Modifier.width(6.dp)); Text(stringResource(R.string.translate))
            }
            if (translated.isNotBlank()) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    SelectionContainer { Text(translated) }
                    Row {
                        TextButton(onClick = { copy(translated) }) { Text(stringResource(R.string.copy_translation)) }
                        TextButton(onClick = { speak(translated) }) { Text(stringResource(R.string.read)) }
                        TextButton(onClick = { Share.text(ctx, translated) }) { Text(stringResource(R.string.share)) }
                    }
                }
            }
        }
    }
}
