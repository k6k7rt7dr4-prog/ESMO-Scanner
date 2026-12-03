package com.esmo.scanner

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface Scr {
    data object Home : Scr
    data object Settings : Scr
    data class Camera(val target: String? = null, val mode: String? = null) : Scr
    data class DocS(val id: String) : Scr
    data class Edit(val id: String, val page: String) : Scr
    data class Crop(val id: String, val page: String) : Scr
    data class Annotate(val id: String, val page: String) : Scr
    data class TextS(val id: String, val initial: String? = null, val translate: Boolean = false) : Scr
    data class IdPhoto(val path: String) : Scr
    data class Count(val path: String) : Scr
    data class Sign(val id: String) : Scr
}

/** Modes for Google's smart scanner (single review flow). The ESMO camera uses CamMode. */
enum class ScanMode { NORMAL, ID, OCR, PASSPORT }

class Actions(
    val go: (Scr) -> Unit,
    val back: () -> Unit,
    val scan: (String?, ScanMode) -> Unit,
    val pickImages: (String?) -> Unit,
    val pickPdf: () -> Unit,
    val qr: () -> Unit,
    val mergePdfs: () -> Unit,
)

/** Locked documents and folders. Unlocking lasts until the app is closed. */
object Locks {
    var folders by mutableStateOf(setOf<String>())
        private set
    val openDocs = mutableStateListOf<String>()
    val openFolders = mutableStateListOf<String>()
    fun init(c: Context) {
        folders = c.getSharedPreferences("esmo", 0).getStringSet("lockedFolders", emptySet())!!.toSet()
    }
    fun setFolder(c: Context, f: String, locked: Boolean) {
        folders = if (locked) folders + f else folders - f
        if (locked) openFolders.remove(f)
        c.getSharedPreferences("esmo", 0).edit().putStringSet("lockedFolders", folders).apply()
    }
}

val IMPORT_TYPES = arrayOf(
    "application/pdf",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "text/plain",
)

/** Imports a PDF, Word, Excel or text file as a new document. */
fun importAny(c: Context, u: Uri): Doc {
    val name = runCatching {
        c.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: ""
    val mime = c.contentResolver.getType(u) ?: ""
    val ext = name.substringAfterLast('.', "").lowercase()
    if (mime == "application/pdf" || ext == "pdf") return Pdf.import(c, u)
    val bytes = c.contentResolver.openInputStream(u)?.use { it.readBytes() } ?: throw Exception(c.getString(R.string.err_open_file))
    val pages = when {
        ext == "docx" || mime.contains("wordprocessingml") -> DocRender.blocks(OfficeImport.docx(bytes))
        ext == "xlsx" || mime.contains("spreadsheetml") -> DocRender.sheets(OfficeImport.xlsx(bytes))
        else -> DocRender.blocks(OfficeImport.text(bytes))
    }
    val d = Store.create(name.substringBeforeLast('.').ifBlank { c.getString(R.string.imported_pdf) })
    pages.forEach { Store.addBitmap(d, it); it.recycle() }
    Store.save(d)
    return d
}

fun toast(c: Context, m: String) = Toast.makeText(c, m, Toast.LENGTH_SHORT).show()
fun nowStamp(): String = SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date())

object Prefs {
    fun lock(c: Context) = c.getSharedPreferences("esmo", 0).getBoolean("lock", false)
    fun setLock(c: Context, v: Boolean) = c.getSharedPreferences("esmo", 0).edit().putBoolean("lock", v).apply()
    fun lastFilter(c: Context): Filter =
        runCatching { Filter.valueOf(c.getSharedPreferences("esmo", 0).getString("filter", "ORIGINAL")!!) }.getOrDefault(Filter.ORIGINAL)
    fun setLastFilter(c: Context, f: Filter) = c.getSharedPreferences("esmo", 0).edit().putString("filter", f.name).apply()
    fun camMode(c: Context): String = c.getSharedPreferences("esmo", 0).getString("camMode", "DOCS")!!
    fun setCamMode(c: Context, v: String) = c.getSharedPreferences("esmo", 0).edit().putString("camMode", v).apply()
    fun autoCapture(c: Context) = c.getSharedPreferences("esmo", 0).getBoolean("autoCap", true)
    fun setAutoCapture(c: Context, v: Boolean) = c.getSharedPreferences("esmo", 0).edit().putBoolean("autoCap", v).apply()
    fun cleanEdges(c: Context) = c.getSharedPreferences("esmo", 0).getBoolean("cleanEdges", true)
    fun setCleanEdges(c: Context, v: Boolean) {
        c.getSharedPreferences("esmo", 0).edit().putBoolean("cleanEdges", v).apply()
        Cv.cleanEdges = v
    }

