@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.os.LocaleListCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(act: FragmentActivity, a: Actions) {
    val ctx = LocalContext.current
    var lock by remember { mutableStateOf(Prefs.lock(ctx)) }
    val rev = Store.rev
    val stats = remember(rev) { Store.all().size to Store.sizeBytes() }
    // "" = follow the phone's language
    var lang by remember { mutableStateOf(AppCompatDelegate.getApplicationLocales().toLanguageTags()) }
    var ocr by remember { mutableStateOf(Prefs.ocrLang(ctx)) }
    var defFilter by remember { mutableStateOf(Prefs.lastFilter(ctx)) }
    val scope = rememberCoroutineScope()

    fun setOcr(v: String) {
        if (v == "ar" && !ArabicOcr.ready(ctx)) {
            scope.launch {
                try {
                    Busy.msg = ctx.getString(R.string.busy_download, 0)
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ArabicOcr.download(ctx) { p -> Busy.msg = ctx.getString(R.string.busy_download, p) }
                    }
                    Prefs.setOcrLang(ctx, "ar"); ocr = "ar"
                } catch (e: Exception) {
                    toast(ctx, ctx.getString(R.string.err_download, e.message ?: ""))
                } finally {
                    Busy.msg = null
                }
            }
        } else {
            Prefs.setOcrLang(ctx, v); ocr = v
        }
    }

    fun setLang(tag: String) {
        lang = tag
        AppCompatDelegate.setApplicationLocales(
            if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag)
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, stringResource(R.string.back)) } },
                title = { Text(stringResource(R.string.settings)) },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Language, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.language), fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(lang.isEmpty(), { setLang("") }, label = { Text(stringResource(R.string.lang_system)) })
                        FilterChip(lang.startsWith("en"), { setLang("en") }, label = { Text("English") })
                        FilterChip(lang.startsWith("ar"), { setLang("ar") }, label = { Text("العربية") })
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.TextFields, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.ocr_language), fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(ocr == "latin", { setOcr("latin") }, label = { Text(stringResource(R.string.ocr_latin)) })
                        FilterChip(ocr == "ar", { setOcr("ar") }, label = { Text(stringResource(R.string.ocr_arabic)) })
                    }
                    Text(
                        stringResource(R.string.ocr_arabic_note), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.FilterBAndW, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.default_filter), fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(Filter.ORIGINAL, Filter.MAGIC, Filter.NO_SHADOW, Filter.LIGHTEN, Filter.GRAY, Filter.BW).forEach { f ->
                            FilterChip(defFilter == f, { defFilter = f; Prefs.setLastFilter(ctx, f) }, label = { Text(stringResource(f.label)) })
                        }
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.app_lock), fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.app_lock_sub), style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(lock, { v ->
                        if (!v) {
                            lock = false; Prefs.setLock(ctx, false)
                        } else if (!canAuth(ctx)) {
                            toast(ctx, ctx.getString(R.string.enable_screen_lock))
                        } else {
                            authenticate(act) { lock = true; Prefs.setLock(ctx, true) }
                        }
                    })
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Storage, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.storage_stats, stats.first, "%.1f".format(stats.second / 1048576.0)))
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.features_title), style = MaterialTheme.typography.titleMedium)
                    stringArrayResource(R.array.features).forEach { f ->
                        Row {
                            Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text(f, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            Text(
                stringResource(R.string.version_line, "3.2.0"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
