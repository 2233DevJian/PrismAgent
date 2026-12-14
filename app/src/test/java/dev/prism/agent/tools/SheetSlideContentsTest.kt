package dev.prism.agent.tools

import java.util.zip.ZipInputStream
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SheetSlideContentsTest {
    private fun array(json: String) = Json.parseToJsonElement(json).jsonArray
    private fun obj(json: String = "{}") = Json.parseToJsonElement(json).jsonObject
    private val sheets = """[{"name":"费用","rows":[["项目","次数","金额"],["午餐",3,{"formula":"B2*12.5"}],["=原文",true,null]]},{"name":"备注","rows":[[" 午餐 & 茶 "]]}]"""
    private val slides = """[{"title":"第一周","paragraphs":["测试 <文本>","两行\n中文"]},{"title":"第二周","paragraphs":["后续行动"]}]"""
    private fun parts(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
            }
        }
    }

    @Test fun workbookTypesPaginationAndDuplicatesAreDeterministic() {
        val bytes = OfficeSheets.create(array(sheets))
        assertArrayEquals(bytes, OfficeSheets.create(array(sheets)))
        val page = OfficeSheets.read(bytes, obj("""{"startRow":2,"maxRows":1,"startColumn":2,"maxColumns":1}"""))
        assertEquals(3, page["nextRow"]!!.jsonPrimitive.int)
        assertEquals(3, page["nextColumn"]!!.jsonPrimitive.int)
        val row = page["rows"]!!.jsonArray.single().jsonObject
        assertEquals(obj("""{"cell":"B2","value":3}"""), row["cells"]!!.jsonArray.single())
        val rows = OfficeSheets.read(bytes, obj())["rows"]!!.jsonArray
        assertEquals("B2*12.5", rows[1].jsonObject["cells"]!!.jsonArray[2].jsonObject["formula"]!!.jsonPrimitive.content)
        assertEquals(JsonPrimitive("=原文"), rows[2].jsonObject["cells"]!!.jsonArray[0].jsonObject["value"])
        assertEquals(JsonPrimitive(true), rows[2].jsonObject["cells"]!!.jsonArray[1].jsonObject["value"])
        assertThrows(ToolProblem::class.java) { OfficeSheets.create(array("""[{"name":"A","rows":[]},{"name":"a","rows":[]}]""")) }
    }

    @Test fun editInsertsAtRealAddressesAndPreservesUnrelatedParts() {
        val pkg = OfficePackage.read(OfficeSheets.create(array(sheets)))
        pkg.putXml("xl/worksheets/sheet1.xml", """<worksheet xmlns="$SHEET_NS"><dimension ref="A1:C3"/><sheetData><row><c t="inlineStr" s="0"><is><r><t>原</t></r><r><t>文</t></r><rPh><t>ignored</t></rPh></is></c><c r="C1"><v>12.5</v></c></row><row r="3"><c><v>1</v></c></row></sheetData><mergeCells><mergeCell ref="E1:F1"/></mergeCells></worksheet>""")
        val original = pkg.bytes()
        val before = OfficeSheets.read(original, obj())["rows"]!!.jsonArray.first().jsonObject["cells"]!!.jsonArray
        assertEquals(JsonPrimitive("原文"), before[0].jsonObject["value"])
        val edits = array("""[{"sheet":"费用","cell":"B1","value":"插入"},{"sheet":"费用","cell":"AA2","value":12},{"sheet":"费用","cell":"A1","value":null}]""")
        val output = OfficeSheets.edit(original, edits)
        val origParts = parts(original); val editedParts = parts(output)
        for (key in origParts.keys - setOf("xl/worksheets/sheet1.xml","xl/workbook.xml"))
            assertArrayEquals(key,origParts[key],editedParts[key])
        val doc = OfficePackage.read(output).xml("xl/worksheets/sheet1.xml").documentElement
        assertEquals("A1:AA3",doc.child("dimension")!!.getAttribute("ref"))
        val first = doc.child("sheetData")!!.kids("row").first().kids("c").toList()
        assertEquals(listOf("A1","B1","C1"),first.map { it.getAttribute("r") })
        assertEquals("0",first[0].getAttribute("s"))
        assertEquals("插入",first[1].child("is")!!.child("t")!!.textContent)
        assertThrows(ToolProblem::class.java) { OfficeSheets.edit(original,array("""[{"sheet":"费用","cell":"F1","value":1}]""")) }
    }

    @Test fun readingRichSharedStringsFollowsRelationshipToNonDefaultPart() {
        val pkg = OfficePackage.read(OfficeSheets.create(array(sheets)))
        val rels = pkg.xml("xl/_rels/workbook.xml.rels")
        rels.documentElement.kids("Relationship").first { it.getAttribute("Type").endsWith("/sharedStrings") }
            .setAttribute("Target","/xl/strings/custom.xml")
        pkg.storeXml("xl/_rels/workbook.xml.rels", rels)
        val shared = pkg.xml("xl/sharedStrings.xml").documentElement
        val first = shared.kids("si").first()
        first.removeChild(first.child("t"))
        first.addChild("r").addChild("t").textContent = "甲"
        first.addChild("rPh").addChild("t").textContent = "音标"
        first.addChild("r").addChild("t").textContent = "乙"
        pkg.storeXml("xl/strings/custom.xml",shared.ownerDocument)
        val value = OfficeSheets.read(pkg.bytes(),obj())["rows"]!!.jsonArray[0].jsonObject["cells"]!!.jsonArray[0].jsonObject["value"]
        assertEquals(JsonPrimitive("甲乙"),value)
    }

    @Test fun emptySharedStringsAndUncachedFormulasDoNotHideOtherCells() {
        val pkg = OfficePackage.read(OfficeSheets.create(array(sheets)))
        fun readCells(contents: String): JsonArray {
            pkg.putXml("xl/worksheets/sheet1.xml", """<worksheet xmlns="$SHEET_NS"><sheetData><row>$contents</row></sheetData></worksheet>""")
            return OfficeSheets.read(pkg.bytes(), obj())["rows"]!!.jsonArray.single().jsonObject["cells"]!!.jsonArray
        }
        val cells = readCells("""<c t="s"/><c t="s"><f>A1</f><v/></c><c><v>42</v></c>""")
        assertEquals(JsonNull, cells[0].jsonObject["value"])
        assertFalse("cachedValue" in cells[1].jsonObject)
        assertEquals(JsonPrimitive(42), cells[2].jsonObject["value"])
        assertThrows(ToolProblem::class.java) { readCells("""<c t="s"><v>999</v></c>""") }
        val normalized = OfficeSheets.create(array("""[{"name":"A","rows":[[{"formula":"  =1+1  "}]]}]"""))
        val formula = OfficeSheets.read(normalized, obj())["rows"]!!.jsonArray.single().jsonObject["cells"]!!.jsonArray.single()
        assertEquals(JsonPrimitive("1+1"), formula.jsonObject["formula"])
    }

    @Test fun realSlideOrderAndRichShapesArePreservedAcrossTargetedEdit() {
        val bytes = OfficeSlides.create(array(slides))
        assertArrayEquals(bytes,OfficeSlides.create(array(slides)))
        val pkg = OfficePackage.read(bytes)
        val presentation = pkg.xml("ppt/presentation.xml")
        val list = presentation.documentElement.child("sldIdLst")!!
        list.insertBefore(list.lastChild,list.firstChild)
        pkg.storeXml("ppt/presentation.xml",presentation)
        val original = pkg.bytes()
        val page = OfficeSlides.read(original,obj("""{"maxSlides":1}"""))
        assertEquals(2,page["nextSlide"]!!.jsonPrimitive.int)
        val shapes = page["slides"]!!.jsonArray.single().jsonObject["shapes"]!!.jsonArray
        assertEquals("第二周", shapes[0].jsonObject["paragraphs"]!!.jsonArray.single().jsonPrimitive.content)
        val changed = OfficeSlides.edit(original,array("""[{"slide":1,"shapeId":3,"paragraphs":["修订 & 复核","另一行\n换行"]}]"""))
        val rows = OfficeSlides.read(changed,obj())["slides"]!!.jsonArray
        assertEquals(array("""["修订 & 复核","另一行\n换行"]"""), rows[0].jsonObject["shapes"]!!.jsonArray[1].jsonObject["paragraphs"])
        assertEquals(array("""["测试 <文本>","两行\n中文"]"""),rows[1].jsonObject["shapes"]!!.jsonArray[1].jsonObject["paragraphs"])
        val a = parts(original); val b = parts(changed)
        for (key in a.keys - "ppt/slides/slide2.xml") assertArrayEquals(key,a[key],b[key])
        assertThrows(ToolProblem::class.java) { OfficeSlides.edit(original,array("""[{"slide":2,"shapeId":400,"paragraphs":[]}]""")) }
    }

    @Test fun rejectsExternalSlideAndDocumentTypeBeforeReadingParts() {
        val pkg = OfficePackage.read(OfficeSlides.create(array(slides)))
        val rels = pkg.xml("ppt/_rels/presentation.xml.rels")
        rels.documentElement.kids("Relationship").first { it.getAttribute("Type").endsWith("/slide") }.apply {
            setAttribute("TargetMode","External"); setAttribute("Target","https://example.invalid/slide.xml")
        }
        pkg.storeXml("ppt/_rels/presentation.xml.rels",rels)
        assertThrows(ToolProblem::class.java) { OfficeSlides.read(pkg.bytes(),obj()) }
        pkg.putXml("ppt/presentation.xml","<!DOCTYPE a><a/>")
        assertThrows(ToolProblem::class.java) { OfficeSlides.read(pkg.bytes(),obj()) }
    }
}
