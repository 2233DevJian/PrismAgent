package dev.prism.agent.tools

import kotlinx.serialization.json.*

internal class SheetSlideTools(private val files: FileTools) {
    fun call(name: String, args: JsonObject, taskId: String): JsonObject {
        if (taskId.isBlank()) officeError("请先启动一项任务。")
        fun source() = files.readBytes(taskId, args.string("fileId"))
        fun save(bytes: ByteArray, extension: String, mime: String): JsonObject {
            val saved = files.saveArtifact(taskId, args.string("name"), extension, mime, bytes)
            return buildJsonObject { put("verified", true); put("file", saved.json()) }
        }
        return when (name) {
            "read_spreadsheet" -> {
                args.only("fileId", "sheet", "startRow", "maxRows", "startColumn", "maxColumns")
                OfficeSheets.read(source(), args)
            }
            "create_spreadsheet" -> {
                args.only("name", "sheets")
                save(OfficeSheets.create(args.array("sheets")), "xlsx", OfficeSheets.MIME)
            }
            "edit_spreadsheet" -> {
                args.only("fileId", "name", "changes")
                save(OfficeSheets.edit(source(), args.array("changes")), "xlsx", OfficeSheets.MIME)
            }
            "read_presentation" -> {
                args.only("fileId", "startSlide", "maxSlides")
                OfficeSlides.read(source(), args)
            }
            "create_presentation" -> {
                args.only("name", "slides")
                save(OfficeSlides.create(args.array("slides")), "pptx", OfficeSlides.MIME)
            }
            "edit_presentation" -> {
                args.only("fileId", "name", "changes")
                save(OfficeSlides.edit(source(), args.array("changes")), "pptx", OfficeSlides.MIME)
            }
            else -> officeError("未识别的表格或演示工具。")
        }
    }

    companion object {
        private val fileId = schemaField("string", "本任务文件的 fileId，由 list_task_files 或成品工具返回。")
        private val name = schemaField("string", "成品文件名，可省略扩展名。")
        private val string = schemaField("string", "文字。")
        private val integer = schemaField("integer", "从 1 开始的整数。")
        private fun listSchema(description: String, items: JsonObject) = buildJsonObject {
            put("type", "array"); put("description", description); put("items", items)
        }
        private fun fields(vararg props: Pair<String, JsonObject>) = buildJsonObject {
            put("type", "object"); put("properties", JsonObject(mapOf(*props)))
            put("required", JsonArray(props.map { JsonPrimitive(it.first) })); put("additionalProperties", false)
        }
        private val cell = buildJsonObject {
            putJsonArray("anyOf") {
                for (type in listOf("string", "number", "boolean", "null")) add(buildJsonObject { put("type", type) })
                add(fields("formula" to schemaField("string", "显式 Excel 公式，如 SUM(B2:B8)。仅写入；由表格程序重算。")))
            }
        }
        private val paragraphs = listSchema("每项一段，可含换行。", string)
        val definitions = listOf(
            tool("read_spreadsheet", "按真实工作表顺序列出 XLSX 表名，读取一张工作表的单元格地址、原始值、公式和可用缓存。", mapOf(
                "fileId" to fileId, "sheet" to schemaField("string", "工作表名，默认第一张数据工作表。"),
                "startRow" to integer, "maxRows" to schemaField("integer", "返回实际存在的行，默认 25，最大 100。"),
                "startColumn" to integer, "maxColumns" to schemaField("integer", "返回的列范围宽度，默认 64，最大 256。")),
                setOf("sheet", "startRow", "maxRows", "startColumn", "maxColumns")),
            tool("create_spreadsheet", "创建可编辑的多表 XLSX，按行写入文字、数值、布尔值、空格或显式公式。", mapOf(
                "name" to name, "sheets" to listSchema("按顺序填写工作表。", fields("name" to string,
                    "rows" to listSchema("从第 1 行开始，各行从 A 列开始。", listSchema("一行单元格。", cell)))))),
            tool("edit_spreadsheet", "从已有 XLSX 另存副本，仅按地址修改选定单元格。null 清空内容。", mapOf(
                "fileId" to fileId, "name" to name, "changes" to listSchema("每项定位一个单元格。", fields(
                    "sheet" to string, "cell" to schemaField("string", "A1 单元格地址，如 B3。"), "value" to cell)))),
            tool("read_presentation", "按文稿真实页序提取 PPTX 可编辑文本和表格，通过形状 ID 定位。", mapOf(
                "fileId" to fileId, "startSlide" to integer, "maxSlides" to schemaField("integer", "每次读取的页数，默认 5，最大 30。")),
                setOf("startSlide", "maxSlides")),
            tool("create_presentation", "生成 16:9 的 PPTX，标题和正文为独立可编辑文本形状。", mapOf(
                "name" to name, "slides" to listSchema("按播放顺序组织各页。", fields("title" to string, "paragraphs" to paragraphs)))),
            tool("edit_presentation", "从已有 PPTX 另存副本，替换所选页上指定文本形状的全部段落。", mapOf(
                "fileId" to fileId, "name" to name, "changes" to listSchema("先读取文稿获得 shapeId。", fields(
                    "slide" to integer, "shapeId" to integer, "paragraphs" to paragraphs)))),
        )
    }
}
