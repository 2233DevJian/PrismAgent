package dev.prism.agent.tools

import java.math.BigDecimal
import java.util.Locale
import kotlinx.serialization.json.*
import org.w3c.dom.Document
import org.w3c.dom.Element

internal object OfficeSheets {
    const val MIME = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    private const val MAIN = "$MIME.main+xml"
    private const val PART = "application/vnd.openxmlformats-officedocument.spreadsheetml."
    private const val MAX_ROW = 1_048_576
    private const val MAX_COLUMN = 16_384
    private val a1 = Regex("([A-Z]{1,3})([1-9][0-9]{0,6})")
    private data class Pos(val row: Int, val column: Int) {
        fun label() = columnLabel(column) + row
    }
    private data class Tab(val name: String, val rel: OfficeRel)

    private fun columnLabel(value: Int): String {
        var n = value
        val out = StringBuilder()
        while (n > 0) { n--; out.append('A' + n % 26); n /= 26 }
        return out.reverse().toString()
    }
    private fun position(raw: String): Pos {
        val match = a1.matchEntire(raw.uppercase(Locale.ROOT)) ?: officeError("无效的 A1 单元格地址。")
        val column = match.groupValues[1].fold(0) { n, c -> n * 26 + c.code - 'A'.code + 1 }
        val row = match.groupValues[2].toInt()
        if (row > MAX_ROW || column > MAX_COLUMN) officeError("单元格地址超出 Excel 范围。")
        return Pos(row, column)
    }
    private fun tabs(book: Document, rels: List<OfficeRel>): List<Tab> {
        val index = rels.associateBy { it.id }
        return book.documentElement.child("sheets")?.kids("sheet")?.map {
            Tab(it.getAttribute("name"), index[it.relId()] ?: officeError("工作表缺少链接。"))
        }?.toList() ?: officeError("缺少工作表列表。")
    }

    private fun richText(container: Element?) = container?.elements()?.joinToString("") {
        if (it.namespaceURI != container.namespaceURI) "" else when (it.localName) {
            "t" -> it.textContent
            "r" -> it.child("t")?.textContent.orEmpty()
            else -> ""
        }
    }.orEmpty()

    private fun orderedRows(data: Element): Sequence<Pair<Int, Element>> = sequence {
        var index = 0
        for (row in data.kids("row")) {
            index = if (row.hasAttribute("r")) row.getAttribute("r").toIntOrNull() ?: officeError("行号无效。") else index + 1
            if (index !in 1..MAX_ROW) officeError("行号超出范围。")
            yield(index to row)
        }
    }
    private fun orderedCells(row: Element): Sequence<Pair<Int, Element>> = sequence {
        var index = 0
        for (cell in row.kids("c")) {
            index = if (cell.hasAttribute("r")) position(cell.getAttribute("r")).column else index + 1
            if (index > MAX_COLUMN) officeError("列号超出范围。")
            yield(index to cell)
        }
    }

    fun read(bytes: ByteArray, args: JsonObject): JsonObject {
        val pkg = OfficePackage.read(bytes)
        val main = pkg.mainPart(MAIN)
        val rels = pkg.relations(main)
        val tabs = tabs(pkg.xml(main), rels)
        val sheet = if ("sheet" in args) tabs.find { it.name == args.string("sheet") }
            else tabs.firstOrNull { it.rel.type.endsWith("/worksheet") }
        if (sheet == null || !sheet.rel.type.endsWith("/worksheet")) officeError("未找到指定的数据工作表。")
        val shared = rels.firstOrNull { it.type.endsWith("/sharedStrings") }?.let {
            pkg.xml(pkg.target(main, it)).documentElement.kids("si").map(::richText).toList()
        }.orEmpty()
        val data = pkg.xml(pkg.target(main, sheet.rel)).documentElement.child("sheetData") ?: officeError("工作表缺少数据区域。")
        val start = args.boundedInt("startRow", 1, MAX_ROW)
        val limit = args.boundedInt("maxRows", 25, 100)
        val col = args.boundedInt("startColumn", 1, MAX_COLUMN)
        val colLimit = args.boundedInt("maxColumns", 64, 256)
        var nextRow: Int? = null
        var nextColumn: Int? = null
        var chars = 0
        var emitted = 0
        val results = buildJsonArray {
            for ((r, row) in orderedRows(data)) {
                if (r < start) continue
                if (emitted == limit) { nextRow = r; break }
                val cells = buildJsonArray {
                    for ((c, cell) in orderedCells(row)) {
                        if (c < col) continue
                        if (c >= col + colLimit) { nextColumn = minOf(nextColumn ?: c, c); continue }
                        val entry = readCell(cell, Pos(r, c), shared)
                        chars += entry.toString().length
                        if (chars > 150_000) officeError("本页内容较多，请降低 maxRows 或 maxColumns。")
                        add(entry)
                    }
                }
                addJsonObject { put("row", r); put("cells", cells) }
                emitted++
            }
        }
        return buildJsonObject {
            put("sheets", JsonArray(tabs.map { JsonPrimitive(it.name) }))
            put("sheet", sheet.name); put("rows", results)
            nextRow?.let { put("nextRow", it) }; nextColumn?.let { put("nextColumn", it) }
        }
    }

