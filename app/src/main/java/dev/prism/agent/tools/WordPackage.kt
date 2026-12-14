package dev.prism.agent.tools

import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal data class WordEdit(val find: String?, val replacement: String?, val expected: Int,
                            val append: String?, val table: List<List<String>>)
internal data class WordParagraph(val index: Int, val text: String, val truncated: Boolean, val style: String?)
internal data class WordOutline(val paragraphCount: Int, val tableCount: Int, val mediaCount: Int,
                                val paragraphs: List<WordParagraph>, val nextParagraph: Int?)

// Limit decompressed members and rendered output while streaming. Only the main XML is edited.
internal class BudgetOutput(private val maximum: Int) : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (size() >= maximum) throw ToolProblem("输出超出大小限制，请拆分后重试。")
        super.write(b)
    }
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > maximum - size()) throw ToolProblem("输出超出大小限制，请拆分后重试。")
        super.write(b, off, len)
    }
}

internal object WordPackage {
    private const val BODY = "word/document.xml"
    private const val TYPES = "[Content_Types].xml"
    private const val XML = "http://www.w3.org/XML/1998/namespace"
    private val wordNamespaces = setOf("http://schemas.openxmlformats.org/wordprocessingml/2006/main",
        "http://purl.oclc.org/ooxml/wordprocessingml/main")

