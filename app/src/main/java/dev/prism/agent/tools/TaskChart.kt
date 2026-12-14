package dev.prism.agent.tools

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

private fun arrayOfItems(item: JsonObject) = buildJsonObject {
    put("type", "array"); put("items", item)
}

private fun fields(vararg entries: Pair<String, JsonObject>) = buildJsonObject {
    put("type", "object"); put("properties", JsonObject(mapOf(*entries))); put("additionalProperties", false)
}

private val axisFields = arrayOf(
    "title" to schemaField("string", "轴标题与单位"),
    "scale" to schemaField("string", "数值轴 linear 或 log，默认 linear"),
    "min" to schemaField("number", "数值轴下限"),
    "max" to schemaField("number", "数值轴上限")
)

internal val chartDefinition = tool("create_chart",
    "生成本任务可预览、分享的 PNG 图表。折线和分组柱图用 values，X 为等距类目；散点用 points。数值轴范围须包含全部数据，log 须全为正数。柱图使用线性轴并包含零点。", mapOf(
        "name" to schemaField("string", "PNG 文件名"),
        "title" to schemaField("string", "图表标题"),
        "style" to schemaField("string", "line、bar 或 scatter"),
        "x_axis" to fields(*axisFields, "data" to arrayOfItems(schemaField("string", "类目名称，与 values 一一对应"))),
        "y_axis" to fields(*axisFields),
        "series" to arrayOfItems(fields(
            "name" to schemaField("string", "图例名称，最多 12 组"),
            "color" to schemaField("string", "可选 #RRGGBB"),
            "values" to arrayOfItems(schemaField("number", "最多 2000 项，柱图合计最多 600 根")),
            "points" to arrayOfItems(fields("x" to schemaField("number", "横坐标"), "y" to schemaField("number", "纵坐标")))
        ))
    ), setOf("title", "x_axis", "y_axis"))

private fun checkChart(valid: Boolean, message: String) { if (!valid) throw ToolProblem(message) }

private fun JsonObject.text(key: String, fallback: String = "") = if (key in this) toolText(key, 80) else fallback
private fun JsonElement?.number(): Double =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf {
        it == 0.0 || abs(it) in 1e-150..1e150
    } ?: throw ToolProblem("图表坐标需要有效数字。")

private fun JsonElement.asRecord() = this as? JsonObject ?: throw ToolProblem("坐标轴、数据组和散点均须为对象。")
private fun JsonObject.list(key: String, max: Int = 2000) =
    (this[key] as? JsonArray)?.takeIf { it.size in 1..max } ?: throw ToolProblem("$key 需要 1–$max 项数据。")

internal data class ChartPoint(val x: Double, val y: Double)
internal data class ChartSeries(val name: String, val color: String, val points: List<ChartPoint>)

internal class ChartAxis(input: JsonObject, values: List<Double>, bars: Boolean = false) {
    val title = input.text("title")
    val logarithmic = input.text("scale", "linear") == "log"
    private val start: Double
    private val end: Double

    init {
        checkChart(input.text("scale", "linear") in setOf("log", "linear"), "轴刻度须为 linear 或 log。")
        checkChart(!bars || !logarithmic, "柱图须使用线性刻度。")
        val lowest = if (bars) minOf(0.0, values.min()) else values.min()
        val highest = if (bars) maxOf(0.0, values.max()) else values.max()
        val min = if ("min" in input) input["min"].number() else lowest
        val max = if ("max" in input) input["max"].number() else highest
        checkChart(min <= lowest && max >= highest, "坐标范围须包含全部数据和柱图的零点。")
        checkChart(!logarithmic || min > 0, "对数刻度只支持正数。")
        val lower = transform(min)
        val upper = transform(max)
        val padding = if (min == max) {
            if (logarithmic || min == 0.0) 1.0 else abs(min) * .1
        } else 0.0
        start = if ("min" in input) lower else lower - padding
        end = if ("max" in input) upper else upper + padding
        checkChart(start < end, "坐标轴上限须大于下限。")
    }

    private fun transform(n: Double) = if (logarithmic) log10(n) else n
    fun position(n: Double) = ((transform(n) - start) / (end - start)).toFloat()
    fun tick(ratio: Float): String {
        val raw = start * (1 - ratio) + end * ratio
        val n = if (logarithmic) 10.0.pow(raw) else raw
        val number = BigDecimal.valueOf(n).round(MathContext(6)).stripTrailingZeros()
        return if (abs(n) in 0.001..1e7) number.toPlainString() else number.toString()
    }
}

