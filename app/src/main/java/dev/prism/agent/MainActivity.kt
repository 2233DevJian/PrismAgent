package dev.prism.agent

import android.Manifest
import android.app.Activity
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.util.Rational
import android.content.ComponentName
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.provider.CalendarContract
import android.view.View
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.*
import dev.prism.agent.runtime.sha256Hex
import dev.prism.agent.session.PHONE_EFFORT
import dev.prism.agent.session.phoneEfforts
import dev.prism.agent.session.PHONE_MODEL
import dev.prism.agent.session.ProviderApi
import dev.prism.agent.session.ProviderSettings
import dev.prism.agent.session.CustomModelOptions
import dev.prism.agent.session.ProviderAccountDialog
import dev.prism.agent.session.GoogleSubscription
import dev.prism.agent.session.GoogleSignInRequired
import dev.prism.agent.tools.FileTools
import dev.prism.agent.tools.ContextTools
import dev.prism.agent.skills.SkillBook
import dev.prism.agent.tools.PrismFile
import dev.prism.agent.tools.ShareImportActivity
import dev.prism.agent.tools.FolderTools
import dev.prism.agent.tools.SystemTools
import dev.prism.agent.tools.ToolProblem
import dev.prism.agent.tools.ToolFamily
import kotlinx.serialization.json.*
import kotlinx.coroutines.*

internal enum class ChatAction { NEW, ATTACH, RESUME, CLOSE_TASK, EVENT }

private const val CREATE_CHAT_EXPORT = 20

internal fun followUpDraft(owner: String?, taskId: String?, text: String): String =
    if (owner != null && owner == taskId) text else ""