    private fun readCell(cell: Element, pos: Pos, shared: List<String>) = buildJsonObject {
        put("cell", pos.label())
        val raw = cell.child("v")?.textContent
        val type = cell.getAttribute("t")
        val value: JsonElement = when (type) {
            "s" -> if (raw.isNullOrBlank()) JsonNull else
                JsonPrimitive(shared.getOrNull(raw.trim().toIntOrNull() ?: -1) ?: officeError("共享字符串索引无效。"))
            "inlineStr" -> JsonPrimitive(richText(cell.child("is")))
            "b" -> when (raw) { "1", "true" -> JsonPrimitive(true); "0", "false" -> JsonPrimitive(false); else -> JsonNull }
            "n", "" -> if (raw.isNullOrBlank()) JsonNull else
                try { JsonPrimitive(BigDecimal(raw)) } catch (_: NumberFormatException) { officeError("工作表中含有无效数字。") }
            else -> raw?.let(::JsonPrimitive) ?: JsonNull
        }
        val formula = cell.child("f")
        if (formula == null) put("value", value) else {
            put("formula", formula.textContent)
            if (value != JsonNull) put("cachedValue", value)
            for (attr in listOf("t", "ref", "si")) if (formula.hasAttribute(attr))
                put(when (attr) { "t" -> "formulaType"; "ref" -> "formulaRange"; else -> "sharedIndex" }, formula.getAttribute(attr))
        }
        if (type == "e" || type == "d") put("type", if (type == "e") "error" else "date")
    }

