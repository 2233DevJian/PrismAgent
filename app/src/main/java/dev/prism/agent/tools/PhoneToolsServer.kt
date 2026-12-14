package dev.prism.agent.tools

import android.content.Context
import android.net.Uri
import java.time.Instant
import kotlinx.serialization.json.*
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.DEFAULT_AGENT
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

internal open class HumanActionRequired(message: String) : Exception(message)

class PhoneToolsServer(context: Context, private val onCalendarEvent: (Long) -> Unit = {},
                      private val onDeletedEvent: (Long) -> Unit = {}, private val onArtifact: (Uri) -> Unit = {}) : AutoCloseable {
    private val app = context.applicationContext
    @Volatile private var current: ActivePhoneTools? = null
    private var generation = 0L
    private var closed = false
    private val idle = McpProtocol { _, _ -> throw ToolProblem("当前没有正在执行的 Prism 任务。") }
    private val server = LoopbackMcp.bindOnAccept { (current?.protocol ?: idle)::handle }
    val url get() = server.url
    val token get() = server.token
    fun start() = server.start()
    internal fun localCaller(): (String, JsonObject) -> JsonObject {
        val protocol = checkNotNull(current).protocol
        return { name, args ->
            val request = buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                putJsonObject("params") { put("name", name); put("arguments", args) }
            }
            val reply = Json.parseToJsonElement(protocol.handle(request.toString()).body).jsonObject
            reply["result"]?.jsonObject ?: buildJsonObject {
                put("isError", true)
                putJsonArray("content") { addJsonObject { put("type", "text"); put("text", "工具名或参数无效。") } }
            }
        }
    }
    fun beginTask(taskId: String, qqDigest: Boolean = false, calendar: (Long) -> Unit = onCalendarEvent,
                                deleted: (Long) -> Unit = onDeletedEvent, artifact: (Uri) -> Unit = onArtifact,
                                waiting: (String, String, JsonObject?) -> Unit = { _, _, _ -> }, completed: (String) -> Unit = {},
                                progress: (String) -> Unit = {}, checkScheduling: () -> Unit = {},
                                failed: (String, Boolean) -> Unit = { _, _ -> }, agentId: String = DEFAULT_AGENT) {
        require(taskId.isNotBlank())
        val version = synchronized(this) { check(!closed); endTask(); generation }
        val next = ActivePhoneTools(app, taskId, qqDigest, calendar, deleted, artifact, waiting, completed, progress, checkScheduling, failed, agentId)
        synchronized(this) {
            if (version != generation) {
                next.endTask()
                throw ToolProblem("本轮已经结束。")
            }
            current = next
        }
    }
    fun invalidateObservations() { current?.invalidateObservations() }
    @Synchronized fun endTask() { generation++; current?.endTask(); current = null }
    override fun close() {
        synchronized(this) { closed = true; endTask() }
        server.close()
    }
}

