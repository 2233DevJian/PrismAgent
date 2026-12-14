package dev.prism.agent.tools

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal object DocumentContents {
    const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    const val MAX_IMPORT_BYTES = 32 * 1024 * 1024
    const val MAX_TEXT_BYTES = 4 * 1024 * 1024
    private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    private const val STRICT_W = "http://purl.oclc.org/ooxml/wordprocessingml/main"
    private const val XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>"""

    private fun unsafeNameChar(c: Char) =
        c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() || c in "/\\:*?\"<>|"

    fun importName(raw: String?): String {
        val name = raw.orEmpty().trim().trim('.').map { if (unsafeNameChar(it)) '_' else it }.joinToString("")
        if (name.isBlank()) return "附件"
        // Stay well below the provider's UTF-8 filename limit and preserve the extension.
        if (name.toByteArray().size <= 180) return name
        val ext = name.substringAfterLast('.', "").takeIf { it.length in 1..12 }?.let { ".$it" }.orEmpty()
        return name.codePoints().limit(38).toArray().let { String(it, 0, it.size) } + ext
    }

    fun outputName(raw: String, ext: String): String {
        val name = raw.trim()
        if (name.isBlank() || name.startsWith('.') || name.endsWith('.') || name.any(::unsafeNameChar))
            throw ToolProblem("请使用不含路径、控制字符的简短文件名。")
        val hasExtension = name.endsWith(".$ext", ignoreCase = true)
        if (!hasExtension && Regex("[A-Za-z][A-Za-z0-9]{0,9}").matches(name.substringAfterLast('.', "")))
            throw ToolProblem("文件扩展名与 format 不一致，请使用 .$ext。")
        val filename = if (hasExtension) name else "$name.$ext"
        if (filename.toByteArray().size > 170) throw ToolProblem("含扩展名的文件名最多 170 个 UTF-8 字节。")
        return filename
    }

    fun pageEnd(text: String, offset: Int, limit: Int): Int {
        fun splitsPair(index: Int) = index > 0 && index < text.length &&
            text[index - 1].isHighSurrogate() && text[index].isLowSurrogate()
        if (offset !in 0..text.length || splitsPair(offset))
            throw ToolProblem("offset 超出范围或位于字符中间，请使用 nextOffset。")
        val end = offset + minOf(limit, text.length - offset)
        return if (splitsPair(end)) end + 1 else end
    }

    fun boundedBytes(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            if (n > limit - out.size()) throw ToolProblem("文档正文超过读取上限，请拆分文件后重试。")
            out.write(buffer, 0, n)
        }
    }

    /** Check the encoded size before allocating output, including supplementary characters. */
    fun utf8Size(text: String, limit: Int = MAX_TEXT_BYTES): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val point = text.codePointAt(i)
            bytes += when {
                point <= 0x7f -> 1
                point <= 0x7ff -> 2
                point in 0xd800..0xdfff -> throw ToolProblem("正文含不完整的 Unicode 字符。")
                point <= 0xffff -> 3
                else -> 4
            }
            if (bytes > limit) throw ToolProblem("正文的 UTF-8 编码超过 4 MiB，请拆分后重试。")
            i += Character.charCount(point)
        }
        return bytes
    }

    fun textBytes(text: String): ByteArray {
        utf8Size(text)
        return text.toByteArray(Charsets.UTF_8)
    }

    fun text(bytes: ByteArray): String {
        val inBytes = ByteBuffer.wrap(bytes)
        fun prefix(vararg codes: Int) = codes.size <= bytes.size && codes.indices.all { (bytes[it].toInt() and 255) == codes[it] }
        val charset = when {
            prefix(0xff, 0xfe) -> Charsets.UTF_16LE.also { inBytes.position(2) }
            prefix(0xfe, 0xff) -> Charsets.UTF_16BE.also { inBytes.position(2) }
            prefix(0xef, 0xbb, 0xbf) -> Charsets.UTF_8.also { inBytes.position(3) }
            else -> Charsets.UTF_8
        }
        val decoded = try { charset.newDecoder().decode(inBytes).toString() }
            catch (_: CharacterCodingException) { throw ToolProblem("附件不是 UTF-8 或带 BOM 的 UTF-16 文本。") }
        if (decoded.any { it < ' ' && it !in "\r\n\t\u000c" }) throw ToolProblem("附件包含二进制数据，无法作为正文读取。")
        utf8Size(decoded)
        return decoded
    }

    fun makeDocx(content: String): ByteArray {
        utf8Size(content)
        val text = content.replace("\r\n", "\n").replace('\r', '\n')
        if (text.codePoints().anyMatch { it !in 0x20..0xd7ff && it !in 0xe000..0xfffd && it !in 0x10000..0x10ffff &&
                it != 9 && it != 10 }) throw ToolProblem("正文包含 Word 无法保存的控制字符。")
        val document = buildString {
            append(XML).append("""<w:document xmlns:w="$W"><w:body>""")
            for (line in text.splitToSequence('\n')) {
                val level = line.takeWhile { it == '#' }.length.takeIf { it in 1..3 && line.getOrNull(it) == ' ' } ?: 0
                val words = if (level == 0) line else line.substring(level + 1)
                append("<w:p>")
                if (level > 0) append("""<w:pPr><w:keepNext/><w:outlineLvl w:val="${level - 1}"/></w:pPr>""")
                append("<w:r>")
                if (level > 0) append("""<w:rPr><w:b/><w:sz w:val="${36 - level * 3}"/></w:rPr>""")
                words.splitToSequence('\t').forEachIndexed { index, word ->
                    if (index > 0) append("<w:tab/>")
                    append("""<w:t xml:space="preserve">""")
                    for (c in word) {
                        when (c) {
                            '&' -> append("&amp;")
                            '<' -> append("&lt;")
                            '>' -> append("&gt;")
                            else -> append(c)
                        }
                        if (length > MAX_TEXT_BYTES) throw ToolProblem("Word 正文 XML 超过 4 MiB，请拆分后重试。")
                    }
                    append("</w:t>")
                    if (length > MAX_TEXT_BYTES) throw ToolProblem("Word 正文 XML 超过 4 MiB，请拆分后重试。")
                }
                append("</w:r></w:p>")
            }
            append("""<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:bottom="1440" w:left="1440" w:right="1440"/></w:sectPr></w:body></w:document>""")
        }
        utf8Size(document)
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            fun entry(name: String, xml: String) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(xml.toByteArray())
                zip.closeEntry()
            }
            entry("[Content_Types].xml", XML + """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""")
            entry("_rels/.rels", XML + """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""")
            entry("word/document.xml", document)
        }
        return result.toByteArray()
    }

    fun readDocx(file: File): String {
        try {
            val data = ZipFile(file).use { zip ->
                val entry = zip.getEntry("word/document.xml") ?: throw ToolProblem("附件缺少 DOCX 正文。")
                zip.getInputStream(entry).use { boundedBytes(it, MAX_TEXT_BYTES) }
            }
            val xml = text(data)
            if (xml.contains("<!DOCTYPE")) throw ToolProblem("不支持含文档类型声明的 DOCX 正文。")
            val body = StringBuilder()
            var inBody = false
            var seenBody = false
            var inText = false
            val handler = object : DefaultHandler() {
                override fun startElement(uri: String, local: String, qName: String, attrs: Attributes) {
                    if (uri != W && uri != STRICT_W) return
                    if (local == "body") { inBody = true; seenBody = true }
                    if (!inBody) return
                    when (local) {
                        "t" -> inText = true
                        "br", "cr" -> body.append('\n')
                        "tab" -> body.append('\t')
                    }
                }
                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (inText) body.append(ch, start, length)
                }
                override fun endElement(uri: String, local: String, qName: String) {
                    if (!inBody || (uri != W && uri != STRICT_W)) return
                    when (local) {
                        "t" -> inText = false
                        "p" -> body.append('\n')
                        "body" -> inBody = false
                    }
                }
                override fun resolveEntity(publicId: String?, systemId: String?) =
                    throw SAXException("External entity")
            }
            SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
                .parse(InputSource(StringReader(xml)), handler)
            if (!seenBody) throw ToolProblem("文件缺少有效的 Word 正文。")
            return body.toString().removeSuffix("\n")
        } catch (e: ToolProblem) { throw e }
        catch (_: Exception) { throw ToolProblem("无法读取 DOCX 正文，请确认文件完整且未加密。") }
    }
}