    private fun parse(bytes: ByteArray): Document {
        val xml = DocumentContents.text(bytes)
        if (xml.contains("<!DOCTYPE")) throw ToolProblem("此 Word XML 声明了外部或自定义实体。")
        // Bound DOM size and nesting before materializing it on a phone.
        val guard = object : DefaultHandler() {
            var depth = 0
            var elements = 0
            override fun startElement(uri: String?, local: String?, name: String?, attrs: Attributes?) {
                if (++depth > 100 || ++elements > 65000) throw ToolProblem("Word XML 结构过大，请拆分文件。")
            }
            override fun endElement(uri: String?, local: String?, name: String?) { depth-- }
            override fun resolveEntity(publicId: String?, systemId: String?) = throw SAXException("External entity")
        }
        SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
            .parse(InputSource(StringReader(xml)), guard)
        val builder = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw SAXException("External entity") }
        return builder.parse(InputSource(StringReader(xml)))
    }

    private fun packageParts(bytes: ByteArray, output: ZipOutputStream?, main: (ByteArray) -> ByteArray): Int {
        var total = 0
        val names = mutableSetOf<String>()
        val buffer = ByteArray(16384)
        try {
            ZipInputStream(bytes.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    if (!names.add(name) || names.size > 4096 || name.startsWith("/") || '\\' in name ||
                        ".." in name.split('/')) throw ToolProblem("Word 包目录重复或无效。")
                    if (output != null && name.startsWith("_xmlsignatures/", true))
                        throw ToolProblem("该 Word 文件带有数字签名，编辑会破坏签名。")
                    output?.putNextEntry(ZipEntry(name).apply { time = 0 })
                    val captured = if (name == BODY || name == TYPES) BudgetOutput(DocumentContents.MAX_TEXT_BYTES) else null
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > 64 * 1024 * 1024) throw ToolProblem("Word 解压后超过 64 MiB，请拆分文件。")
                        if (captured != null) captured.write(buffer, 0, n) else output?.write(buffer, 0, n)
                    }
                    if (captured != null) {
                        val data = captured.toByteArray()
                        if (name == BODY) {
                            val updated = main(data)
                            output?.write(updated)
                        } else {
                            val overrides = parse(data).getElementsByTagNameNS(
                                "http://schemas.openxmlformats.org/package/2006/content-types", "Override")
                            if ((0 until overrides.length).none {
                                    val item = overrides.item(it) as Element
                                    item.getAttribute("PartName") == "/$BODY" && item.getAttribute("ContentType") ==
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
                                }) throw ToolProblem("附件缺少标准 DOCX 正文声明。")
                            output?.write(data)
                        }
                    }
                    output?.closeEntry()
                }
            }
            if (!names.containsAll(setOf(TYPES, "_rels/.rels", BODY))) throw ToolProblem("附件缺少必要的 DOCX 部件。")
            return names.count { it.startsWith("word/media/") && !it.endsWith('/') }
        } catch (e: ToolProblem) { throw e }
        catch (_: Exception) { throw ToolProblem("无法处理 DOCX，请确认文件完整且未加密。") }
    }

    private fun Element.children(): Sequence<Element> = sequence {
        var item = firstChild
        while (item != null) {
            if (item is Element) yield(item)
            item = item.nextSibling
        }
    }

    private fun body(document: Document): Element {
        val root = document.documentElement
        if (root.localName != "document" || root.namespaceURI !in wordNamespaces) throw ToolProblem("缺少有效的 Word 正文。")
        return root.children().singleOrNull { it.namespaceURI == root.namespaceURI && it.localName == "body" }
            ?: throw ToolProblem("缺少唯一的 Word 正文。")
    }

    // Body/table paragraphs only. A text box or revision can contain its own nested story.
    private fun walk(block: Element, visit: (Element) -> Unit) {
        for (child in block.children().filter { it.namespaceURI == block.namespaceURI }) {
            when (child.localName) {
                "p" -> visit(child)
                "tbl", "tr", "tc" -> { visit(child); walk(child, visit) }
            }
        }
    }

    private fun paragraphText(paragraph: Element): String = buildString {
        fun read(node: Element) {
            for (child in node.children().filter { it.namespaceURI == paragraph.namespaceURI }) {
                when (child.localName) {
                    "t" -> append(child.textContent)
                    "tab" -> append('\t')
                    "br", "cr" -> append('\n')
                    "r", "hyperlink", "ins", "sdt", "sdtContent", "fldSimple", "smartTag" -> read(child)
                }
            }
        }
        read(paragraph)
    }

    fun inspect(bytes: ByteArray, start: Int, limit: Int): WordOutline {
        val paragraphs = mutableListOf<WordParagraph>()
        var count = 0
        var tables = 0
        val media = packageParts(bytes, null) { data ->
            walk(body(parse(data))) { block ->
                if (block.localName == "tbl") tables++
                if (block.localName == "p" && ++count >= start && paragraphs.size < limit) {
                    val full = paragraphText(block)
                    val end = if (full.length <= 480) full.length else if (full[479].isHighSurrogate()) 479 else 480
                    val style = block.children().firstOrNull { it.namespaceURI == block.namespaceURI && it.localName == "pPr" }
                        ?.children()?.firstOrNull { it.namespaceURI == block.namespaceURI && it.localName == "pStyle" }
                        ?.getAttributeNS(block.namespaceURI, "val")
                    paragraphs.add(WordParagraph(count, full.substring(0, end), end < full.length, style))
                }
            }
            data
        }
        if (start > maxOf(1, count)) throw ToolProblem("起始段落超出范围，共 ${count} 段。")
        return WordOutline(count, tables, media, paragraphs, (start + paragraphs.size).takeIf { it <= count })
    }

    fun edit(bytes: ByteArray, edit: WordEdit): ByteArray {
        val output = BudgetOutput(DocumentContents.MAX_IMPORT_BYTES)
        ZipOutputStream(output).use { zip ->
            packageParts(bytes, zip) { xml ->
                val document = parse(xml)
                val body = body(document)
                edit.find?.let { find ->
                    var matches = 0
                    var fieldDepth = 0
                    walk(body) { p ->
                        if (p.localName != "p") return@walk
                        val markers = p.getElementsByTagNameNS(p.namespaceURI, "fldChar")
                        if (markers.length > 0) {
                            for (i in 0 until markers.length) {
                                when ((markers.item(i) as Element).getAttributeNS(p.namespaceURI, "fldCharType")) {
                                    "begin" -> fieldDepth++
                                    "end" -> fieldDepth = maxOf(0, fieldDepth - 1)
                                }
                            }
                        } else if (fieldDepth == 0) {
                            visitRuns(p) { nodes ->
                                matches += replace(nodes, find, edit.replacement.orEmpty(), edit.expected - matches)
                            }
                        }
                    }
                    if (matches != edit.expected) throw ToolProblem("可编辑正文中匹配 ${matches} 处，预期 ${edit.expected} 处。请核对原文。")
                }
                val section = body.children().firstOrNull { it.namespaceURI == body.namespaceURI && it.localName == "sectPr" }
                edit.append?.replace("\r\n", "\n")?.replace('\r', '\n')?.split('\n')?.forEach {
                    body.insertBefore(paragraph(body, it), section)
                }
                if (edit.table.isNotEmpty()) body.insertBefore(table(body, edit.table), section)
                val updated = BudgetOutput(DocumentContents.MAX_TEXT_BYTES)
                TransformerFactory.newInstance().newTransformer().apply {
                    setOutputProperty(OutputKeys.ENCODING, "UTF-8")
                    setOutputProperty(OutputKeys.INDENT, "no")
                }.transform(DOMSource(document), StreamResult(updated))
                updated.toByteArray()
            }
        }
        return output.toByteArray()
    }

    private fun visitRuns(p: Element, visit: (List<Element>) -> Unit) {
        val nodes = mutableListOf<Element>()
        fun flush() { if (nodes.isNotEmpty()) { visit(nodes); nodes.clear() } }
        for (child in p.children()) {
            if (child.namespaceURI == p.namespaceURI && child.localName in transparentParagraphMarkers) continue
            if (child.namespaceURI != p.namespaceURI || child.localName != "r") { flush(); continue }
            for (item in child.children()) {
                if (item.namespaceURI == p.namespaceURI && (item.localName == "rPr" || item.localName == "lastRenderedPageBreak")) continue
                if (item.namespaceURI == p.namespaceURI && item.localName == "t") {
                    if (item.textContent.isNotEmpty()) nodes.add(item)
                } else flush()
            }
        }
        flush()
    }

    private val transparentParagraphMarkers = setOf("proofErr", "bookmarkStart", "bookmarkEnd")

    private fun replace(nodes: List<Element>, find: String, replacement: String, allowed: Int): Int {
        require(find.isNotEmpty())
        val starts = IntArray(nodes.size)
        val text = buildString { nodes.forEachIndexed { i, e -> starts[i] = length; append(e.textContent) } }
        val hits = mutableListOf<Int>()
        var pos = text.indexOf(find)
        while (pos >= 0) {
            if (hits.size >= allowed) throw ToolProblem("匹配数量超过 expected，请核对更具体的原文或给出准确数量。")
            hits.add(pos)
            pos = text.indexOf(find, pos + find.length)
        }
        fun runAt(offset: Int): Int {
            val index = starts.binarySearch(offset)
            return if (index >= 0) index else -index - 2
        }
        for (hit in hits.asReversed()) {
            val first = runAt(hit)
            val last = runAt(hit + find.length - 1)
            val preserveRuns = find.length == replacement.length && (first + 1..last).none {
                replacement[starts[it] - hit].isLowSurrogate()
            }
            for (i in first..last) {
                val value = nodes[i].textContent
                val before = if (i == first) value.substring(0, hit - starts[i]) else ""
                val inserted = when {
                    preserveRuns -> replacement.substring(maxOf(0, starts[i] - hit),
                        if (i == last) replacement.length else starts[i + 1] - hit)
                    i == first -> replacement
                    else -> ""
                }
                val after = if (i == last) value.substring(hit + find.length - starts[i]) else ""
                val updated = before + inserted + after
                nodes[i].textContent = updated
                if (updated.startsWith(' ') || updated.endsWith(' '))
                    nodes[i].setAttributeNS(XML, "xml:space", "preserve")
            }
        }
        return hits.size
    }

    private fun element(parent: Element, local: String): Element =
        parent.ownerDocument.createElementNS(parent.namespaceURI, parent.prefix?.let { "$it:$local" } ?: local)

    private fun paragraph(parent: Element, text: String): Element {
        val p = element(parent, "p")
        val run = element(p, "r")
        p.appendChild(run)
        text.split('\t').forEachIndexed { i, value ->
            if (i > 0) run.appendChild(element(run, "tab"))
            run.appendChild(element(run, "t").apply { setAttributeNS(XML, "xml:space", "preserve"); textContent = value })
        }
        return p
    }

    private fun table(parent: Element, rows: List<List<String>>): Element {
        val table = element(parent, "tbl")
        val props = element(table, "tblPr")
        val borders = element(props, "tblBorders")
        for (side in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
            borders.appendChild(element(borders, side).apply {
                setAttributeNS(namespaceURI, "${prefix ?: "w"}:val", "single")
                setAttributeNS(namespaceURI, "${prefix ?: "w"}:sz", "4")
            })
        }
        props.appendChild(borders)
        table.appendChild(props)
        val grid = element(table, "tblGrid")
        repeat(rows.first().size) { grid.appendChild(element(grid, "gridCol")) }
        table.appendChild(grid)
        for (row in rows) {
            val tr = element(table, "tr")
            table.appendChild(tr)
            for (text in row) {
                val cell = element(tr, "tc")
                cell.appendChild(paragraph(cell, text))
                tr.appendChild(cell)
            }
        }
        return table
    }
}
