package dev.prism.agent.tools

import kotlinx.serialization.json.*
import org.w3c.dom.Element

internal object OfficeSlides {
    const val MIME = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
    private const val PART = "application/vnd.openxmlformats-officedocument.presentationml."
    private const val MAIN = "$MIME.main+xml"
    private const val ROOT_NS = """xmlns:p="$SLIDE_NS" xmlns:a="$DRAW_NS" xmlns:r="$OFFICE_REL""""
    private const val STRICT_DRAW = "http://purl.oclc.org/ooxml/drawingml/main"

    private fun orderedSlides(pkg: OfficePackage): List<String> {
        val main = pkg.mainPart(MAIN)
        val rels = pkg.relations(main).associateBy { it.id }
        return pkg.xml(main).documentElement.child("sldIdLst")?.kids("sldId")?.map {
            val rel = rels[it.relId()]?.takeIf { r -> r.type.endsWith("/slide") } ?: officeError("幻灯片索引无效。")
            pkg.target(main, rel)
        }?.toList().orEmpty()
    }

    // DrawingML paragraphs have text runs, field values and explicit soft line breaks.
    private fun drawing(e: Element) = e.namespaceURI == DRAW_NS || e.namespaceURI == STRICT_DRAW
    private fun drawingKids(e: Element, name: String) = e.elements().filter { drawing(it) && it.localName == name }
    private fun paragraphs(body: Element) = drawingKids(body, "p").map { p ->
        p.elements().filter(::drawing).joinToString("") { run ->
            when (run.localName) {
                "r", "fld" -> drawingKids(run, "t").joinToString("") { it.textContent }
                "br" -> "\n"
                else -> ""
            }
        }
    }.toList()

    private fun shapes(tree: Element): Sequence<Element> = sequence {
        for (child in tree.elements()) {
            if (child.namespaceURI != tree.namespaceURI) continue
            when (child.localName) {
                "sp", "cxnSp", "graphicFrame", "pic" -> yield(child)
                "grpSp" -> yieldAll(shapes(child))
            }
        }
    }
    private fun properties(shape: Element): Element? = shape.elements()
        .firstOrNull { it.namespaceURI == shape.namespaceURI && it.localName.startsWith("nv") }?.child("cNvPr")
    private fun tree(slide: Element) = slide.child("cSld")?.child("spTree") ?: officeError("幻灯片缺少形状树。")
    private fun tableRows(shape: Element): JsonArray? {
        val graphic = drawingKids(shape, "graphic").firstOrNull() ?: return null
        val data = drawingKids(graphic, "graphicData").firstOrNull() ?: return null
        val table = drawingKids(data, "tbl").firstOrNull() ?: return null
        return buildJsonArray {
            for (row in drawingKids(table, "tr")) addJsonArray {
                for (cell in drawingKids(row, "tc")) add(drawingKids(cell, "txBody").firstOrNull()?.let {
                    paragraphs(it).joinToString("\n")
                }.orEmpty())
            }
        }
    }

    fun read(bytes: ByteArray, args: JsonObject): JsonObject {
        val pkg = OfficePackage.read(bytes)
        val paths = orderedSlides(pkg)
        val start = args.boundedInt("startSlide", 1, Int.MAX_VALUE)
        val limit = args.boundedInt("maxSlides", 5, 30)
        if (start > maxOf(paths.size, 1)) officeError("起始页超出演示文稿范围。")
        var characters = 0
        val slides = buildJsonArray {
            for ((i, path) in paths.withIndex().drop(start-1).take(limit)) {
                val slide = pkg.xml(path).documentElement
                val content = buildJsonArray {
                    for (shape in shapes(tree(slide))) {
                        val prop = properties(shape) ?: continue
                        val id = prop.getAttribute("id").toLongOrNull() ?: continue
                        val body = shape.child("txBody")
                        val table = if (shape.localName == "graphicFrame") tableRows(shape) else null
                        val entry = buildJsonObject {
                            put("shapeId", id); put("name", prop.getAttribute("name"))
                            put("kind", if (body != null) "text" else if (table != null) "table" else shape.localName)
                            if (body != null) put("paragraphs", JsonArray(paragraphs(body).map(::JsonPrimitive)))
                            if (table != null) put("rows", table)
                        }
                        characters += entry.toString().length
                        if (characters > 250_000) officeError("内容过多，请减少 maxSlides 或拆分过大的幻灯片。")
                        add(entry)
                    }
                }
                addJsonObject { put("slide", i+1); put("shapes", content) }
            }
        }
        return buildJsonObject {
            put("slideCount", paths.size); put("slides", slides)
            if (start-1+slides.size < paths.size) put("nextSlide", start+slides.size)
        }
    }

