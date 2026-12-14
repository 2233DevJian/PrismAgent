package dev.prism.agent.tools

import android.database.Cursor
import android.provider.DocumentsContract.Document
import dev.prism.agent.DEFAULT_AGENT
import dev.prism.agent.FolderScopes
import dev.prism.agent.GLOBAL_FOLDERS
import java.io.FileNotFoundException
import java.lang.reflect.Proxy
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageBoundaryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun agentsInheritGlobalFoldersButNeverAnotherProfilesPrivateOrRevokedGrants() {
        val persisted = setOf("global", "one", "two", "unassigned")
        val scopes = FolderScopes(persisted, mapOf(
            GLOBAL_FOLDERS to setOf("global"), DEFAULT_AGENT to setOf("one", "revoked"),
            "agent-2" to setOf("two"), "agent-3" to emptySet()
        ))
        assertEquals(setOf("global", "one"), scopes.accessibleTo(DEFAULT_AGENT))
        assertEquals(setOf("global", "two"), scopes.accessibleTo("agent-2"))
        assertEquals(setOf("global"), scopes.accessibleTo("agent-3"))
        assertTrue(scopes.accessibleTo("unknown").isEmpty())
        assertTrue(scopes.accessibleTo(GLOBAL_FOLDERS).isEmpty())
        assertTrue(scopes.owners("unassigned").isEmpty())
        assertTrue(scopes.owners("revoked").isEmpty())
    }

    @Test fun legacyFolderMigrationDistinguishesImplicitPrismAccessFromExplicitRemoval() {
        val persisted = setOf("old", "other")
        val assigned = mapOf("agent-2" to setOf("other"))
        val legacy = FolderScopes(persisted, assigned)
        assertEquals(setOf("old"), legacy.legacyPrism)
        assertEquals(setOf(DEFAULT_AGENT), legacy.owners("old"))
        assertEquals(setOf("agent-2"), legacy.owners("other"))
        val empty = FolderScopes(persisted, assigned + (DEFAULT_AGENT to emptySet<String>()))
        assertNull(empty.legacyPrism)
        assertTrue(empty.accessibleTo(DEFAULT_AGENT).isEmpty())
        assertTrue(empty.owners("old").isEmpty())
    }

    @Test fun extremeImageAspectRatiosStillHaveTwoPositiveDimensions() {
        assertEquals(1 to 1024, imageTargetSize(1, 4097, 1024))
        assertEquals(1024 to 1, imageTargetSize(4097, 1, 1024))
        assertEquals(40 to 20, imageTargetSize(40, 20, 128))
    }

    @Test fun exportVerificationReadsAtMostOneBytePastExpectedLength() {
        val data = byteArrayOf(1, 2)
        assertTrue(matchesExport(data.inputStream(), data))
        assertFalse(matchesExport(byteArrayOf(1).inputStream(), data))
        assertFalse(matchesExport(byteArrayOf(1, 3).inputStream(), data))
        byteArrayOf(1, 2, 3, 4).inputStream().use {
            assertFalse(matchesExport(it, data))
            assertEquals(4, it.read())
        }
    }

    @Test fun calculationResultsCanBeUsedInTheNextRequest() {
        for (n in listOf("100", "1000", "0.0000001", "-1000", "0")) {
            val result = decimalCalculation("sum", listOf(n, "0"))
            assertEquals(n, result)
            assertEquals(n, decimalCalculation("product", listOf(result, "1")))
        }
        assertEquals("0", decimalCalculation("subtract", listOf("0.001", "0.001")))
    }

    @Test fun calculationRejectsUnrepresentableResultsBeforeExpandingTheExponent() {
        val large = "9".repeat(100)
        val small = "0." + "0".repeat(99) + "1"
        assertEquals(large, decimalCalculation("sum", listOf(large)))
        assertEquals(small, decimalCalculation("min", listOf(small)))
        assertThrows(ToolProblem::class.java) { decimalCalculation("sum", listOf(large, "1")) }
        assertThrows(ToolProblem::class.java) { decimalCalculation("divide", listOf(small, "10")) }
        assertThrows(ToolProblem::class.java) { decimalCalculation("product", List(1000) { large }) }
    }

    @Test fun chineseAndEmojiUseEncodedBytesForBothWritingAndReading() {
        val limit = DocumentContents.MAX_TEXT_BYTES
        val text = "中".repeat((limit - 4) / 3) + "😀"
        val encoded = DocumentContents.textBytes(text)
        assertEquals(limit, encoded.size)
        assertEquals(text, DocumentContents.text(encoded))
        assertThrows(ToolProblem::class.java) { DocumentContents.textBytes(text + "a") }
        // UTF-16 input fits the raw file limit, but its decoded text would exceed the UTF-8 budget.
        val utf16 = byteArrayOf(-1, -2) + (text + "a").toByteArray(Charsets.UTF_16LE)
        assertTrue(utf16.size < limit)
        assertThrows(ToolProblem::class.java) { DocumentContents.text(utf16) }
    }

    @Test fun generatedWordXmlMustFitItsOwnReadLimitAfterMarkupAndEscaping() {
        val text = "😀".repeat(DocumentContents.MAX_TEXT_BYTES / 4 - 512) + "中"
        val doc = temp.newFile("ok.docx").apply { writeBytes(DocumentContents.makeDocx(text)) }
        assertEquals(text, DocumentContents.readDocx(doc))
        assertThrows(ToolProblem::class.java) { DocumentContents.makeDocx("😀".repeat(DocumentContents.MAX_TEXT_BYTES / 4)) }
        assertThrows(ToolProblem::class.java) { DocumentContents.makeDocx("&".repeat(DocumentContents.MAX_TEXT_BYTES / 5)) }
    }

    private val id = "a".repeat(64)
    private val index = buildJsonObject {
        put("fileId", id); put("name", "报告.md"); put("kind", "artifact"); put("path", "Download/Prism/报告.md")
        put("uri", "content://media/external_primary/downloads/1"); put("mime", "text/markdown")
        put("bytes", 3); put("sha256", "b".repeat(64))
    }

    @Test fun optionalScreenshotDimensionsCanBeMissingOrMalformed() {
        assertNull(decodeIndexedFile(id, index.toString()).screenshotSize)
        assertNull(decodeIndexedFile(id, JsonObject(index + mapOf("height" to JsonArray(emptyList()),
            "width" to JsonPrimitive(100))).toString()).screenshotSize)
    }

    @Test fun aLegacyPathCanOnlyBeRecoveredFromAVerifiedProviderRecord() {
        val legacy = JsonObject(index - "path").toString()
        val hydrated = decodeIndexedFile(id, legacy) { uri, name ->
            assertEquals("content://media/external_primary/downloads/1", uri)
            "Download/Prism/$name"
        }
        assertEquals("Download/Prism/报告.md", hydrated.path)
        assertThrows(ToolProblem::class.java) { decodeIndexedFile(id, legacy) { _, _ -> throw ToolProblem("缺少目录") } }
    }

    @Test fun requiredFileMetadataCannotBeInvented() {
        for (key in index.keys) {
            val error = assertThrows(ToolProblem::class.java) { decodeIndexedFile(id, JsonObject(index - key).toString()) }
            assertTrue(error.message.orEmpty().contains(key))
        }
        for (bad in listOf("[]", "{", JsonObject(index + ("sha256" to JsonPrimitive("no"))).toString(),
                JsonObject(index + ("kind" to JsonPrimitive("other"))).toString())) {
            assertThrows(ToolProblem::class.java) { decodeIndexedFile(id, bad) }
        }
        assertThrows(ToolProblem::class.java) { decodeIndexedFile("c".repeat(64), index.toString()) }
    }

    // A provider can reorder, omit, or explicitly null projected columns.
    private fun cursor(vararg col: Pair<String, Any?>): Cursor {
        val names = col.map { it.first }
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            if (method.name == "getColumnIndex") return@newProxyInstance names.indexOf(args!![0] as String)
            val value = col[args!![0] as Int].second
            when (method.name) {
                "getType" -> when (value) { null -> Cursor.FIELD_TYPE_NULL; is Number -> Cursor.FIELD_TYPE_INTEGER; else -> Cursor.FIELD_TYPE_STRING }
                "getLong" -> (value as Number).toLong()
                "getString" -> value as String
                else -> error(method.name)
            }
        } as Cursor
    }

    @Test fun directoryEntriesRequireIdentityAndTypeWhileOptionalColumnsCanBeAbsent() {
        val identity = arrayOf(Document.COLUMN_MIME_TYPE to Document.MIME_TYPE_DIR, Document.COLUMN_DOCUMENT_ID to "folder",
            Document.COLUMN_DISPLAY_NAME to "导出")
        val entry = FolderTools.readEntry(cursor(*identity, Document.COLUMN_SIZE to null, Document.COLUMN_LAST_MODIFIED to "invalid"))
        assertNull(entry.size); assertNull(entry.modified); assertNull(entry.flags)
        val problem = assertThrows(ToolProblem::class.java) { entry.exportFileId() }
        assertTrue(problem.message.orEmpty().contains("换名"))
        for ((missing, _) in identity) {
            assertThrows(ToolProblem::class.java) {
                FolderTools.readEntry(cursor(*identity.filterNot { it.first == missing }.toTypedArray()))
            }
        }
    }

    @Test fun receiptsClearOnlyForConclusiveAbsence() {
        var removals = 0
        val remove = { removals++; true }
        val data = byteArrayOf(4, 2)
        assertArrayEquals(data, recoverPdfReceipt({ data }, remove))
        for (problem in listOf(SecurityException("权限已撤销"), FileNotFoundException("提供方暂不可读"), ToolProblem("哈希不同"))) {
            assertSame(problem, assertThrows(Exception::class.java) { recoverPdfReceipt({ throw problem }, remove) })
        }
        assertEquals(0, removals)
        assertNull(recoverPdfReceipt({ null }, remove))
        assertEquals(1, removals)
        assertThrows(ToolProblem::class.java) { recoverPdfReceipt({ null }, { false }) }
    }

    @Test fun anEmptyMediaQueryAlsoNeedsAnAbsentFileBeforeTheReceiptIsRemoved() {
        confirmMissingPdf { throw FileNotFoundException("已删除") }
        assertThrows(ToolProblem::class.java) { confirmMissingPdf { null } }
        assertThrows(ToolProblem::class.java) { confirmMissingPdf { byteArrayOf(1).inputStream() } }
        assertThrows(SecurityException::class.java) { confirmMissingPdf { throw SecurityException("权限已撤销") } }
        val denied = FileNotFoundException("无法打开").apply { initCause(SecurityException("权限已撤销")) }
        assertSame(denied, assertThrows(FileNotFoundException::class.java) { confirmMissingPdf { throw denied } })
    }
}
