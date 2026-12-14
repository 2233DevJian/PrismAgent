package dev.prism.agent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.roundToInt

/** Native drawing and type shared by the conversation and its navigation panels. */
internal fun isPrismDark(mode: String?, systemDark: Boolean) = when (mode) {
    "light" -> false
    "dark" -> true
    else -> systemDark
}

private fun Context.darkAppearance(): Boolean {
    val mode = getSharedPreferences("prism_service", Context.MODE_PRIVATE).getString("optical_theme", "system")
    val night = android.content.res.Configuration.UI_MODE_NIGHT_MASK
    return isPrismDark(mode, resources.configuration.uiMode and night == android.content.res.Configuration.UI_MODE_NIGHT_YES)
}

internal fun nativeTheme(context: Context) = if (context.darkAppearance())
    android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar

internal class ChatDesign(val context: Context) {
    val dark = context.darkAppearance()
    val ink = if (dark) Color.rgb(241, 247, 246) else Color.rgb(20, 28, 29)
    val muted = if (dark) Color.rgb(172, 191, 192) else Color.rgb(81, 104, 106)
    val green = if (dark) Color.rgb(110, 231, 220) else Color.rgb(10, 107, 101)
    val mint = if (dark) Color.rgb(27, 56, 55) else Color.rgb(228, 242, 239)
    val line = if (dark) Color.rgb(55, 71, 72) else Color.rgb(212, 225, 221)
    val paper = if (dark) Color.rgb(21, 29, 31) else Color.rgb(252, 254, 253)
    val inset = if (dark) Color.rgb(26, 36, 38) else Color.rgb(241, 246, 244)
    val onGreen = if (dark) Color.rgb(10, 39, 38) else Color.WHITE
    val danger = if (dark) Color.rgb(255, 151, 157) else Color.rgb(158, 45, 58)
    val dangerWash = if (dark) Color.rgb(60, 36, 41) else Color.rgb(251, 234, 236)
    val white = Color.WHITE
    fun dp(n: Int) = (context.resources.displayMetrics.density * n).roundToInt()
    fun shape(fill: Int, radius: Int, border: Int = 0) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (border != 0) setStroke(dp(1), border)
    }
    fun touch(fill: Int = Color.TRANSPARENT, radius: Int = 15, border: Int = 0) =
        RippleDrawable(ColorStateList.valueOf(if (dark) 0x3372D0B7 else 0x180C6353), shape(fill, radius, border), shape(white, radius))

    fun text(value: String, size: Int, color: Int = ink, medium: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
        includeFontPadding = false
        typeface = PrismFonts.ui(context, if (medium) 500 else 400)
    }
    fun wordmark(size: Int) = text("Prism", size).apply {
        typeface = PrismFonts.ui(context, 700)
        letterSpacing = -0.055f
    }
    fun icon(res: Int, color: Int = green) = ImageView(context).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun iconButton(res: Int, label: String, action: () -> Unit) = ImageButton(context).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(ink)
        contentDescription = label
        tooltipText = label
        scaleType = ImageView.ScaleType.CENTER
        background = touch()
        setOnClickListener { action() }
    }
    fun stack() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    fun params(w: Int = -1, h: Int = -2, weight: Float = 0f) =
        LinearLayout.LayoutParams(if (w < 0) w else dp(w), if (h < 0) h else dp(h), weight)
    fun pad(v: View, x: Int, y: Int) = v.setPadding(dp(x), dp(y), dp(x), dp(y))
    fun gap(box: LinearLayout, n: Int) {
        box.addView(Space(context), if (box.orientation == LinearLayout.VERTICAL) params(1, n) else params(n, 1))
    }
    fun actionRow(res: Int, title: String, detail: String = "", click: () -> Unit) = row().apply {
        minimumHeight = dp(54)
        pad(this, 12, 7)
        background = touch()
        addView(icon(res), params(21, 21))
        gap(this, 14)
        val labels = stack()
        labels.addView(text(title, 15, ink, true))
        if (detail.isNotBlank()) {
            gap(labels, 3)
            labels.addView(text(detail, 12, muted).apply {
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            })
        }
        addView(labels, params(0, -2, 1f))
        addView(icon(R.drawable.ic_next, muted), params(16, 16))
        isFocusable = true
        setOnClickListener { click() }
    }
}