    fun create(sheets: JsonArray): ByteArray {
        if (sheets.size !in 1..64) officeError("工作簿应包含 1 至 64 张表。")
        val pkg = OfficePackage()
        val names = mutableListOf<String>()
        val shared = linkedMapOf<String, Int>()
        val rels = mutableListOf<Triple<String, String, String>>()
        val main = "xl/workbook.xml"
        val types = linkedMapOf(main to MAIN, "xl/sharedStrings.xml" to "${PART}sharedStrings+xml")
        sheets.forEachIndexed { i, item ->
            val sheet = item.officeObject()
            sheet.only("name", "rows")
            val name = sheet.string("name")
            if (name.length > 31 || name.any { it in "[]:*?/\\" || it.isISOControl() } ||
                name.startsWith("'") || name.endsWith("'") || names.any { it.equals(name, true) }) officeError("表名应唯一、最多 31 字符且符合 Excel 表名规则。")
            names.add(name)
            val target = "worksheets/sheet${i+1}.xml"
            rels += Triple("rId${i+1}", "worksheet", target)
            val path = "xl/$target"
            types[path] = "${PART}worksheet+xml"
            pkg.putXml(path, """<worksheet xmlns="$SHEET_NS"><sheetData/></worksheet>""")
            val document = pkg.xml(path)
            val data = document.documentElement.child("sheetData")!!
            sheet.array("rows").forEachIndexed { r, rowValue ->
                if (r >= MAX_ROW) officeError("行数超出 Excel 范围。")
                val row = data.addChild("row").apply { setAttribute("r", (r+1).toString()) }
                val cells = rowValue as? JsonArray ?: officeError("每一行应包含单元格数组。")
                if (cells.size > MAX_COLUMN) officeError("列数超出 Excel 范围。")
                cells.forEachIndexed { c, value ->
                    if (value != JsonNull) {
                        val cell = row.addChild("c").apply { setAttribute("r", Pos(r+1,c+1).label()) }
                        writeCell(cell, value, shared)
                    }
                }
            }
            pkg.storeXml(path, document)
        }
        rels += Triple("rIdStrings", "sharedStrings", "sharedStrings.xml")
        pkg.putXml("xl/sharedStrings.xml", """<sst xmlns="$SHEET_NS">""" + shared.keys.joinToString("") {
            """<si><t xml:space="preserve">${xmlText(it)}</t></si>"""
        } + "</sst>")
        pkg.putXml(main, """<workbook xmlns="$SHEET_NS" xmlns:r="$OFFICE_REL"><sheets>""" +
            names.mapIndexed { i, n -> """<sheet name="${xmlText(n)}" sheetId="${i+1}" r:id="rId${i+1}"/>""" }.joinToString("") +
            """</sheets><calcPr calcId="0" fullCalcOnLoad="1"/></workbook>""")
        pkg.putTypes(types)
        pkg.putRelations("", listOf(Triple("rId1", "officeDocument", main)))
        pkg.putRelations(main, rels)
        return pkg.bytes()
    }

    private fun writeCell(cell: Element, value: JsonElement, shared: MutableMap<String, Int>?) {
        cell.elements().filter { it.localName in setOf("v", "f", "is") && it.namespaceURI == cell.namespaceURI }
            .toList().forEach(cell::removeChild)
        cell.removeAttribute("t")
        val ext = cell.child("extLst")
        fun append(local: String) = cell.addChild(local).also { if (ext != null) cell.insertBefore(it, ext) }
        when (value) {
            JsonNull -> Unit
            is JsonObject -> {
                value.only("formula")
                val formula = value.string("formula").trim().removePrefix("=")
                if (formula.isBlank() || formula.length > 8192) officeError("公式应包含 1 至 8192 个字符。")
                xmlText(formula)
                append("f").textContent = formula
            }
            is JsonPrimitive -> when {
                value.isString -> {
                    val text = value.content
                    if (text.length > 32767) officeError("单元格文字超过 Excel 的 32767 字符上限。")
                    xmlText(text)
                    if (shared == null) {
                        cell.setAttribute("t", "inlineStr")
                        append("is").addChild("t").apply {
                            setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
                            textContent = text
                        }
                    } else {
                        cell.setAttribute("t", "s")
                        append("v").textContent = shared.getOrPut(text) { shared.size }.toString()
                    }
                }
                value.booleanOrNull != null -> {
                    cell.setAttribute("t", "b")
                    append("v").textContent = if (value.boolean) "1" else "0"
                }
                else -> {
                    if (value.doubleOrNull?.isFinite() != true) officeError("数字超出 Excel 范围。")
                    append("v").textContent = value.content
                }
            }
            else -> officeError("单元格应为文字、数值、布尔值、null 或显式公式。")
        }
    }

