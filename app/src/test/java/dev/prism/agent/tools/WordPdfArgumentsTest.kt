package dev.prism.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class WordPdfArgumentsTest {
    private fun args(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun wordEditsAllowRemovalAndRejectAmbiguousOrInvalidOperations() {
        val remove = WordPdfTools.parseWordEdit(args("""{"find":"旧","replacement":""}"""))
        assertEquals("", remove.replacement)
        assertEquals(1, remove.expected)
        for (invalid in listOf("""{}""", """{"find":"旧"}""", """{"replacement":"新"}""",
            """{"find":"文","replacement":"字","expected":0}""", """{"append":"一","expected":1}""",
            """{"table":[["字"],["表","格"]]}""", """{"append":"\u0001"}""")) {
            assertThrows(ToolProblem::class.java) { WordPdfTools.parseWordEdit(args(invalid)) }
        }
    }

    @Test fun orderedPdfSelectionsSupportRepeatsAndValidateOneBasedPageNumbers() {
        val pages = WordPdfTools.parsePages(args("""{"pages":[{"fileId":"a","page":2},{"fileId":"b","page":1},{"fileId":"a","page":2}]}"""))
        assertEquals(listOf(SelectedPdfPage("a", 2), SelectedPdfPage("b", 1), SelectedPdfPage("a", 2)), pages)
        for (invalid in listOf("""{"pages":[]}""", """{"pages":[{"fileId":"a","page":0}]}""",
            """{"pages":[{"fileId":"a","page":"1"}]}""", """{"pages":[{"fileId":"a"}]}""",
            """{"pages":[{"fileId":"a","page":1,"other":1}]}""")) {
            assertThrows(ToolProblem::class.java) { WordPdfTools.parsePages(args(invalid)) }
        }
    }

    @Test fun previewsPreservePageAspectRatioAndBoundBitmapSize() {
        assertEquals(849 to 1200, PdfPages.dimensions(596, 842, 1200))
        assertEquals(1600 to 1, PdfPages.dimensions(Int.MAX_VALUE, 1, 1600))
        assertThrows(ToolProblem::class.java) { PdfPages.dimensions(10, 0, 900) }
    }
}
