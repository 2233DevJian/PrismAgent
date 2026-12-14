package dev.prism.agent.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class WordPackageTest {
    private val w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private fun entries(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) { val item = zip.nextEntry ?: break; put(item.name, zip.readBytes()) }
        }
    }

    private fun fixture(body: String): ByteArray {
        val parts = entries(DocumentContents.makeDocx("base")).toMutableMap()
        parts["word/document.xml"] = """<w:document xmlns:w="$w"><w:body>$body<w:sectPr/></w:body></w:document>""".toByteArray()
        parts["word/header1.xml"] = "<test/>".toByteArray()
        parts["word/media/image1.png"] = byteArrayOf(1, 2, 3, 42)
        return packed(parts)
    }

    private fun packed(parts: Map<String, ByteArray>): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip -> parts.forEach { (name, data) -> zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() } }
        return result.toByteArray()
    }

    @Test fun editsAcrossRunsAndPreservesOtherPartsAndTextStyle() {
        val original = fixture("""<w:p><w:r><w:rPr><w:b/></w:rPr><w:t>起甲</w:t></w:r><w:r><w:rPr><w:i/></w:rPr><w:t>乙尾</w:t></w:r></w:p>""")
        val edit = WordEdit("甲乙", " 中 ", 1, "补充", listOf(listOf("列一", "列二")))
        val result = WordPackage.edit(original, edit)
        assertArrayEquals(result, WordPackage.edit(original, edit))
        val parts = entries(result)
        for ((name, data) in entries(original)) if (name != "word/document.xml") assertArrayEquals(data, parts[name])
        val xml = parts.getValue("word/document.xml").decodeToString()
        assertTrue(xml.contains("<w:b")); assertTrue(xml.contains("<w:i")); assertTrue(xml.indexOf("列二") < xml.indexOf("<w:sectPr"))
        val temp = File.createTempFile("word-edit-", ".docx")
        try { temp.writeBytes(result); assertEquals("起 中 尾\n补充\n列一\n列二", DocumentContents.readDocx(temp)) } finally { temp.delete() }
        val page = WordPackage.inspect(result, 2, 2)
        assertEquals(4, page.paragraphCount); assertEquals(1, page.tableCount); assertEquals(4, page.nextParagraph)
        assertEquals(listOf("补充", "列一"), page.paragraphs.map { it.text })
    }

    @Test fun replacementsRequireExactCountAndNeverCrossTabsOrParagraphs() {
        val source = fixture("""<w:p><w:r><w:t>甲甲</w:t><w:tab/><w:t>乙</w:t></w:r></w:p><w:p><w:r><w:t>尾</w:t></w:r></w:p>""")
        for (find in listOf("甲", "甲乙", "乙尾")) assertThrows(ToolProblem::class.java) {
            WordPackage.edit(source, WordEdit(find, "", 1, null, emptyList()))
        }
        val edited = WordPackage.edit(source, WordEdit("甲", "", 2, null, emptyList()))
        assertEquals("\t乙", WordPackage.inspect(edited, 1, 2).paragraphs.first().text)
    }

    @Test fun fieldResultsAndEmbeddedObjectsAreExcludedFromReplacement() {
        val source = fixture("""<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:t>甲</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>""")
        assertThrows(ToolProblem::class.java) { WordPackage.edit(source, WordEdit("甲", "乙", 1, null, emptyList())) }
    }

    @Test fun replacementsSpanInvisibleWordMarkersAndPreserveThem() {
        val source = fixture("""<w:p><w:r><w:t>规</w:t></w:r><w:proofErr w:type="spellStart"/>
            <w:bookmarkStart w:id="1" w:name="b"/><w:r><w:lastRenderedPageBreak/><w:t>则</w:t></w:r>
            <w:bookmarkEnd w:id="1"/><w:proofErr w:type="spellEnd"/></w:p>""")
        val changed = WordPackage.edit(source, WordEdit("规则", "说明", 1, null, emptyList()))
        assertEquals("说明", WordPackage.inspect(changed, 1, 1).paragraphs.single().text)
        val xml = entries(changed).getValue("word/document.xml").decodeToString()
        for (marker in listOf("proofErr", "bookmarkStart", "bookmarkEnd", "lastRenderedPageBreak"))
            assertTrue(xml.contains("<w:$marker"))
    }

    @Test fun equalLengthReplacementKeepsRunBoundariesAndDoesNotSplitEmoji() {
        val source = fixture("""<w:p><w:r><w:t>甲</w:t></w:r><w:r><w:rPr><w:b/></w:rPr><w:t>乙</w:t></w:r></w:p>""")
        fun xml(replacement: String) = entries(WordPackage.edit(source, WordEdit("甲乙", replacement, 1, null, emptyList())))
            .getValue("word/document.xml").decodeToString()
        assertTrue(xml("丙丁").contains(">丙</w:t>")); assertTrue(xml("丙丁").contains(">丁</w:t>"))
        val emojiDoc = WordPackage.edit(source, WordEdit("甲乙", "😄", 1, null, emptyList()))
        assertEquals("😄", WordPackage.inspect(emojiDoc, 1, 1).paragraphs.single().text)
    }

    @Test fun rejectsSignedEditsMalformedPackagesAndXmlEntityDeclarations() {
        val parts = entries(DocumentContents.makeDocx("可编辑"))
        val append = WordEdit(null, null, 1, "补充", emptyList())
        val signed = packed(parts + ("_xmlsignatures/sig1.xml" to "<signed/>".toByteArray()))
        assertThrows(ToolProblem::class.java) { WordPackage.edit(signed, append) }
        val withoutTypes = packed(parts - "[Content_Types].xml")
        assertThrows(ToolProblem::class.java) { WordPackage.inspect(withoutTypes, 1, 1) }
        val withDtd = packed(parts + ("word/document.xml" to
            """<!DOCTYPE w:document [<!ENTITY a "content">]><w:document xmlns:w="$w"><w:body/></w:document>""".toByteArray()))
        assertThrows(ToolProblem::class.java) { WordPackage.edit(withDtd, append) }
    }
}