private class ActivePhoneTools(private val app: Context, private val task: String, private val groupDigest: Boolean,
                               private val onCalendarEvent: (Long) -> Unit, private val onDeletedEvent: (Long) -> Unit,
                               onArtifact: (Uri) -> Unit, private val waiting: (String, String, JsonObject?) -> Unit,
                               private val completed: (String) -> Unit, private val progress: (String) -> Unit,
                               private val checkScheduling: () -> Unit, private val failed: (String, Boolean) -> Unit, agentId: String) {
    private val rows = AndroidReminderRows(app)
    private val reminders = ReminderWriter(rows)
    private val calendar = CalendarTools(app)
    private val screen = ScreenTools(app, ::checkActionsAllowed).apply { beginTask() }
    private val files = FileTools(app, onArtifact)
    private val wordPdf = WordPdfTools(app, files)
    private val sheetSlide = SheetSlideTools(files)
    private val folders = FolderTools(app, files, agentId)
    private val media = MediaFileTools(app, files)
    private val system = SystemTools(app)
    private val data = DataTools(app, files, system)
    private val skills = SkillBook(app)
    private val utilities = DeviceUtilities(app, ::checkActionsAllowed)
    private val compute = ComputeTools(app, files)
    private val contextTools = ContextTools(app, task, agentId)
    val protocol = McpProtocol(::call)
    // Only MCP workers acquire this lock. A replacement attempt (including a reconnect) first
    // acquires it exclusively to drain provider operations that already entered the revoked attempt.
    private companion object { val calls = ReentrantReadWriteLock(true) }
    private val recovery = RecoveryCheck(canObserveScreen = android.os.Build.VERSION.SDK_INT >= 34)
    @Volatile private var ended = false
    @Volatile private var admitted = false
    @Volatile private var needsHumanAction = false
    @Volatile private var terminal: String? = null
    fun endTask() {
        ended = true
        screen.endTask()
        system.endTask()
        compute.close()
    }
    fun invalidateObservations() { recovery.gap(); screen.invalidateObservations() }

    private fun checkActive() { if (ended) throw ToolProblem("本轮已经结束。") }

    private fun checkActionsAllowed() {
        checkActive()
        if (terminal != null || needsHumanAction) throw ToolProblem("本轮手机操作已暂停，等待用户继续原任务。")
    }

    private fun control(mode: String, note: String, request: JsonObject? = null) = calls.write {
        checkActive()
        if (terminal == "action" && mode == "input") return@write controlReceipt("action")
        if (needsHumanAction && mode != "action") throw ToolProblem("请先处理手机上的系统提示。")
        if (terminal == null) {
            if (mode == "complete") {
                checkScheduling()
                recovery.before("finish_task")
                completed(note)
            } else waiting(mode, note, request)
            terminal = mode
        }
        if (terminal != mode) throw ToolProblem("本轮已在等待交接或已经结束。")
        controlReceipt(mode)
    }

    private fun controlReceipt(mode: String) = buildJsonObject {
        put("status", mode); put("taskId", task); put("furtherActionsAllowed", false)
    }

    fun call(name: String, args: JsonObject): JsonObject {
        checkActive()
        if (!admitted) calls.write { checkActive(); admitted = true }
        val result = try {
            callAdmitted(name, args)
        } catch (e: Exception) {
            if (!ended) failed(name, e is HumanActionRequired)
            throw e
        }
        if (!ended) progress(name)
        return result
    }

    private fun callAdmitted(name: String, args: JsonObject): JsonObject {
        if (name == "ask_user") {
            val questions = parseQuestions(args)
            val note = questions.mapIndexed { i, row -> "${i + 1}. " + row.jsonObject.string("question") }.joinToString("\n")
            return control("input", note, buildJsonObject { put("questions", questions) })
        }
        if (name == "memory_delete") {
            if (groupDigest) throw ToolProblem("群摘要任务不允许删除记忆。")
            return calls.write {
                checkActionsAllowed()
                control("input", "请核对要删除的记忆。", contextTools.requestRemoval(args))
            }
        }
        if (name == "wait_for_user") {
            args.only("mode", "reason")
            val mode = args.string("mode")
            if (mode !in setOf("input", "review")) throw ToolProblem("mode 需要 input 或 review。")
            return control(mode, args.toolText("reason", 600))
        }
        try {
            if (name == "finish_task") {
                args.only("summary")
                return control("complete", args.toolText("summary", 600))
            }
            if (name == "wait_for_app") {
                calls.read { checkActionsAllowed(); checkScheduling() }
                // Only observes the foreground package. Do not hold the control lock while asleep.
                val result = guardedDispatch(name, args)
                return calls.read {
                    checkActionsAllowed()
                    result
                }
            }
            return calls.read {
                checkActionsAllowed()
                checkScheduling()
                val target = if (name == "open_app") (args["packageName"] as? JsonPrimitive)?.contentOrNull else null
                val epoch = recovery.before(name, target)
                val result = guardedDispatch(name, args)
                checkActive()
                val foreground = if (name == "foreground_app") result.string("packageName") else null
                val checked = recovery.observed(epoch, name, foreground)
                if (checked == null) result else JsonObject(result + ("resumeCheck" to JsonPrimitive(
                    "调度已恢复。上一次可能改变状态的操作是 $checked；请根据本次回读核对结果后决定下一步。")))
            }
        } catch (e: HumanActionRequired) {
            control("action", e.message ?: "请处理手机上的系统提示。")
            throw e
        }
    }

    private fun guardedDispatch(name: String, args: JsonObject): JsonObject = try {
        dispatch(name, args)
    } catch (e: HumanActionRequired) {
        // Block later operations even while we wait for concurrent readers to exit.
        calls.read {
            checkActionsAllowed()
            needsHumanAction = true
        }
        throw e
    }

    private fun dispatch(name: String, args: JsonObject): JsonObject {
        val input = if (groupDigest) qqDigestArguments(name, args) else args
        return when (toolOwners[name]) {
            ToolFamily.DEVICE_UTIL -> utilities.call(name, input)
            ToolFamily.COMPUTE -> compute.call(name, input, task)
            ToolFamily.CONTEXT -> contextTools.call(name, input)
            ToolFamily.SYSTEM -> system.call(name, input)
            ToolFamily.DATA -> data.call(name, input, task)
            ToolFamily.FOLDER -> folders.call(name, input, task)
            ToolFamily.MEDIA -> media.call(name, input, task)
            ToolFamily.WORD_PDF -> wordPdf.call(name, input, task)
            ToolFamily.SHEET_SLIDE -> sheetSlide.call(name, input, task)
            ToolFamily.SKILL -> skills.call(name, input)
            ToolFamily.FILE -> files.call(name, input, task)
            ToolFamily.SCREEN -> screen.call(name, input)
            ToolFamily.CALENDAR -> calendar.call(name, input).also {
                if (name == "delete_calendar_event" && it["verifiedAbsent"]?.jsonPrimitive?.booleanOrNull == true)
                    onDeletedEvent(it.getValue("eventId").jsonPrimitive.long)
                if (name == "update_calendar_reminder" && it["verified"]?.jsonPrimitive?.booleanOrNull == true)
                    onCalendarEvent(it.getValue("eventId").jsonPrimitive.long)
            }
            ToolFamily.BASIC -> basic(name, input, task)
            null -> throw ToolProblem("未知手机工具。")
        }
    }

    private fun basic(name: String, input: JsonObject, task: String): JsonObject = when (name) {
        "save_current_screenshot" -> {
            input.only("packageName", "name")
            val target = buildJsonObject { put("packageName", input.string("packageName")) }
            val image = screen.call("capture_screen", target)
            checkActionsAllowed()
            files.saveScreenshot(task, input.string("name"), image)
        }
        "device_status" -> deviceTimeInfo(input)
        "foreground_app" -> {
            input.only()
            buildJsonObject {
                put("packageName", ForegroundAppService.currentPackage(app))
                put("observedAt", Instant.now().toString())
            }
        }
        "create_calendar_reminder" -> {
            val event = reminders.create(task, ReminderRequest.parse(input), Instant.now())
            onCalendarEvent(event.id)
            event.asJson()
        }
        "read_calendar_reminder" -> {
            input.only("eventId")
            val id = input.integer("eventId")
            if (id <= 0) throw ToolProblem("eventId 必须为正整数。")
            rows.read(id).asJson()
        }
        else -> throw ToolProblem("未知设备工具。")
    }
}

