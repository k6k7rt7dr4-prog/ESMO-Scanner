package com.esmo.scanner

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads the content of Word (.docx), Excel (.xlsx) and text files so they can be turned into
 * document pages (then PDF). Pure JVM (standard DOM parser) so it can be tested on a desktop JVM.
 */
object OfficeImport {
    sealed interface Block
    data class Para(val text: String) : Block
    data class Table(val rows: List<List<String>>) : Block

    private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    private const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val m = HashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) m[e.name] = z.readBytes()
            }
        }
        return m
    }

    private fun xml(b: ByteArray): org.w3c.dom.Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        f.isExpandEntityReferences = false
        return f.newDocumentBuilder().parse(ByteArrayInputStream(b))
    }

    private fun Node.elements(): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    /** Text of a Word paragraph: runs, tabs and line breaks. */
    private fun paraText(p: Element): String {
        val sb = StringBuilder()
        fun walk(n: Node) {
            if (n is Element && n.namespaceURI == W) {
                when (n.localName) {
                    "t" -> { sb.append(n.textContent); return }
                    "tab" -> { sb.append('\t'); return }
                    "br", "cr" -> { sb.append('\n'); return }
                }
            }
            for (i in 0 until n.childNodes.length) walk(n.childNodes.item(i))
        }
        walk(p)
        return sb.toString()
    }

    fun docx(bytes: ByteArray): List<Block> {
        val files = unzip(bytes)
        val doc = xml(files["word/document.xml"] ?: throw Exception("not a Word file"))
        val body = doc.getElementsByTagNameNS(W, "body").item(0) ?: return emptyList()
        val out = ArrayList<Block>()
        fun visit(parent: Node) {
            for (e in parent.elements()) {
                if (e.namespaceURI != W) { visit(e); continue }
                when (e.localName) {
                    "p" -> out.add(Para(paraText(e)))
                    "tbl" -> {
                        val rows = e.elements().filter { it.localName == "tr" }.map { tr ->
                            tr.elements().filter { it.localName == "tc" }.map { tc ->
                                tc.elements().filter { it.localName == "p" }.joinToString("\n") { paraText(it) }
                            }
                        }
                        out.add(Table(rows))
                    }
                    "sdt", "sdtContent", "customXml" -> visit(e)
                }
            }
        }
        visit(body)
        return out
    }

    private fun colIndex(ref: String): Int {
        var n = 0
        for (ch in ref) { if (ch.isLetter()) n = n * 26 + (ch.uppercaseChar() - 'A' + 1) else break }
        return (n - 1).coerceAtLeast(0)
    }

    /** Sheets as (name, rows). */
    fun xlsx(bytes: ByteArray): List<Pair<String, List<List<String>>>> {
        val files = unzip(bytes)
        val shared = files["xl/sharedStrings.xml"]?.let { b ->
            xml(b).getElementsByTagNameNS(S, "si").let { nl ->
                (0 until nl.length).map { i ->
                    val si = nl.item(i) as Element
                    val ts = si.getElementsByTagNameNS(S, "t")
                    (0 until ts.length).joinToString("") { ts.item(it).textContent }
                }
            }
        } ?: emptyList()
        val wb = xml(files["xl/workbook.xml"] ?: throw Exception("not an Excel file"))
        val rels = files["xl/_rels/workbook.xml.rels"]?.let { xml(it) }
        val relMap = HashMap<String, String>()
        rels?.getElementsByTagName("Relationship")?.let { nl ->
            for (i in 0 until nl.length) {
                val e = nl.item(i) as Element
                relMap[e.getAttribute("Id")] = e.getAttribute("Target")
            }
        }
        val sheets = wb.getElementsByTagNameNS(S, "sheet")
        val out = ArrayList<Pair<String, List<List<String>>>>()
        for (i in 0 until sheets.length) {
            val sh = sheets.item(i) as Element
            val name = sh.getAttribute("name")
            val rid = sh.getAttributeNS(R, "id")
            var target = relMap[rid] ?: "worksheets/sheet${i + 1}.xml"
            target = target.removePrefix("/xl/").removePrefix("/")
            val path = if (target.startsWith("xl/")) target else "xl/$target"
            val sx = files[path]?.let { xml(it) } ?: continue
            val rows = ArrayList<List<String>>()
            val rowNodes = sx.getElementsByTagNameNS(S, "row")
            for (r in 0 until rowNodes.length) {
                val row = rowNodes.item(r) as Element
                val cells = ArrayList<String>()
                for (c in row.elements().filter { it.localName == "c" }) {
                    val idx = c.getAttribute("r").takeIf { it.isNotEmpty() }?.let { colIndex(it) } ?: cells.size
                    val t = c.getAttribute("t")
                    val v = c.elements().firstOrNull { it.localName == "v" }?.textContent ?: ""
                    val text = when (t) {
                        "s" -> v.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                        "inlineStr" -> c.getElementsByTagNameNS(S, "t").let { nl -> (0 until nl.length).joinToString("") { nl.item(it).textContent } }
                        "b" -> if (v == "1") "TRUE" else "FALSE"
                        else -> v.toDoubleOrNull()?.let { d -> if (d == Math.floor(d) && kotlin.math.abs(d) < 1e15) d.toLong().toString() else d.toString() } ?: v
                    }
                    while (cells.size < idx) cells.add("")
                    if (idx < cells.size) cells[idx] = text else cells.add(text)
                }
                rows.add(cells)
            }
            while (rows.isNotEmpty() && rows.last().all { it.isBlank() }) rows.removeAt(rows.lastIndex)
            out.add(name to rows)
        }
        return out
    }

    fun text(bytes: ByteArray): List<Block> = String(bytes, Charsets.UTF_8).removePrefix("﻿").lines().map { Para(it) }
}
