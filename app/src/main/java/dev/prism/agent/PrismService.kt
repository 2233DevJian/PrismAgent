package dev.prism.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.KeyguardManager
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.ResultReceiver
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import dev.prism.agent.runtime.LinuxRuntime
import dev.prism.agent.session.GoogleSubscription
import dev.prism.agent.session.GoogleModelCatalog
import dev.prism.agent.session.GoogleSignInRequired
import dev.prism.agent.session.ProviderSettings
import dev.prism.agent.session.ProviderApi
import dev.prism.agent.session.PHONE_INSTRUCTIONS
import dev.prism.agent.session.ReplyOutput
import dev.prism.agent.session.phoneEfforts
import dev.prism.agent.session.taskEffort
import dev.prism.agent.tools.phoneTools
import dev.prism.agent.session.CodexSession
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.skills.selectSkills
import dev.prism.agent.session.UnresolvedPhoneCalls
import dev.prism.agent.tools.PhoneToolsServer
import dev.prism.agent.tools.FileTools
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import dev.prism.agent.tools.ToolProblem
import kotlinx.serialization.json.*
import kotlinx.coroutines.*

class PrismService : Service() {
    companion object {
        const val PREPARE = "dev.prism.PREPARE"
        const val MODELS = "dev.prism.CODEX_MODELS"
        const val LOGIN = "dev.prism.LOGIN"
        const val RUN = "dev.prism.RUN"
        const val RESUME = "dev.prism.RESUME"
        const val STOP = "dev.prism.STOP"
        const val PROMPT = "prompt"
        const val ENABLE = "dev.prism.ENABLE_RESIDENT"
        const val DISABLE = "dev.prism.DISABLE_RESIDENT"
        const val NOTIF_TASK = "dev.prism.NOTIFICATION_TASK"
        const val NOTIF_RESUME = "dev.prism.NOTIFICATION_RESUME"
        const val NOTIF_ACTION_DONE = "dev.prism.ACTION_DONE"
        const val CLOSE_TASK = "dev.prism.CLOSE_TASK"
        const val RESTORE_REPLY = "dev.prism.RESTORE_REPLY"
        private const val WARM = "warm"
        private const val NOTIFICATION = 4100
        private const val HANDOFF_NOTIFICATION = 4101
        fun showIdleNotification(context: Context) {
            val notifications = context.getSystemService(NotificationManager::class.java)
            val task = PrismState.changes.value.task
            notifications.cancel(NOTIFICATION)
            if (task?.phase?.canReply == true) {
                notifications.createNotificationChannel(NotificationChannel(CHANNEL, "Prism 任务", NotificationManager.IMPORTANCE_LOW))
                notifications.notify(HANDOFF_NOTIFICATION, serviceNotification(context, false, false, false, false, task, false))
            } else notifications.cancel(HANDOFF_NOTIFICATION)
        }
        fun enabled(context: Context) = context.getSharedPreferences("prism_service", MODE_PRIVATE).getBoolean("resident", false)
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    private var operation: String? = null
    private var operationId: String? = null
    private data class Command(val action: String, val prompt: String, val temporary: Boolean,
                               val submission: String?, val taskId: String?, val attempt: Int, val modelsResult: ResultReceiver?)
    private var waiting: Command? = null
    private val taskPower by lazy { TaskExecutionPower(this) }
    private val scheduling = SchedulingClock()
    private var heartbeat: Job? = null
    private var refresh: Job? = null
    private var interrupting: Job? = null
    private var idleWatch: Job? = null
    private var retryMillis = 1_000L
    private var retrying = false
    private var resident = false
    private var isForeground = false
    private var latestStartId = 0
    @Volatile private var destroyed = false
    private val hostLock = Any()
    @Volatile private var host: Host? = null

    private class Host(val tools: PhoneToolsServer, val client: CodexSession) : AutoCloseable {
        override fun close() { try { client.close() } finally { tools.close() } }
    }
    private val providers by lazy { ProviderSettings(this) }
    private val agentProfiles by lazy { AgentProfiles(this) }
    @Volatile private var activeCodex: CodexSession? = null
    private val runtime by lazy { LinuxRuntime(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PrismState.load(this)
        resident = enabled(this)
        PrismState.update { it.copy(resident = resident) }
        serviceScope.launch { PrismState.changes.collect { TaskIsland.refresh(applicationContext, it) } }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Prism 任务", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        return dispatchServiceStart(intent?.action, resident, {
            if (!ensureForeground()) {
                PrismState.finishSubmission(intent?.getStringExtra(EXTRA_SUBMISSION), false)
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra<ResultReceiver>(EXTRA_MODELS_RESULT)?.send(0, null)
                return START_NOT_STICKY
            }
        }) { handleStart(intent) }
    }

