package dev.prism.agent

import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.webkit.*
import android.widget.Toast
import dev.prism.agent.tools.PrismFile
import dev.prism.agent.tools.ToolProblem
import dev.prism.agent.tools.webAddress
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream

/** The bundled optical workspace receives only display data and a port tied to this page's origin. */
internal class OpticalHome(
    private val activity: Context,
    initialProgress: OnboardingProgress = OnboardingProgress.done,
    private val action: (String, JsonObject) -> Unit
) {
    private val origin = "https://prism.invalid"
    private val assets = mapOf("index.html" to "text/html", "optics.css" to "text/css",
        "intro.css" to "text/css", "intro.js" to "text/javascript",
        "onboarding.css" to "text/css", "onboarding.js" to "text/javascript",
        "motion.js" to "text/javascript", "extensions.js" to "text/javascript", "extensions.css" to "text/css",
        "workspace-settings.js" to "text/javascript", "workspace-settings.css" to "text/css",
        "spectrum-bands.png" to "image/png",
        "settings-devices-light.webp" to "image/webp", "settings-devices-dark.webp" to "image/webp",
        "permission-page.css" to "text/css", "data-support.css" to "text/css",
        "provider-settings.js" to "text/javascript", "provider-settings.css" to "text/css",
        "fonts/google-sans.ttf" to "font/ttf", "fonts/mono.woff2" to "font/woff2",
        "fonts/serif-ui.woff2" to "font/woff2", "fonts/noto-serif-sc.ttf" to "font/ttf",
        "providers/openai.svg" to "image/svg+xml", "providers/gemini-color.svg" to "image/svg+xml",
        "providers/claude-color.svg" to "image/svg+xml", "providers/deepseek-color.svg" to "image/svg+xml",
        "vendor/markdown-it-15.0.3.min.js" to "text/javascript",
        "views.js" to "text/javascript", "reply.js" to "text/javascript", "app.js" to "text/javascript", "fonts.css" to "text/css")
    private val initialTheme = if (nativeTheme(activity) == android.R.style.Theme_Material_NoActionBar) "dark" else "light"
    private val pageUrl = "$origin/index.html?theme=$initialTheme${initialProgress.query}"
    val root = WebView(activity)
    private var port: WebMessagePort? = null
    private val latest = linkedMapOf<String, JsonElement>()
    private var files: List<PrismFile> = emptyList()
    private var openFile: (PrismFile) -> Unit = {}
    var draft = ""
        private set
    var overlay = false
        private set
    private var focusPending = false
    init {
        root.setBackgroundColor(Color.TRANSPARENT)
        root.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            textZoom = 100
        }
        root.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (view.url == pageUrl && request.isForMainFrame && request.hasGesture() && request.method == "GET" &&
                    !request.url.host.equals("prism.invalid", ignoreCase = true)) {
                    val address = try { webAddress(request.url.toString()) } catch (_: ToolProblem) { return true }
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(address)).addCategory(Intent.CATEGORY_BROWSABLE)
                    try { activity.startActivity(intent) }
                    catch (_: ActivityNotFoundException) { Toast.makeText(activity, "手机上没有可打开此网页的应用。", Toast.LENGTH_SHORT).show() }
                    catch (_: SecurityException) { Toast.makeText(activity, "系统未允许打开此网页。", Toast.LENGTH_SHORT).show() }
                }
                return true
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val uri = request.url
                val name = uri.path?.removePrefix("/").orEmpty()
                val mime = assets[name]
                if (uri.scheme == "https" && uri.authority == "prism.invalid" && mime != null && request.method == "GET")
                    return runCatching { WebResourceResponse(mime, if (mime.startsWith("font")) null else "utf-8", activity.assets.open("optical/$name")) }
                        .getOrElse { WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(byteArrayOf())) }
                return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }
            override fun onPageFinished(view: WebView, url: String) {
                if (url != pageUrl) return
                port?.close()
                val pair = view.createWebMessageChannel()
                port = pair[0]
                pair[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(source: WebMessagePort, message: WebMessage) {
                        if (pair[0] !== port) return
                        val raw = message.data?.takeIf { it.length <= 220_000 } ?: return
                        val input = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
                        val name = (input["action"] as? JsonPrimitive)?.content ?: return
                        when (name) {
                            "draft" -> draft = input.str("value").take(32_000)
                            "overlay" -> { overlay = (input["open"] as? JsonPrimitive)?.booleanOrNull == true; action(name, input) }
                            "file" -> files.firstOrNull { it.id == input.str("id") }?.let(openFile)
                            else -> action(name, input)
                        }
                    }
                })
                view.postWebMessage(WebMessage("prism-port", arrayOf(pair[1])), Uri.parse(origin))
                latest.forEach { (key, value) -> send(key, value) }
                send("draft", JsonPrimitive(draft))
                if (focusPending) focus()
            }
        }
        root.loadUrl(pageUrl)
    }
    fun send(type: String, data: JsonElement) {
        port?.postMessage(WebMessage(buildJsonObject { put("type", type); put("data", data) }.toString()))
    }
    fun publish(type: String, value: JsonElement) {
        if (latest[type] == value) return
        latest[type] = value
        send(type, value)
    }
    fun updateInfo(field: String, value: JsonElement) {
        val info = latest["info"] as? JsonObject ?: return
        if (info[field] == value) return
        val changed = mapOf(field to value)
        latest["info"] = JsonObject(info + changed)
        send("info", JsonObject(changed))
    }
    fun setText(value: String) { draft = value; send("draft", JsonPrimitive(value)) }
    fun focus() {
        focusPending = port == null
        root.requestFocus()
        send("focus", JsonNull)
        root.post { activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            .showSoftInput(root, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
    }
    fun copyResult(requestId: String, ok: Boolean) = send("copyResult", buildJsonObject {
        put("requestId", requestId); put("ok", ok)
    })
    fun back() = send("back", JsonNull)
    fun preview(file: PrismFile, text: String = "", jpeg: String = "") = send("preview", buildJsonObject {
        put("file", file.json()); put("text", text); put("jpeg", jpeg)
    })
    fun dispose() { port?.close(); port = null; root.destroy() }
    fun render(s: ScreenState, t: TaskRecord?, importing: Boolean) {
        publish("screen", buildJsonObject {
            put("busy", s.busy); put("resident", s.resident); put("status", s.status)
            put("operationId", s.operationId)
            put("signedIn", s.signedIn?.let(::JsonPrimitive) ?: JsonNull); put("login", s.loginUrl != null)
            put("windows", s.rateWindows)
            put("importing", importing); put("runtimePhase", s.runtimePhase.name)
            if (t != null) putJsonObject("task") {
                put("id", t.id); put("attempt", t.attempt); put("prompt", t.prompt); put("followUp", t.followUp)
                put("agentId", t.agentId)
                put("reply", t.reply); put("note", t.note); put("phase", t.phase.name); put("label", t.phase.label)
                put("lastStep", t.lastStep); put("toolStep", t.lastToolStep); put("progressAt", t.progressAt)
                put("startedAt", t.startedAt); put("temporary", t.temporary); put("effort", t.effort)
                if (t.hasRecordedProvider) put("provider", t.provider)
                if (t.hasRecordedModel) put("model", t.model) else put("modelKnown", false)
                if (t.apiRoute.isNotEmpty()) put("apiRoute", t.apiRoute)
                t.nextModel?.let { put("nextModel", it.json()) }
                if (t.phase == TaskPhase.INPUT) t.inputRequest?.let { put("inputRequest", it) }
                put("turnStartedAt", t.turnStartedAt); put("firstTextAt", t.firstTextAt)
                put("turnEndedAt", t.turnEndedAt); put("priorOutput", t.priorOutput)
                if (t.hasRecordedTrace) put("steps", JsonArray(t.toolTrace.map { it.json() }))
                put("replyBreaks", JsonArray(t.replyBreaks.map(::JsonPrimitive)))
                put("eventId", t.eventId)
                t.usage.usageCounters()?.let { put("usage", it); put("tokenDays", t.activityDays().daysJson()) }
                put("previous", JsonArray(t.previousTurns.map(ChatTurn::json)))
            }
        })
    }
    fun showFiles(waiting: List<PrismFile>, items: List<PrismFile>, open: (PrismFile) -> Unit) {
        files = items; openFile = open
        publish("files", buildJsonObject {
            put("pending", JsonArray(waiting.map { buildJsonObject { put("id", it.id); put("name", it.name) } }))
            put("items", JsonArray(items.map { it.json() }))
        })
    }
}

