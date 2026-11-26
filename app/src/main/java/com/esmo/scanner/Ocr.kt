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

    suspend fun file(f: File): String {
        val b = withContext(Dispatchers.IO) { Img.decode(f, 2400) } ?: return ""
        return recognizer.process(InputImage.fromBitmap(b, 0)).await().text
    }

    suspend fun doc(c: android.content.Context, d: Doc): String {
        val sb = StringBuilder()
        Store.files(d).forEachIndexed { i, f ->
            Busy.msg = c.getString(R.string.busy_ocr_page, i + 1, d.pages.size)
            val t = file(f)
            if (d.pages.size > 1) sb.append("— ").append(c.getString(R.string.page_n, i + 1)).append(" —\n")
            sb.append(t).append("\n\n")
        }
        return sb.toString().trim()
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