class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var home: OpticalHome
    private val motionRefresh by lazy { MotionRefresh(this, home.root) }
    private val workspace by lazy { WorkspaceSettings(this, folders) }
    private val agentProfiles by lazy { AgentProfiles(this) }
    private var pendingFolderAgent: String? = null
    private val agentContext by lazy { AgentContext(this) }
    private val updates by lazy { UpdateSettings(this, scope, ::publishWorkspace) }
    private var temporaryDraft = false
    private var newDraft = false
    private var removeDraftBack: (() -> Unit)? = null
    private var newText = ""
    private var followUpText = ""
    private var followUpOwner: String? = null
    private data class Submission(val token: String, val fresh: Boolean, val text: String)
    private var submission: Submission? = null
    private data class NewTaskConfirmation(val token: String, val id: String, val attempt: Int, val message: String, val temporary: Boolean)
    private var newTaskConfirmation: NewTaskConfirmation? = null
    private val fetchingModels = mutableSetOf<String>()
    private var customProbe: Job? = null
    private var enteringMini = false
    private val runOptions by lazy { getSharedPreferences("prism_service", MODE_PRIVATE) }
    private var onboarding = OnboardingProgress.done
    private val providers by lazy { ProviderSettings(this) }
    private val google by lazy { GoogleSubscription(this) }
    private var googleJob: Job? = null
    private var googleSignedIn: Boolean? = null
    private var googleStatus = ""
    private var apkDigest: String? = null
    private var readingApkDigest = false
    private var seenCatalogVersion = -1
    private var seenSkillGeneration = SkillBook.generation
    private val documents by lazy { FileTools(applicationContext) }
    private val folders by lazy { FolderTools(applicationContext, documents) }
    private val extensions: ExtensionSettings by lazy {
        ExtensionSettings(this, scope, ::publishWorkspace, { home.send("extensionResult", it) }, ::insertSkill)
    }
    private var lastTaskId: String? = null
    private var lastVisibleTaskId: String? = null
    private var lastWorkspaceProvider: String? = null
    private var fileRefresh: Job? = null
    private var importing = false
    private var exportingChats = false
    private var lastOpened: String? = null
    private var foreground = false
    private var externalUi = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val theme = nativeTheme(this)
        setTheme(theme)
        super.onCreate(savedInstanceState)
        val dark = theme == android.R.style.Theme_Material_NoActionBar
        onboarding = OnboardingProgress.load(this, runOptions)
        PrismState.load(this)
        if (PrismState.changes.value.runtimePhase == RuntimePhase.IDLE) scope.launch {
            val ready = withContext(Dispatchers.IO) { runCatching { dev.prism.agent.runtime.LinuxRuntime(applicationContext).ready }.getOrDefault(false) }
            if (ready) PrismState.update { if (it.runtimePhase == RuntimePhase.IDLE) it.copy(runtimePhase = RuntimePhase.READY) else it }
        }
        home = OpticalHome(this, onboarding, ::opticalAction)
        extensions.pickerRequest = savedInstanceState?.getString("skillPickerRequest")
        pendingFolderAgent = savedInstanceState?.getString("pendingFolderAgent")
        temporaryDraft = savedInstanceState?.getBoolean("temporaryDraft") ?: false
        val root = FrameLayout(this)
        val page = FrameLayout(this)
        page.addView(home.root, FrameLayout.LayoutParams(-1, -1))
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        page.setOnApplyWindowInsetsListener { v, ins ->
            val edges = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = ins.getInsets(WindowInsets.Type.ime()).bottom
            v.setPadding(0, 0, 0, keyboard)
            val scale = resources.displayMetrics.density
            home.publish("safeInsets", buildJsonObject {
                put("top", edges.top / scale); put("left", edges.left / scale); put("right", edges.right / scale)
                put("bottom", (edges.bottom - keyboard).coerceAtLeast(0) / scale)
            })
            ins
        }
        root.addView(page)
        setContentView(root)
        applyWindowAppearance(dark)
        val drafts = getPreferences(MODE_PRIVATE)
        newDraft = savedInstanceState?.getBoolean("newDraft") ?: drafts.getBoolean("newDraft", false)
        if (PrismState.changes.value.task == null) newDraft = true
        newText = savedInstanceState?.getString("newText") ?: drafts.getString("newText", "").orEmpty()
        followUpText = savedInstanceState?.getString("followUpText") ?: drafts.getString("followUpText", "").orEmpty()
        val currentTaskId = PrismState.changes.value.task?.id
        followUpOwner = savedInstanceState?.getString("followUpOwner") ?: drafts.getString("followUpOwner", currentTaskId)
        if (savedInstanceState == null) {
            val visible = drafts.getString("resident_draft", null) ?: if (newDraft) newText else followUpText
            setDraft(if (newDraft) visible else followUpDraft(followUpOwner, currentTaskId, visible))
            drafts.edit().remove("resident_draft").remove("newDraft").remove("newText").remove("followUpText").remove("followUpOwner").apply()
        }
        savedInstanceState?.getString("submissionToken")?.let { token ->
            if (PrismState.changes.value.submission?.token == token)
                submission = Submission(token, savedInstanceState.getBoolean("submissionFresh"), savedInstanceState.getString("submissionText").orEmpty())
        }
        lastTaskId = PrismState.changes.value.task?.id
        savedInstanceState?.getString("visibleDraft")?.let { setDraft(if (newDraft) it else followUpDraft(followUpOwner, currentTaskId, it)) }
        // onResume publishes the initial permission, folder and catalog snapshot.
        seenCatalogVersion = PrismState.changes.value.catalogVersion
        scope.launch { PrismState.changes.collect { render(it) } }
        scope.launch { FileTools.changes.collect { refreshFiles() } }
        if (savedInstanceState == null) focusNotificationPrompt(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        focusNotificationPrompt(intent)
        if (hasWindowFocus()) openRequestedWindow()
    }

    private fun focusNotificationPrompt(intent: Intent) {
        if (intent.action == VIEW_HANDOFF) {
            intent.action = null
            val task = PrismState.changes.value.task
            if (task?.matches(intent.getStringExtra(EXTRA_TASK_ID), intent.getIntExtra(EXTRA_ATTEMPT, -1)) == true) {
                switchDraft(false)
                home.send("showConversation", JsonNull)
            }
            return
        }
        if (intent.action != COMPOSE_TASK) return
        intent.action = null
        if (!PrismState.changes.value.busy && PrismState.changes.value.task?.phase?.canReply != true) switchDraft(true)
        focusPrompt()
    }

    private fun focusPrompt() {
        home.focus()
    }

    private fun setDraft(value: String) = home.setText(value)

    private fun switchDraft(fresh: Boolean) {
        if (newDraft != fresh) {
            val taskId = PrismState.changes.value.task?.id
            if (newDraft) newText = home.draft else {
                followUpText = home.draft
                followUpOwner = taskId
            }
            newDraft = fresh
            setDraft(if (fresh) newText else followUpDraft(followUpOwner, taskId, followUpText))
        }
        render(PrismState.changes.value)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean("newDraft", newDraft)
        out.putString("newText", newText)
        out.putString("followUpText", followUpText)
        out.putString("followUpOwner", if (newDraft) followUpOwner else PrismState.changes.value.task?.id)
        out.putString("visibleDraft", home.draft)
        extensions.pickerRequest?.let { out.putString("skillPickerRequest", it) }
        pendingFolderAgent?.let { out.putString("pendingFolderAgent", it) }
        out.putBoolean("temporaryDraft", temporaryDraft)
        submission?.let {
            out.putString("submissionToken", it.token)
            out.putBoolean("submissionFresh", it.fresh)
            out.putString("submissionText", it.text)
        }
    }

    @Deprecated("Platform back navigation")
    override fun onBackPressed() {
        if (home.overlay) home.back() else if (newDraft && PrismState.changes.value.task != null) leaveDraft() else super.onBackPressed()
    }

    private fun leaveDraft() {
        if (home.root.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true)
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(home.root.windowToken, 0)
        else switchDraft(false)
    }

    override fun onResume() {
        super.onResume()
        extensions.refresh()
        if (!onboarding.active) updates.check()
        foreground = true
        TaskIsland.editor(this, true)
        externalUi = false
        if (PrismService.enabled(this) && !PrismState.changes.value.resident) start(PrismService.ENABLE)
        else if (!PrismState.changes.value.busy && PrismState.queued(this) != null) start(PrismService.RESTORE_REPLY)
        publishWorkspace()
        ResidentRecents.sync(this, PrismService.enabled(this))
        refreshFiles()
        render(PrismState.changes.value)
    }

    override fun onPause() {
        foreground = false
        motionRefresh.stop()
        TaskIsland.editor(this, false, enteringMini || isInPictureInPictureMode,
            leaving = !onboarding.active && !externalUi && !importing && !isChangingConfigurations &&
                getSystemService(android.os.PowerManager::class.java).isInteractive)
        super.onPause()
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (foreground && ::home.isInitialized) motionRefresh.interaction()
        return super.dispatchTouchEvent(event)
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!prepareCrossAppWindow()) foldResidentActivity()
    }
    override fun onStop() { super.onStop(); foldResidentActivity() }

    private fun foldResidentActivity(): Boolean {
        if (onboarding.active || isFinishing || isChangingConfigurations || isInMultiWindowMode || enteringMini || externalUi || importing || !isTaskRoot) return false
        if (!getSystemService(android.os.PowerManager::class.java).isInteractive ||
            !ResidentRecents.shouldFold(this, PrismState.changes.value.resident)) return false
        val task = getSystemService(android.app.ActivityManager::class.java).appTasks.firstOrNull {
            runCatching { it.taskInfo.taskId == taskId && it.taskInfo.numActivities == 1 }.getOrDefault(false)
        } ?: return false
        val draft = home.draft
        getPreferences(MODE_PRIVATE).edit().putString("resident_draft", draft)
            .putString("newText", newText).putString("followUpText", followUpText)
            .putString("followUpOwner", if (newDraft) followUpOwner else PrismState.changes.value.task?.id)
            .putBoolean("newDraft", newDraft).apply()
        // HyperOS may still display the foreground task even with FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS.
        // Close just our own editor. The independently started service owns the running task.
        return runCatching { task.finishAndRemoveTask() }.isSuccess
    }

    @Deprecated("Uses the platform activity launch path")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        externalUi = true
        try { super.startActivityForResult(intent, requestCode, options) }
        catch (e: RuntimeException) { externalUi = false; throw e }
    }
    override fun onDestroy() { scope.cancel(); (home.root.parent as? android.view.ViewGroup)?.removeView(home.root); home.dispose(); super.onDestroy() }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        SystemTools.setForegroundActivity(this, hasFocus)
        if (hasFocus) openRequestedWindow()
    }

    private fun openRequestedWindow() {
        val request = intent
        if (request.action != OPEN_TASK_WINDOW) return
        request.action = null
        val state = PrismState.changes.value
        if (state.busy && state.task?.matches(request.getStringExtra(EXTRA_TASK_ID),
                request.getIntExtra(EXTRA_ATTEMPT, -1)) == true)
            window.decorView.post { if (hasWindowFocus() && !isFinishing) enterTaskWindow() }
    }

    internal fun prepareCrossAppWindow(): Boolean {
        if (enteringMini || isInPictureInPictureMode) return true
        if (isFinishing || externalUi || importing || !foreground || PrismState.changes.value.activeTaskId == null)
            return false
        // The service will draw the island on pause. Do not pin or background the editor
        // before launching the requested app (Android restricts background launches).
        if (TaskIsland.automatic(this)) return true
        return runOptions.getInt("launch_mode", 0) == 0 &&
            runOptions.getBoolean("cross_app_window", ResidentRecents.xiaomiDevice) && enterSystemPip()
    }

    /** Tool intents can leave Prism before onUserLeaveHint, including SET_ALARM and SHOW_ALARMS. */
    internal fun launchAgentActivity(intent: Intent) {
        if (prepareCrossAppWindow()) {
            // The handler must open outside the editor's pinned task, even if it is a trampoline.
            super.startActivityForResult(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), -1, null)
        } else {
            startActivity(intent)
        }
    }

    private fun enterTaskWindow(): Boolean {
        if (TaskIsland.open(this)) {
            moveTaskToBack(true)
            return true
        }
        return enterSystemPip()
    }

    private fun enterSystemPip(): Boolean {
        enteringMini = true
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        val state = PrismState.changes.value
        state.task?.takeIf { it.phase == TaskPhase.RUNNING && state.activeTaskId == it.id }?.let { task ->
            val stop = Intent(this, PrismService::class.java).setAction(PrismService.STOP)
                .setData(Uri.Builder().scheme("prism").authority("pip-stop").appendPath(task.id).appendPath(task.attempt.toString()).build())
                .putExtra(EXTRA_TASK_ID, task.id).putExtra(EXTRA_ATTEMPT, task.attempt)
            val pending = android.app.PendingIntent.getService(this, 8, stop, android.app.PendingIntent.FLAG_IMMUTABLE)
            params.setActions(listOf(android.app.RemoteAction(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stop),
                "停止任务", "停止并保留进度", pending)))
        }
        val opened = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            runCatching { enterPictureInPictureMode(params.build()) }.getOrDefault(false)
        if (!opened) {
            enteringMini = false
            Toast.makeText(this, "系统未允许任务小窗。可在系统应用信息中查看画中画权限。", Toast.LENGTH_LONG).show()
        }
        return opened
    }

    override fun onPictureInPictureModeChanged(inPip: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(inPip, config)
        if (inPip) motionRefresh.stop()
        enteringMini = false
        home.publish("pip", JsonPrimitive(inPip))
    }

    @Deprecated("Uses the platform picker for this Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CREATE_CHAT_EXPORT) {
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null) exportingChats = false
            else saveChatExport(uri)
            return
        }
        if (requestCode == ExtensionSettings.PICK_SKILL) {
            extensions.picked(resultCode, data?.data)
            return
        }
        if (requestCode == 8 || requestCode == 88) {
            val owner = if (requestCode == 88) pendingFolderAgent else GLOBAL_FOLDERS
            pendingFolderAgent = null
            val uri = data?.data
            if (resultCode != RESULT_OK || uri == null || owner == null) return
            try {
                folders.add(owner, uri, data.flags)
                toast(if (owner == GLOBAL_FOLDERS) "已添加全局授权文件夹" else "已添加智能体专属文件夹")
            } catch (e: IllegalArgumentException) {
                toast(e.message ?: "请重新选择文件夹。")
            } catch (_: Exception) { toast("未能保存文件夹授权，请重新选择。") }
            publishWorkspace()
            return
        }
        if (requestCode != 7 || resultCode != RESULT_OK || data == null) return
        val uris = buildSet {
            data.data?.let { add(it) }
            data.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { add(it) } }
        }
        val taskId = PrismState.changes.value.activeTaskId
        importing = true
        render(PrismState.changes.value)
        scope.launch {
            try {
                for (uri in uris) try {
                    withContext(Dispatchers.IO) { documents.importUri(uri, taskId) }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Toast.makeText(this@MainActivity, e.message ?: "附件导入失败", Toast.LENGTH_LONG).show()
                }
            } finally {
                importing = false
                render(PrismState.changes.value)
                refreshFiles()
            }
        }
    }

    private fun refreshFiles() {
        fileRefresh?.cancel()
        val taskId = PrismState.changes.value.task?.id
        fileRefresh = scope.launch {
            val (waiting, files) = try {
                withContext(Dispatchers.IO) { documents.pendingFiles() to taskId?.let { documents.filesFor(it) }.orEmpty() }
            } catch (e: ToolProblem) {
                home.showFiles(emptyList(), emptyList()) {}
                Toast.makeText(this@MainActivity, e.message, Toast.LENGTH_LONG).show()
                return@launch
            }
            home.showFiles(waiting, files) { file ->
                if (file.isArtifact && file.mime.startsWith("text/") && taskId != null) previewText(taskId, file)
                else if (file.screenshotSize != null && taskId != null) previewScreenshot(taskId, file)
                else home.preview(file)
            }
        }
    }

    private fun previewScreenshot(taskId: String, file: PrismFile) {
        scope.launch {
            val image = withContext(Dispatchers.IO) { runCatching {
                val bytes = documents.readBytes(taskId, file.id)
                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
            }.getOrNull() }
            if (image == null) { Toast.makeText(this@MainActivity, "无法读取已校验截图，请检查文件是否移动。", Toast.LENGTH_LONG).show(); return@launch }
            if (!newDraft && PrismState.changes.value.task?.id == taskId) home.preview(file, jpeg = image)
        }
    }

    private fun previewText(taskId: String, file: PrismFile) {
        scope.launch {
            val page = try {
                withContext(Dispatchers.IO) { documents.call("read_task_file", buildJsonObject {
                    put("fileId", file.id); put("maxChars", 16000)
                }, taskId) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Toast.makeText(this@MainActivity, e.message ?: "无法读取文件", Toast.LENGTH_LONG).show()
                return@launch
            }
            val plain = page["text"]?.jsonPrimitive?.content.orEmpty()
            if (!newDraft && PrismState.changes.value.task?.id == taskId) home.preview(file, plain +
                if (page["nextOffset"]?.jsonPrimitive?.intOrNull != null) "\n\n（预览节选，可用其他应用打开全文）" else "")
        }
    }

    private fun openDocument(file: PrismFile) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(file.uri, file.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        tryOpen(Intent.createChooser(view, "打开文件").putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
            arrayOf(ComponentName(this, ShareImportActivity::class.java))))
    }

    private fun applyWindowAppearance(themeDark: Boolean) {
        val dark = onboarding.darkBars(themeDark)
        val background = when {
            onboarding.darkRoom -> Color.BLACK
            dark -> Color.rgb(14, 22, 24)
            else -> Color.rgb(249, 250, 248)
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(background))
        (home.root.parent as? View)?.setBackgroundColor(background)
        val flags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (dark) 0 else flags, flags)
    }

    private fun start(action: String, text: String = "", sent: Submission? = null, target: TaskRecord? = null) {
        try {
            startForegroundService(Intent(this, PrismService::class.java).setAction(action).putExtra(PrismService.PROMPT, text)
                .putExtra("temporary", action == PrismService.RUN && temporaryDraft)
                .putExtra(EXTRA_SUBMISSION, sent?.token).putExtra(EXTRA_TASK_ID, target?.id)
                .putExtra(EXTRA_ATTEMPT, target?.attempt ?: -1))
        } catch (e: RuntimeException) {
            PrismState.finishSubmission(sent?.token, false)
            PrismState.update { it.copy(runtimePhase = RuntimePhase.FAILED, status = "系统未能启动本机服务。") }
            Toast.makeText(this, e.message ?: "无法启动任务", Toast.LENGTH_LONG).show()
        }
    }

    private fun render(s: ScreenState) {
        if (seenSkillGeneration != SkillBook.generation) {
            seenSkillGeneration = SkillBook.generation
            extensions.refresh()
        }
        if (s.catalogVersion != seenCatalogVersion) {
            seenCatalogVersion = s.catalogVersion
            publishWorkspace()
        }
        val task = s.task
        val sent = submission
        val receipt = s.submission
        if (sent != null && receipt?.token == sent.token && receipt.status != SubmissionStatus.PENDING) {
            submission = null
            if (receipt.status == SubmissionStatus.ACCEPTED) {
                if (sent.fresh) {
                    newText = home.draft.takeUnless { it == sent.text }.orEmpty()
                    newDraft = false
                    temporaryDraft = false
                    followUpText = ""
                    setDraft("")
                    publishWorkspace()
                } else if (home.draft == sent.text) {
                    followUpText = ""
                    setDraft("")
                }
                if (foreground) when (runOptions.getInt("launch_mode", 0)) {
                    1 -> enterTaskWindow()
                    2 -> if (!foldResidentActivity()) moveTaskToBack(true)
                }
            }
        }
        if (lastTaskId != task?.id) {
            lastTaskId = task?.id
            home.showFiles(emptyList(), emptyList()) {}
            refreshFiles()
        }
        if (sent == null && newDraft && task != null && s.activeTaskId == task.id) {
            newText = home.draft
            newDraft = false
            temporaryDraft = false
            followUpText = followUpDraft(followUpOwner, task.id, followUpText)
            setDraft(followUpText)
        }
        val visibleTask = task.takeUnless { newDraft }
        if (lastVisibleTaskId != visibleTask?.id) {
            lastVisibleTaskId = visibleTask?.id
            home.updateInfo("agentContext", agentContext.describe(agentProfiles.selectedId, visibleTask))
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if ((home.overlay || newDraft && task != null) && removeDraftBack == null) {
                val callback = android.window.OnBackInvokedCallback { if (home.overlay) home.back() else leaveDraft() }
                onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                removeDraftBack = { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback) }
            } else if (!home.overlay && (!newDraft || task == null)) {
                removeDraftBack?.invoke()
                removeDraftBack = null
            }
        }
        home.render(s, visibleTask, importing)
        if (s.loginUrl == null) lastOpened = null
        else if (foreground && s.loginUrl != lastOpened) openLogin(s.loginUrl)
    }

    private fun submit(fresh: Boolean, message: String, confirmationToken: String? = null) {
        val state = PrismState.changes.value
        if (state.busy || importing || submission != null) return
        if (fresh && message.isBlank()) { focusPrompt(); return }
        val previous = state.task
        val pending = newTaskConfirmation
        newTaskConfirmation = null
        if (confirmationToken != null && (pending == null || confirmationToken != pending.token ||
                !fresh || previous?.matches(pending.id, pending.attempt) != true ||
                pending.message != message || pending.temporary != temporaryDraft)) {
            toast("任务或草稿已变化，请重新提交。")
            return
        }
        if (fresh && previous?.phase?.canReply == true && confirmationToken == null) {
            val check = NewTaskConfirmation(java.util.UUID.randomUUID().toString(), previous.id, previous.attempt, message, temporaryDraft)
            newTaskConfirmation = check
            home.send("confirmNew", buildJsonObject {
                put("token", check.token); put("value", message); put("temporary", previous.temporary)
            })
            return
        }
        val sent = Submission(java.util.UUID.randomUUID().toString(), fresh, message)
        submission = sent
        PrismState.update { it.copy(submission = SubmissionReceipt(sent.token, SubmissionStatus.PENDING)) }
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(home.root.windowToken, 0)
        home.root.clearFocus()
        start(if (fresh) PrismService.RUN else PrismService.RESUME, message, sent, state.task)
    }

    private fun handleAction(action: ChatAction) {
        val state = PrismState.changes.value
        when (action) {
            ChatAction.NEW -> if (!state.busy) {
                switchDraft(true)
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(home.root.windowToken, 0)
                home.root.clearFocus()
            }
            ChatAction.ATTACH -> {
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                runCatching { startActivityForResult(pick, 7) }.onFailure {
                    Toast.makeText(this, "手机没有可用的文件选择器", Toast.LENGTH_LONG).show()
                }
            }
            ChatAction.RESUME -> {
                if (state.task?.phase == TaskPhase.INPUT && home.draft.isBlank()) focusPrompt()
                else if (state.task?.phase == TaskPhase.ACTION && home.draft.isBlank())
                    submit(false, "我已完成页面提示的操作，请核对当前页面后继续。")
                else submit(false, home.draft)
            }
            ChatAction.CLOSE_TASK -> state.task?.let {
                startService(Intent(this, PrismService::class.java).setAction(PrismService.CLOSE_TASK)
                    .putExtra(EXTRA_TASK_ID, it.id).putExtra(EXTRA_ATTEMPT, it.attempt))
            }
            ChatAction.EVENT -> state.task?.eventId?.takeIf { it > 0 }?.let(::openCalendarEvent)
        }
    }

    private fun publishWorkspace() {
        val provider = agentProfiles.model(agentProfiles.selectedId, providers.selected()).provider
        val oldProvider = lastWorkspaceProvider
        lastWorkspaceProvider = provider
        if (oldProvider != null && oldProvider != provider && PrismService.enabled(this))
            start(PrismService.RESTORE_REPLY)
        home.publish("info", buildJsonObject {
            workspace.describe(this)
            put("agentContext", agentContext.describe(agentProfiles.selectedId,
                PrismState.changes.value.task?.takeUnless { newDraft }))
            put("updates", updates.state())
            put("apkDigest", apkDigest)
            put("readingApkDigest", readingApkDigest)
            put("catalog", providers.publicState())
            put("agentProfiles", agentProfiles.describe(providers.selected()))
            put("googleSignedIn", googleSignedIn?.let(::JsonPrimitive) ?: JsonNull)
            put("googleStatus", googleStatus)
            val preference = runOptions.getString("effort", null)?.takeIf(phoneEfforts::contains)
            put("model", PHONE_MODEL); put("effort", preference ?: PHONE_EFFORT)
            put("effortExplicit", preference != null)
            put("theme", runOptions.getString("optical_theme", "system"))
            put("systemDark", (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
            put("tools", ToolFamily.entries.sumOf { it.tools.size })
            extensions.summary.forEach { (key, value) -> put(key, value) }
            put("temporary", temporaryDraft)
            putJsonArray("toolFamilies") {
                ToolFamily.entries.forEach { family -> addJsonObject {
                    put("name", family.label)
                    putJsonArray("items") { family.tools.forEach { tool -> addJsonObject {
                        put("name", tool.str("name")); put("description", tool.str("description"))
                    } } }
                } }
            }
        })
    }

    private fun saveCustomModel(data: JsonObject) {
        val requestId = data.str("requestId")
        if (requestId.isBlank() || requestId.length > 100) return
        val revision = (data["revision"] as? JsonPrimitive)?.longOrNull ?: -1L
        val model = data.str("model")
        val error = runCatching {
            val options = data["options"] as? JsonObject ?: error("模型设置无效。")
            providers.saveCustomOptions(model, revision, CustomModelOptions.parse(options))
        }.exceptionOrNull()
        home.updateInfo("catalog", providers.publicState())
        home.send("customModelResult", buildJsonObject {
            put("requestId", requestId); put("revision", revision); put("model", model)
            put("ok", error == null); put("message", error?.message.orEmpty())
        })
    }

    private fun probeCustomModel(data: JsonObject) {
        val requestId = data.str("requestId")
        if (requestId.isBlank() || requestId.length > 100) return
        val revision = (data["revision"] as? JsonPrimitive)?.longOrNull ?: -1L
        customProbe?.cancel()
        customProbe = scope.launch {
            var message = ""
            val elapsed = try {
                withTimeout(20_000) {
                    withContext(Dispatchers.IO) {
                        val api = ProviderApi(providers.discoveryConnection("custom", revision))
                        val start = SystemClock.elapsedRealtime()
                        api.probeModels()
                        SystemClock.elapsedRealtime() - start
                    }
                }
            } catch (_: TimeoutCancellationException) {
                message = "获取模型列表超时。"
                null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val status = Regex("""\bHTTP [1-5]\d\d\b""").find(error.message.orEmpty())?.value
                message = if (status != null) "模型列表接口返回 $status。" else "无法访问模型列表接口，请检查连接配置。"
                null
            }
            if (providers.revision("custom") != revision) message = "连接配置已更改，请重新测速。"
            home.send("customModelPingResult", buildJsonObject {
                put("requestId", requestId); put("revision", revision)
                put("ok", message.isEmpty()); put("message", message)
                if (message.isEmpty() && elapsed != null) put("latencyMs", elapsed)
            })
        }
    }

    private fun refreshProviderModels(provider: String, requestId: String) {
        fun reply(ok: Boolean, message: String) {
            if (isFinishing || isDestroyed) return
            publishWorkspace()
            home.send("providerModelsResult", buildJsonObject {
                put("provider", provider); put("requestId", requestId); put("ok", ok); put("message", message)
            })
        }
        if (requestId.isBlank() || requestId.length > 100 || provider !in setOf("chatgpt","gemini","claude","deepseek","custom"))
            return
        if (!fetchingModels.add(provider)) { reply(false, "模型列表正在更新。"); return }
        fun finish(ok: Boolean, message: String) { fetchingModels.remove(provider); reply(ok, message) }
        when (provider) {
            "chatgpt" -> {
                if (PrismState.changes.value.busy) { finish(false, "请在当前任务结束后获取模型。"); return }
                val receiver = object : android.os.ResultReceiver(android.os.Handler(mainLooper)) {
                    override fun onReceiveResult(code: Int, data: Bundle?) {
                        finish(code == 1, if (code == 1) "已更新模型列表。" else "模型列表未更新，请核对订阅登录状态后重试。")
                    }
                }
                try { startForegroundService(Intent(this, PrismService::class.java).setAction(PrismService.MODELS)
                    .putExtra(EXTRA_MODELS_RESULT, receiver)) }
                catch (_: RuntimeException) { finish(false, "无法启动模型查询，请重试。") }
            }
            "gemini" -> googleAccount(false, true, ::finish)
            else -> scope.launch {
                var ok = false
                try {
                    val revision = providers.revision(provider)
                    val models = withContext(Dispatchers.IO) { ProviderApi(providers.discoveryConnection(provider, revision)).models() }
                    providers.saveDiscovery(provider, revision, models)
                    ok = true
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Keep existing settings and catalog on discovery failure. */ }
                finally { finish(ok, if (ok) "已更新模型列表。" else "获取失败，请检查连接设置后重试。") }
            }
        }
    }

    private fun googleAccount(login: Boolean, list: Boolean, finished: ((Boolean, String) -> Unit)? = null) {
        if (googleJob?.isActive == true) { finished?.invoke(false, "正在连接 Google 订阅，请稍后重试。"); return }
        googleJob = scope.launch {
            var success = false
            googleStatus = if (login) "正在等待 Google 登录…" else "正在检查 Google 订阅账号…"
            publishWorkspace()
            try {
                withContext(Dispatchers.IO) {
                    if (login) google.login(onUrl = { url ->
                        val uri = Uri.parse(url)
                        check(uri.scheme == "https" && uri.host == "accounts.google.com") { "未收到官方 Google 登录链接。" }
                        runOnUiThread { if (!isFinishing && !isDestroyed) tryOpen(Intent(Intent.ACTION_VIEW, uri)) }
                    }, requestCode = { withContext(Dispatchers.Main) { googleCode() } })
                }
                val models = withContext(Dispatchers.IO) { google.models() }
                googleSignedIn = true
                providers.setModels("gemini", models)
                success = true
                googleStatus = if (list) "已连接，已获取 ${providers.models("gemini").size} 个模型。" else "已登录 Google 订阅账号。"
            } catch (e: CancellationException) {
                googleStatus = ""; throw e
            } catch (_: GoogleSignInRequired) {
                googleSignedIn = false
                googleStatus = "请使用个人 Google 账号登录。"
            } catch (e: Exception) {
                googleStatus = "Google 订阅连接失败，请检查网络和账号授权。"
            } finally {
                if (finished != null) finished(success, googleStatus.ifBlank { "查询已取消。" })
                else if (!isDestroyed) publishWorkspace()
            }
        }
    }

    private suspend fun googleCode(): String = requestNativeGoogleCode(this)

    private fun deleteArchived(id: String) {
        val current = PrismState.changes.value.task?.id == id
        val error = PrismState.deleteArchived(this, id)
        if (error != null) toast(error)
        else if (current) {
            if (!newDraft) { newDraft = true; followUpText = ""; setDraft(newText) }
            refreshCurrentNotification()
            render(PrismState.changes.value)
        }
        home.publish("history", PrismState.history(this))
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun chooseChatExportLocation() {
        if (exportingChats) { toast("正在导出聊天记录"); return }
        val date = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/zip").putExtra(Intent.EXTRA_TITLE, "Prism-聊天记录-$date.zip")
        try {
            exportingChats = true
            startActivityForResult(intent, CREATE_CHAT_EXPORT)
        } catch (_: RuntimeException) {
            exportingChats = false
            toast("无法打开系统文件保存窗口。")
        }
    }

    private fun saveChatExport(uri: Uri) {
        exportingChats = true
        scope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    val snapshot = PrismState.savedChats(applicationContext)
                    val output = checkNotNull(contentResolver.openOutputStream(uri, "wt"))
                    ChatExport.write(output, snapshot, documents::filesFor)
                }
                toast("已导出 $count 条对话")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                toast("聊天记录导出失败，请检查保存位置和可用空间。")
            } finally {
                exportingChats = false
            }
        }
    }

    private fun refreshCurrentNotification() {
        if (PrismService.enabled(this)) start(PrismService.RESTORE_REPLY)
        else PrismService.showIdleNotification(this)
    }

    private fun chooseTaskModel(task: TaskRecord, data: JsonObject) {
        val provider = data.str("provider")
        val target = TaskModel(provider, data.str("model"), data.str("apiRoute"))
        fun select() {
            try {
                check(!newDraft && !isFinishing && !isDestroyed) { "请重新打开要切换的对话。" }
                require(target.model in providers.models(provider)) { "模型列表已变化，请重新选择。" }
                val route = if (provider == "custom") providers.customProtocol() + "|" + providers.customAddress() else ""
                require(target.apiRoute == route) { "连接配置已更改，请重新选择模型。" }
                PrismState.chooseTaskModel(this, task, target)
            } catch (e: Exception) { toast(e.message ?: "无法切换模型。") }
        }
        if (!task.needsModelConfirmation(target)) { select(); return }
        val service = when (provider) {
            "chatgpt" -> "ChatGPT 官方订阅"
            "gemini" -> "Gemini 官方订阅"
            "claude" -> "Claude API"
            "deepseek" -> "DeepSeek 官方 API"
            "custom" -> "自定义模型提供商\n${providers.customAddress()}"
            else -> return
        }
        val label = data.str("displayName").take(200).ifBlank { target.model }
        val dialog = OpticalDialog(this, "切换模型提供商？")
        dialog.note("$service\n$label\n\n下一轮起，Prism 会把本次对话的上下文和任务所需资料发给这个服务。")
        dialog.action("取消") { dialog.dismiss() }
        dialog.action("切换", primary = true) { dialog.dismiss(); select() }
        dialog.show()
    }

    private fun opticalAction(name: String, data: JsonObject) {
        val state = PrismState.changes.value
        val task = state.task
        val id = data.str("id")
        fun sameTask() = task != null && !newDraft && task.matches(id, (data["attempt"] as? JsonPrimitive)?.intOrNull ?: -1)
        when (name) {
            "agentContext" -> {
                val agent = data.str("agentId")
                val error = runCatching {
                    require(agent == agentProfiles.selectedId) { "智能体已切换，请重新打开设置。" }
                    if (data.str("key") == "chatPrompt") {
                        require(!newDraft && task != null && task.id == data.str("taskId") && task.agentId == agent &&
                            agentContext.settings(agent).perChatPrompt) { "请先打开此智能体的对话并启用独立提示词。" }
                        val value = if (data["inherit"] == JsonPrimitive(true)) null else data.text("value", 4000, allowEmpty = true)
                        PrismState.changeTask(this, task.id, true) { it.copy(chatSystemPrompt = value) }
                    } else agentContext.change(agent, data)
                }.exceptionOrNull()
                home.updateInfo("agentContext", agentContext.describe(agentProfiles.selectedId,
                    PrismState.changes.value.task?.takeUnless { newDraft }))
                val requestId = data.str("requestId")
                if (requestId.isNotEmpty()) home.send("agentContextResult", buildJsonObject {
                    put("requestId", requestId); put("error", error?.message.orEmpty())
                }) else if (error != null) toast(error.message ?: "设置未保存。")
            }
            "updateAuto" -> (data["value"] as? JsonPrimitive)?.booleanOrNull?.let(updates::setAutomatic)
            "updateChannel" -> updates.setChannel(data.str("value"))
            "updateCheck" -> updates.check(manual = true)?.let(::toast)
            "providerConfig" -> if (data.str("provider") in setOf("claude", "deepseek", "custom"))
                ProviderAccountDialog.show(this, providers, data.str("provider"), ::publishWorkspace)
            "providerSlot", "providerSelect", "providerUse", "providerMove" -> try {
                val index = (data["slot"] as? JsonPrimitive)?.intOrNull ?: -1
                val provider = data.str("provider")
                val model = data.str("model")
                if (name == "providerSelect") providers.select(provider, model)
                else if (index in 0..2) {
                    if (name == "providerMove") providers.moveSlot(index, provider, model)
                    else if (name == "providerUse") providers.setSlot(index, provider, model, select = true)
                    else if (model.isEmpty()) providers.clearSlot(index)
                    else providers.setSlot(index, provider, model)
                }
                publishWorkspace()
            } catch (e: Exception) {
                Toast.makeText(this, e.message ?: "无法选择模型。", Toast.LENGTH_SHORT).show()
                publishWorkspace()
            }
            "providerModels" -> refreshProviderModels(data.str("provider"), data.str("requestId"))
            "customModelSave" -> saveCustomModel(data)
            "customModelPing" -> probeCustomModel(data)
            "googleLogin" -> googleAccount(login = true, list = true)
            "googleCheck" -> googleAccount(login = false, list = false)
            "overlay" -> render(state)
            "motion" -> if (foreground) motionRefresh.interaction()
            "exportChats" -> chooseChatExportLocation()
            "history" -> home.publish("history", PrismState.history(this))
            "select" -> when (val selection = PrismState.selectHistory(this, id)) {
                HistorySelection.OPENED -> {
                    if (task?.id != id) {
                        followUpText = ""
                        if (!newDraft) setDraft("")
                        refreshCurrentNotification()
                    }
                    switchDraft(false); temporaryDraft = false
                    refreshFiles(); publishWorkspace(); home.publish("history", PrismState.history(this))
                }
                else -> Toast.makeText(this, selection.message, Toast.LENGTH_SHORT).show()
            }
            "archive", "unarchive" -> { PrismState.archive(this, id, name == "archive"); home.publish("history", PrismState.history(this)) }
            "deleteArchived" -> deleteArchived(id)
            "new" -> if (!state.busy && !importing) {
                temporaryDraft = (data["temporary"] as? JsonPrimitive)?.booleanOrNull == true
                handleAction(ChatAction.NEW); publishWorkspace()
            }
            "send" -> if (!state.busy && (id.isEmpty() && (newDraft || task == null) || sameTask())) {
                val value = data.str("value").take(32_000)
                if (value.isNotBlank()) submit(newDraft || task == null, value,
                    data.str("confirmationToken").takeIf { data["confirmed"] == JsonPrimitive(true) })
            }
            "stop" -> {
                val operation = data.str("operationId").takeIf(String::isNotEmpty) ?: return
                val attempt = if (state.activeTaskId == null) null else (data["attempt"] as? JsonPrimitive)?.intOrNull ?: return
                if (state.acceptsStop(operation, id, attempt)) startService(Intent(this, PrismService::class.java)
                    .setAction(PrismService.STOP).putExtra(EXTRA_OPERATION, operation).apply {
                        if (attempt != null) { putExtra(EXTRA_TASK_ID, id); putExtra(EXTRA_ATTEMPT, attempt) }
                    })
            }
            "resume" -> if (sameTask() && !state.busy) {
                if ((data["plain"] as? JsonPrimitive)?.booleanOrNull == true && task?.phase in setOf(TaskPhase.REVIEW, TaskPhase.PAUSED))
                    submit(false, "")
                else handleAction(ChatAction.RESUME)
            }
            "done" -> if (sameTask() && !state.busy) handleAction(ChatAction.CLOSE_TASK)
            "deleteMemory", "keepMemory" -> if (sameTask() && !state.busy && !importing && submission == null &&
                    task?.phase == TaskPhase.INPUT && PrismState.queued(this) == null) {
                val request = task.inputRequest ?: return
                val item = request["removeMemory"] as? JsonObject ?: return
                val receipt = if (name == "keepMemory") "已取消删除记忆。" else {
                    try {
                        ContextTools(this, task.id, task.agentId).confirmRemoval(request)
                        publishWorkspace()
                        "已确认删除记忆，并核对该条目已移除。"
                    } catch (_: Exception) { "记忆库或条目已变化，未能确认删除，请重新核对。" }
                }
                PrismState.changeTask(this, task.id, true) { it.copy(inputRequest = null, note = receipt) }
                toast(receipt)
                submit(false,"$receipt 条目 ID 为 ${item.str("id")}。")
            }
            "event" -> if (sameTask()) handleAction(ChatAction.EVENT)
            "attach" -> handleAction(ChatAction.ATTACH)
            "detach" -> try { documents.detachPending(data.str("fileId")) } catch (e: ToolProblem) {
                Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
            }
            "fileOpen", "fileShare" -> if (sameTask()) {
                val file = try { documents.requireTaskFile(id, data.str("fileId")) } catch (e: ToolProblem) {
                    Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
                    return
                }
                if (name == "fileOpen") openDocument(file) else tryOpen(Intent.createChooser(Intent(Intent.ACTION_SEND)
                    .setType(file.mime).putExtra(Intent.EXTRA_STREAM, file.uri)
                    .apply { clipData = android.content.ClipData.newUri(contentResolver, file.name, file.uri) }
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "分享文件"))
            }
            "taskModel" -> if (sameTask() && !state.busy) chooseTaskModel(requireNotNull(task), data)
            "theme" -> if (data.str("value") in setOf("light", "dark", "system")) {
                runOptions.edit().putString("optical_theme", data.str("value")).apply()
                setTheme(nativeTheme(this))
                publishWorkspace()
            }
            "resident" -> (data["enabled"] as? JsonPrimitive)?.booleanOrNull?.let { enable ->
                if (enable) {
                    start(PrismService.ENABLE)
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
                } else try {
                    startService(Intent(this, PrismService::class.java).setAction(PrismService.DISABLE))
                } catch (_: RuntimeException) { toast("系统暂时无法关闭驻留，请重试。") }
            }
            "assistantInstructions" -> {
                val value = (data["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return
                if (value.length > 2000) { toast("助手指令最多 2,000 个字符。"); return }
                if (runOptions.edit().putString("assistant_instructions", value.trim()).commit())
                    toast(if (value.isBlank()) "已清空助手指令。" else "已保存助手指令。")
                else toast("助手指令保存失败，请检查存储空间。")
                publishWorkspace()
            }
            "reduceMotion" -> (data["enabled"] as? JsonPrimitive)?.booleanOrNull?.let {
                runOptions.edit().putBoolean("reduce_motion", it).apply(); publishWorkspace()
            }
            "runOption" -> {
                val key = data.str("key")
                workspace.changeOption(key, data["value"] as? JsonPrimitive)
                if (key == "task_island") TaskIsland.refresh(applicationContext, state, true)
                publishWorkspace()
            }
            "agentProfile" -> {
                try {
                    if (data.str("op") == "removeFolder") {
                        val agentId = data.str("profileId")
                        require(agentProfiles.contains(agentId)) { "目标智能体不存在。" }
                        folders.remove(agentId, data.str("folderId"))
                    } else agentProfiles.change(data, providers)
                } catch (e: Exception) { toast(e.message ?: "无法更新智能体配置。") }
                if (data.str("op") == "name") home.updateInfo("agentProfiles", agentProfiles.describe(providers.selected()))
                else publishWorkspace()
            }
            "agentFolder" -> {
                val agentId = data.str("profileId")
                if (agentProfiles.contains(agentId) && pendingFolderAgent == null) try {
                    pendingFolderAgent = agentId
                    workspace.openFolderPicker(88)
                } catch (_: RuntimeException) {
                    pendingFolderAgent = null
                    toast("无法打开系统文件夹选择器。")
                }
            }
            "apkDigest" -> if (apkDigest == null && !readingApkDigest) scope.launch {
                readingApkDigest = true
                publishWorkspace()
                try {
                    apkDigest = withContext(Dispatchers.IO) {
                        java.io.File(applicationInfo.sourceDir).inputStream().use(::sha256Hex)
                    }
                } catch (_: java.io.IOException) {
                    toast("无法读取本机安装包，请重试。")
                } finally {
                    readingApkDigest = false
                    if (!isDestroyed) publishWorkspace()
                }
            } else Unit
            "batterySettings" -> if (!TaskExecutionPower.openSettings(this)) toast("请从应用信息查看电池设置。")
            "pip" -> if (state.busy || state.resident) enterTaskWindow()
            "previewIsland" -> if (!state.busy) TaskIsland.preview(this) else toast("请在本轮任务结束后预览")
            "islandPermission" -> try { workspace.openPermission("overlay") }
                catch (_: RuntimeException) { toast("请在系统设置中允许 Prism 显示悬浮窗") }
            "foldBackground" -> if ((state.busy || state.resident) && !foldResidentActivity()) moveTaskToBack(true)
            "addFolder" -> try { workspace.openFolderPicker() } catch (_: RuntimeException) { toast("无法打开系统文件夹选择器。") }
            "removeFolder" -> if (data["confirmed"] == JsonPrimitive(true)) {
                try {
                    folders.remove(GLOBAL_FOLDERS, data.str("folderId"))
                } catch (_: Exception) { toast("系统未能解除该目录授权。") }
                publishWorkspace()
            }
            "extension" -> extensions.handle(data)
            "focusDraft" -> focusPrompt()
            "insertSkill" -> extensions.handle(JsonObject(data + ("op" to JsonPrimitive("insertSkill"))))
            "fillSample" -> if (state.busy || importing) toast("请在当前任务结束后填入模板。") else {
                val sample = when (data.str("sample")) { "qq" -> QQ_DIGEST; "calendar" -> CALENDAR_TEST; else -> return }
                switchDraft(true); setDraft(sample); focusPrompt()
            }
            "prepare" -> if (!state.busy) start(PrismService.PREPARE)
            "login" -> if (state.loginUrl != null) openLogin(state.loginUrl) else if (!state.busy) start(PrismService.LOGIN)
            "permission", "optionalPerm" -> try { workspace.openPermission(data.str("key")) }
                catch (_: RuntimeException) { toast("系统未能打开该权限，请从应用信息查看。") }
            "effort" -> {
                val value = data.str("value")
                if (state.busy) toast("请在本轮结束后调整")
                else if (value in phoneEfforts) runOptions.edit().putString("effort", value).apply()
                publishWorkspace()
            }
            "onboarding" -> {
                val next = OnboardingProgress.parse(data.str("step"), data.str("provider")) ?: return
                next.save(runOptions)
                onboarding = next
                applyWindowAppearance(nativeTheme(this) == android.R.style.Theme_Material_NoActionBar)
                if (!next.active) updates.check()
            }
            "systemTheme" -> applyWindowAppearance(data.str("value") == "dark")
            "copy" -> {
                val value = data.str("value")
                val ok = value.length <= 48_000 && try {
                    getSystemService(android.content.ClipboardManager::class.java)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Prism", value))
                    true
                } catch (_: RuntimeException) { false }
                home.copyResult(data.str("requestId"), ok)
            }
        }
    }

    private fun insertSkill(name: String) {
        val marker = "$" + name
        if (marker in home.draft.split(Regex("\\s+"))) return
        val next = if (home.draft.isBlank()) "$marker " else "$marker " + home.draft
        require(next.length <= 32_000) { "草稿已接近长度上限，请先缩短内容。" }
        setDraft(next)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        publishWorkspace()
    }

    private fun openLogin(url: String) {
        val uri = Uri.parse(url)
        lastOpened = url
        if (uri.scheme == "https" && (uri.host == "auth.openai.com" || uri.host == "chatgpt.com"))
            tryOpen(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        else Toast.makeText(this, "登录地址不是受支持的官方 HTTPS 页面", Toast.LENGTH_LONG).show()
    }

    private fun tryOpen(intent: Intent) {
        try { startActivity(intent) }
        catch (e: RuntimeException) { Toast.makeText(this, "无法打开，手机上可能没有对应应用。", Toast.LENGTH_LONG).show() }
    }

    private fun openCalendarEvent(id: Long) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(
            ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id),
            "vnd.android.cursor.item/event",
        )
        val calendars = packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR), 0
        ).map { it.activityInfo.packageName }.distinct()
        val supported = calendars.map { Intent(view).setPackage(it) }
            .filter { it.resolveActivity(packageManager) != null }
        tryOpen(supported.singleOrNull() ?: view)
    }

}
