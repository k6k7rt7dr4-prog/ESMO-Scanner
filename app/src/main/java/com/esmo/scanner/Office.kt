package com.esmo.scanner

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Writes Word (.docx), PowerPoint (.pptx) and Excel (.xlsx) files (Office Open XML) with no
 * external libraries. Word and PowerPoint start from small template files in assets so the
 * output carries proper styles, theme and masters; Excel is written directly.
 * Pure JVM code (no Android APIs) so it can be tested on a desktop JVM.
 */
object Office {
    class Pic(val jpeg: ByteArray, val w: Int, val h: Int)

    /** One document page: recognised text lines and/or the page image. */
    class Page(val lines: List<String>, val pic: Pic?)

    private const val NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val NS_PIC = "http://schemas.openxmlformats.org/drawingml/2006/picture"
    private const val NS_R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val REL_IMAGE = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/image"

    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            when {
                ch == '&' -> sb.append("&amp;")
                ch == '<' -> sb.append("&lt;")
                ch == '>' -> sb.append("&gt;")
                ch == '"' -> sb.append("&quot;")
                ch.code < 0x20 && ch != '\t' && ch != '\n' && ch != '\r' -> {}
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun isRtl(s: String) = s.any { it in '֐'..'ࣿ' }

    private fun readZip(input: InputStream): LinkedHashMap<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(input).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) map[e.name] = z.readBytes()
            }
        }
        return map
    }

    private fun writeZip(entries: Map<String, ByteArray>, out: OutputStream) {
        val z = ZipOutputStream(out)
        // [Content_Types].xml must come first
        val ordered = entries.keys.sortedBy { if (it == "[Content_Types].xml") 0 else 1 }
        for (name in ordered) {
            z.putNextEntry(ZipEntry(name))
            z.write(entries.getValue(name))
            z.closeEntry()
        }
        z.finish()
        z.flush()
    }

    private fun fit(w: Int, h: Int, maxW: Long, maxH: Long): Pair<Long, Long> {
        val s = minOf(maxW.toDouble() / w, maxH.toDouble() / h)
        return (w * s).toLong() to (h * s).toLong()
    }

    // ---------------------------------------------------------------- Word

    fun docx(template: InputStream, pages: List<Page>, out: OutputStream) {
        val files = readZip(template)
        val docXml = String(files.getValue("word/document.xml"), Charsets.UTF_8)
        val relsName = "word/_rels/document.xml.rels"
        var rels = String(files.getValue(relsName), Charsets.UTF_8)
        val body = StringBuilder()
        var img = 0
        pages.forEachIndexed { pi, p ->
            if (pi > 0) body.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            for (line in p.lines) {
                val rtl = isRtl(line)
                body.append("<w:p>")
                if (rtl) body.append("<w:pPr><w:bidi/></w:pPr>")
                body.append("<w:r>")
                if (rtl) body.append("<w:rPr><w:rtl/></w:rPr>")
                body.append("<w:t xml:space=\"preserve\">").append(esc(line)).append("</w:t></w:r></w:p>")
            }
            p.pic?.let { pic ->
                img++
                val rid = "rIdEsmoImg$img"
                files["word/media/esmo$img.jpeg"] = pic.jpeg
                rels = rels.replace(
                    "</Relationships>",
                    "<Relationship Id=\"$rid\" Type=\"$REL_IMAGE\" Target=\"media/esmo$img.jpeg\"/></Relationships>",
                )
                val (cx, cy) = fit(pic.w, pic.h, 6120000L, 9000000L)
                body.append(
                    "<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:drawing>" +
                        "<wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">" +
                        "<wp:extent cx=\"$cx\" cy=\"$cy\"/><wp:docPr id=\"$img\" name=\"Page $img\"/>" +
                        "<wp:cNvGraphicFramePr><a:graphicFrameLocks xmlns:a=\"$NS_A\" noChangeAspect=\"1\"/></wp:cNvGraphicFramePr>" +
                        "<a:graphic xmlns:a=\"$NS_A\"><a:graphicData uri=\"$NS_PIC\">" +
                        "<pic:pic xmlns:pic=\"$NS_PIC\"><pic:nvPicPr><pic:cNvPr id=\"$img\" name=\"esmo$img.jpeg\"/><pic:cNvPicPr/></pic:nvPicPr>" +
                        "<pic:blipFill><a:blip r:embed=\"$rid\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
                        "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>" +
                        "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>" +
                        "</a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"
                )
            }
        }
        val start = docXml.indexOf("<w:body>") + "<w:body>".length
        val sect = docXml.indexOf("<w:sectPr", start)
        val newDoc = docXml.substring(0, start) + body + docXml.substring(sect)
        files["word/document.xml"] = newDoc.toByteArray(Charsets.UTF_8)
        files[relsName] = rels.toByteArray(Charsets.UTF_8)
        writeZip(files, out)
    }

    // ---------------------------------------------------------------- PowerPoint

    fun pptx(template: InputStream, pics: List<Pic>, out: OutputStream) {
        val files = readZip(template)
        var pres = String(files.getValue("ppt/presentation.xml"), Charsets.UTF_8)
        var presRels = String(files.getValue("ppt/_rels/presentation.xml.rels"), Charsets.UTF_8)
        var types = String(files.getValue("[Content_Types].xml"), Charsets.UTF_8)
        val m = Regex("<p:sldSz cx=\"(\\d+)\" cy=\"(\\d+)\"").find(pres)
        val sw = m?.groupValues?.get(1)?.toLong() ?: 9144000L
        val sh = m?.groupValues?.get(2)?.toLong() ?: 6858000L
        val layout = files.keys.firstOrNull { it == "ppt/slideLayouts/slideLayout7.xml" }
            ?: files.keys.first { it.startsWith("ppt/slideLayouts/slideLayout") && it.endsWith(".xml") }
        val ids = StringBuilder("<p:sldIdLst>")
        pics.forEachIndexed { i, pic ->
            val n = i + 1
            val (cx, cy) = fit(pic.w, pic.h, sw, sh)
            val x = (sw - cx) / 2
            val y = (sh - cy) / 2
            files["ppt/media/esmo$n.jpeg"] = pic.jpeg
            files["ppt/slides/slide$n.xml"] = (
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<p:sld xmlns:a=\"$NS_A\" xmlns:r=\"$NS_R\" xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\">" +
                    "<p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
                    "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>" +
                    "<p:pic><p:nvPicPr><p:cNvPr id=\"2\" name=\"Page $n\"/><p:cNvPicPr><a:picLocks noChangeAspect=\"1\"/></p:cNvPicPr><p:nvPr/></p:nvPicPr>" +
                    "<p:blipFill><a:blip r:embed=\"rId2\"/><a:stretch><a:fillRect/></a:stretch></p:blipFill>" +
                    "<p:spPr><a:xfrm><a:off x=\"$x\" y=\"$y\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:pic>" +
                    "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"
                ).toByteArray(Charsets.UTF_8)
            files["ppt/slides/_rels/slide$n.xml.rels"] = (
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                    "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout\" Target=\"../slideLayouts/${layout.substringAfterLast('/')}\"/>" +
                    "<Relationship Id=\"rId2\" Type=\"$REL_IMAGE\" Target=\"../media/esmo$n.jpeg\"/>" +
                    "</Relationships>"
                ).toByteArray(Charsets.UTF_8)
            presRels = presRels.replace(
                "</Relationships>",
                "<Relationship Id=\"rIdEsmoS$n\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide\" Target=\"slides/slide$n.xml\"/></Relationships>",
            )
            types = types.replace(
                "</Types>",
                "<Override PartName=\"/ppt/slides/slide$n.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/></Types>",
            )
            ids.append("<p:sldId id=\"${255 + n}\" r:id=\"rIdEsmoS$n\"/>")
        }
        ids.append("</p:sldIdLst>")
        pres = pres.replace(Regex("<p:sldIdLst>.*?</p:sldIdLst>|<p:sldIdLst/>"), "")
        val at = pres.indexOf("<p:sldSz")
        pres = pres.substring(0, at) + ids + pres.substring(at)
        files["ppt/presentation.xml"] = pres.toByteArray(Charsets.UTF_8)
        files["ppt/_rels/presentation.xml.rels"] = presRels.toByteArray(Charsets.UTF_8)
        files["[Content_Types].xml"] = types.toByteArray(Charsets.UTF_8)
        writeZip(files, out)
    }

    // ---------------------------------------------------------------- Excel

    private fun colName(i: Int): String {
        var n = i + 1
        val sb = StringBuilder()
        while (n > 0) { val r = (n - 1) % 26; sb.insert(0, ('A' + r)); n = (n - 1) / 26 }
        return sb.toString()
    }

    private val NUM = Regex("^-?\\d+(\\.\\d+)?$")

    /** Each sheet: name + rows of cells. Numbers are stored as numbers, everything else as text. */
    fun xlsx(sheets: List<Pair<String, List<List<String>>>>, out: OutputStream) {
        val files = LinkedHashMap<String, ByteArray>()
        val ct = StringBuilder(
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
        )
        val wbSheets = StringBuilder()
        val wbRels = StringBuilder()
        val used = HashSet<String>()
        sheets.forEachIndexed { i, (rawName, rows) ->
            val n = i + 1
            var name = rawName.replace(Regex("[\\\\/?*\\[\\]:]"), " ").take(31).ifBlank { "Sheet$n" }
            while (!used.add(name.lowercase())) name = (name.take(27) + " ($n)")
            ct.append("<Override PartName=\"/xl/worksheets/sheet$n.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
            wbSheets.append("<sheet name=\"${esc(name)}\" sheetId=\"$n\" r:id=\"rId$n\"/>")
            wbRels.append("<Relationship Id=\"rId$n\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet$n.xml\"/>")
            val sd = StringBuilder()
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            rows.forEachIndexed { r, cells ->
                sd.append("<row r=\"${r + 1}\">")
                cells.forEachIndexed { c, v ->
                    val ref = colName(c) + (r + 1)
                    val t = v.trim()
                    if (t.isEmpty()) return@forEachIndexed
                    if (NUM.matches(t) && t.length < 15) sd.append("<c r=\"$ref\"><v>$t</v></c>")
                    else sd.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(t)}</t></is></c>")
                }
                sd.append("</row>")
            }
            val cols = if (maxCols > 0) "<cols><col min=\"1\" max=\"$maxCols\" width=\"22\" customWidth=\"1\"/></cols>" else ""
            files["xl/worksheets/sheet$n.xml"] = (
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                    "<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">$cols<sheetData>$sd</sheetData></worksheet>"
                ).toByteArray(Charsets.UTF_8)
        }
        ct.append("</Types>")
        files["[Content_Types].xml"] = ct.toString().toByteArray(Charsets.UTF_8)
        files["_rels/.rels"] = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
                "</Relationships>"
            ).toByteArray(Charsets.UTF_8)
        files["xl/workbook.xml"] = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"$NS_R\"><sheets>$wbSheets</sheets></workbook>"
            ).toByteArray(Charsets.UTF_8)
        files["xl/_rels/workbook.xml.rels"] = (
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">$wbRels</Relationships>"
            ).toByteArray(Charsets.UTF_8)
        writeZip(files, out)
    }

    fun toBytes(block: (OutputStream) -> Unit): ByteArray = ByteArrayOutputStream().also(block).toByteArray()
}