/** Forget old screen tokens on a scheduling gap. Require relevant evidence before another write. */
internal class RecoveryCheck(private val canObserveScreen: Boolean = true) {
    private var epoch = 0L
    private var effect: String? = null
    private var effectTarget: String? = null
    private var pending: String? = null
    private var pendingTarget: String? = null
    @Synchronized fun gap() { epoch++; pending = effect; pendingTarget = effectTarget }
    @Synchronized fun before(tool: String, target: String? = null): Long {
        val writes = evidence(tool) != null
        if (!canObserveScreen && pending?.let(::evidence) == screen && (writes || tool == "finish_task" || tool in screen)) {
            if (pending == "open_app" && pendingTarget != null)
                throw ToolProblem("请先调用 foreground_app 回读目标应用是否已打开，再继续任务。")
            throw HumanActionRequired("调度已恢复。这台手机无法安全读取窗口，请核对 $pending 的实际结果，再回复任务继续。")
        }
        if (pending != null && (writes || tool == "finish_task"))
            throw ToolProblem("系统刚恢复。请重新读取目标页面、文件或日程，核对 $pending 的实际结果，然后再操作。")
        if (writes) { effect = tool; effectTarget = target }
        return epoch
    }
    @Synchronized fun observed(generation: Long, tool: String, foreground: String? = null): String? {
        val previous = pending ?: return null
        if (generation != epoch) return null
        if (!canObserveScreen && previous == "open_app" && pendingTarget != null && tool == "foreground_app") {
            if (foreground != pendingTarget)
                throw HumanActionRequired("调度恢复后前台与上次打开的目标应用不一致，请核对手机界面，再继续任务。")
        } else if (tool !in evidence(previous).orEmpty()) return null
        pending = null
        return previous
    }