    fun edit(bytes: ByteArray, changes: JsonArray): ByteArray {
        if (changes.size !in 1..500) officeError("一次需修改 1 至 500 个文本形状。")
        val pkg = OfficePackage.read(bytes)
        val paths = orderedSlides(pkg)
        val groups = changes.map { it.officeObject() }.groupBy { it.integer("slide") }
        for ((number, edits) in groups) {
            if (number !in 1L..paths.size.toLong()) officeError("找不到第 $number 页。")
            val path = paths[number.toInt()-1]
            val doc = pkg.xml(path)
            val index = shapes(tree(doc.documentElement)).associateBy { properties(it)?.getAttribute("id")?.toLongOrNull() }
            for (edit in edits) {
                edit.only("slide", "shapeId", "paragraphs")
                val body = index[edit.integer("shapeId")]?.child("txBody") ?: officeError("没有此可编辑文本形状，请先读取该页。")
                replaceParagraphs(body, strings(edit.array("paragraphs")))
            }
            pkg.storeXml(path, doc)
        }
        return pkg.bytes()
    }

    private fun strings(items: JsonArray): List<String> = items.map {
        val value = (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: officeError("段落需要字符串。")
        xmlText(value)
        value
    }

    private fun replaceParagraphs(body: Element, values: List<String>) {
        val old = drawingKids(body, "p").toList()
        val sample = old.firstOrNull() ?: officeError("文本形状没有有效的段落。")
        values.ifEmpty { listOf("") }.forEachIndexed { i, text ->
            val source = old.getOrElse(i) { old.last() }
            val p = body.addChild("p", sample.namespaceURI, sample.prefix)
            body.insertBefore(p, sample)
            source.child("pPr")?.let { p.appendChild(it.cloneNode(true)) }
            val style = source.child("r")?.child("rPr")
            for ((j, line) in text.replace("\r\n","\n").replace('\r','\n').split('\n').withIndex()) {
                if (j > 0) p.addChild("br")
                val run = p.addChild("r")
                if (style != null) {
                    val copy = style.cloneNode(true) as Element
                    copy.elements().filter { it.localName in setOf("hlinkClick", "hlinkMouseOver") }.toList().forEach(copy::removeChild)
                    run.appendChild(copy)
                }
                run.addChild("t").textContent = line
            }
            source.child("endParaRPr")?.let { p.appendChild(it.cloneNode(true)) }
        }
        old.forEach(body::removeChild)
    }

    private const val TREE_START = """<p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>"""
    private const val COLOR_MAP = """<p:clrMap accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" bg1="lt1" bg2="lt2" folHlink="folHlink" hlink="hlink" tx1="dk1" tx2="dk2"/>"""
    private const val USE_MASTER_COLORS = """<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>"""
    private fun textShape(id: Int, title: Boolean, lines: List<String>): String {
        val y = if (title) 460000 else 1700000
        val height = if (title) 1120000 else 4700000
        val size = if (title) 3400 else 2100
        val name = if (title) "标题" else "正文"
        val ph = if (title) """type="title" """ else """type="body" idx="1" """
        val color = if (title) "132B48" else "263849"
        return buildString {
            append("""<p:sp><p:nvSpPr><p:cNvPr id="$id" name="$name"/><p:cNvSpPr/><p:nvPr><p:ph $ph/></p:nvPr></p:nvSpPr><p:spPr><a:xfrm><a:off x="620000" y="$y"/><a:ext cx="10920000" cy="$height"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr><p:txBody><a:bodyPr wrap="square" anchor="t"><a:normAutofit/></a:bodyPr><a:lstStyle/>""")
            for (line in lines.ifEmpty { listOf("") }) {
                append("""<a:p><a:pPr><a:spcAft><a:spcPts val="700"/></a:spcAft><a:buNone/></a:pPr>""")
                val pieces = line.replace("\r\n","\n").replace('\r','\n').split('\n')
                for ((i, piece) in pieces.withIndex()) {
                    if (i > 0) append("<a:br/>")
                    append("""<a:r><a:rPr lang="zh-CN" sz="$size" b="${if (title) 1 else 0}"><a:solidFill><a:srgbClr val="$color"/></a:solidFill><a:latin typeface="Aptos"/><a:ea typeface="Microsoft YaHei"/></a:rPr><a:t>${xmlText(piece)}</a:t></a:r>""")
                }
                append("""<a:endParaRPr lang="zh-CN" sz="$size"/></a:p>""")
            }
            append("</p:txBody></p:sp>")
        }
    }

    fun create(slides: JsonArray): ByteArray {
        if (slides.size !in 1..150) officeError("演示文稿应包含 1 至 150 页。")
        val pkg = OfficePackage()
        val main = "ppt/presentation.xml"
        val master = "ppt/slideMasters/slideMaster1.xml"
        val layout = "ppt/slideLayouts/slideLayout1.xml"
        val theme = "ppt/theme/theme1.xml"
        val types = linkedMapOf(main to MAIN, master to "${PART}slideMaster+xml", layout to "${PART}slideLayout+xml",
            theme to "application/vnd.openxmlformats-officedocument.theme+xml")
        val links = mutableListOf(Triple("master", "slideMaster", "slideMasters/slideMaster1.xml"))
        val ids = StringBuilder()
        slides.forEachIndexed { i, item ->
            val slide = item.officeObject()
            slide.only("title", "paragraphs")
            val title = slide.string("title")
            val body = strings(slide.array("paragraphs"))
            val path = "ppt/slides/slide${i+1}.xml"
            types[path] = "${PART}slide+xml"
            links += Triple("rId${i+1}", "slide", path.removePrefix("ppt/"))
            ids.append("""<p:sldId id="${256+i}" r:id="rId${i+1}"/>""")
            val shapes = textShape(2, true, listOf(title)) + textShape(3, false, body)
            pkg.putXml(path, """<p:sld $ROOT_NS><p:cSld>$TREE_START$shapes</p:spTree></p:cSld>$USE_MASTER_COLORS</p:sld>""")
            pkg.putRelations(path, listOf(Triple("layout", "slideLayout", "../slideLayouts/slideLayout1.xml")))
        }
        val placeholders = textShape(2, true, emptyList()) + textShape(3, false, emptyList())
        pkg.putXml(main, """<p:presentation $ROOT_NS><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="master"/></p:sldMasterIdLst><p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx="12192000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""")
        pkg.putXml(master, """<p:sldMaster $ROOT_NS><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>$TREE_START$placeholders</p:spTree></p:cSld>$COLOR_MAP<p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="layout"/></p:sldLayoutIdLst><p:txStyles><p:titleStyle/><p:bodyStyle/><p:otherStyle/></p:txStyles></p:sldMaster>""")
        pkg.putXml(layout, """<p:sldLayout $ROOT_NS type="tx" preserve="1"><p:cSld name="标题与正文">$TREE_START$placeholders</p:spTree></p:cSld>$USE_MASTER_COLORS</p:sldLayout>""")
        pkg.putXml(theme, themeXml())
        pkg.putTypes(types)
        pkg.putRelations("", listOf(Triple("rId1", "officeDocument", main)))
        pkg.putRelations(main, links)
        pkg.putRelations(master, listOf(Triple("layout", "slideLayout", "../slideLayouts/slideLayout1.xml"), Triple("theme", "theme", "../theme/theme1.xml")))
        pkg.putRelations(layout, listOf(Triple("master", "slideMaster", "../slideMasters/slideMaster1.xml")))
        return pkg.bytes()
    }

    private fun themeXml(): String {
        val colors = linkedMapOf("dk1" to "15253A","lt1" to "FFFFFF","dk2" to "34465B","lt2" to "EAF0F5",
            "accent1" to "236C97","accent2" to "D46C4D","accent3" to "50866E","accent4" to "846AA0",
            "accent5" to "BC8B37","accent6" to "458688","hlink" to "1767A1","folHlink" to "785590")
        val palette = colors.entries.joinToString("") { (key, value) -> """<a:$key><a:srgbClr val="$value"/></a:$key>""" }
        val fonts = """<a:latin typeface="Aptos"/><a:ea typeface="Microsoft YaHei"/><a:cs typeface="Arial"/>"""
        val fill = """<a:solidFill><a:schemeClr val="phClr"/></a:solidFill>"""
        val strokes = listOf(12700,25400,38100).joinToString("") { """<a:ln w="$it">$fill<a:prstDash val="solid"/></a:ln>""" }
        val effects = "<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)
        return """<a:theme xmlns:a="$DRAW_NS" name="Prism"><a:themeElements><a:clrScheme name="Prism">$palette</a:clrScheme><a:fontScheme name="Prism"><a:majorFont>$fonts</a:majorFont><a:minorFont>$fonts</a:minorFont></a:fontScheme><a:fmtScheme name="Prism"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst><a:lnStyleLst>$strokes</a:lnStyleLst><a:effectStyleLst>$effects</a:effectStyleLst><a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""
    }
}
