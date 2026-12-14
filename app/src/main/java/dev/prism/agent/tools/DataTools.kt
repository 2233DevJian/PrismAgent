package dev.prism.agent.tools

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.math.MathContext

internal object DelimitedText {
    fun rows(text: String, sep: Char, offset: Int, limit: Int): Pair<List<List<String>>, Boolean> {
        require(offset >= 0 && limit > 0)
        val page = mutableListOf<List<String>>()
        var record = mutableListOf<String>(); val field = StringBuilder()
        var quoted = false; var closed = false; var i = 0; var count = 0
        fun endCell() {
            if (record.size >= 1024 || field.length > 256_000) throw ToolProblem("单行列数或单元格内容过长。")
            record.add(field.toString()); field.clear(); closed = false
        }
        fun endRow(): Boolean {
            endCell()
            if (count++ >= offset) page.add(record)
            record = mutableListOf()
            return page.size > limit
        }
        while (i < text.length) {
            val c = text[i++]
            when {
                quoted && c == '"' -> if (i < text.length && text[i] == '"') { field.append('"'); i++ }
                    else { quoted = false; closed = true }
                quoted -> field.append(c)
                c == sep -> endCell()
                c == '\n' || c == '\r' -> {
                    if (c == '\r' && i < text.length && text[i] == '\n') i++
                    if (endRow()) return page.take(limit) to true
                }
                closed -> throw ToolProblem("CSV 引号后有未转义内容。")
                c == '"' && field.isEmpty() -> quoted = true
                c == '"' -> throw ToolProblem("CSV 字段中的双引号需要转义。")
                else -> field.append(c)
            }
        }
        if (quoted) throw ToolProblem("CSV 字段缺少结束引号。")
        if (closed || field.isNotEmpty() || record.isNotEmpty()) endRow()
        return page.take(limit) to (page.size > limit)
    }

    fun encode(rows: JsonArray, sep: Char): String = rows.joinToString("\r\n", postfix = "\r\n") { row ->
        val cells = row as? JsonArray ?: throw ToolProblem("rows 的每项必须是一行单元格数组。")
        cells.joinToString(sep.toString()) { cell ->
            val value = when (cell) {
                JsonNull -> ""
                is JsonPrimitive -> cell.content
                else -> throw ToolProblem("单元格须为文字、数值、布尔值或 null。")
            }
            if (value.any { it == sep || it in "\"\r\n" }) "\"" + value.replace("\"", "\"\"") + "\"" else value
        }
    }
}

private const val DECIMAL_DIGITS = 100
private val decimalInput = Regex("[+-]?(?:[0-9]{1,$DECIMAL_DIGITS}(?:\\.[0-9]{0,$DECIMAL_DIGITS})?|\\.[0-9]{1,$DECIMAL_DIGITS})")

internal fun decimalCalculation(op: String, numbers: List<String>): String {
    if (numbers.size !in 1..1000) throw ToolProblem("请提供 1–1000 个十进制数。")
    val values = numbers.map {
        if (!decimalInput.matches(it))
            throw ToolProblem("请输入普通十进制数，整数和小数部分各最多 $DECIMAL_DIGITS 位。")
        BigDecimal(it)
    }
    val mc = MathContext.DECIMAL128
    val sum = values.fold(BigDecimal.ZERO, BigDecimal::add)
    val value = when (op) {
        "sum" -> sum
        "mean" -> sum.divide(BigDecimal(values.size), mc)
        "min" -> values.minOrNull()!!
        "max" -> values.maxOrNull()!!
        "product" -> values.fold(BigDecimal.ONE) { a,b -> a.multiply(b, mc) }
        "subtract", "divide", "percent" -> {
            if (values.size != 2) throw ToolProblem("此运算需要两个数。")
            if (op == "subtract") values[0] - values[1] else {
                if (values[1].signum() == 0) throw ToolProblem("除数不能为零。")
                val ratio = values[0].divide(values[1], mc)
                if (op == "percent") ratio.movePointRight(2) else ratio
            }
        }
        else -> throw ToolProblem("不支持的运算。")
    }
    if (value.signum() == 0) return "0"
    val normalized = value.stripTrailingZeros()
    if (normalized.precision() - normalized.scale() > DECIMAL_DIGITS || normalized.scale() > DECIMAL_DIGITS)
        throw ToolProblem("计算结果超出范围，整数和小数部分各最多 $DECIMAL_DIGITS 位。")
    return normalized.toPlainString()
}

