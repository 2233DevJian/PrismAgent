package dev.prism.agent

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** Only the tray animates. The camera stays centered in a stationary, solid black pill. */
internal class TaskIslandView(
    context: Context, onOpen: () -> Unit, onStop: () -> Unit, onHide: () -> Unit,
) : FrameLayout(context) {
    private val prefs = context.getSharedPreferences("prism_service", Context.MODE_PRIVATE)
    private fun motion() = !prefs.getBoolean("reduce_motion", false) && ValueAnimator.areAnimatorsEnabled()
    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()
    private fun words(size: Float, weight: Int) = TextView(context).apply {
        typeface = PrismFonts.ui(context, weight)
        textSize = size
        includeFontPadding = false
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val amber = 0xffffc772.toInt()
    private var expanded = false
    private var fraction = 0f
    private var animation: ValueAnimator? = null
    private var gap = dp(10)
    private val pill = Capsule()
    private val tray = Tray()
    private val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val title = words(17f, 700).apply {
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = dp(25)
        setPadding(dp(4), 0, dp(4), 0)
    }
    private val detail = words(14f, 400).apply {
        maxLines = 3
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        minHeight = dp(25)
        setTextColor(0xffd5dddf.toInt())
        setLineSpacing(dp(2).toFloat(), 1f)
        setPadding(dp(4), 0, dp(4), 0)
    }
    private val actions = LinearLayout(context)
    private val stop: TextView

    init {
        addView(tray, LayoutParams(-1, -2))
        tray.addView(content, LayoutParams(-1, -2))
        content.addView(title, LinearLayout.LayoutParams(-1, -2))
        content.addView(detail, LinearLayout.LayoutParams(-1, -2))
        content.addView(actions, LinearLayout.LayoutParams(-1, maxOf(dp(44), title.lineHeight + dp(6)))
            .apply { topMargin = dp(17) })
        action("回到 Prism", 125f, 0xffb9e7d5, 0xff000000, onOpen)
        stop = action("停止", 76f, 0xff382327, 0xffffbebc, onStop)
        action("隐藏", 76f, 0xff282c2d, 0xffffffff, onHide)
        tray.visibility = GONE
        addView(pill, LayoutParams(dp(82), dp(32), Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        pill.setOnClickListener { toggle(!expanded) }
        geometry(dp(82), dp(32), gap)
    }

    fun geometry(widthPx: Int, heightPx: Int, gapPx: Int) {
        gap = gapPx
        pill.layoutParams.width = widthPx
        pill.layoutParams.height = heightPx
        (tray.layoutParams as LayoutParams).topMargin = heightPx / 2
        tray.setPadding(dp(16), heightPx - heightPx / 2 + gap + dp(15), dp(16), dp(17))
        requestLayout()
    }

    fun bind(label: String, step: String, running: Boolean, attention: Boolean, canStop: Boolean) {
        if (title.text != label) title.text = label
        title.setTextColor(if (attention) amber else Color.WHITE)
        if (detail.text != step) detail.text = step
        detail.visibility = if (step.isBlank() || step == label) GONE else VISIBLE
        stop.visibility = if (canStop) VISIBLE else GONE
        pill.contentDescription = if (label.startsWith("Prism ")) label else "Prism，$label"
        pill.stateDescription = if (expanded) "收起详情" else "展开详情"
        pill.running = running
        pill.attention = attention
        pill.invalidate()
    }

    private fun action(label: String, weight: Float, fill: Long, ink: Long, click: () -> Unit) =
        words(14f, 650).apply {
            text = label
            setTextColor(ink.toInt())
            val shape = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(fill.toInt()) }
            background = RippleDrawable(ColorStateList.valueOf(0x33ffffff), shape, null)
            actions.addView(this, LinearLayout.LayoutParams(0, -1, weight).apply {
                if (actions.childCount > 0) marginStart = dp(7)
            })
            setOnClickListener { if (expanded && fraction >= .85f && visibility == VISIBLE) click() }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val target = if (tray.visibility == GONE) pill.layoutParams.width else dp(323)
        val width = resolveSize(target, widthMeasureSpec)
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        tray.invalidate()
        if (Build.VERSION.SDK_INT >= 33) {
            // Leave the status bar on both sides of the camera touchable even with the tray open.
            val touches = Region(pill.left, 0, pill.right, minOf(height, pill.bottom + gap))
            if (tray.visibility != GONE) touches.op(0, pill.bottom + gap, width, height, Region.Op.UNION)
            rootSurfaceControl?.setTouchableRegion(touches)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE ||
            (event.actionMasked == MotionEvent.ACTION_DOWN && event.y < pill.bottom + gap &&
                (event.x < pill.left || event.x >= pill.right))) {
            collapse()
            return false
        }
        return super.dispatchTouchEvent(event)
    }

    fun collapse() = toggle(false)

    private fun toggle(show: Boolean) {
        if (expanded == show) return
        expanded = show
        animation?.cancel()
        pill.stateDescription = if (show) "收起详情" else "展开详情"
        tray.importantForAccessibility = if (show) IMPORTANT_FOR_ACCESSIBILITY_AUTO
            else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        tray.visibility = VISIBLE
        animation = ValueAnimator.ofFloat(fraction, if (show) 1f else 0f).apply {
            duration = if (motion()) (280 * abs((if (show) 1f else 0f) - fraction)).toLong() else 0L
            interpolator = PathInterpolator(.24f, .42f, .28f, 1f)
            addUpdateListener {
                fraction = it.animatedValue as Float
                tray.invalidate()
                content.alpha = ((fraction - .68f) / .32f).coerceIn(0f, 1f)
                if (!expanded && fraction == 0f) tray.visibility = GONE
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animation?.end()
        super.onDetachedFromWindow()
    }

    private inner class Tray : FrameLayout(this@TaskIslandView.context) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        private val neck = Path()
        private val body = RectF()
        init { setWillNotDraw(false) }

        override fun onDraw(canvas: Canvas) {
            // Grow down past the system icons before opening the shoulders. Never
            // apply a scale to the neck: it stays flush with both sides of the pill.
            val half = (pill.bottom - top).toFloat()
            val fullTop = half + gap
            val end = half + (height - half) * fraction
            val card = minOf(fullTop, end - half)
            val spread = (end - half - card) / (height - half - fullTop).coerceAtLeast(1f)
            val l = pill.left.toFloat()
            val r = pill.right.toFloat()
            val wing = l * spread
            val bend = minOf(dp(14).toFloat(), card, wing * .4f)
            val radius = minOf(dp(25).toFloat(), half + (end - half - card) * .5f)
            val shoulder = minOf(radius, wing - bend, end - card - radius).coerceAtLeast(0f)
            body.set(l - wing, card, r + (width - r) * spread, end)
            neck.rewind()
            neck.moveTo(l, 0f)
            neck.lineTo(r, 0f)
            neck.lineTo(r, card - bend)
            neck.quadTo(r, card, r + bend, card)
            neck.lineTo(body.right - shoulder, card)
            if (shoulder > 0) neck.arcTo(body.right - 2 * shoulder, card, body.right, card + 2 * shoulder, -90f, 90f, false)
            neck.lineTo(body.right, end - radius)
            neck.arcTo(body.right - 2 * radius, end - 2 * radius, body.right, end, 0f, 90f, false)
            neck.lineTo(body.left + radius, end)
            neck.arcTo(body.left, end - 2 * radius, body.left + 2 * radius, end, 90f, 90f, false)
            neck.lineTo(body.left, card + shoulder)
            if (shoulder > 0) neck.arcTo(body.left, card, body.left + 2 * shoulder, card + 2 * shoulder, 180f, 90f, false)
            neck.lineTo(l - bend, card)
            neck.quadTo(l, card, l, card - bend)
            neck.close()
            canvas.drawPath(neck, ink)
        }

        override fun dispatchDraw(canvas: Canvas) {
            // Uniform scaling keeps glyphs and buttons in proportion as they appear.
            if (fraction <= .68f) return
            canvas.save()
            if (fraction < 1f) {
                val scale = minOf(body.width() / width, body.height() / (height - body.top))
                canvas.scale(scale, scale, width / 2f, body.top)
            }
            super.dispatchDraw(canvas)
            canvas.restore()
        }
    }

    private inner class Capsule : View(this@TaskIslandView.context) {
        var running = false
        var attention = false
        private val glass = BitmapFactory.decodeResource(resources, R.drawable.island_prism)
        private val glassBounds = RectF(-10f, -9.5f, 10f, 9.5f)
        private val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        private val colors = intArrayOf(0xff99f1cc.toInt(), 0xff65dbcc.toInt(), 0xff6bc9ed.toInt(),
            0xff8b9aff.toInt(), 0xffbc95f4.toInt())

        override fun onDraw(canvas: Canvas) {
            val cy = height / 2f
            pen.color = Color.BLACK
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), cy, cy, pen)
            val unit = minOf(height / 32f, width / 82f)
            canvas.save()
            canvas.translate(width * .795f, cy)
            canvas.scale(unit, unit)
            canvas.drawBitmap(glass, null, glassBounds, pen)
            canvas.restore()

            canvas.save()
            canvas.translate(width * .206f, cy)
            canvas.scale(unit, unit)
            when {
                attention -> {
                    pen.color = amber
                    pen.strokeWidth = 3.5f
                    canvas.drawLine(-3.3f, -5f, -3.3f, 5f, pen)
                    canvas.drawLine(3.3f, -5f, 3.3f, 5f, pen)
                }
                else -> {
                    val pulse = running && motion()
                    val t = if (pulse) SystemClock.uptimeMillis() % 2400L else 650L
                    val a = t * 2 * PI / 2400
                    for (i in colors.indices) {
                        val x = 3.65f * (i - 2)
                        val h = if (running) {
                            (2 + (6 - 1.3 * abs(2 - i)) *
                                (.5 + .34 * sin(2 * a - 1.48 * i) + .16 * sin(3 * a + i))).toFloat()
                        } else 3.5f - .75f * abs(2 - i)
                        pen.color = colors[i]
                        canvas.drawRoundRect(x - 1, -h, x + 1, h, 1f, 1f, pen)
                    }
                    if (pulse) postInvalidateDelayed(24L)
                }
            }
            canvas.restore()
        }
    }
}
