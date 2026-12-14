package dev.prism.agent.tools

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import kotlin.math.roundToInt

internal data class SelectedPdfPage(val fileId: String, val page: Int)

internal object PdfPages {
    fun <T> open(file: File, use: (PdfRenderer) -> T): T {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        val pdf = try { PdfRenderer(fd) } catch (e: Exception) {
            fd.close()
            throw ToolProblem("无法打开 PDF，请确认文件完整且无打开密码。")
        }
        return pdf.use(use)
    }

    fun <T> page(pdf: PdfRenderer, number: Int, use: (PdfRenderer.Page) -> T): T {
        if (number !in 1..pdf.pageCount) throw ToolProblem("页码超出范围，PDF 共 ${pdf.pageCount} 页。")
        return pdf.openPage(number - 1).use(use)
    }

    fun dimensions(width: Int, height: Int, longest: Int): Pair<Int, Int> {
        if (width < 1 || height < 1) throw ToolProblem("PDF 页面的尺寸无效。")
        val factor = longest.toDouble() / maxOf(width, height)
        return maxOf(1, (width * factor).roundToInt()) to maxOf(1, (height * factor).roundToInt())
    }

    fun <T> render(page: PdfRenderer.Page, longest: Int, use: (Bitmap) -> T): T {
        val (w, h) = dimensions(page.width, page.height, longest)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return use(bitmap)
        } finally { bitmap.recycle() }
    }

    private fun bytes(pdf: PdfDocument): ByteArray {
        val out = BudgetOutput(DocumentContents.MAX_IMPORT_BYTES)
        pdf.writeTo(out)
        return out.toByteArray()
    }

    private inline fun document(use: (PdfDocument) -> ByteArray): ByteArray {
        val pdf = PdfDocument()
        return try { use(pdf) } finally { pdf.close() }
    }

    fun create(content: String): ByteArray = document { pdf ->
        val left = 48
        val top = 46
        val width = 595
        val height = 842
        val bottom = height - 48
        var number = 0
        var current: PdfDocument.Page? = null
        var y = top
        val footer = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9f; color = Color.DKGRAY; textAlign = Paint.Align.CENTER }
        fun finish() {
            val active = current ?: return
            active.canvas.drawText(number.toString(), width / 2f, height - 23f, footer)
            pdf.finishPage(active)
            current = null
        }
        fun next() {
            finish()
            if (++number > 100) throw ToolProblem("生成的 PDF 超过 100 页，请拆分正文。")
            current = pdf.startPage(PdfDocument.PageInfo.Builder(width, height, number).create())
            y = top
        }
        try {
            next()
            for (part in content.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
                val level = part.takeWhile { it == '#' }.length.takeIf { it in 1..3 && part.getOrNull(it) == ' ' } ?: 0
                val text = if (level == 0) part else part.substring(level + 1)
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    color = Color.BLACK
                    textSize = when (level) { 1 -> 23f; 2 -> 18f; 3 -> 15f; else -> 12f }
                    typeface = if (level == 0) Typeface.DEFAULT else Typeface.DEFAULT_BOLD
                }
                val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width - left * 2)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(true).setUseLineSpacingFromFallbacks(true)
                    .setLineSpacing(3f, 1f).build()
                if (level > 0 && y > top && bottom - y < minOf(layout.height, 100) + 24) next()
                var line = 0
                while (line < layout.lineCount) {
                    val lineTop = layout.getLineTop(line)
                    var end = line
                    while (end < layout.lineCount && layout.getLineTop(end + 1) - lineTop <= bottom - y) end++
                    if (end == line) {
                        if (y == top) throw ToolProblem("单行超出页面高度。")
                        next()
                        continue
                    }
                    val used = layout.getLineTop(end) - lineTop
                    val canvas = checkNotNull(current).canvas
                    val state = canvas.save()
                    try {
                        canvas.clipRect(left, y, width - left, y + used)
                        canvas.translate(left.toFloat(), (y - lineTop).toFloat())
                        layout.draw(canvas)
                    } finally { canvas.restoreToCount(state) }
                    y += used
                    line = end
                    if (line < layout.lineCount) next()
                }
                y += if (level > 0) 7 else 4
            }
        } finally { finish() }
        bytes(pdf)
    }

    // Each source page is rendered at a bounded resolution before embedding it in a new PDF page.
    fun assemble(pages: List<SelectedPdfPage>, sources: Map<String, File>): ByteArray = document { output ->
        var totalPixels = 0L
        for ((index, selected) in pages.withIndex()) {
            open(sources.getValue(selected.fileId)) { input ->
                page(input, selected.page) { source ->
                    if (maxOf(source.width, source.height) > 14400) throw ToolProblem("原页面边长超过 200 英寸，无法重组。")
                    val (w, h) = dimensions(source.width, source.height, 1200)
                    totalPixels += w.toLong() * h
                    if (totalPixels > 10000000) throw ToolProblem("所选页面的图片总量过大，请分批组合。")
                    render(source, 1200) { bitmap ->
                        val fresh = output.startPage(PdfDocument.PageInfo.Builder(source.width, source.height, index + 1).create())
                        try {
                            fresh.canvas.drawBitmap(bitmap, null, RectF(0f, 0f, source.width.toFloat(), source.height.toFloat()),
                                Paint(Paint.FILTER_BITMAP_FLAG))
                        } finally { output.finishPage(fresh) }
                    }
                }
            }
        }
        bytes(output)
    }
}