    private fun handleStart(intent: Intent?): Int {
        val action = intent?.action
        if (action == CLOSE_TASK && intent != null) {
            val task = PrismState.changes.value.task
            if ((work == null || operation == WARM) && task != null && task.phase.canReply &&
                task.matches(intent.getStringExtra(EXTRA_TASK_ID), intent.getIntExtra(EXTRA_ATTEMPT, -1))) {
                changeAttempt(task) { it.copy(phase = TaskPhase.COMPLETED, note = "用户确认已办妥。") }
                status("已按你的确认结束任务。")
                if (resident) publish() else getSystemService(NotificationManager::class.java).cancel(HANDOFF_NOTIFICATION)
            }
            if (work == null) settle()
            return restartMode()
        }
        if (action == ENABLE || action == DISABLE) {
            resident = action == ENABLE
            getSharedPreferences("prism_service", MODE_PRIVATE).edit().putBoolean("resident", resident).apply()
            ResidentRecents.sync(this, resident)
            PrismState.update { it.copy(resident = resident) }
        }
        if (action == null || action == ENABLE || action == DISABLE || action == RESTORE_REPLY) {
            if (resident) publish()
            if (work == null) settle()
            else if (operation == WARM && waiting == null && (!resident || !selectedCodex())) work?.cancel()
            else publish()
            return restartMode()
        }
        if (action == STOP) {
            val stop = requireNotNull(intent)
            val attempt = if (stop.hasExtra(EXTRA_ATTEMPT)) stop.getIntExtra(EXTRA_ATTEMPT, -1) else null
            if (!PrismState.changes.value.acceptsStop(stop.getStringExtra(EXTRA_OPERATION), stop.getStringExtra(EXTRA_TASK_ID), attempt)) {
                if (work == null) settle()
                return restartMode()
            }
            val job = work
            if (job == null) settle() else if (interrupting?.isActive != true && operation != WARM) {
                status("正在停止…")
                host?.tools?.endTask()
                val client = activeCodex
                if (client == null) job.cancel()
                else {
                    interrupting = serviceScope.launch(start = CoroutineStart.LAZY) {
                        interruptAndStop(job) { client.cancel() }
                    }
                    interrupting!!.start()
                }
            }
            return restartMode()
        }
        if (action !in setOf(PREPARE, LOGIN, MODELS, RUN, RESUME, NOTIF_TASK, NOTIF_RESUME, NOTIF_ACTION_DONE)) {
            if (work == null) settle()
            return restartMode()
        }
        val incoming = requireNotNull(intent)
        val continuation = action == NOTIF_RESUME || action == NOTIF_ACTION_DONE
        val remote = action == NOTIF_TASK || continuation
        val prompt = if (action == NOTIF_ACTION_DONE) "我已完成页面提示的操作，请重新核对当前页面后继续。"
        else if (remote)
            RemoteInput.getResultsFromIntent(incoming)?.getCharSequence(TASK_INPUT)?.toString().orEmpty().trim()
        else incoming.getStringExtra(PROMPT).orEmpty().trim()
        val current = PrismState.changes.value.task
        val id = incoming.getStringExtra(EXTRA_TASK_ID)
        val attempt = incoming.getIntExtra(EXTRA_ATTEMPT, -1)
        if (remote && (prompt.length !in 1..32_000 || getSystemService(KeyguardManager::class.java).isDeviceLocked ||
                action == NOTIF_TASK && (!resident || current?.phase?.canReply == true) ||
                continuation && (current == null || !current.matches(id, attempt) || !current.phase.canReply) ||
                action == NOTIF_ACTION_DONE && current?.phase != TaskPhase.ACTION)) {
            if (work == null) settle()
            return restartMode()
        }
        val requested = when { continuation -> RESUME; action == NOTIF_TASK -> RUN; else -> requireNotNull(action) }
        val temporary = action == RUN && incoming.getBooleanExtra("temporary", false)
        if (continuation) {
            if (!PrismState.enqueue(this, TaskReply(requireNotNull(id), attempt, prompt)))
                Toast.makeText(this, "已有答复或任务已变化，请在首页核对。", Toast.LENGTH_SHORT).show()
            if (work == null) settle()
        } else {
            val token = incoming.getStringExtra(EXTRA_SUBMISSION)
            @Suppress("DEPRECATION")
            val receiver = if (requested == MODELS) incoming.getParcelableExtra<ResultReceiver>(EXTRA_MODELS_RESULT) else null
            val command = Command(requested, prompt, temporary, token,
                if (token == null) current?.id else id, if (token == null) current?.attempt ?: -1 else attempt, receiver)
            when {
                work == null -> if (!runCommand(command)) settle()
                waiting == null && operation == WARM -> waiting = command
                else -> reject(command, "已有任务在执行，请在完成后提交。")
            }
        }
        return restartMode()
    }

