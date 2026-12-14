package dev.prism.agent.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class DocumentContentsTest {
    @Test fun wordOutputIsDeterministicAndPreservesChineseAndParagraphs() {
        val input = "# 实验报告\n核对 A&B < 4。\n\n有两个段落。"
        val bytes = DocumentContents.makeDocx(input)
        assertArrayEquals(bytes, DocumentContents.makeDocx(input))
        withDocument(bytes) { assertEquals("实验报告\n核对 A&B < 4。\n\n有两个段落。", DocumentContents.readDocx(it)) }
    }

    @Test fun readsExistingWordRunsLineBreaksAndTabs() {
        val xml = """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>第</w:t><w:tab/><w:t>一课</w:t><w:br/><w:t>作业</w:t></w:r></w:p></w:body></w:document>"""
        withDocument(zipXml(xml)) { assertEquals("第\t一课\n作业", DocumentContents.readDocx(it)) }
    }

    @Test fun rejectsDtdAndNonWordPackages() {
        withDocument(zipXml("<!DOCTYPE foo [<!ENTITY x 'expanded'>]><foo/>")) {
            assertThrows(ToolProblem::class.java) { DocumentContents.readDocx(it) }
        }
        withDocument(zipXml("<foo/>")) {
            assertThrows(ToolProblem::class.java) { DocumentContents.readDocx(it) }
        }
    }

    @Test fun decodesUtf8AndUtf16AndRejectsBinaryData() {
        assertEquals("课程", DocumentContents.text("课程".toByteArray()))
        assertEquals("课", DocumentContents.text(byteArrayOf(-1, -2) + "课".toByteArray(Charsets.UTF_16LE)))
        assertThrows(ToolProblem::class.java) { DocumentContents.text(byteArrayOf(0, 1, 3, 4)) }
        assertThrows(ToolProblem::class.java) { DocumentContents.text(byteArrayOf(-1, -1, -1)) }
    }

    @Test fun generatedNamesCannotEscapeDownloadsOrMasqueradeAsOtherFormats() {
        assertEquals("设计报告.docx", DocumentContents.outputName("设计报告", "docx"))
        assertEquals("第 1.2 课.docx", DocumentContents.outputName("第 1.2 课", "docx"))
        assertEquals("课程.MD", DocumentContents.outputName("课程.MD", "md"))
        for (invalid in listOf("../报告", "D:\\secret", ".hidden", "报告.pdf", "ab\u202Etxt")) {
            assertThrows(ToolProblem::class.java) { DocumentContents.outputName(invalid, "docx") }
        }
    }

    private fun withDocument(bytes: ByteArray, block: (File) -> Unit) {
        val file = File.createTempFile("prism-doc-", ".docx")
        try { file.writeBytes(bytes); block(file) } finally { file.delete() }
    }

    @Test fun generatedFilenameBudgetIncludesSuffixOnEveryCall() {
        val exact = "课".repeat(55) + "a"
        val filename = DocumentContents.outputName(exact, "pdf")
        assertEquals(170, filename.toByteArray().size)
        assertEquals(filename, DocumentContents.outputName(filename, "pdf"))
        assertThrows(ToolProblem::class.java) { DocumentContents.outputName(exact + "b", "pdf") }
    }

    @Test fun textPageOffsetsOnlyRejectTheMiddleOfAnActualPair() {
        val text = "\uDC00🙂A\uDC00"
        assertEquals(1, DocumentContents.pageEnd(text, 0, 1))
        assertEquals(3, DocumentContents.pageEnd(text, 1, 1))
        assertThrows(ToolProblem::class.java) { DocumentContents.pageEnd(text, 2, 1) }
        assertEquals(4, DocumentContents.pageEnd(text, 3, 1))
        assertEquals(5, DocumentContents.pageEnd(text, 4, 1))
    }

    private fun zipXml(xml: String): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use {
            it.putNextEntry(ZipEntry("word/document.xml"))
            it.write(xml.toByteArray())
            it.closeEntry()
        }
        return output.toByteArray()
    }
}
