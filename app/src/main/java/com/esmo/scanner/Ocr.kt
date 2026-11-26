package com.esmo.scanner

import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

object Ocr {
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    val langs = listOf(
        "العربية" to TranslateLanguage.ARABIC,
        "English" to TranslateLanguage.ENGLISH,
        "Français" to TranslateLanguage.FRENCH,
        "Deutsch" to TranslateLanguage.GERMAN,
        "Español" to TranslateLanguage.SPANISH,
        "Italiano" to TranslateLanguage.ITALIAN,
        "Türkçe" to TranslateLanguage.TURKISH,
        "Русский" to TranslateLanguage.RUSSIAN,
        "中文" to TranslateLanguage.CHINESE,
    )

    private fun arabic(c: android.content.Context) = Prefs.ocrLang(c) == "ar" && ArabicOcr.ready(c)

    suspend fun file(c: android.content.Context, f: File): String {
        val b = withContext(Dispatchers.IO) { Img.decode(f, 2400) } ?: return ""
        if (arabic(c)) return withContext(Dispatchers.Default) { ArabicOcr.text(c, b) }
        return recognizer.process(InputImage.fromBitmap(b, 0)).await().text
    }

    suspend fun doc(c: android.content.Context, d: Doc): String {
        val sb = StringBuilder()
        Store.files(d).forEachIndexed { i, f ->
            Busy.msg = c.getString(R.string.busy_ocr_page, i + 1, d.pages.size)
            val t = file(c, f)
            if (d.pages.size > 1) sb.append("— ").append(c.getString(R.string.page_n, i + 1)).append(" —\n")
            sb.append(t).append("\n\n")
        }
        return sb.toString().trim()
    }

    /** A recognised line of text and its box on the page (pixels). */
    class Line(val text: String, val l: Int, val t: Int, val r: Int, val b: Int)

    suspend fun lines(c: android.content.Context, f: File): List<Line> {
        val b = withContext(Dispatchers.IO) { Img.decode(f, 2400) } ?: return emptyList()
        if (arabic(c)) return withContext(Dispatchers.Default) { ArabicOcr.lines(c, b) }
        val res = recognizer.process(InputImage.fromBitmap(b, 0)).await()
        return res.textBlocks.flatMap { blk ->
            blk.lines.mapNotNull { ln ->
                val r = ln.boundingBox ?: return@mapNotNull null
                Line(ln.text, r.left, r.top, r.right, r.bottom)
            }
        }
    }

    /**
     * Groups lines into table rows by vertical overlap, then orders each row by x
     * (right-to-left when the row is Arabic). Used for Excel tables and Word paragraphs.
     */
    fun rows(lines: List<Line>): List<List<String>> {
        val sorted = lines.sortedBy { (it.t + it.b) / 2 }
        val rows = ArrayList<MutableList<Line>>()
        for (ln in sorted) {
            val cy = (ln.t + ln.b) / 2
            val row = rows.lastOrNull()
            if (row != null) {
                val top = row.minOf { it.t }
                val bot = row.maxOf { it.b }
                val h = minOf(ln.b - ln.t, bot - top).coerceAtLeast(1)
                if (cy in top..bot || minOf(ln.b, bot) - maxOf(ln.t, top) > h / 2) { row.add(ln); continue }
            }
            rows.add(mutableListOf(ln))
        }
        return rows.map { r ->
            val rtl = r.joinToString("") { it.text }.any { it in '\u0600'..'\u06FF' }
            (if (rtl) r.sortedByDescending { it.r } else r.sortedBy { it.l }).map { it.text }
        }
    }

    /** On-device translation; the language model downloads once (needs internet the first time). */
    suspend fun translate(text: String, src: String, tgt: String): String {
        val t = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(tgt).build()
        )
        try {
            t.downloadModelIfNeeded().await()
            return text.split("\n").map { if (it.isBlank()) it else t.translate(it).await() }.joinToString("\n")
        } finally {
            t.close()
        }
    }
}