    /** Text recognition language: "latin" (ML Kit) or "ar" (Tesseract Arabic+English). Defaults to Arabic on Arabic phones. */
    fun ocrLang(c: Context): String = c.getSharedPreferences("esmo", 0).getString("ocr", null)
        ?: if (c.resources.configuration.locales[0].language == "ar") "ar" else "latin"
    fun setOcrLang(c: Context, v: String) = c.getSharedPreferences("esmo", 0).edit().putString("ocr", v).apply()
}

val AUTH = BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL
fun canAuth(c: Context) = BiometricManager.from(c).canAuthenticate(AUTH) == BiometricManager.BIOMETRIC_SUCCESS

fun authenticate(act: FragmentActivity, ok: () -> Unit) {
    if (!canAuth(act)) {
        ok(); return
    }
    val prompt = BiometricPrompt(act, ContextCompat.getMainExecutor(act), object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = ok()
    })
    prompt.authenticate(
        BiometricPrompt.PromptInfo.Builder()
            .setTitle("ESMO-Scanner")
            .setSubtitle(act.getString(R.string.unlock_subtitle))
            .setAllowedAuthenticators(AUTH)
            .build()
    )
}

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Store.init(this)
        Cv.init()
        Cv.cleanEdges = Prefs.cleanEdges(this)
        Locks.init(this)
        AiShadow.init(this)
        Dewarp.init(this)
        Thread { PageAi.init(applicationContext) }.start()
        val act = this
        setContent {
            EsmoTheme {
                var unlocked by remember { mutableStateOf(!Prefs.lock(act)) }
                if (unlocked) MainApp(act) else LockScreen { authenticate(act) { unlocked = true } }
            }
        }
    }
}

/** Brand colours: black and red (matches the ESMO icon). */
@Composable
fun EsmoTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) {
        darkColorScheme(
            primary = Color(0xFFFF4D57), onPrimary = Color(0xFF2A0004),
            primaryContainer = Color(0xFF4A0A10), onPrimaryContainer = Color(0xFFFFDAD8),
            secondary = Color(0xFFFF8A80), onSecondary = Color(0xFF2A0004),
            background = Color(0xFF000000), onBackground = Color(0xFFEDEDED),
            surface = Color(0xFF0B0B0B), onSurface = Color(0xFFEDEDED),
            surfaceVariant = Color(0xFF1E1E1E), onSurfaceVariant = Color(0xFFC4C4C4),
            surfaceContainer = Color(0xFF141414), surfaceContainerHigh = Color(0xFF1C1C1C),
            surfaceContainerHighest = Color(0xFF252525), surfaceContainerLow = Color(0xFF101010),
            outline = Color(0xFF5A5A5A), outlineVariant = Color(0xFF2E2E2E),
        )
    } else {
        lightColorScheme(
            primary = Color(0xFFD7141F), onPrimary = Color.White,
            primaryContainer = Color(0xFFFFE1E1), onPrimaryContainer = Color(0xFF3B0004),
            secondary = Color(0xFF111111), onSecondary = Color.White,
            background = Color(0xFFFAFAFA), onBackground = Color(0xFF111111),
            surface = Color(0xFFFFFFFF), onSurface = Color(0xFF111111),
            surfaceVariant = Color(0xFFEEEEEE), onSurfaceVariant = Color(0xFF4A4A4A),
            surfaceContainer = Color(0xFFF3F3F3), surfaceContainerHigh = Color(0xFFEDEDED),
            surfaceContainerHighest = Color(0xFFE6E6E6), surfaceContainerLow = Color(0xFFF7F7F7),
            outline = Color(0xFF8A8A8A), outlineVariant = Color(0xFFD6D6D6),
        )
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun LockScreen(onUnlock: () -> Unit) {
    LaunchedEffect(Unit) { onUnlock() }
    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(Icons.Filled.Lock, null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.locked_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(24.dp))
            Button(onClick = onUnlock) { Text(stringResource(R.string.unlock)) }
        }
    }
}

