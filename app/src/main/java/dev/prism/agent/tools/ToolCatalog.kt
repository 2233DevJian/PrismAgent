package dev.prism.agent.tools

import kotlinx.serialization.json.*
import dev.prism.agent.skills.SkillBook

internal fun schemaField(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

internal fun tool(name: String, description: String, fields: Map<String, JsonObject> = emptyMap(),
                 optional: Set<String> = emptySet()) = buildJsonObject {
    put("name", name)
    put("description", description)
    putJsonObject("inputSchema") {
        put("type", "object")
        put("properties", JsonObject(fields))
        putJsonArray("required") { (fields.keys - optional).forEach { add(it) } }
        put("additionalProperties", false)
    }
}

internal val controlTools = setOf("finish_task", "wait_for_user", "ask_user", "memory_delete")

private val baseTools = listOf(
    tool("ask_user", "需要用户提供信息或选择时，一次问 1–4 个问题。本轮暂停，用户答复在下一轮按原顺序返回。", mapOf(
        "questions" to buildJsonObject {
            put("type", "array")
            putJsonObject("items") {
                put("type", "object")
                putJsonObject("properties") {
                    put("question", schemaField("string", "问题，最多 240 字符。"))
                    put("multiple", schemaField("boolean", "是否允许选择多项，默认单选。"))
                    putJsonObject("options") {
                        put("type", "array"); put("description", "最多 8 个不同选项。始终允许自行输入。")
                        put("items", schemaField("string", "最多 100 字符。"))
                    }
                }
                putJsonArray("required") { add("question") }
                put("additionalProperties", false)
            }
        })),
    tool("wait_for_user", "在需要用户解锁、回答、提供材料或审阅成品时暂停本任务，随后只向用户说明下一步。", mapOf(
        "mode" to schemaField("string", "input 为等待操作或答复，review 为等待用户审阅。"),
        "reason" to schemaField("string", "当前停在哪一步，以及用户需要做什么。"))),
    tool("finish_task", "在全部交付条件已核对时结束当前任务，并记录依据。如果用户需要接手或指定审阅点，使用 wait_for_user。", mapOf(
        "summary" to schemaField("string", "核对过的结果或已经回答的问题。"))),
    tool("save_current_screenshot", "截取指定前台应用当前可见的窗口，保存到相册 Pictures/Prism，回读校验后返回本任务的文件、尺寸和路径。", mapOf(
        "name" to schemaField("string", "图片文件名，可用 .jpg 或 .jpeg。"),
        "packageName" to schemaField("string", "目标前台应用的准确包名。"))),
    tool("device_status", "读取实际日期、时间、星期、时区、UTC 偏移和时间戳。按相对时间创建提醒前先读取。", mapOf(
        "timeZone" to schemaField("string", "可选 IANA 时区，如 Asia/Shanghai。默认手机时区。")), setOf("timeZone")),
    tool("foreground_app", "用户启用观察后读取当前活动窗口的包名和观察时间。"),
    tool("create_calendar_reminder", "写入系统日历事件与提醒，并回读确认。日期有歧义时请先向用户确认。重试时沿用同一操作标识和时间。",
        mapOf(
            "operationKey" to schemaField("string", "同一任务的第一个事件可省略（默认 primary）。每个额外事件使用独立且稳定的标识。"),
            "title" to schemaField("string", "事件标题。"),
            "start" to schemaField("string", "事件开始或截止时刻，带 UTC 偏移，例如 2026-12-01T09:00:00+08:00。"),
            "end" to schemaField("string", "事件结束时刻，带 UTC 偏移且晚于 start。"),
            "timeZone" to schemaField("string", "对应 IANA 时区，例如 Asia/Singapore。"),
            "minutesBefore" to schemaField("integer", "开始前多少分钟提醒。0 表示开始时提醒。")
        ), setOf("operationKey")),
    tool("read_calendar_reminder", "按事件 ID 回读 Prism 创建的事件和提醒。", mapOf(
        "eventId" to schemaField("integer", "写入工具返回的系统日历事件 ID。")
    ))
)

internal enum class ToolFamily(val label: String, val tools: List<JsonObject>) {
    BASIC("设备与提醒", baseTools),
    CALENDAR("日历管理", CalendarTools.definitions),
    SCREEN("应用与屏幕", ScreenTools.definitions),
    SYSTEM("系统、通信与导航", SystemTools.definitions),
    FILE("任务附件与文件交付", FileTools.definitions),
    FOLDER("授权文件夹", FolderTools.definitions),
    MEDIA("图片与压缩包", MediaFileTools.definitions),
    DATA("数据与文件流转", DataTools.definitions),
    WORD_PDF("Word 与 PDF", WordPdfTools.definitions),
    SHEET_SLIDE("电子表格与演示文稿", SheetSlideTools.definitions),
    SKILL("技能管理", SkillBook.definitions),
    DEVICE_UTIL("使用统计与朗读", DeviceUtilities.definitions),
    COMPUTE("计算与图表", ComputeTools.definitions),
    CONTEXT("对话与记忆", ContextTools.definitions),
}
internal val phoneTools by lazy { ToolFamily.entries.flatMap { it.tools } }
internal val toolOwners by lazy {
    buildMap {
        for (family in ToolFamily.entries) for (definition in family.tools) {
            val name = definition.getValue("name").jsonPrimitive.content
            check(put(name, family) == null) { "重复的工具名：$name" }
        }
    }
}
internal val phoneToolNames get() = toolOwners.keys
