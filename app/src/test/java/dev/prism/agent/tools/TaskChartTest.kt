package dev.prism.agent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class TaskChartTest {
    private fun chart(style: String, series: String, x: String = "{}", y: String = "{}"): TaskChart {
        val input = """{"name":"图表.png","style":"$style","series":$series,"x_axis":$x,"y_axis":$y}"""
        return TaskChart.parse(Json.parseToJsonElement(input).jsonObject)
    }

    @Test fun groupedBarsIncludeZeroAndKeepCategoryAlignment() {
        val data = chart("bar", """[{"values":[-2,4]},{"values":[8,3]}]""", """{"data":["甲","乙"]}""")
        assertEquals(listOf("甲","乙"), data.labels)
        assertEquals(0.2f, data.y.position(0.0), 0.001f)
        assertEquals(1.0, data.series[1].points[1].x, 0.0)
        val positive = chart("bar", """[{"values":[3,8]}]""")
        assertEquals("0", positive.y.tick(0f))
    }

    @Test fun scalesMapConstantAndLogarithmicValuesWithoutDivisionByZero() {
        val data = chart("scatter", """[{"points":[{"x":1,"y":4},{"x":100,"y":4}]}]""", """{"scale":"log"}""")
        assertEquals(.5f, data.x.position(10.0), 0.0001f)
        assertEquals("10", data.x.tick(.5f))
        assertEquals(.5f, data.y.position(4.0), 0.0001f)
        assertEquals(emptyList<String>(), data.labels)
    }

    @Test fun rejectsMisleadingOrInvalidChartData() {
        val values = """[{"values":[0,8]}]"""
        assertThrows(ToolProblem::class.java) { chart("line", values, """{"data":["甲"]}""") }
        assertThrows(ToolProblem::class.java) { chart("line", values, y="""{"scale":"log"}""") }
        assertThrows(ToolProblem::class.java) { chart("bar", values, y="""{"min":1}""") }
        assertThrows(ToolProblem::class.java) { chart("scatter", values) }
        assertThrows(ToolProblem::class.java) { chart("line", """[{"values":[1e9999]}]""") }
        assertThrows(ToolProblem::class.java) { chart("line", """[{"values":[1],"color":"red"}]""") }
    }
}