internal class DataTools(private val context: Context, private val files: FileTools, private val system: SystemTools) {
    fun call(name: String, args: JsonObject, task: String): JsonObject = when (name) {
        "calculate" -> {
            args.only("operation","numbers")
            val nums = args["numbers"] as? JsonArray ?: throw ToolProblem("numbers 需要数组。")
            buildJsonObject { put("value", decimalCalculation(args.string("operation"), nums.map {
                (it as? JsonPrimitive)?.content ?: throw ToolProblem("需要十进制数。")
            })) }
        }
        "read_delimited_table" -> {
            args.only("fileId","format","offset","limit")
            val format = args.string("format")
            val offset = if ("offset" in args) args.integer("offset") else 0L
            val limit = if ("limit" in args) args.integer("limit") else 50L
            if (offset !in 0..1000000 || limit !in 1..200) throw ToolProblem("分页参数超出范围。")
            val bytes = files.readBytes(task,args.string("fileId"))
            if (bytes.size > DocumentContents.MAX_TEXT_BYTES) throw ToolProblem("CSV 正文上限为 4 MiB。")
            val (rows, more) = DelimitedText.rows(DocumentContents.text(bytes), separator(format), offset.toInt(), limit.toInt())
            if (rows.sumOf { row -> row.sumOf { it.length } } > 64_000) throw ToolProblem("结果过长，请减少 limit。")
            buildJsonObject {
                putJsonArray("rows") { rows.forEach { row -> add(JsonArray(row.map(::JsonPrimitive))) } }
                put("nextOffset", if (more) JsonPrimitive(offset+rows.size) else JsonNull)
            }
        }
        "write_delimited_table" -> {
            args.only("name","format","rows")
            val format = args.string("format")
            val rows = args["rows"] as? JsonArray ?: throw ToolProblem("rows 需要二维数组。")
            if (rows.isEmpty()) throw ToolProblem("至少需要一行。")
            val content = DelimitedText.encode(rows, separator(format))
            val saved = files.saveArtifact(task,args.string("name"),format,
                if (format == "csv") "text/csv" else "text/tab-separated-values", ("\uFEFF"+content).toByteArray())
            buildJsonObject { put("verified", true); put("file",saved.json()) }
        }
        "find_saved_files" -> {
            args.only("query")
            buildJsonObject { putJsonArray("files") { files.savedArtifacts(args.string("query")).forEach { add(it.json()) } } }
        }
        "attach_saved_file" -> {
            args.only("fileId")
            buildJsonObject { put("file",files.attachArtifact(args.string("fileId"), task).json()) }
        }
        "open_task_file", "share_task_file" -> {
            args.only("fileId")
            val f = files.requireTaskFile(task,args.string("fileId"))
            val snapshot = SharedSnapshotProvider.prepare(context, f, files.readBytes(task, f.id))
            val open = name == "open_task_file"
            val inner = if (open) Intent(Intent.ACTION_VIEW).setDataAndType(snapshot,f.mime)
                else Intent(Intent.ACTION_SEND).setType(f.mime).putExtra(Intent.EXTRA_STREAM,snapshot)
            inner.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            inner.clipData = android.content.ClipData.newRawUri(f.name, snapshot)
            val chooser = Intent.createChooser(inner, if (open) "打开文件" else "分享文件").putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
                arrayOf(ComponentName(context,ShareImportActivity::class.java)))
            system.launchUserInterface(chooser)
        }
        else -> throw ToolProblem("未知数据工具。")
    }
    private fun separator(format: String): Char = when (format) {
        "csv" -> ','; "tsv" -> '\t'; else -> throw ToolProblem("format 须为 csv 或 tsv。")
    }
    companion object {
        private val id = mapOf("fileId" to schemaField("string","来自任务文件或成品搜索的文件 ID。"))
        private val fmt = "format" to schemaField("string","csv 或 tsv。")
        val definitions = listOf(
            tool("calculate","做十进制计算；percent 为第一个数除以第二个数后乘 100。",mapOf(
                "operation" to schemaField("string","sum、mean、min、max、product、subtract、divide 或 percent。"),
                "numbers" to buildJsonObject { put("type","array"); putJsonObject("items"){ put("type","string") } })),
            tool("read_delimited_table","分页读取 CSV/TSV，处理双引号、分隔符和单元格内的换行。",id + mapOf(fmt,
                "offset" to schemaField("integer","起始行，从 0 开始。"),"limit" to schemaField("integer","1–200 行。")),setOf("offset","limit")),
            tool("write_delimited_table","将二维数据保存为带 UTF-8 BOM 的 CSV 或 TSV。",mapOf(fmt, "name" to schemaField("string","输出文件名。"),
                "rows" to buildJsonObject { put("type","array"); putJsonObject("items"){put("type","array");putJsonObject("items"){} } })),
            tool("find_saved_files","按名称查询之前由 Prism 保存的成品。",mapOf("query" to schemaField("string","文件名中的文字。"))),
            tool("attach_saved_file","把指定历史成品校验后加入本任务。",id),
            tool("open_task_file","打开当前任务文件的系统查看器选择页。",id),
            tool("share_task_file","按用户要求打开系统文件分享面板，由用户选择接收方。",id),
        )
    }
}
