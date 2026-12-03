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

/**
 * How a page was produced from its untouched original photo. Edits are non-destructive:
 * the visible page is always re-rendered from [orig] with crop quad, rotation and filter.
 * quad = 8 floats (tl, tr, br, bl as x,y pairs) normalised 0..1 to the original image.
 */
data class PageSrc(
    val orig: String,
    val quad: FloatArray? = null,
    val rot: Int = 0,
    val filter: Filter = Filter.ORIGINAL,
    val strength: Float = 0f,
)

class Doc(
    val id: String,
    var name: String,
    var folder: String,
    val created: Long,
    var updated: Long,
    val pages: MutableList<String>,
    var ocr: String,
    var fav: Boolean,
    val src: MutableMap<String, PageSrc> = mutableMapOf(),
    var locked: Boolean = false,
    val tags: MutableList<String> = mutableListOf(),
)

/** Global "working..." message shown as a progress dialog. */
object Busy {
    var msg by mutableStateOf<String?>(null)
    /** True while a screen shows its own progress (the camera's scan animation): no dialog then. */
    var overlay by mutableStateOf(false)
}

/** Pages whose automatic crop was not certain: their crop button shows a red dot until the crop is opened. */
object CropHints {
    val unsure = androidx.compose.runtime.mutableStateMapOf<String, Boolean>()
    fun key(doc: String, page: String) = "$doc/$page"
    fun has(doc: String, page: String) = unsure.containsKey(key(doc, page))
    fun clear(doc: String, page: String) { unsure.remove(key(doc, page)) }
}