internal class TaskChart private constructor(
    val title: String, val style: String, val series: List<ChartSeries>, val labels: List<String>,
    val x: ChartAxis, val y: ChartAxis,
) {
    companion object {
        private val colors = listOf("#087F78", "#BE4B2F", "#3966A4", "#B47700", "#784DB4", "#AF437D",
            "#437329", "#854E38", "#1987BC", "#424561", "#CC781D", "#707A83")

        fun parse(input: JsonObject): TaskChart {
            input.only("style", "title", "series", "name", "x_axis", "y_axis")
            val style = input.string("style")
            checkChart(style in setOf("line", "bar", "scatter"), "请选择 line、bar 或 scatter。")
            val scatter = style == "scatter"
            val rows = input.list("series", colors.size).mapIndexed { index, item ->
                val row = item.asRecord()
                row.only("name", "color", if (scatter) "points" else "values")
                val color = row.text("color", colors[index])
                checkChart(Regex("#[0-9A-Fa-f]{6}").matches(color), "颜色应使用 #RRGGBB 格式。")
                val points = if (scatter) row.list("points").map {
                    val point = it.asRecord()
                    point.only("x", "y")
                    ChartPoint(point["x"].number(), point["y"].number())
                } else row.list("values").mapIndexed { i, value -> ChartPoint(i.toDouble(), value.number()) }
                ChartSeries(row.text("name", "系列 ${index+1}"), color, points)
            }
            val x = input["x_axis"]?.asRecord() ?: JsonObject(emptyMap())
            val y = input["y_axis"]?.asRecord() ?: JsonObject(emptyMap())
            if (scatter) x.only("title", "scale", "min", "max") else x.only("title", "data")
            y.only("title", "scale", "min", "max")
            val labels = when {
                scatter -> emptyList()
                "data" in x -> x.list("data").map {
                    (it as? JsonPrimitive)?.takeIf { value -> value.isString && value.content.length <= 80 }?.content
                        ?: throw ToolProblem("类目名称须为最多 80 字的字符串。")
                }
                else -> rows.first().points.indices.map { (it+1).toString() }
            }
            checkChart(scatter || rows.all { it.points.size == labels.size }, "各组 values 须与类目数量一致。")
            val points = rows.flatMap { it.points }
            checkChart(style != "bar" || points.size <= 600, "柱图最多 600 根柱，请汇总后绘图。")
            return TaskChart(input.text("title", input.string("name").removeSuffix(".png")), style, rows, labels,
                ChartAxis(x, points.map { it.x }), ChartAxis(y, points.map { it.y }, style == "bar"))
        }
    }

    fun png(): ByteArray {
        val image = Bitmap.createBitmap(1800, 1090 + (series.size-1)/3*60, Bitmap.Config.ARGB_8888)
        try {
            draw(Canvas(image))
            val bytes = ByteArrayOutputStream()
            checkChart(image.compress(Bitmap.CompressFormat.PNG, 100, bytes), "图表编码失败。")
            return bytes.toByteArray()
        } finally { image.recycle() }
    }

    private fun draw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG)
        val left = 245f
        val top = 165f
        val width = 1410f
        val height = 680f
        val bottom = top + height
        val categoryWidth = width / maxOf(1, labels.size)
        fun px(v: Double) = if (labels.isEmpty()) left + width * x.position(v)
            else left + categoryWidth * (v.toFloat() + .5f)
        fun py(v: Double) = bottom - height * y.position(v)

        fun text(value: String, tx: Float, ty: Float, size: Float, limit: Float, align: Paint.Align = Paint.Align.CENTER) {
            pen.textAlign = align
            pen.textSize = size
            pen.color = 0xff192d36.toInt()
            pen.isFakeBoldText = size > 34
            var label = value
            if (pen.measureText(label) > limit) {
                pen.textSize = maxOf(23f, size * limit / pen.measureText(label))
                if (pen.measureText(label) > limit) {
                    label = label.take(pen.breakText(label, true, limit - pen.measureText("…"), null)) + "…"
                }
            }
            canvas.drawText(label, tx, ty, pen)
        }

        text(title, 900f, 73f, 48f, 1650f)
        text(y.title, left, top - 28, 34f, width, Paint.Align.LEFT)
        text(x.title, left + width/2, bottom + 115, 34f, width)
        for (i in 0..4) {
            val t = i/4f
            val cy = bottom - height*t
            pen.strokeWidth = 2f
            pen.color = 0xffdbe4e7.toInt()
            canvas.drawLine(left, cy, left + width, cy, pen)
            text(y.tick(t), left - 20, cy + 11, 32f, left - 50, Paint.Align.RIGHT)
            if (labels.isEmpty()) text(x.tick(t), left + width*t, bottom + 52, 32f, 250f)
        }
        val ticks = minOf(labels.size, 8)
        val tickWidth = categoryWidth * maxOf(1, labels.lastIndex / maxOf(1, ticks - 1))
        for (i in 0 until ticks) {
            val index = (i.toDouble() * labels.lastIndex / maxOf(1, ticks - 1)).roundToInt()
            text(labels[index], px(index.toDouble()), bottom + 52, 31f, tickWidth - 14)
        }
        pen.color = 0xff748790.toInt()
        pen.strokeWidth = 3f
        canvas.drawLine(left, top, left, bottom, pen)
        canvas.drawLine(left, bottom, left+width, bottom, pen)
        if (style == "bar") canvas.drawLine(left, py(0.0), left+width, py(0.0), pen)

        val groupWidth = minOf(categoryWidth * .8f, 110f * series.size)
        val barWidth = groupWidth / series.size
        for ((i, row) in series.withIndex()) {
            pen.color = Color.parseColor(row.color)
            val path = Path()
            for ((j,point) in row.points.withIndex()) {
                val cx = px(point.x)
                val cy = py(point.y)
                when (style) {
                    "scatter" -> canvas.drawCircle(cx, cy, 6f, pen)
                    "bar" -> {
                        val start = cx - groupWidth/2 + i * barWidth
                        val zero = py(0.0)
                        canvas.drawRect(start, minOf(cy,zero), start+barWidth*.93f, maxOf(cy,zero), pen)
                    }
                    "line" -> {
                        if (j==0) path.moveTo(cx, cy) else path.lineTo(cx, cy)
                        if (row.points.size <= 60) canvas.drawCircle(cx,cy,7f,pen)
                    }
                }
            }
            if (style == "line") {
                pen.style = Paint.Style.STROKE
                pen.strokeWidth = 4f
                canvas.drawPath(path,pen)
                pen.style = Paint.Style.FILL
            }
            val legendX = left + i%3 * width/3
            val legendY = 1035f + i/3 * 60
            canvas.drawCircle(legendX, legendY-10f, 11f, pen)
            text(row.name, legendX+22, legendY, 31f, width/3-42, Paint.Align.LEFT)
        }
    }
}