@Composable
fun MainApp(act: FragmentActivity) {
    val ctx = LocalContext.current
    val scope = Bg.scope
    val clip = LocalClipboardManager.current
    val stack = remember { mutableStateListOf<Scr>(Scr.Home) }
    var target by remember { mutableStateOf<String?>(null) }
    var mode by remember { mutableStateOf(ScanMode.NORMAL) }
    var qrText by remember { mutableStateOf<String?>(null) }

    fun go(s: Scr) {
        stack.add(s)
    }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex) else act.finish()
    }

    fun ingest(uris: List<Uri>, autoCrop: Boolean) {
        if (uris.isEmpty()) return
        val t = target
        val m = mode
        scope.launch {
            Busy.msg = ctx.getString(R.string.busy_saving_pages)
            try {
                val d = withContext(Dispatchers.IO) {
                    val name = when (m) {
                        ScanMode.ID -> ctx.getString(R.string.name_id_card, nowStamp())
                        ScanMode.OCR -> ctx.getString(R.string.name_text, nowStamp())
                        ScanMode.PASSPORT -> ctx.getString(R.string.name_passport, nowStamp())
                        else -> ctx.getString(R.string.name_doc, nowStamp())
                    }
                    val doc = t?.let { Store.load(it) } ?: Store.create(name)
                    if (m == ScanMode.PASSPORT) {
                        Img.loadUri(ctx, uris[0])?.let { Store.addBitmap(doc, Img.passport(it)) }
                    } else if (m == ScanMode.ID && uris.size >= 2) {
                        val a = Img.loadUri(ctx, uris[0])
                        val b = Img.loadUri(ctx, uris[1])
                        if (a != null && b != null) Store.addBitmap(doc, Img.idCard(a, b))
                    } else {
                        uris.forEach { Store.addUri(ctx, doc, it, autoCrop) }
                    }
                    Store.save(doc)
                    doc
                }
                if (m == ScanMode.OCR) {
                    val text = Ocr.doc(ctx, d)
                    d.ocr = text
                    withContext(Dispatchers.IO) { Store.save(d, false) }
                    go(Scr.TextS(d.id))
                } else if (t == null) {
                    go(Scr.DocS(d.id))
                }
            } catch (e: Exception) {
                errToast(ctx, e)
            } finally {
                Busy.msg = null
            }
        }
    }

    val scanL = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            val res = GmsDocumentScanningResult.fromActivityResultIntent(r.data)
            ingest(res?.pages?.map { it.imageUri } ?: emptyList(), false)
        }
    }
    val imgL = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { ingest(it, true) }
    val pdfL = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u ->
        if (u != null) scope.launch {
            Busy.msg = ctx.getString(R.string.busy_import_pdf)
            try {
                val d = withContext(Dispatchers.IO) { importAny(ctx, u) }
                go(Scr.DocS(d.id))
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_import, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }
    val pdfsL = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { us ->
        if (us.isNotEmpty()) scope.launch {
            Busy.msg = ctx.getString(R.string.busy_import_pdf)
            try {
                val d = withContext(Dispatchers.IO) {
                    val doc = Store.create(ctx.getString(R.string.name_merged, nowStamp()))
                    us.forEach { Pdf.importInto(ctx, it, doc) }
                    Store.save(doc)
                    doc
                }
                go(Scr.DocS(d.id))
            } catch (e: Exception) {
                toast(ctx, ctx.getString(R.string.err_import, e.message ?: ""))
            } finally {
                Busy.msg = null
            }
        }
    }
    val permL = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) permL.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    fun scan(t: String?, m: ScanMode) {
        target = t
        mode = m
        val b = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
        if (m == ScanMode.ID) b.setPageLimit(2)
        if (m == ScanMode.PASSPORT) b.setPageLimit(1)
        if (m == ScanMode.OCR) b.setPageLimit(10)
        GmsDocumentScanning.getClient(b.build()).getStartScanIntent(act)
            .addOnSuccessListener { scanL.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { toast(ctx, ctx.getString(R.string.err_scanner, it.message ?: "")) }
    }

    fun pickImages(t: String?) {
        target = t
        mode = ScanMode.NORMAL
        imgL.launch("image/*")
    }

    fun qr() {
        GmsBarcodeScanning.getClient(ctx).startScan()
            .addOnSuccessListener { qrText = it.rawValue ?: it.displayValue ?: "" }
            .addOnFailureListener { toast(ctx, ctx.getString(R.string.err_qr, it.message ?: "")) }
    }

    val actions = Actions(
        go = { go(it) }, back = { back() }, scan = { t, m -> scan(t, m) },
        pickImages = { pickImages(it) }, pickPdf = { pdfL.launch(IMPORT_TYPES) }, qr = { qr() },
        mergePdfs = { pdfsL.launch(arrayOf("application/pdf")) },
    )

    BackHandler(enabled = stack.size > 1) { back() }

    val cur = stack.last()
    key(stack.size, cur) {
        // Work may finish after its screen was closed; its navigation (back/go) is then ignored, so it can
        // never close the wrong screen.
        val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
        DisposableEffect(Unit) { onDispose { alive.set(false) } }
        val ga = Actions(
            go = { if (alive.get()) actions.go(it) }, back = { if (alive.get()) actions.back() },
            scan = actions.scan, pickImages = actions.pickImages, pickPdf = actions.pickPdf, qr = actions.qr,
            mergePdfs = actions.mergePdfs,
        )
        when (cur) {
            Scr.Home -> HomeScreen(ga)
            Scr.Settings -> SettingsScreen(act, ga)
            is Scr.Camera -> CameraScreen(cur.target, cur.mode, ga)
            is Scr.DocS -> DocScreen(cur.id, ga)
            is Scr.Edit -> EditScreen(cur.id, cur.page, ga)
            is Scr.Crop -> CropScreen(cur.id, cur.page, ga)
            is Scr.Annotate -> AnnotateScreen(cur.id, cur.page, ga)
            is Scr.TextS -> TextScreen(cur.id, cur.initial, ga, cur.translate)
            is Scr.IdPhoto -> IdPhotoScreen(cur.path, ga)
            is Scr.Count -> CountScreen(cur.path, ga)
            is Scr.Sign -> SignScreen(cur.id, ga)
        }
    }

    Busy.msg?.takeIf { !Busy.overlay }?.let { m ->
        Dialog(onDismissRequest = {}) {
            Card {
                Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator()
                    Spacer(Modifier.width(16.dp))
                    Text(m)
                }
            }
        }
    }

    qrText?.let { t ->
        AlertDialog(
            onDismissRequest = { qrText = null },
            title = { Text(stringResource(R.string.qr_result)) },
            text = { SelectionContainer { Text(t) } },
            confirmButton = {
                TextButton(onClick = {
                    clip.setText(AnnotatedString(t)); toast(ctx, ctx.getString(R.string.copied)); qrText = null
                }) { Text(stringResource(R.string.copy)) }
            },
            dismissButton = {
                Row {
                    if (t.startsWith("http")) TextButton(onClick = {
                        try {
                            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(t)))
                        } catch (e: Exception) {
                            toast(ctx, ctx.getString(R.string.err_no_app))
                        }
                        qrText = null
                    }) { Text(stringResource(R.string.open)) }
                    TextButton(onClick = { Share.text(ctx, t); qrText = null }) { Text(stringResource(R.string.share)) }
                }
            },
        )
    }
}
