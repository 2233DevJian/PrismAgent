package dev.prism.agent

import dev.prism.agent.session.googleVariantEffort
import dev.prism.agent.session.googleFamilyId
import dev.prism.agent.session.phoneEfforts
import dev.prism.agent.session.providerIds
import dev.prism.agent.session.taskEffort

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

internal enum class TaskPhase(val label: String) {
    RUNNING("执行中"), ACTION("等待你操作"), INPUT("等待你回答"), REVIEW("等待你审阅"), PAUSED("待续办"), COMPLETED("已完成");
    val canReply get() = this != RUNNING && this != COMPLETED
}

private const val MAX_TURNS = 32
private const val MAX_TOOL_STEPS = 40

private fun String.jsonObjectOrNull(): JsonObject? =
    if (isBlank()) null else try { Json.parseToJsonElement(this) as? JsonObject } catch (_: IllegalArgumentException) { null }

/** Only numeric protocol counters are display data, including when reading older task records. */
internal fun String.usageCounters(): JsonObject? {
    val raw = jsonObjectOrNull() ?: return null
    fun JsonElement?.count() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it >= 0 }
    return buildJsonObject {
        raw["modelContextWindow"].count()?.let { put("modelContextWindow", it) }
        for (group in listOf("total", "last")) {
            val source = raw[group] as? JsonObject ?: continue
            val counters = buildJsonObject {
                for (key in listOf("totalTokens", "inputTokens", "cachedInputTokens", "outputTokens", "reasoningOutputTokens"))
                    source[key].count()?.let { put(key, it) }
            }
            if (counters.isNotEmpty()) put(group, counters)
        }
    }.takeIf { it.isNotEmpty() }
}

private fun JsonElement?.stringValue() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
internal enum class HistorySelection(val message: String) {
    OPENED(""), BUSY("当前任务正在执行，请稍后切换。"), QUEUED("已有答复排队，处理后可切换任务。"),
    MISSING("这条任务记录已不存在。"), DAMAGED("这条任务记录已损坏，无法打开。")
}

internal enum class SubmissionStatus { PENDING, ACCEPTED, REJECTED }
internal data class SubmissionReceipt(val token: String, val status: SubmissionStatus)
internal data class ToolStep(val tool: String, val label: String, val at: Long, val ok: Boolean = true) {
    fun json() = buildJsonObject { put("tool", tool); put("desc", label); put("at", at); if (!ok) put("ok", false) }
}

private fun JsonArray.readToolSteps(): List<ToolStep> = mapNotNull { element ->
    val step = element as? JsonObject ?: return@mapNotNull null
    val tool = step["tool"].stringValue() ?: return@mapNotNull null
    val label = step["desc"].stringValue() ?: return@mapNotNull null
    ToolStep(tool, label, (step["at"] as? JsonPrimitive)?.longOrNull ?: 0L, (step["ok"] as? JsonPrimitive)?.booleanOrNull != false)
}.takeLast(MAX_TOOL_STEPS)

