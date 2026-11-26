package com.esmo.scanner

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class Doc(
    val id: String,
    var name: String,
    var folder: String,
    val created: Long,
    var updated: Long,
    val pages: MutableList<String>,
    var ocr: String,
    var fav: Boolean,
)

/** Global "working..." message shown as a progress dialog. */
object Busy {
    var msg by mutableStateOf<String?>(null)
}

/** Documents live in filesDir/docs/<id>/ with page JPEGs and a meta.json. */
object Store {
    lateinit var root: File
    var rev by mutableIntStateOf(0)

    fun init(c: Context) {
        root = File(c.filesDir, "docs").apply { mkdirs() }
    }

    fun dir(id: String) = File(root, id)
    fun file(d: Doc, p: String) = File(dir(d.id), p)
    fun files(d: Doc) = d.pages.map { file(d, it) }

    fun all(): List<Doc> = (root.listFiles() ?: emptyArray())
        .filter { it.isDirectory }
        .mapNotNull { load(it.name) }
        .sortedByDescending { it.updated }

    fun load(id: String): Doc? = try {
        val j = JSONObject(File(dir(id), "meta.json").readText())
        val arr = j.optJSONArray("pages") ?: JSONArray()
        Doc(
            id, j.optString("name"), j.optString("folder"), j.optLong("created"), j.optLong("updated"),
            MutableList(arr.length()) { arr.getString(it) }, j.optString("ocr"), j.optBoolean("fav"),
        )
    } catch (e: Exception) {
        null
    }

    @Synchronized
    fun save(d: Doc, touch: Boolean = true) {
        if (touch) d.updated = System.currentTimeMillis()
        val j = JSONObject()
            .put("name", d.name).put("folder", d.folder)
            .put("created", d.created).put("updated", d.updated)
            .put("pages", JSONArray(d.pages)).put("ocr", d.ocr).put("fav", d.fav)
        dir(d.id).mkdirs()
        File(dir(d.id), "meta.json").writeText(j.toString())
        rev++
    }

    fun create(name: String, folder: String = ""): Doc {
        val now = System.currentTimeMillis()
        val d = Doc(UUID.randomUUID().toString(), name, folder, now, now, mutableListOf(), "", false)
        save(d)
        return d
    }

    private fun newName() = "p_${System.currentTimeMillis()}_${(10000..99999).random()}.jpg"

    fun addBitmap(d: Doc, b: Bitmap, at: Int = -1): String {
        val n = newName()
        Img.saveJpeg(b, file(d, n))
        if (at in 0..d.pages.size) d.pages.add(at, n) else d.pages.add(n)
        return n
    }

    fun addUri(c: Context, d: Doc, u: Uri) {
        Img.loadUri(c, u)?.let { addBitmap(d, it) }
    }

    fun replacePage(d: Doc, old: String, b: Bitmap) {
        val i = d.pages.indexOf(old)
        if (i < 0) return
        val n = newName()
        Img.saveJpeg(b, file(d, n))
        d.pages[i] = n
        file(d, old).delete()
        save(d)
    }

    fun removePage(d: Doc, p: String) {
        d.pages.remove(p)
        file(d, p).delete()
        save(d)
    }

    fun copyPage(from: Doc, p: String, to: Doc) {
        val n = newName()
        file(from, p).copyTo(file(to, n), true)
        to.pages.add(n)
    }

    fun delete(d: Doc) {
        dir(d.id).deleteRecursively()
        rev++
    }

    fun folders() = all().map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()

    fun sizeBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}