/** Documents live in filesDir/docs/<id>/ with page JPEGs, original photos (o_*.jpg) and meta.json. */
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
        val src = mutableMapOf<String, PageSrc>()
        j.optJSONObject("src")?.let { so ->
            so.keys().forEach { k ->
                val o = so.getJSONObject(k)
                val qa = o.optJSONArray("quad")
                src[k] = PageSrc(
                    o.getString("orig"),
                    qa?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } },
                    o.optInt("rot"),
                    runCatching { Filter.valueOf(o.optString("filter", "ORIGINAL")) }.getOrDefault(Filter.ORIGINAL),
                    o.optDouble("str", 0.0).toFloat(),
                )
            }
        }
        Doc(
            id, j.optString("name"), j.optString("folder"), j.optLong("created"), j.optLong("updated"),
            MutableList(arr.length()) { arr.getString(it) }, j.optString("ocr"), j.optBoolean("fav"),
            src, j.optBoolean("locked"),
            j.optJSONArray("tags")?.let { t -> MutableList(t.length()) { t.getString(it) } } ?: mutableListOf(),
        )
    } catch (e: Exception) {
        null
    }

    @Synchronized
    fun save(d: Doc, touch: Boolean = true) {
        if (touch) d.updated = System.currentTimeMillis()
        val so = JSONObject()
        d.src.filterKeys { it in d.pages }.forEach { (k, s) ->
            val o = JSONObject().put("orig", s.orig).put("rot", s.rot).put("filter", s.filter.name).put("str", s.strength.toDouble())
            s.quad?.let { q -> o.put("quad", JSONArray(q.map { it.toDouble() })) }
            so.put(k, o)
        }
        val j = JSONObject()
            .put("name", d.name).put("folder", d.folder)
            .put("created", d.created).put("updated", d.updated)
            .put("pages", JSONArray(d.pages)).put("ocr", d.ocr).put("fav", d.fav)
            .put("src", so).put("locked", d.locked).put("tags", JSONArray(d.tags))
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

    private fun newName(prefix: String = "p_") = "$prefix${System.currentTimeMillis()}_${(10000..99999).random()}.jpg"

    /** Adds a finished page without an original (it becomes its own original on first edit). */
    fun addBitmap(d: Doc, b: Bitmap, at: Int = -1): String {
        val n = newName()
        Img.saveJpeg(b, file(d, n))
        if (at in 0..d.pages.size) d.pages.add(at, n) else d.pages.add(n)
        return n
    }

    /** Imported photos are auto-cropped to the page (adjustable later from the original). */
    fun addUri(c: Context, d: Doc, u: Uri, autoCrop: Boolean = true) {
        Img.loadUri(c, u)?.let { addOriginal(d, it, PageSrc("", if (autoCrop) Cv.detect(it) else null)) }
    }

    /** Renders a page from its original with crop, rotation and filter. */
    fun render(orig: File, s: PageSrc, maxDim: Int = 3000): Bitmap? {
        val b = Img.decode(orig, maxDim) ?: return null
        return renderFrom(b, s)
    }

    /** Crop, rotation and filter applied to an original already in memory. */
    fun renderFrom(orig: Bitmap, s: PageSrc): Bitmap {
        var b = orig
        s.quad?.let { q -> b = Cv.warpNorm(b, q) }
        if (s.rot % 360 != 0) b = Img.rotate(b, s.rot.toFloat())
        return Cv.apply(b, s.filter, s.strength)
    }

    /** Stores the untouched photo and adds the rendered page. */
    fun addOriginal(d: Doc, orig: Bitmap, s: PageSrc, at: Int = -1): String =
        addRendered(d, orig, s, renderFrom(orig, s), at)

    /** Adds a page whose rendering was already made (e.g. in parallel). Must be called one page at a time. */
    @Synchronized
    fun addRendered(d: Doc, orig: Bitmap, s: PageSrc, out: Bitmap, at: Int = -1): String {
        val on = newName("o_")
        Img.saveJpeg(orig, file(d, on), 95)
        val ps = s.copy(orig = on)
        val n = addBitmap(d, out, at)
        d.src[n] = ps
        return n
    }

    /** Returns the page's source, creating an original from the current page if it has none yet. */
    fun ensureSrc(d: Doc, p: String): PageSrc {
        d.src[p]?.let { if (file(d, it.orig).exists()) return it }
        val on = newName("o_")
        file(d, p).copyTo(file(d, on), true)
        return PageSrc(on).also { d.src[p] = it }
    }

    /** Re-renders a page from its original with new settings. Returns the new page name. */
    fun reRender(d: Doc, p: String, s: PageSrc): String? {
        val out = render(file(d, s.orig), s) ?: return null
        return commitRender(d, p, s, out)
    }

    /** Puts an already rendered page in place of [p] (rendering can run in parallel, this cannot). */
    @Synchronized
    fun commitRender(d: Doc, p: String, s: PageSrc, out: Bitmap): String? {
        val i = d.pages.indexOf(p)
        if (i < 0) return null
        val n = newName()
        Img.saveJpeg(out, file(d, n))
        d.pages[i] = n
        d.src.remove(p)
        d.src[n] = s
        file(d, p).delete()
        save(d)
        return n
    }

    /**
     * Replaces a page with a new image that becomes its new original (used after signing / annotating /
     * combining). Old original is deleted.
     */
    fun replacePage(d: Doc, old: String, b: Bitmap): String? {
        val i = d.pages.indexOf(old)
        if (i < 0) return null
        val n = newName()
        val on = newName("o_")
        Img.saveJpeg(b, file(d, n))
        file(d, n).copyTo(file(d, on), true)
        d.pages[i] = n
        d.src.remove(old)?.let { file(d, it.orig).delete() }
        d.src[n] = PageSrc(on)
        file(d, old).delete()
        save(d)
        return n
    }

    fun removePage(d: Doc, p: String) {
        d.pages.remove(p)
        file(d, p).delete()
        d.src.remove(p)?.let { file(d, it.orig).delete() }
        save(d)
    }

    fun copyPage(from: Doc, p: String, to: Doc, at: Int = -1) {
        val n = newName()
        file(from, p).copyTo(file(to, n), true)
        if (at in 0..to.pages.size) to.pages.add(at, n) else to.pages.add(n)
        from.src[p]?.let { s ->
            val of = file(from, s.orig)
            if (of.exists()) {
                val on = newName("o_")
                of.copyTo(file(to, on), true)
                to.src[n] = s.copy(orig = on)
            }
        }
    }

    fun delete(d: Doc) {
        dir(d.id).deleteRecursively()
        rev++
    }

    fun folders() = all().map { it.folder }.filter { it.isNotBlank() }.distinct().sorted()
    fun tags() = all().flatMap { it.tags }.distinct().sorted()

    fun sizeBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}