private fun JsonArray.readReplyBreaks(output: String): List<Int> = buildList {
    for (element in this@readReplyBreaks) {
        val index = (element as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: continue
        if (index <= (lastOrNull() ?: 0) || index >= output.length) continue
        if (output[index - 1].isHighSurrogate() && output[index].isLowSurrogate()) continue
        add(index)
    }
}

internal data class ChatTurn(
    val input: String,
    val output: String,
    val provider: String = "",
    val model: String = "",
    val phase: TaskPhase? = null,
    val lastStep: String = "",
    val note: String = "",
    val steps: List<ToolStep>? = null,
    val turnStartedAt: Long = 0,
    val turnEndedAt: Long = 0,
    val replyBreaks: List<Int> = emptyList(),
    val modelKnown: Boolean = true,
    val apiRoute: String = "",
    val effort: String? = null,
) {
    private fun metadata() = buildJsonObject {
        if (!modelKnown) put("modelKnown", false)
        if (provider.isNotBlank()) put("provider", provider)
        if (model.isNotBlank()) put("model", model)
        effort?.let { put("effort", it) }
        if (apiRoute.isNotEmpty()) put("apiRoute", apiRoute)
        phase?.let { put("phase", it.name); put("label", it.label) }
        if (lastStep.isNotBlank()) put("lastStep", lastStep)
        if (note.isNotBlank()) put("note", note)
        steps?.let { put("steps", JsonArray(it.map(ToolStep::json))) }
        if (turnStartedAt > 0) put("turnStartedAt", turnStartedAt)
        if (turnEndedAt > 0) put("turnEndedAt", turnEndedAt)
        if (replyBreaks.isNotEmpty()) put("replyBreaks", JsonArray(replyBreaks.map(::JsonPrimitive)))
    }

    fun json() = buildJsonObject {
        put("input", input); put("output", output)
        metadata().forEach { (key, value) -> put(key, value) }
    }

    // Older versions can still read the first two entries after a downgrade.
    fun stored() = buildJsonArray {
        add(input); add(output)
        metadata().takeUnless { it.isEmpty() }?.let { add(it) }
    }

    companion object {
        fun restored(element: JsonElement): ChatTurn? {
            val pair = element as? JsonArray ?: return null
            val input = pair.getOrNull(0).stringValue() ?: return null
            val output = pair.getOrNull(1).stringValue() ?: return null
            val meta = pair.getOrNull(2) as? JsonObject ?: return ChatTurn(input, output)
            return ChatTurn(input, output, provider = meta["provider"].stringValue().orEmpty(),
                model = meta["model"].stringValue().orEmpty(),
                effort = meta["effort"].stringValue()?.takeIf { it in phoneEfforts || it == "default" },
                apiRoute = meta["apiRoute"].stringValue().orEmpty(),
                phase = TaskPhase.entries.find { it.name == meta["phase"].stringValue() },
                lastStep = meta["lastStep"].stringValue().orEmpty(), note = meta["note"].stringValue().orEmpty(),
                steps = (meta["steps"] as? JsonArray)?.readToolSteps(),
                turnStartedAt = (meta["turnStartedAt"] as? JsonPrimitive)?.longOrNull ?: 0L,
                turnEndedAt = (meta["turnEndedAt"] as? JsonPrimitive)?.longOrNull ?: 0L,
                replyBreaks = (meta["replyBreaks"] as? JsonArray)?.readReplyBreaks(output).orEmpty(),
                modelKnown = (meta["modelKnown"] as? JsonPrimitive)?.booleanOrNull != false)
        }
    }
}

internal data class TaskModel(val provider: String, val model: String, val apiRoute: String = "") {
    fun sameService(other: TaskModel) = provider == other.provider && apiRoute == other.apiRoute
    fun json() = buildJsonObject {
        put("provider", provider); put("model", model); put("apiRoute", apiRoute)
    }

    companion object {
        fun read(raw: JsonElement?): TaskModel? {
            val data = raw as? JsonObject ?: raw.stringValue()?.jsonObjectOrNull() ?: return null
            val provider = data["provider"].stringValue()?.takeIf { it in providerIds } ?: return null
            val model = data["model"].stringValue()?.takeIf { it.isNotBlank() } ?: return null
            val route = data["apiRoute"].stringValue().orEmpty()
            if ((provider == "custom") != route.isNotBlank()) return null
            return TaskModel(provider, model, route)
        }
    }
}

internal data class TaskRecord(
    val id: String,
    val prompt: String,
    val thread: String = "",
    val eventId: Long = 0,
    val reply: String = "",
    val phase: TaskPhase = TaskPhase.RUNNING,
    val followUp: String = "",
    val attempt: Int = 1,
    val note: String = "",
    val lastStep: String = "",
    val progressAt: Long = 0,
    val previousTurns: List<ChatTurn> = emptyList(),
    val lastToolStep: String = "",
    val temporary: Boolean = false,
    val startedAt: Long = 0,
    val effort: String = "medium",
    val usage: String = "",
    val turnStartedAt: Long = startedAt,
    val firstTextAt: Long = 0,
    val turnEndedAt: Long = 0,
    val priorOutput: Long = 0,
    val toolTrace: List<ToolStep> = emptyList(),
    val provider: String = "chatgpt",
    val model: String = dev.prism.agent.session.PHONE_MODEL,
    val apiRoute: String = "",
    val tokenDays: Map<String, DayTokens> = emptyMap(),
    val replyBreaks: List<Int> = emptyList(),
    val hasRecordedTrace: Boolean = true,
    val hasRecordedProvider: Boolean = true,
    val hasRecordedModel: Boolean = true,
    val agentId: String = DEFAULT_AGENT,
    val chatSystemPrompt: String? = null,
    val initialPresets: JsonArray = JsonArray(emptyList()),
    val nextModel: TaskModel? = null,
    val inputRequest: JsonObject? = null,
) {
    val currentModel get() = TaskModel(provider, if (provider == "gemini") googleFamilyId(model) else model, apiRoute)
    fun needsModelConfirmation(target: TaskModel) =
        !target.sameService(currentModel) && nextModel?.sameService(target) != true

    val earlierReplies get() = previousTurns.map { it.input }.filter(String::isNotBlank)
    val finished get() = phase == TaskPhase.COMPLETED
    fun continueWith(input: String, preference: String? = effort): TaskRecord {
        val turn = beginTurn(input)
        val target = nextModel ?: return turn.copy(effort = taskEffort(provider, preference, model))
        // Fill in legacy turns that used to inherit the conversation's model before changing it.
        val history = turn.previousTurns.map { row ->
            if (row.provider.isNotEmpty() && row.provider != provider) row
            else row.copy(provider = provider, model = row.model.ifBlank { if (row.modelKnown) model else "" },
                apiRoute = row.apiRoute.ifBlank { apiRoute })
        }
        val switched = turn.copy(provider = target.provider, model = target.model, apiRoute = target.apiRoute,
            previousTurns = history, nextModel = null, effort = taskEffort(target.provider, preference, target.model))
        return if (target.sameService(currentModel)) switched
            else switched.copy(thread = "", tokenDays = activityDays(), usage = "", priorOutput = 0)
    }

    fun currentTurn() = ChatTurn(followUp, reply.ifBlank { note }, modelKnown = hasRecordedModel,
        provider = if (hasRecordedProvider) provider else "", model = if (hasRecordedModel) model else "",
        effort = effort.takeIf { hasRecordedModel },
        apiRoute = apiRoute, phase = phase, lastStep = lastStep, note = note, steps = toolTrace.takeIf { hasRecordedTrace },
        turnStartedAt = turnStartedAt, turnEndedAt = turnEndedAt,
        replyBreaks = if (reply.isBlank()) emptyList() else replyBreaks)

    private fun beginTurn(input: String): TaskRecord = copy(
        phase = TaskPhase.RUNNING, attempt = attempt + 1, lastStep = "", progressAt = 0,
        lastToolStep = lastToolStep.ifBlank { lastStep },
        turnStartedAt = System.currentTimeMillis(), firstTextAt = 0, turnEndedAt = 0,
        priorOutput = ((usage.usageCounters()?.get("total") as? JsonObject)
            ?.get("outputTokens") as? JsonPrimitive)?.longOrNull ?: 0,
        toolTrace = emptyList(), hasRecordedTrace = true, hasRecordedModel = true, hasRecordedProvider = true,
        previousTurns = ((if (hasRecordedModel) previousTurns else previousTurns.map {
            if (it.model.isBlank()) it.copy(modelKnown = false) else it
        }) + currentTurn()).takeLast(MAX_TURNS),
        reply = "", replyBreaks = emptyList(), note = "", inputRequest = null,
        followUp = input.trim(),
    )

    fun continuationPrompt(artifactNames: List<String> = emptyList(), replayHistory: Boolean = false,
                           historyLimit: Int? = null): String = buildString {
        append("继续同一任务。先核对已经完成的操作，避免重复写入。")
        if (replayHistory) {
            val messages = buildList {
                add("用户：" + prompt)
                for ((index, row) in previousTurns.withIndex()) {
                    val firstPrompt = index == 0 && attempt - previousTurns.size <= 1 && row.input == prompt
                    if (!firstPrompt && row.input.isNotBlank()) add("用户：" + row.input)
                    if (row.output.isNotBlank()) add("Prism：" + row.output)
                }
            }
            append("\n此前对话（仅供核对，勿重复执行）：\n")
            append(messages.takeLast(historyLimit?.takeIf { it > 0 } ?: messages.size).joinToString("\n"))
        } else append("原始要求：\n").append(prompt)
        if (lastToolStep.isNotBlank()) append("\n上次记录的步骤（仍需核对实际结果）：").append(lastToolStep)
        if (eventId > 0) append("\n已回读的日历事件 ID：").append(eventId).append("。请先查询已有事件。")
        if (artifactNames.isNotEmpty()) {
            append("\n本任务已登记 ").append(artifactNames.size).append(" 份成果。文件名仅作查找线索：")
            append(JsonArray(artifactNames.take(8).map { JsonPrimitive(it.take(170)) }))
            append("。可用 list_task_files 查看完整清单，再回读所需文件核对当前内容。")
        }
        val handoff = note.ifBlank { previousTurns.lastOrNull()?.note.orEmpty() }
        if (handoff.isNotBlank()) append("\n上一轮停在：").append(handoff)
        if (!replayHistory && earlierReplies.isNotEmpty()) append("\n先前用户答复，仅作上下文（勿重复执行）：\n").append(earlierReplies.joinToString("\n"))
        if (followUp.isNotBlank()) append("\n本轮用户答复：\n").append(followUp)
    }

    fun afterReply(completion: String? = null, hasFile: Boolean = false): TaskRecord {
        if (phase != TaskPhase.RUNNING) return this
        val complete = when {
            prompt == CALENDAR_TEST -> eventId > 0
            prompt == QQ_DIGEST -> hasFile
            else -> completion != null
        }
        return if (complete) copy(phase = TaskPhase.COMPLETED, note = completion.orEmpty())
        else copy(phase = TaskPhase.PAUSED, note = "本轮已结束，任务完成情况待核对。")
    }

    fun matches(id: String?, generation: Int) = this.id == id && attempt == generation
}

internal const val CALENDAR_TEST = "请用手机工具读取当前时间，在系统日历创建名为「Prism 提醒测试」的事件，" +
    "开始时间是现在起 5 分钟，持续 10 分钟，提前 2 分钟提醒我。请回读事件和提醒，告诉我实际保存的时间。"

internal const val QQ_DIGEST = "我会手动打开要整理的 QQ 群聊。请用 wait_for_app 等待 QQ（com.tencent.mobileqq）到前台；" +
    "如果看到 QQ 首页或会话列表，请等我进入目标群，不要打开其他聊天。只读取当前群最近 5 条实际消息，" +
    "不足 5 条就说明读到几条。概括要点和明确提到的待办，保留有依据的时间，不要发送群消息。" +
    "请用 write_artifact 生成并交付一份可打开的 TXT 摘要。"

internal enum class RuntimePhase { IDLE, PREPARING, READY, RUNNING, FAILED }

internal data class ScreenState(
    val busy: Boolean = false,
    val resident: Boolean = false,
    val status: String = "可以准备手机运行环境并登录。",
    val loginUrl: String? = null,
    val task: TaskRecord? = null,
    val activeTaskId: String? = null,
    val operationId: String? = null,
    val submission: SubmissionReceipt? = null,
    val signedIn: Boolean? = null,
    val runtimePhase: RuntimePhase = RuntimePhase.IDLE,
    val catalogVersion: Int = 0,
    val rateWindows: JsonArray = JsonArray(emptyList()),
)

internal fun ScreenState.acceptsStop(operation: String?, taskId: String?, attempt: Int?): Boolean =
    busy && (operation != null || attempt != null) &&
        (operation == null || operation == operationId) &&
        (attempt == null || activeTaskId == taskId && task?.matches(taskId, attempt) == true)

internal data class TaskReply(val id: String, val attempt: Int, val text: String)

/** The active task and saved rows are captured together. Decode outside the task lock. */
internal class SavedChats(private val stored: Map<String, *>, private val current: TaskRecord?) {
    val archived: Set<*> = stored["archived"] as? Set<*> ?: emptySet<String>()

    fun records(): Sequence<TaskRecord> = sequence {
        if (current != null && !current.temporary) yield(current)
        for ((key, value) in stored) {
            if (!key.startsWith("history/")) continue
            val id = key.removePrefix("history/")
            if (id != current?.id) PrismState.historyTask(id, value)?.let { yield(it) }
        }
    }
}

/** Only user-visible task data is saved here. Codex owns the subscription credentials. */
internal object PrismState {
    private val mutable = MutableStateFlow(ScreenState())
    val changes = mutable.asStateFlow()
    private var initialized = false

    @Synchronized fun load(context: Context) {
        if (initialized) return
        val prefs = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE)
        val task = restoredTask(snapshot(prefs))
        mutable.value = ScreenState(task = task, status = when {
            task == null -> "可以准备手机运行环境并登录。"
            task.finished -> "已恢复上一次对话，可以查看结果或补充要求。"
            else -> "有一项任务等待继续，可补充要求并核对已有结果。"
        })
        initialized = true
    }

    private fun snapshot(prefs: android.content.SharedPreferences) = buildJsonObject {
        val values = prefs.all
        for (key in historyFields) when (val value = values[key]) {
            is String -> put(key, value)
            is Boolean -> put(key, value)
            is Number -> put(key, value.toLong())
        }
    }

    internal fun restoredTask(row: JsonObject): TaskRecord? {
        fun str(key: String) = row[key].stringValue().orEmpty()
        fun primitive(key: String) = row[key] as? JsonPrimitive
        fun number(key: String) = primitive(key)?.longOrNull ?: 0L
        fun array(key: String): JsonArray? {
            val raw = row[key]
            return raw as? JsonArray ?: raw.stringValue()?.let {
                runCatching { Json.parseToJsonElement(it) as? JsonArray }.getOrNull()
            }
        }
        val id = str("id").takeIf(String::isNotBlank) ?: return null
        val prompt = str("prompt").takeIf(String::isNotBlank) ?: return null
        val phase = TaskPhase.entries.find { it.name == str("phase") }
            ?: if (primitive("finished")?.booleanOrNull == true) TaskPhase.COMPLETED else TaskPhase.PAUSED
        val turns = array("previousTurns").orEmpty().mapNotNull(ChatTurn::restored).takeLast(MAX_TURNS)
        // Older versions kept an unbounded duplicate of the structured turns' user inputs.
        val older = array("earlierReplies").orEmpty().mapNotNull { it.stringValue() }.filter(String::isNotBlank)
        val known = turns.map { it.input }.filter(String::isNotBlank)
        val prefix = if (older.takeLast(known.size) == known) older.dropLast(known.size) else emptyList()
        val previous = prefix.takeLast(MAX_TURNS - turns.size).map { ChatTurn(it, "") } + turns
        val trace = array("toolTrace")
        val reply = str("reply")
        val provider = str("provider").ifBlank { "chatgpt" }
        val storedEffort = str("effort")
        // History describes the original request. Only a new turn should acquire a new default.
        val recordedEffort = when {
            storedEffort in phoneEfforts && provider == "custom" -> storedEffort
            storedEffort in phoneEfforts -> taskEffort(provider, storedEffort)
            provider == "gemini" -> googleVariantEffort(str("model")) ?: "default"
            storedEffort == "default" || storedEffort == "auto" -> "default"
            else -> taskEffort(provider, null)
        }
        return TaskRecord(id = id, prompt = prompt, thread = str("thread"), eventId = number("eventId"),
            agentId = str("agentId").ifBlank { DEFAULT_AGENT }, chatSystemPrompt = row["chatSystemPrompt"].stringValue(),
            initialPresets = JsonArray(array("initialPresets").orEmpty().filterIsInstance<JsonObject>().take(8)),
            reply = reply, phase = if (phase == TaskPhase.RUNNING) TaskPhase.PAUSED else phase,
            followUp = str("followUp"), attempt = primitive("attempt")?.intOrNull?.takeIf { it > 0 } ?: 1,
            note = str("note"), lastStep = str("lastStep"), progressAt = number("progressAt"),
            previousTurns = previous, lastToolStep = str("lastToolStep"),
            temporary = primitive("temporary")?.booleanOrNull == true, startedAt = number("startedAt"),
            effort = recordedEffort,
            usage = str("usage").usageCounters()?.toString().orEmpty(),
            provider = provider,
            model = str("model").ifBlank { dev.prism.agent.session.PHONE_MODEL },
            hasRecordedProvider = str("provider").isNotBlank(), hasRecordedModel = str("model").isNotBlank(),
            apiRoute = str("apiRoute"), nextModel = TaskModel.read(row["nextModel"]), tokenDays = readTokenDays(str("tokenDays")),
            turnStartedAt = primitive("turnStartedAt")?.longOrNull ?: number("startedAt"),
            firstTextAt = number("firstTextAt"), turnEndedAt = number("turnEndedAt"), priorOutput = number("priorOutput"),
            toolTrace = trace?.readToolSteps().orEmpty(), hasRecordedTrace = trace != null,
            inputRequest = str("inputRequest").jsonObjectOrNull().takeIf { phase == TaskPhase.INPUT },
            replyBreaks = array("replyBreaks")?.readReplyBreaks(reply).orEmpty())
    }

    internal fun historyTask(id: String, raw: Any?): TaskRecord? =
        (raw as? String)?.jsonObjectOrNull()?.let(::restoredTask)?.takeIf { it.id == id && !it.temporary }

    @Synchronized fun finishSubmission(token: String?, accepted: Boolean) {
        val pending = mutable.value.submission ?: return
        if (pending.token == token && pending.status == SubmissionStatus.PENDING)
            update { it.copy(submission = pending.copy(status = if (accepted) SubmissionStatus.ACCEPTED else SubmissionStatus.REJECTED)) }
    }

    @Synchronized fun update(transform: (ScreenState) -> ScreenState) {
        mutable.value = transform(mutable.value)
    }

    @Synchronized fun saveTask(context: Context, task: TaskRecord) {
        val prefs = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE)
        val edit = prefs.edit()
        // Save the previous conversation in the same commit that switches the active task.
        val previous = mutable.value.task
        if (previous != null && previous.id != task.id && !previous.temporary) {
            edit.putString("history/" + previous.id, snapshot(prefs).toString())
        }
        edit.remove("history/" + task.id)
        val stored = prefs.all
        if (!task.matches(stored["queuedId"] as? String, stored["queuedAttempt"] as? Int ?: -1) || task.finished)
            edit.remove("queuedId").remove("queuedAttempt").remove("queuedText")
        if (task.hasRecordedProvider) edit.putString("provider", task.provider) else edit.remove("provider")
        if (task.hasRecordedModel) edit.putString("model", task.model) else edit.remove("model")
        if (task.hasRecordedTrace) edit.putString("toolTrace", JsonArray(task.toolTrace.map(ToolStep::json)).toString())
        else edit.remove("toolTrace")
        check(edit.putString("id", task.id).putString("prompt", task.prompt)
            .putString("agentId", task.agentId).putString("chatSystemPrompt", task.chatSystemPrompt)
            .putString("initialPresets", task.initialPresets.toString())
            .putString("thread", task.thread).putLong("eventId", task.eventId)
            .putString("reply", task.reply).putBoolean("finished", task.finished)
            .putString("phase", task.phase.name).putInt("attempt", task.attempt).putString("note", task.note)
            .putString("lastStep", task.lastStep).putLong("progressAt", task.progressAt)
            .putString("lastToolStep", task.lastToolStep).putBoolean("temporary", task.temporary)
            .putLong("startedAt", task.startedAt).putString("effort", task.effort).putString("usage", task.usage)
            .putString("tokenDays", task.tokenDays.daysJson().toString())
            .putString("apiRoute", task.apiRoute)
            .putString("nextModel", task.nextModel?.json()?.toString())
            .putString("inputRequest", task.inputRequest?.takeIf { task.phase == TaskPhase.INPUT }?.toString())
            .putLong("turnStartedAt", task.turnStartedAt).putLong("firstTextAt", task.firstTextAt)
            .putLong("turnEndedAt", task.turnEndedAt).putLong("priorOutput", task.priorOutput)
            .putString("replyBreaks", JsonArray(task.replyBreaks.map(::JsonPrimitive)).toString())
            .remove("earlierReplies")
            .putString("previousTurns", JsonArray(task.previousTurns.map(ChatTurn::stored)).toString())
            .putString("followUp", task.followUp).commit()) {
            "无法保存任务进度，请检查手机存储空间"
        }
        mutable.value = mutable.value.copy(task = task)
    }

    private val historyFields = listOf("tokenDays", "id", "prompt", "thread", "eventId", "reply", "phase", "finished", "followUp",
        "attempt", "note", "lastStep", "progressAt", "earlierReplies", "previousTurns", "lastToolStep", "startedAt", "effort", "temporary", "usage",
        "turnStartedAt", "firstTextAt", "turnEndedAt", "priorOutput", "toolTrace", "provider", "model", "apiRoute", "replyBreaks",
        "agentId", "chatSystemPrompt", "initialPresets", "nextModel", "inputRequest")

    @Synchronized fun savedChats(context: Context) =
        SavedChats(context.getSharedPreferences("prism_task", Context.MODE_PRIVATE).all, mutable.value.task)

    fun history(context: Context): JsonArray {
        val saved = savedChats(context)
        val records = saved.records().toList()
        return JsonArray(records.sortedByDescending { it.startedAt.takeIf { t -> t > 0 } ?: it.progressAt }.map { row ->
            buildJsonObject {
                put("id", row.id); put("phase", row.phase.name); put("startedAt", row.startedAt)
                put("agentId", row.agentId)
                if (row.apiRoute.isNotEmpty()) put("apiRoute", row.apiRoute)
                put("progressAt", row.progressAt); put("effort", row.effort); put("provider", row.provider); put("model", row.model)
                put("title", row.prompt.take(120)); put("summary", row.note.take(160))
                row.usage.usageCounters()?.let { put("usage", it) }
                put("tokenDays", row.activityDays().daysJson()); put("archived", row.id in saved.archived)
            }
        })
    }

    @Synchronized fun archive(context: Context, id: String, archive: Boolean) {
        val prefs = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE)
        if (!prefs.contains("history/$id") && mutable.value.task?.takeUnless { it.temporary }?.id != id) return
        val archived = (prefs.all["archived"] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
        prefs.edit().putStringSet("archived", if (archive) archived + id else archived - id).apply()
    }

    @Synchronized fun deleteArchived(context: Context, id: String): String? {
        val prefs = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE)
        val archived = (prefs.all["archived"] as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty()
        if (id !in archived) return "这项任务已不在归档中。"
        val state = mutable.value
        val current = state.task?.id == id
        if (current && (state.busy || state.activeTaskId == id ||
                state.submission?.status == SubmissionStatus.PENDING || queued(context) != null))
            return "任务正在执行或等待处理答复，暂时无法删除。"
        val edit = prefs.edit().remove("history/$id").putStringSet("archived", archived - id)
        if (current) {
            historyFields.forEach { edit.remove(it) }
            edit.remove("queuedId").remove("queuedText").remove("queuedAttempt")
        }
        if (!edit.commit()) return "未能保存删除结果，请检查手机存储后重试。"
        if (current) mutable.value = state.copy(task = null, submission = null, status = "可以输入新任务。")
        return null
    }

    @Synchronized fun selectHistory(context: Context, id: String): HistorySelection {
        if (mutable.value.task?.id == id) return HistorySelection.OPENED
        if (mutable.value.busy) return HistorySelection.BUSY
        if (queued(context) != null) return HistorySelection.QUEUED
        val stored = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE).all
        val key = "history/$id"
        if (!stored.containsKey(key)) return HistorySelection.MISSING
        val task = historyTask(id, stored[key]) ?: return HistorySelection.DAMAGED
        saveTask(context, task)
        return HistorySelection.OPENED
    }

    @Synchronized fun queued(context: Context): TaskReply? {
        val task = mutable.value.task ?: return null
        val stored = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE).all
        if (!task.phase.canReply || !task.matches(stored["queuedId"] as? String, stored["queuedAttempt"] as? Int ?: -1))
            return null
        return (stored["queuedText"] as? String)?.let { TaskReply(task.id, task.attempt, it) }
    }

    @Synchronized fun progress(context: Context, id: String, attempt: Int, step: String, tool: String?, ok: Boolean = true) {
        val task = mutable.value.task ?: return
        if (!task.matches(id, attempt) || (tool == null && task.phase != TaskPhase.RUNNING)) return
        val now = System.currentTimeMillis()
        val trace = if (tool == null) task.toolTrace else (task.toolTrace + ToolStep(tool, step, now, ok)).takeLast(MAX_TOOL_STEPS)
        val active = task.phase == TaskPhase.RUNNING
        val latest = task.copy(lastStep = if (active) step else task.lastStep, progressAt = if (active) now else task.progressAt,
            lastToolStep = if (tool != null && ok && tool !in dev.prism.agent.tools.controlTools) step else task.lastToolStep,
            toolTrace = trace, hasRecordedTrace = task.hasRecordedTrace || tool != null)
        val edit = context.getSharedPreferences("prism_task", Context.MODE_PRIVATE).edit()
            .putString("lastStep", latest.lastStep).putLong("progressAt", latest.progressAt).putString("lastToolStep", latest.lastToolStep)
        if (tool != null) edit.putString("toolTrace", JsonArray(trace.map { it.json() }).toString())
        edit.apply()
        mutable.value = mutable.value.copy(task = latest)
    }

    @Synchronized fun enqueue(context: Context, reply: TaskReply): Boolean {
        val task = mutable.value.task ?: return false
        if (!task.phase.canReply || !task.matches(reply.id, reply.attempt)) return false
        queued(context)?.let { return it == reply }
        return context.getSharedPreferences("prism_task", Context.MODE_PRIVATE).edit()
            .putString("queuedId", reply.id).putInt("queuedAttempt", reply.attempt).putString("queuedText", reply.text).commit()
    }

    @Synchronized fun claim(context: Context, reply: TaskReply, preference: String?): TaskRecord? {
        if (queued(context) != reply) return null
        return mutable.value.task?.continueWith(reply.text, preference)
            ?.also { saveTask(context, it) }
    }

    @Synchronized fun chooseTaskModel(context: Context, expected: TaskRecord, target: TaskModel) {
        val state = mutable.value
        check(!state.busy && state.submission?.status != SubmissionStatus.PENDING && queued(context) == null) {
            "请等本轮任务结束后再切换模型。"
        }
        val task = state.task
        check(task != null && task.matches(expected.id, expected.attempt) && task.nextModel == expected.nextModel) {
            "当前对话已变化，请重新选择模型。"
        }
        saveTask(context, task.copy(nextModel = target.takeUnless { it == task.currentModel }))
    }

    @Synchronized fun changeTask(context: Context, id: String, durable: Boolean,
                                 transform: (TaskRecord) -> TaskRecord) {
        val task = mutable.value.task?.takeIf { it.id == id } ?: return
        val next = transform(task)
        if (durable) saveTask(context, next) else mutable.value = mutable.value.copy(task = next)
    }
}

internal fun JsonObject.str(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