    private fun restartMode() = if (resident) START_STICKY else START_NOT_STICKY

    private fun reject(command: Command, message: String) {
        command.modelsResult?.send(0, null)
        PrismState.finishSubmission(command.submission, false)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun runCommand(command: Command): Boolean {
        val current = PrismState.changes.value.task
        if (command.action in setOf(RUN, RESUME) &&
            (command.taskId != current?.id || command.attempt != (current?.attempt ?: -1))) {
            reject(command, "任务轮次已变化，请核对后重新提交。")
            return false
        }
        startWork(command.action, command.prompt, temporary = command.temporary, submission = command.submission, modelsResult = command.modelsResult)
        return true
    }

    private fun startWork(action: String, prompt: String = "", queued: TaskReply? = null, temporary: Boolean = false,
                          submission: String? = null, modelsResult: ResultReceiver? = null) {
        if (!ensureForeground()) {
            PrismState.finishSubmission(submission, false)
            modelsResult?.send(0, null)
            return
        }
        idleWatch?.cancel()
        idleWatch = null
        retrying = false
        operation = action
        operationId = UUID.randomUUID().toString()
        val previousPhase = PrismState.changes.value.runtimePhase
        PrismState.update { if (action == WARM) it.copy(runtimePhase = RuntimePhase.PREPARING)
            else it.copy(busy = true, operationId = operationId, loginUrl = null, status = "正在准备本机运行环境…", runtimePhase = RuntimePhase.PREPARING) }
        publish()
        work = serviceScope.launch(start = CoroutineStart.LAZY) {
            var success = false
            val taskWork = action == RUN || action == RESUME
            try {
                if (taskWork) {
                    taskPower.acquire()
                    scheduling.reset(SystemClock.elapsedRealtime())
                    heartbeat = serviceScope.launch { while (isActive) { delay(4_000); checkScheduling() } }
                }
                withContext(Dispatchers.IO) { execute(action, prompt, queued, temporary, submission) }
                success = true
                PrismState.update { it.copy(runtimePhase = RuntimePhase.READY) }
            } catch (e: CancellationException) {
                PrismState.update { it.copy(runtimePhase = if (it.runtimePhase == RuntimePhase.RUNNING) RuntimePhase.READY else previousPhase) }
                if (action != WARM) interrupted("任务已停止，可以核对已有结果后继续。")
            } catch (e: Exception) {
                PrismState.update { it.copy(runtimePhase = RuntimePhase.FAILED) }
                interrupted((if (action == WARM) "驻留连接待重试 · " else "操作未完成 · ") + (e.message?.take(350) ?: e.javaClass.simpleName))
            } finally {
                // cancel() closes the shared Codex process even if its turn has already finished.
                // Keep ownership of this operation until both the turn and its interrupt have exited.
                withContext(NonCancellable) { interrupting?.join() }
                interrupting = null
                activeCodex = null
                modelsResult?.send(if (success) 1 else 0, null)
                PrismState.finishSubmission(submission, false)
                heartbeat?.cancel(); heartbeat = null
                if (taskWork) taskPower.release()
                if (!destroyed && action != WARM) PrismState.update { it.copy(busy = false, operationId = null, loginUrl = null, activeTaskId = null) }
                work = null
                operation = null
                operationId = null
                if (!destroyed) settle(afterAttempt = true)
            }
        }
        work!!.start()
    }

    /** Idle waits on the RPC reader's disconnect signal without polling the model. */
    private fun settle(afterAttempt: Boolean = false) {
        PrismState.queued(this)?.let { startWork(RESUME, it.text, it); return }
        // A persisted reply has priority. Keep the waiting command until the reply has finished.
        waiting?.let { next ->
            waiting = null
            if (runCommand(next)) return
        }
        if (!resident) {
            // Android may already have accepted another start not yet delivered to this instance.
            if (!stopSelfResult(latestStartId)) return
            idleWatch?.cancel()
            releaseHost()
            if (isForeground) stopForeground(STOP_FOREGROUND_REMOVE)
            isForeground = false
            showIdleNotification(this)
            return
        }
        if (!ensureForeground()) return
        if (!selectedCodex()) {
            idleWatch?.cancel()
            idleWatch = null
            retrying = false
            publish()
            return
        }
        if (idleWatch?.isActive == true) return
        val client = host?.client?.takeIf { it.connected }
        if (client == null && !afterAttempt) { startWork(WARM); return }
        retrying = client == null
        publish()
        idleWatch = serviceScope.launch {
            if (client != null) {
                retryMillis = 1_000L
                client.awaitDisconnect()
                PrismState.update { it.copy(runtimePhase = RuntimePhase.PREPARING, status = "本机连接已中断，正在准备重连。") }
                retrying = true
                publish()
            }
            delay(retryMillis)
            retryMillis = (retryMillis * 2).coerceAtMost(60_000L)
            idleWatch = null
            startWork(WARM)
        }
    }

    private fun sessionHost(): Host = synchronized(hostLock) {
        check(!destroyed)
        host?.let { if (!it.client.isClosed) return it else it.close() }
        val tools = PhoneToolsServer(this)
        try {
            tools.start()
            val client = CodexSession({ runtime.startAppServer(tools.url, tools.token) }, {}, ::status, onLimits = { limits ->
                val windows = buildJsonArray {
                    for (name in listOf("primary", "secondary")) {
                        val item = limits[name] as? JsonObject ?: continue
                        val mins = (item["windowDurationMins"] as? JsonPrimitive)?.intOrNull ?: continue
                        val pct = (item["usedPercent"] as? JsonPrimitive)?.intOrNull ?: continue
                        addJsonObject { put("mins", mins); put("pct", pct.coerceIn(0, 100))
                            (item["resetsAt"] as? JsonPrimitive)?.longOrNull?.let { put("reset", it) } }
                    }
                }
                if ((limits["limitId"] as? JsonPrimitive)?.contentOrNull in setOf(null, "codex"))
                    PrismState.update { it.copy(rateWindows = windows) }
            })
            Host(tools, client).also { host = it }
        } catch (failure: Throwable) { tools.close(); throw failure }
    }

    private suspend fun execute(action: String, prompt: String, queued: TaskReply?, temporary: Boolean, submission: String?) {
        val preference = getSharedPreferences("prism_service", MODE_PRIVATE).getString("effort", null)?.takeIf(phoneEfforts::contains)
        fun activate(task: TaskRecord) {
            PrismState.update { it.copy(activeTaskId = task.id) }
            PrismState.finishSubmission(submission, true)
            FileTools(this).attachPending(task.id)
            progress(task, "已接收，正在准备运行环境")
        }
        // Claim persisted replies before connecting, so a failed connection cannot replay one forever.
        val resumed = if (action != RESUME) null else {
            val task = if (queued != null) PrismState.claim(this, queued, preference) ?: return
            else requireNotNull(PrismState.changes.value.task) { "没有可继续的任务" }
                .continueWith(prompt, preference).also { PrismState.saveTask(this, it) }
            task.also(::activate)
        }
        if (action == RUN) require(prompt.isNotBlank()) { "请先输入任务" }
        val agentId = resumed?.agentId ?: agentProfiles.selectedId
        val selected = agentProfiles.model(agentId, providers.selected())
        if (action == RUN && agentId != DEFAULT_AGENT && selected.provider != "gemini") require(selected.model in providers.models(selected.provider)) {
            "此智能体使用的模型已移除，请在自定义智能体中重新选择。"
        }
        val provider = when (action) { RUN -> selected.provider; RESUME -> requireNotNull(resumed).provider
            WARM -> selected.provider; else -> "chatgpt" }
        val model = resumed?.model ?: selected.model
        val usingCodex = provider == "chatgpt"
        if (action == WARM && !usingCodex) { status("本机已待命，可以输入任务。"); return }
        if (usingCodex) runtime.prepare(::status)
        if (action == PREPARE) { status("运行环境已准备好，可以登录 ChatGPT。"); return }
        val wroteFile = AtomicBoolean(false)
        val completion = AtomicReference<String?>()
        val runner = sessionHost()
        val server = runner.tools
        val client = runner.client
        if (usingCodex) activeCodex = client
        currentCoroutineContext().ensureActive()
        val signedIn = if (usingCodex) client.connect().also { signed ->
            PrismState.update { it.copy(signedIn = signed, rateWindows = if (signed) it.rateWindows else JsonArray(emptyList())) }
        } else false
        val externalApi = if (provider !in setOf("chatgpt", "gemini")) {
            val connection = providers.connection(provider) ?: error("请先在模型提供商中配置此账号。")
            if (provider == "custom") ProviderApi(connection, providers.customOptions(model, connection))
            else ProviderApi(connection)
        } else null
        val apiRoute = if (provider == "custom") requireNotNull(externalApi).connection.let {
            it.protocol + "|" + it.baseUrl
        } else ""
        if (resumed != null && provider == "custom") check(resumed.apiRoute == apiRoute) {
            "自定义接口地址或协议已变更，请恢复原配置，或在对话栏重新选择模型并确认切换。"
        }
        val google = if (provider == "gemini") GoogleSubscription(this) else null
        val googleRoute = google?.let {
            val available = try { it.models() } catch (_: GoogleSignInRequired) {
                error("请先在 Google Gemini 官方订阅页面完成登录。")
            }
            if (providers.setModels("gemini", available)) PrismState.update { s -> s.copy(catalogVersion = s.catalogVersion + 1) }
            GoogleModelCatalog(available).resolve(model, preference)
        }
        val effectiveModel = googleRoute?.model ?: model
        val effort = googleRoute?.effort ?: externalApi?.effortFor(model) ?: taskEffort(provider, preference)
        if (action == MODELS) {
            providers.setCodexModels(client.models())
            PrismState.update { it.copy(catalogVersion = it.catalogVersion + 1, status = "已获取 ChatGPT 模型列表。") }
            return
        }
        val task = if (action != RUN) {
            if (resumed != null && (resumed.model != effectiveModel || resumed.effort != effort)) {
                changeAttempt(resumed) { it.copy(model = effectiveModel, effort = effort) }
                resumed.copy(model = effectiveModel, effort = effort)
            } else resumed
        } else {
            currentCoroutineContext().ensureActive()
            newRun(signedIn || !usingCodex, prompt, temporary, effort).copy(
                provider = provider, model = effectiveModel, apiRoute = apiRoute, agentId = agentId,
                initialPresets = AgentContext(this).settings(agentId).presets).also {
                PrismState.saveTask(this, it)
                activate(it)
            }
        }
        try {
            if (task != null) server.beginTask(task.id, task.prompt == QQ_DIGEST, agentId = task.agentId,
                calendar = { eventId -> changeAttempt(task) { it.copy(eventId = eventId) } },
                deleted = { eventId -> changeAttempt(task) {
                    if (it.eventId == eventId) it.copy(eventId = 0) else it
                } },
                artifact = { wroteFile.set(true); if (PrismState.changes.value.task?.matches(task.id, task.attempt) == true)
                    status("文件已保存，可从任务下方打开。") },
                waiting = { mode, reason, request ->
                    changeAttempt(task) { it.copy(phase = when (mode) {
                        "review" -> TaskPhase.REVIEW; "action" -> TaskPhase.ACTION; else -> TaskPhase.INPUT
                    },
                        note = reason, inputRequest = request, lastStep = "已暂停手机操作", progressAt = System.currentTimeMillis()) }
                    status(reason)
                    refreshNotification()
                },
                completed = { summary ->
                    if (task.prompt == CALENDAR_TEST && (PrismState.changes.value.task?.eventId ?: 0) <= 0)
                        throw ToolProblem("请先核对日历回读结果，再报告完成。")
                    if (task.prompt == QQ_DIGEST && !FileTools(this).filesFor(task.id).any { it.isArtifact })
                        throw ToolProblem("请先生成并核对本任务的摘要文件。")
                    completion.set(summary)
                },
                progress = { progress(task, stepLabel(it), tool = it) }, checkScheduling = ::checkScheduling,
                failed = { name, needsAction ->
                    progress(task, if (needsAction) "需要你在手机上操作" else "工具返回错误", tool = name, ok = false)
                },
            )
            if (action == WARM) {
                val unfinished = PrismState.changes.value.task?.finished == false
                status(if (unfinished) "Linux 已就绪。可从侧栏打开当前任务，查看进度并续办。"
                    else if (signedIn) "Linux 已就绪，可以从首页或驻留通知输入任务。"
                    else "Linux 已就绪。在控制中心的模型提供商页面登录 ChatGPT。")
                return
            }
            if (action == LOGIN) {
                if (!signedIn) client.login { url ->
                    PrismState.update { it.copy(loginUrl = url, status = "请在手机浏览器完成官方登录，然后返回 Prism。") }
                }
                val loginStatus = "已通过 ChatGPT 账号登录（" + (client.safePlanLabel ?: "未返回套餐名") + "）。"
                PrismState.update { it.copy(signedIn = true, loginUrl = null, status = loginStatus) }
                try {
                    providers.setCodexModels(client.models())
                    PrismState.update { it.copy(catalogVersion = it.catalogVersion + 1) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status(loginStatus + "模型列表暂未更新，可在提供商页面重试。")
                }
            } else {
                if (usingCodex) requireTaskLogin(signedIn)
                val current = requireNotNull(task)
                val taskFiles = FileTools(this).filesFor(current.id)
                val context = AgentContext(this)
                val config = context.settings(current.agentId)
                val instructions = config.instructions(current)
                val rules = context.messageRules(current.agentId)
                val outgoing = current.copy(prompt = rules.transform(current.prompt, "send"),
                    followUp = rules.transform(current.followUp, "send"),
                    previousTurns = current.previousTurns.map { it.copy(input = rules.transform(it.input, "send")) })
                require(if (action == RESUME) current.followUp.isBlank() || outgoing.followUp.isNotBlank() else outgoing.prompt.isNotBlank()) {
                    "正则转换后的本轮请求为空，请修改规则。"
                }
                val replay = provider == "custom" || (externalApi == null && current.thread.isBlank())
                val input = if (action == RESUME) outgoing.continuationPrompt(
                    taskFiles.filter { it.isArtifact }.map { it.name }, replay, externalApi?.options?.contextLimit)
                    else outgoing.prompt
                val direct = replyOutput { current }
                val filtered = if (rules.hasReceive) FilteredReply(rules, direct) else null
                var partialNavigation = false
                try {
                    PrismState.update { it.copy(runtimePhase = RuntimePhase.RUNNING) }
                    // Resolve explicit skill mentions only from user-authored messages.
                    val skillPrompt = (listOf(current.prompt) + current.earlierReplies + current.followUp).joinToString("\n")
                    val skills = selectSkills(skillPrompt, SkillBook(this).allSkills, taskFiles.map { it.name })
                    val onThread: (String) -> Unit = { id ->
                        changeAttempt(current) { it.withThread(id, threadScopedUsage = usingCodex) }
                    }
                    val onText = filtered ?: direct
                    val onUsage: (JsonObject) -> Unit = { usage ->
                        changeAttempt(current) { it.withUsage(usage) }
                    }
                    val (bundled, custom) = skills.partition { it.builtIn }
                    val preferences = getSharedPreferences("prism_service", MODE_PRIVATE).getString("assistant_instructions", "").orEmpty()
                    val userInput = buildString {
                        append(config.background(current, action == RUN || current.thread.isBlank() || externalApi != null) {
                            PrismState.history(this@PrismService)
                        })
                        if (preferences.isNotBlank()) append("用户的常用偏好（仅在适用于当前请求时采用）：")
                            .append(JsonPrimitive(preferences)).append("\n\n")
                        for (skill in custom) append("用户选择的自定义技能 ").append(skill.name).append("：\n")
                            .append(skill.markdown).append("\n\n")
                        if (isNotEmpty()) append("本轮用户请求：\n")
                        append(input)
                    }
                    val skillText = bundled.joinToString("\n\n") { it.markdown }
                    when {
                        externalApi != null -> {
                            val context = if (action != RESUME || replay) userInput else buildString {
                                append(userInput)
                                append("\n\n此前对话（供核对）：\n")
                                append(outgoing.previousTurns.takeLast(12).joinToString("\n") {
                                    "用户：" + it.input.take(1200) + "\nPrism：" + it.output.take(2400) })
                            }
                            externalApi.run(current.model, (PHONE_INSTRUCTIONS + instructions + "\n\n" + skillText).trimEnd(), context, JsonArray(phoneTools), server.localCaller(),
                                onText) { usage -> onUsage(addPriorApiUsage(current.usage, usage)) }
                        }
                        google != null -> google.runTask(listOf(skillText, userInput).filter(String::isNotBlank).joinToString("\n\n"), requireNotNull(googleRoute),
                            current.thread.ifBlank { null }, server.url, server.token, onText, ::status, onThread, instructions) { usage ->
                            onUsage(addPriorApiUsage(current.usage, usage))
                        }
                        else -> client.runTask(userInput, current.thread.ifBlank { null }, bundled, current.effort,
                            current.model, onUsage, instructions, onText, recoveryPrefix = current.presetContext(), onThread = onThread)
                    }
                } catch (e: UnresolvedPhoneCalls) {
                    if (PrismState.changes.value.task?.phase?.canReply != true &&
                        !e.hasDeliveredDigest(current.prompt == QQ_DIGEST, wroteFile.get())) throw e
                    partialNavigation = true
                } finally {
                    filtered?.flush()
                }
                val hasFile = FileTools(this).filesFor(current.id).any { it.isArtifact }
                changeAttempt(current) {
                    it.afterReply(completion.get(), hasFile)
                }
                val latest = requireNotNull(PrismState.changes.value.task)
                status(when {
                    !latest.finished -> latest.phase.label + " · " + latest.note
                    partialNavigation -> "群摘要已保存。部分界面操作未成功，可打开 TXT 核对覆盖范围。"
                    hasFile -> "本任务有已保存的文件，可在下方打开。"
                    latest.eventId > 0 -> "已收到回复。此任务有已回读的日历事件，可以打开核对。"
                    else -> "已收到回复，可在输入框补充要求并继续。"
                })
            }
        } finally {
            server.endTask()
            if (task != null) changeAttempt(task) { it.copy(turnEndedAt = System.currentTimeMillis()) }
        }
    }

    private fun status(message: String) = PrismState.update { it.copy(status = message) }

    private fun replyOutput(target: () -> TaskRecord?): ReplyOutput = object : ReplyOutput {
        override fun invoke(text: String) = write(text, false)
        override fun newMessage(text: String) = write(text, true)
        private fun write(text: String, newMessage: Boolean) {
            val task = target() ?: return
            PrismState.changeTask(this@PrismService, task.id, newMessage) { latest ->
                if (latest.attempt == task.attempt) latest.appendReply(text, newMessage) else latest
            }
        }
    }

    private fun changeAttempt(task: TaskRecord, change: (TaskRecord) -> TaskRecord) =
        PrismState.changeTask(this, task.id, true) { if (it.attempt == task.attempt) change(it) else it }

    private fun progress(task: TaskRecord, step: String, tool: String? = null, ok: Boolean = true) {
        PrismState.progress(this, task.id, task.attempt, step, tool, ok)
        refreshNotification()
    }

    private fun interrupted(reason: String) {
        if (destroyed) return
        val state = PrismState.changes.value
        state.activeTaskId?.let { id -> PrismState.changeTask(this, id, true) {
            if (it.phase == TaskPhase.RUNNING) it.copy(phase = TaskPhase.PAUSED, note = reason) else it
        } }
        status(PrismState.changes.value.task?.takeIf { it.id == state.activeTaskId && it.phase.canReply }?.note ?: reason)
    }

    private fun checkScheduling() {
        if (!scheduling.check(SystemClock.elapsedRealtime())) return
        host?.tools?.invalidateObservations()
        val state = PrismState.changes.value
        if (state.task != null && state.activeTaskId == state.task.id && state.task.phase == TaskPhase.RUNNING) {
            val message = "调度恢复，需重新核对页面和上一步结果"
            status(message)
            progress(state.task, message)
        }
    }

    private fun refreshNotification() {
        serviceScope.launch {
            if (destroyed || operation == null || refresh?.isActive == true) return@launch
            refresh = serviceScope.launch { delay(250); if (!destroyed && operation != null) publish() }
        }
    }

    private fun selectedCodex() = agentProfiles.model(agentProfiles.selectedId, providers.selected()).provider == "chatgpt"

    private fun currentNotification(): android.app.Notification {
        val busy = operation != null && operation != WARM
        val state = PrismState.changes.value
        val taskWork = (operation == RUN || operation == RESUME) && state.activeTaskId != null
        return serviceNotification(this, resident, busy, host?.client?.connected == true || !selectedCodex(), retrying,
            state.task, taskWork, operationId)
    }

    private fun ensureForeground(): Boolean {
        if (isForeground) return true
        return try {
            startForeground(NOTIFICATION, currentNotification())
            isForeground = true
            getSystemService(NotificationManager::class.java).cancel(HANDOFF_NOTIFICATION)
            true
        } catch (e: IllegalStateException) {
            if (android.os.Build.VERSION.SDK_INT < 31 || e !is android.app.ForegroundServiceStartNotAllowedException) throw e
            if (stopSelfResult(latestStartId)) {
                resident = false
                PrismState.update { it.copy(resident = false, status = "系统暂时限制后台启动，请打开 Prism 后继续。") }
            }
            false
        }
    }

    private fun publish() {
        if (isForeground) getSystemService(NotificationManager::class.java).notify(NOTIFICATION, currentNotification())
    }

    private fun releaseHost() {
        val previous = synchronized(hostLock) { host.also { host = null } } ?: return
        previous.tools.endTask()
        Thread({ previous.close() }, "prism-session-shutdown").start()
    }

    override fun onDestroy() {
        if (PrismState.changes.value.activeTaskId != null) interrupted("运行服务已中断，已保留任务和最近进展。")
        waiting?.let { it.modelsResult?.send(0, null); PrismState.finishSubmission(it.submission, false) }
        destroyed = true
        taskPower.release()
        serviceScope.cancel()
        releaseHost()
        PrismState.update { it.copy(resident = false, busy = false, operationId = null, activeTaskId = null, loginUrl = null) }
        TaskIsland.serviceStopped(applicationContext)
        super.onDestroy()
    }
}

internal const val EXTRA_MODELS_RESULT = "prism_models_result"
internal const val EXTRA_SUBMISSION = "prism_submission"

internal inline fun <T> dispatchServiceStart(action: String?, resident: Boolean, publish: () -> Unit, dispatch: () -> T): T {
    when (action) {
        null -> if (resident) publish()
        PrismService.ENABLE, PrismService.RESTORE_REPLY, PrismService.NOTIF_TASK, PrismService.NOTIF_RESUME,
        PrismService.NOTIF_ACTION_DONE, PrismService.PREPARE, PrismService.LOGIN, PrismService.MODELS, PrismService.RUN, PrismService.RESUME -> publish()
    }
    return dispatch()
}

internal fun TaskRecord.withThread(id: String, threadScopedUsage: Boolean): TaskRecord =
    if (threadScopedUsage && thread.isNotBlank() && thread != id)
        copy(thread = id, usage = "", tokenDays = activityDays(), priorOutput = 0)
    else copy(thread = id)

private fun requireTaskLogin(signedIn: Boolean) {
    check(signedIn) { "请在控制中心选择「模型提供商」和「ChatGPT 官方订阅」，登录后继续任务。" }
}

internal fun newRun(signedIn: Boolean, prompt: String, temporary: Boolean, effort: String): TaskRecord {
    requireTaskLogin(signedIn)
    return TaskRecord(UUID.randomUUID().toString(), prompt, temporary = temporary,
        startedAt = System.currentTimeMillis(), effort = effort)
}

internal fun String.replyTail(): String {
    val cut = length - 48_000
    if (cut <= 0) return this
    val split = this[cut].isLowSurrogate() && this[cut - 1].isHighSurrogate()
    return substring(if (split) cut + 1 else cut)
}

internal fun TaskRecord.appendReply(text: String, newMessage: Boolean): TaskRecord {
    if (text.isEmpty()) return this
    val start = newMessage && reply.isNotEmpty()
    val prefix = if (start) reply + "\n\n" else reply
    val full = prefix + text
    val retained = full.replyTail()
    val drop = full.length - retained.length
    val boundaries = if (start) replyBreaks + prefix.length else replyBreaks
    return copy(reply = retained,
        replyBreaks = if (drop == 0) boundaries else boundaries.filter { it > drop }.map { it - drop },
        firstTextAt = firstTextAt.takeIf { it > 0 } ?: System.currentTimeMillis())
}

internal class SchedulingClock(private val maxGap: Long = 18_000) {
    private var last: Long? = null
    @Synchronized fun reset(now: Long) { last = now }
    @Synchronized fun check(now: Long): Boolean {
        val previous = last
        if (previous == null || now > previous) last = now
        return previous != null && now - previous > maxGap
    }
}

internal fun stepLabel(tool: String) = when (tool) {
    "wait_for_user" -> "已请求用户接手"
    "ask_user", "memory_delete" -> "已请求用户答复"
    "save_skill" -> "已保存自定义技能"
    "memory_write" -> "已保存并核对记忆"
    "memory_list", "memory_read" -> "已查询记忆"
    "recent_chats", "conversation_search", "conversation_read" -> "已查询历史对话"
    "create_chart" -> "已生成图表文件"
    "eval_javascript" -> "已运行本机计算"
    "get_screen_time" -> "已查询应用使用时间"
    "text_to_speech" -> "已请求朗读"
    "get_speech_status" -> "已查询朗读状态"
    "stop_speech" -> "已停止朗读"
    "finish_task" -> "已报告任务完成"
    "read_screen" -> "已读取当前页面"
    "capture_screen" -> "已取得页面截图"
    "save_current_screenshot" -> "截图已保存到相册并校验"
    "open_app", "wait_for_app" -> "已核对前台应用"
    "tap_point", "tap_element", "long_press_point", "long_press_element" -> "已发出点击或长按操作"
    "set_text", "type_focused_text" -> "已请求输入文字，等待读屏核对"
    "scroll", "swipe_screen" -> "已滑动页面"
    "write_artifact" -> "成果文件已保存"
    else -> "已调用 $tool"
}

/** Let the server interrupt the live turn before cancellation releases its protocol listener. */
internal suspend fun interruptAndStop(work: Job, interrupt: suspend () -> Unit) {
    try {
        withTimeoutOrNull(5_500) { interrupt() }
    } catch (_: Exception) {
        // The child may already have closed its pipe. Local cancellation still releases the run.
    } finally {
        work.cancel()
    }
}

internal fun addPriorApiUsage(previous: String, update: JsonObject): JsonObject {
    val before = previous.usageCounters()?.get("total") as? JsonObject ?: return update
    val current = update["total"] as? JsonObject ?: return update
    return JsonObject(update + ("total" to buildJsonObject {
        for (name in before.keys + current.keys) {
            val a = (before[name] as? JsonPrimitive)?.longOrNull ?: 0L
            val b = (current[name] as? JsonPrimitive)?.longOrNull ?: 0L
            put(name, a + b)
        }
    }))
}
