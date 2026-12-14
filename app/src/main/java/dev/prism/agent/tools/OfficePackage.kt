package dev.prism.agent.tools

import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.net.URI
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlinx.serialization.json.*
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

internal const val OFFICE_REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
internal const val PKG_REL = "http://schemas.openxmlformats.org/package/2006/relationships"
internal const val CONTENT_TYPES = "http://schemas.openxmlformats.org/package/2006/content-types"
internal const val SHEET_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
internal const val SLIDE_NS = "http://schemas.openxmlformats.org/presentationml/2006/main"
internal const val DRAW_NS = "http://schemas.openxmlformats.org/drawingml/2006/main"
internal const val OFFICE_XML = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>"""

internal fun officeError(message: String): Nothing = throw ToolProblem(message)

internal fun xmlText(value: String): String {
    if (value.codePoints().anyMatch { it !in 32..0xd7ff && it !in 0xe000..0xfffd && it !in 0x10000..0x10ffff && it != 9 && it != 10 && it != 13 })
        officeError("文字包含 Office 无法保存的控制字符。")
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;").replace("\r", "&#13;")
}

internal fun Element.elements(): Sequence<Element> = sequence {
    var child = firstChild
    while (child != null) {
        if (child is Element) yield(child)
        child = child.nextSibling
    }
}

internal fun Element.kids(local: String, ns: String = namespaceURI) =
    elements().filter { it.localName == local && it.namespaceURI == ns }

internal fun Element.child(local: String) = kids(local).firstOrNull()
internal fun Element.addChild(local: String, ns: String = namespaceURI, prefix: String? = this.prefix): Element =
    ownerDocument.createElementNS(ns, if (prefix.isNullOrEmpty()) local else "$prefix:$local").also(::appendChild)

internal fun JsonObject.array(key: String): JsonArray =
    this[key] as? JsonArray ?: officeError("参数 $key 需要数组。")
internal fun JsonElement.officeObject(): JsonObject = this as? JsonObject ?: officeError("列表项需要对象。")
internal fun JsonObject.boundedInt(key: String, default: Int, max: Int): Int {
    val number = if (key in this) integer(key) else default.toLong()
    if (number !in 1L..max.toLong()) officeError("$key 应在 1 到 $max 之间。")
    return number.toInt()
}

internal data class OfficeRel(val id: String, val type: String, val target: String, val external: Boolean)

/** Bounded in-memory OPC parts. Relationship lookup never dereferences a URL or filesystem path. */
internal class OfficePackage(private val parts: MutableMap<String, ByteArray> = linkedMapOf()) {
    fun putXml(path: String, body: String) { parts[path] = (OFFICE_XML + body).toByteArray() }
    fun remove(path: String) { parts.remove(path) }
    fun has(path: String) = path in parts
    fun xml(path: String): Document {
        val bytes = parts[path] ?: officeError("Office 文件缺少部件 $path。")
        if (bytes.size > 3 * 1024 * 1024) officeError("Office XML 部件超过 3 MiB，请拆分后读取。")
        val source = when {
            bytes.size >= 2 && bytes[0] == '<'.code.toByte() && bytes[1] == 0.toByte() -> String(bytes, Charsets.UTF_16LE)
            bytes.size >= 2 && bytes[0] == 0.toByte() && bytes[1] == '<'.code.toByte() -> String(bytes, Charsets.UTF_16BE)
            else -> DocumentContents.text(bytes)
        }
        if ("<!DOCTYPE" in source) officeError("不支持包含文档类型声明的 Office 部件。")
        try {
            // Bound DOM size/depth even for a small compressed XML part with many empty nodes.
            var nodes = 0
            var depth = 0
            val guard = object : DefaultHandler() {
                override fun startElement(uri: String?, local: String?, qName: String?, attrs: Attributes?) {
                    nodes += 1 + (attrs?.length ?: 0)
                    if (++depth > 100 || nodes > 250_000) throw SAXException("XML limits")
                }
                override fun endElement(uri: String?, local: String?, qName: String?) { depth-- }
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException("XML entity")
            }
            SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(source)), guard)
            val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            parser.setEntityResolver { _, _ -> throw SAXException("XML entity") }
            return parser.parse(InputSource(StringReader(source)))
        } catch (_: Exception) {
            officeError("Office 部件 $path 的 XML 无效或过于复杂。")
        }
    }

    fun storeXml(path: String, document: Document) {
        val out = ByteArrayOutputStream()
        TransformerFactory.newInstance().newTransformer().transform(DOMSource(document), StreamResult(out))
        if (out.size() > 3 * 1024 * 1024) officeError("修改后的 XML 部件超过 3 MiB。")
        parts[path] = out.toByteArray()
    }

    fun relations(part: String): List<OfficeRel> {
        val path = relPath(part)
        if (!has(path)) return emptyList()
        return xml(path).documentElement.kids("Relationship", PKG_REL).map {
            OfficeRel(it.getAttribute("Id"), it.getAttribute("Type"), it.getAttribute("Target"),
                it.getAttribute("TargetMode").equals("External", true))
        }.toList()
    }

    fun target(part: String, rel: OfficeRel): String {
        if (rel.external) officeError("不能读取或修改外部链接部件。")
        val uri = try { URI(rel.target) } catch (_: Exception) { officeError("Office 部件链接无效。") }
        if (uri.isAbsolute || uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null)
            officeError("Office 部件需要包内相对链接。")
        val parent = part.substringBeforeLast('/', "")
        fun internalPath(path: String): String {
            val segments = mutableListOf<String>()
            val combined = if (path.startsWith('/') || parent.isEmpty()) path else "$parent/$path"
            for (piece in combined.split('/')) when (piece) {
                "", "." -> Unit
                ".." -> if (segments.isEmpty()) officeError("Office 部件链接越界。") else segments.removeAt(segments.lastIndex)
                else -> segments.add(piece)
            }
            return segments.joinToString("/")
        }
        val raw = uri.rawPath ?: officeError("Office 部件链接没有路径。")
        // Some producers store escaped OPC names verbatim, others store the decoded ZIP member.
        return internalPath(raw).takeIf { it in parts } ?: internalPath(uri.path).takeIf { it in parts }
            ?: officeError("Office 部件链接的目标缺失。")
    }

    fun mainPart(mainType: String): String {
        val rel = relations("").singleOrNull { it.type.endsWith("/officeDocument") } ?: officeError("缺少 Office 主文档。")
        val path = target("", rel)
        val allowed = xml("[Content_Types].xml").documentElement.kids("Override", CONTENT_TYPES)
            .any { it.getAttribute("PartName") == "/$path" && it.getAttribute("ContentType") == mainType }
        if (!allowed) officeError("文档类型不匹配，请提供标准 XLSX 或 PPTX 文件。")
        return path
    }

    fun bytes(): ByteArray {
        val result = ByteArrayOutputStream()
        ZipOutputStream(result).use { zip ->
            for ((name, data) in parts.toSortedMap()) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(data)
                zip.closeEntry()
            }
        }
        return result.toByteArray()
    }

    companion object {
        fun relPath(part: String): String {
            val dir = part.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            return "${dir}_rels/${part.substringAfterLast('/')}.rels"
        }

        fun read(bytes: ByteArray): OfficePackage {
            val parts = linkedMapOf<String, ByteArray>()
            var budget = 32 * 1024 * 1024
            var count = 0
            try {
                ZipInputStream(bytes.inputStream()).use { input ->
                    while (true) {
                        val entry = input.nextEntry ?: break
                        if (++count > 4000) officeError("Office 文件的部件过多。")
                        if (entry.isDirectory) {
                            if (input.read() != -1) officeError("Office 文件包含无效的目录部件。")
                            continue
                        }
                        val name = entry.name
                        if (name in parts || '\\' in name || name.split('/').any { it.isEmpty() || it == ".." || it == "." })
                            officeError("Office 文件包含重复或无效的部件名。")
                        val data = DocumentContents.boundedBytes(input, budget)
                        budget -= data.size
                        parts[name] = data
                    }
                }
            } catch (e: ToolProblem) { throw e }
            catch (_: Exception) { officeError("无法打开 Office 文件，请确认文件完整且未加密。") }
            return OfficePackage(parts)
        }
    }
}

internal fun OfficePackage.putRelations(part: String, links: List<Triple<String, String, String>>) {
    putXml(OfficePackage.relPath(part), buildString {
        append("""<Relationships xmlns="$PKG_REL">""")
        for ((id, kind, target) in links)
            append("""<Relationship Id="$id" Type="$OFFICE_REL/$kind" Target="${xmlText(target)}"/>""")
        append("</Relationships>")
    })
}

internal fun OfficePackage.putTypes(overrides: Map<String, String>) {
    putXml("[Content_Types].xml", buildString {
        append("""<Types xmlns="$CONTENT_TYPES"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>""")
        for ((path, type) in overrides) append("""<Override PartName="/$path" ContentType="$type"/>""")
        append("</Types>")
    })
}

internal fun Element.relId(): String = getAttributeNS(OFFICE_REL, "id").ifEmpty {
    getAttributeNS("http://purl.oclc.org/ooxml/officeDocument/relationships", "id")
}