    private companion object {
        val screen = setOf("read_screen", "capture_screen")
        val calendar = setOf("read_calendar_reminder", "search_calendar_events")
        val files = setOf("list_task_files", "read_task_file", "find_saved_files", "inspect_docx", "inspect_pdf",
            "read_spreadsheet", "read_presentation", "inspect_image", "list_zip_entries", "read_delimited_table")
        val folders = setOf("list_folder_items")
        val volume = setOf("get_volume")
        val clipboard = setOf("read_clipboard_text")
        val notifications = setOf("list_active_notifications")

        fun evidence(tool: String): Set<String>? = when {
            tool.startsWith("open_") || tool.startsWith("tap_") || tool.startsWith("long_press_") ||
                tool.startsWith("navigate_") || tool.startsWith("request_") || tool.startsWith("compose_") ||
                tool in setOf("scroll", "swipe_screen", "set_text", "type_focused_text", "share_task_file", "show_alarms", "search_web") -> screen
            tool in setOf("create_calendar_reminder", "update_calendar_reminder", "delete_calendar_event") -> calendar
            tool in setOf("create_folder", "rename_folder_item", "delete_folder_item", "export_task_file") -> folders
            tool == "set_volume" -> volume
            tool == "write_clipboard_text" -> clipboard
            tool == "dismiss_notification" -> notifications
            tool == "save_skill" -> setOf("read_skill","list_skills")
            tool == "memory_write" -> setOf("memory_read","memory_list")
            tool == "text_to_speech" || tool == "stop_speech" -> setOf("get_speech_status")
            tool.startsWith("create_") || tool.startsWith("edit_") || tool.startsWith("write_") ||
                tool in setOf("save_current_screenshot", "zip_task_files", "extract_zip_entry", "assemble_pdf_pages",
                    "convert_image", "import_folder_file", "attach_saved_file") -> files
            else -> null
        }
    }
}

/** The QQ digest shortcut reads a user-selected conversation and writes its local deliverable. */
internal fun qqDigestArguments(name: String, args: JsonObject): JsonObject = when (name) {
    "read_screen", "capture_screen", "wait_for_app" -> {
        val qq = JsonPrimitive("com.tencent.mobileqq")
        if (args["packageName"] != null && args["packageName"] != qq)
            throw ToolProblem("群摘要只读取用户打开的 QQ 群。")
        JsonObject(args + ("packageName" to qq))
    }
    "write_artifact" -> {
        if (args["format"] != JsonPrimitive("txt")) throw ToolProblem("此群摘要需要交付 TXT 文件。")
        args
    }
    "scroll", "swipe_screen", "device_status", "foreground_app", "list_task_files", "read_task_file" -> args
    else -> throw ToolProblem("本次群摘要只需要阅读当前群并交付文件。请保持当前会话。")
}
