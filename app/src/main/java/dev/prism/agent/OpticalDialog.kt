package dev.prism.agent

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.textclassifier.TextClassifier
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.suspendCancellableCoroutine

/** A floating native window whose entire card stays reachable when the keyboard is open. */
internal class OpticalDialog(
    private val activity: Activity,
    title: String,
    private val secure: Boolean = false,
) {
    val ui = ChatDesign(activity)
    private val dialog = Dialog(activity, if (ui.dark) android.R.style.Theme_Material_Dialog_NoActionBar
        else android.R.style.Theme_Material_Light_Dialog_NoActionBar)
    private val body = ui.stack()
    private val actions = ui.row()
    private val secretFields = mutableListOf<EditText>()
    private var afterDismiss: () -> Unit = {}
    val isShowing get() = dialog.isShowing
    private val ownerWindow = activity.window.decorView
    private val ownerListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = dismiss()
    }
    private val resizeListener = View.OnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
        if (isShowing && r - l != oldR - oldL) sizeWindow()
    }

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setOwnerActivity(activity)
        dialog.setTitle(title)
        dialog.setCanceledOnTouchOutside(true)
        requireNotNull(dialog.window).apply {
            if (secure) addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(if (ui.dark) .54f else .33f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            setWindowAnimations(0)
        }
        val content = ui.stack().apply {
            ui.pad(this, 18, 16)
            isFocusableInTouchMode = true
            descendantFocusability = android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS
        }
        val head = ui.row()
        head.addView(ui.text(title, 21, ui.ink, true).apply {
            isAccessibilityHeading = true
        }, ui.params(0, -2, 1f))
        ui.gap(head, 6)
        head.addView(ui.iconButton(R.drawable.ic_close, "关闭") { dialog.cancel() }.apply {
            background = InsetDrawable(ui.touch(ui.inset, 20, ui.line), ui.dp(5))
        }, ui.params(48, 48))
        content.addView(head, ui.params())
        ui.gap(content, 8)
        content.addView(body, ui.params())
        content.addView(actions, ui.params().apply { topMargin = ui.dp(14) })
        actions.visibility = View.GONE
        val card = ScrollView(activity).apply {
            background = ui.shape(ui.paper, 24, ui.line)
            clipToOutline = true
            elevation = ui.dp(6).toFloat()
            outlineAmbientShadowColor = 0x5512292A
            outlineSpotShadowColor = 0x7712292A
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(content)
        }
        val surround = FrameLayout(activity).apply {
            clipChildren = false
            clipToPadding = false
            ui.pad(this, 12, 12)
            if (secure) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
                isSaveFromParentEnabled = false
                isSaveEnabled = false
            }
            addView(card, FrameLayout.LayoutParams(-1, -2))
        }
        dialog.setContentView(surround)
        dialog.setOnDismissListener {
            secretFields.forEach { it.text.clear() }
            ownerWindow.removeOnAttachStateChangeListener(ownerListener)
            ownerWindow.removeOnLayoutChangeListener(resizeListener)
            afterDismiss()
        }
    }

    private fun sizeWindow() {
        val width = activity.windowManager.currentWindowMetrics.bounds.width()
        dialog.window?.setLayout(width.coerceAtMost(ui.dp(504)), WindowManager.LayoutParams.WRAP_CONTENT)
    }

    fun show(onDismiss: () -> Unit = {}) {
        afterDismiss = onDismiss
        if (activity.isFinishing || activity.isDestroyed) {
            secretFields.forEach { it.text.clear() }
            onDismiss()
            return
        }
        ownerWindow.addOnAttachStateChangeListener(ownerListener)
        ownerWindow.addOnLayoutChangeListener(resizeListener)
        sizeWindow()
        dialog.show()
    }

    fun dismiss() {
        secretFields.forEach { it.text.clear() }
        dialog.dismiss()
    }

    fun add(view: View, space: Int = 0) {
        body.addView(view, ui.params().apply { topMargin = ui.dp(space) })
    }

    fun note(value: String, space: Int = 0) =
        ui.text(value, 14, ui.muted).apply { setLineSpacing(ui.dp(2).toFloat(), 1f); add(this, space) }

    fun field(label: String, hintText: String, type: Int, limit: Int, secret: Boolean = false,
              lines: Int = 1): EditText {
        require(!secret || secure)
        val caption = ui.text(label, 13, ui.ink, true)
        add(caption, 12)
        return EditText(activity).apply {
            id = View.generateViewId()
            caption.labelFor = id
            hint = hintText
            setSingleLine(lines == 1)
            inputType = type
            maxLines = lines
            minHeight = ui.dp(if (lines == 1) 48 else 76)
            gravity = Gravity.START or if (lines == 1) Gravity.CENTER_VERTICAL else Gravity.TOP
            textSize = 15f
            typeface = PrismFonts.ui(activity)
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            highlightColor = ui.mint
            backgroundTintList = null
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), ui.shape(ui.paper, 13, ui.green))
                addState(intArrayOf(), ui.shape(ui.inset, 13, ui.line))
            }
            ui.pad(this, 13, 10)
            filters = arrayOf(InputFilter.LengthFilter(limit))
            if (secret) {
                isSaveEnabled = false
                isSaveFromParentEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                    EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_DONE
                setTextClassifier(TextClassifier.NO_OP)
                secretFields.add(this)
            }
            add(this, 6)
        }
    }

    fun button(label: String, primary: Boolean = false, destructive: Boolean = false) =
        Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            typeface = PrismFonts.ui(activity, 500)
            letterSpacing = 0f
            gravity = Gravity.CENTER
            minWidth = 0
            minimumWidth = 0
            minHeight = ui.dp(48)
            minimumHeight = ui.dp(48)
            stateListAnimator = null
            val fill = when { destructive -> ui.dangerWash; primary -> ui.green; else -> ui.inset }
            val ink = when { destructive -> ui.danger; primary -> ui.onGreen; else -> ui.ink }
            setTextColor(ColorStateList(arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(ui.muted, ink)))
            backgroundTintList = null
            background = StateListDrawable().apply {
                addState(intArrayOf(-android.R.attr.state_enabled), ui.shape(ui.inset, 14, ui.line))
                addState(intArrayOf(), ui.touch(fill, 14, if (primary || destructive) 0 else ui.line))
            }
            ui.pad(this, 12, 8)
        }

    fun action(label: String, primary: Boolean = false, destructive: Boolean = false,
               whenClicked: (() -> Unit)? = null): Button {
        actions.visibility = View.VISIBLE
        if (actions.childCount > 0) ui.gap(actions, 8)
        return button(label, primary, destructive).apply {
            if (whenClicked != null) setOnClickListener { whenClicked() }
            actions.addView(this, ui.params(0, -2, 1f))
        }
    }

    fun status() = note("", 10).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setTextColor(ui.green)
        visibility = View.GONE
    }

    fun confirmRemoval(title: String, message: String, remove: () -> Unit) {
        val confirmation = OpticalDialog(activity, title, secure)
        confirmation.note(message)
        confirmation.action("取消") { confirmation.dismiss() }
        confirmation.action("移除", destructive = true) {
            confirmation.dismiss()
            remove()
        }
        confirmation.show()
    }
}

internal fun TextView.showStatus(value: String) {
    text = value
    visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
}

internal suspend fun requestNativeGoogleCode(activity: Activity): String = suspendCancellableCoroutine { waiting ->
    val dialog = OpticalDialog(activity, "完成 Google 订阅登录", secure = true)
    dialog.note("在 Google 官方页面完成授权后，把授权码或回调网址粘贴在这里。")
    val input = dialog.field("授权结果", "授权码或回调网址", InputType.TYPE_CLASS_TEXT or
        InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 16_384, secret = true)
    dialog.action("取消") { dialog.dismiss() }
    dialog.action("完成登录", primary = true) {
        val code = input.text.toString().trim()
        if (code.isEmpty()) {
            input.error = "请先粘贴授权结果"
            input.requestFocus()
        } else {
            input.text.clear()
            if (waiting.isActive) waiting.resumeWith(Result.success(code))
            dialog.dismiss()
        }
    }
    dialog.show { if (waiting.isActive) waiting.cancel() }
    waiting.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
}