    fun edit(bytes: ByteArray, changes: JsonArray): ByteArray {
        if (changes.size !in 1..1000) officeError("一次需修改 1 至 1000 个单元格。")
        val pkg = OfficePackage.read(bytes)
        val main = pkg.mainPart(MAIN)
        val book = pkg.xml(main)
        val rels = pkg.relations(main)
        val tabs = tabs(book, rels)
        val groups = changes.map { it.officeObject() }.groupBy { it.string("sheet") }
        for ((name, edits) in groups) {
            val tab = tabs.find { it.name == name && it.rel.type.endsWith("/worksheet") } ?: officeError("未找到数据工作表 $name。")
            val path = pkg.target(main, tab.rel)
            val doc = pkg.xml(path)
            val root = doc.documentElement
            val data = root.child("sheetData") ?: officeError("工作表缺少数据区域。")
            // Make implicit row/column indices explicit before inserting new siblings.
            val rowMap = java.util.TreeMap(orderedRows(data).toMap())
            val occupied = mutableSetOf<Pos>()
            val protected = mutableListOf<Pair<Pos, Pos>>()
            for ((r, row) in rowMap) {
                row.setAttribute("r", r.toString())
                for ((c, cell) in orderedCells(row)) {
                    val pos = Pos(r, c)
                    occupied += pos
                    cell.setAttribute("r", pos.label())
                    val formula = cell.child("f")
                    if (formula != null && formula.getAttribute("t") in setOf("array", "shared", "dataTable"))
                        protected += range(formula.getAttribute("ref").ifEmpty { pos.label() })
                }
            }
            val merged = root.child("mergeCells")?.kids("mergeCell")?.map { range(it.getAttribute("ref")) }?.toList().orEmpty()
            for (edit in edits) {
                edit.only("sheet", "cell", "value")
                val pos = position(edit.string("cell"))
                if (protected.any { contains(it, pos) } || merged.any { contains(it, pos) && it.first != pos })
                    officeError("无法单独修改共享或数组公式区域、数据表或合并区域的非首格。")
                val value = edit["value"] ?: officeError("缺少单元格 value。")
                val row = rowMap.getOrPut(pos.row) {
                    data.addChild("row").apply {
                        setAttribute("r", pos.row.toString())
                        rowMap.higherEntry(pos.row)?.let { data.insertBefore(this, it.value) }
                    }
                }
                row.removeAttribute("spans")
                val cells = orderedCells(row).toList()
                val cell = cells.find { it.first == pos.column }?.second ?: row.addChild("c").apply {
                    setAttribute("r", pos.label())
                    val before = cells.firstOrNull { it.first > pos.column }?.second ?: row.child("extLst")
                    if (before != null) row.insertBefore(this, before)
                }
                writeCell(cell, value, null)
                occupied += pos
            }
            root.child("dimension")?.let { dim ->
                if (dim.hasAttribute("ref")) { val original = range(dim.getAttribute("ref")); occupied += original.first; occupied += original.second }
                dim.setAttribute("ref", Pos(occupied.minOf { it.row },occupied.minOf { it.column }).label() + ":" +
                    Pos(occupied.maxOf { it.row },occupied.maxOf { it.column }).label())
            }
            pkg.storeXml(path, doc)
        }
        val calc = book.documentElement.child("calcPr") ?: book.documentElement.addChild("calcPr").also { node ->
            val later = book.documentElement.elements().firstOrNull { it.localName in setOf("oleSize", "customWorkbookViews", "pivotCaches", "smartTagPr", "smartTagTypes", "webPublishing", "fileRecoveryPr", "webPublishObjects", "extLst") }
            if (later != null) book.documentElement.insertBefore(node, later)
        }
        calc.setAttribute("fullCalcOnLoad", "1"); calc.setAttribute("calcId", "0")
        pkg.storeXml(main, book)
        // A stale dependency chain can reference a removed formula. Office rebuilds it on open.
        val chain = rels.firstOrNull { it.type.endsWith("/calcChain") }
        if (chain != null) {
            val path = pkg.target(main, chain)
            val relPath = OfficePackage.relPath(main)
            val relDoc = pkg.xml(relPath)
            relDoc.documentElement.kids("Relationship").filter { it.getAttribute("Id") == chain.id }.toList().forEach(relDoc.documentElement::removeChild)
            val types = pkg.xml("[Content_Types].xml")
            types.documentElement.kids("Override").filter { it.getAttribute("PartName") == "/$path" }.toList().forEach(types.documentElement::removeChild)
            pkg.storeXml(relPath, relDoc); pkg.storeXml("[Content_Types].xml", types); pkg.remove(path)
        }
        return pkg.bytes()
    }

    private fun range(ref: String) = position(ref.substringBefore(':')) to position(ref.substringAfter(':'))
    private fun contains(bounds: Pair<Pos, Pos>, pos: Pos) =
        pos.row in bounds.first.row..bounds.second.row && pos.column in bounds.first.column..bounds.second.column
}
