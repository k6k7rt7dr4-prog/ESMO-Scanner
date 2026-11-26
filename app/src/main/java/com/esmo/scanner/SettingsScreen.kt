@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.esmo.scanner

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity

val FEATURES = listOf(
    "مسح المستندات بالكاميرا مع كشف الحواف والقص التلقائي",
    "مسح دفعة واحدة لعدة صفحات",
    "فلاتر: ألوان سحرية، تحسين، تفتيح، رمادي، أبيض وأسود، توفير الحبر",
    "تدوير الصفحات وإعادة ترتيبها وحذفها",
    "وضع بطاقة الهوية: الوجه والظهر في صفحة واحدة",
    "استخراج النص من الصور (OCR) وتعديله ونسخه",
    "البحث داخل نصوص المستندات",
    "ترجمة النص على الجهاز لـ 9 لغات",
    "قراءة النص بصوت",
    "تصدير PDF بثلاث درجات ضغط وحجم A4 أو حجم الصورة",
    "علامة مائية على ملفات PDF",
    "توقيع إلكتروني بالرسم مع حفظ التوقيع",
    "استيراد صور من المعرض واستيراد PDF وتحويله لصفحات",
    "دمج المستندات واستخراج صفحة لمستند جديد",
    "مجلدات ومفضلة",
    "مشاركة PDF وصور وTXT، وحفظ في المعرض والتنزيلات",
    "طباعة مباشرة",
    "قارئ QR والباركود",
    "قفل التطبيق بالبصمة أو رمز الجهاز",
    "كل شيء يعمل على جهازك، بدون حساب وبدون علامة مائية إجبارية",
)

@Composable
fun SettingsScreen(act: FragmentActivity, a: Actions) {
    val ctx = LocalContext.current
    var lock by remember { mutableStateOf(Prefs.lock(ctx)) }
    val rev = Store.rev
    val stats = remember(rev) { Store.all().size to Store.sizeBytes() }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = a.back) { Icon(Icons.Filled.ArrowBack, "رجوع") } },
                title = { Text("الإعدادات") },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Lock, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("قفل التطبيق", fontWeight = FontWeight.SemiBold)
                        Text("بالبصمة أو رمز قفل الشاشة", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(lock, { v ->
                        if (!v) {
                            lock = false; Prefs.setLock(ctx, false)
                        } else if (!canAuth(ctx)) {
                            toast(ctx, "فعّل قفل الشاشة أو البصمة في إعدادات الهاتف أولاً")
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
                    Text("${stats.first} مستند  •  ${"%.1f".format(stats.second / 1048576.0)} ميجابايت")
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("مزايا ESMO-Scanner", style = MaterialTheme.typography.titleMedium)
                    FEATURES.forEach { f ->
                        Row {
                            Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(8.dp))
                            Text(f, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            Text(
                "ESMO-Scanner الإصدار 1.0.0",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
