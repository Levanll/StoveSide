package cn.levanll.stoveside

import cn.levanll.stoveside.domain.RecipeParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeParserTest {

    @Test
    fun `parses chinese minutes`() {
        val r = RecipeParser.parse("红烧肉\n1. 五花肉切块，冷水下锅焯5分钟\n2. 炒糖色，小火10分钟", "fallback")
        assertEquals("红烧肉", r.name)
        assertEquals(2, r.steps.size)
        assertEquals(5 * 60, r.steps[0].durationSec)
        assertEquals(10 * 60, r.steps[1].durationSec)
        assertTrue(r.steps[0].title.contains("五花肉"))
    }

    @Test
    fun `parses english units`() {
        val r = RecipeParser.parse("Pancakes\n- Whisk the batter 2 mins\n- Fry on medium heat for 90 seconds", "p")
        assertEquals(2, r.steps.size)
        assertEquals(120, r.steps[0].durationSec)
        assertEquals(90, r.steps[1].durationSec)
    }

    @Test
    fun `chinese numerals`() {
        assertEquals(15.0, RecipeParser.parseNumber("十五")!!, 0.001)
        assertEquals(20.0, RecipeParser.parseNumber("二十")!!, 0.001)
        assertEquals(0.5, RecipeParser.parseNumber("半")!!, 0.001)
        assertEquals(1800, RecipeParser.toSeconds("半", "小时"))
    }

    @Test
    fun `unparseable text is kept as a note`() {
        val r = RecipeParser.parse("随便写点东西没有时间", "菜")
        assertEquals(1, r.steps.size)
        assertEquals(0, r.steps[0].durationSec)
        assertTrue(r.steps[0].title.isNotBlank())
    }

    @Test
    fun `absurd duration dropped`() {
        assertEquals(0, RecipeParser.toSeconds("99", "小时"))
    }
    @Test
    fun `version comparison`() {
        assertEquals(1, cn.levanll.stoveside.update.UpdateChecker.compareVersions("1.0.1", "1.0.0"))
        assertEquals(-1, cn.levanll.stoveside.update.UpdateChecker.compareVersions("1.0.0", "1.1.0"))
        assertEquals(0, cn.levanll.stoveside.update.UpdateChecker.compareVersions("v1.0.0", "1.0.0"))
        assertEquals(1, cn.levanll.stoveside.update.UpdateChecker.compareVersions("1.2", "1.1.9"))
    }
    @Test
    fun `half hour with counter`() {
        // 「一个半小时」= 90 分钟，不是 30 分钟
        assertEquals(5400, RecipeParser.parse("炖一个半小时", "x").steps[0].durationSec)
        assertEquals(5400, RecipeParser.parse("1个半小时", "x").steps[0].durationSec)
        assertEquals(1800, RecipeParser.parse("半小时", "x").steps[0].durationSec)
        // 「两小时半」= 2.5 小时 = 9000 秒，与「一个半小时」不是一回事
        assertEquals(9000, RecipeParser.parse("两小时半", "x").steps[0].durationSec)
    }

    @Test
    fun `english single h unit`() {
        assertEquals(3600, RecipeParser.parse("bake 1h", "x").steps[0].durationSec)
        assertEquals(5400, RecipeParser.parse("simmer 1.5h", "x").steps[0].durationSec)
    }

    @Test
    fun `whole complete quantities and exact fractional units are accepted`() {
        val cases = mapOf(
            "煮1234秒" to 1234,
            "1.25分钟" to 75,
            "bake 1.25 hours" to 4500,
            "bake 0.005h" to 18,
            "Rest. 5 minutes" to 300,
            "Rest． 5 minutes" to 300,
            "煮43200秒" to 43200,
            "煮720分钟" to 43200,
            "炖12小时" to 43200,
            "炖11个半小时" to 41400,
            "炖十一个半小时" to 41400,
            "1个半h" to 5400,
            "1 个半 h" to 5400,
            "11个半h" to 41400,
            "两小时半" to 9000,
            "焖半个小时" to 1800,
            "煮半分钟" to 30,
            "煮十五分钟" to 900,
            "煮两分钟" to 120,
            "时间：5分钟" to 300,
            "1. 煮5分钟" to 300,
            "1.煮5分钟" to 300,
            "- 煮5分钟" to 300,
            "-煮5分钟" to 300,
        )
        cases.forEach { (line, expected) ->
            val step = RecipeParser.parse(line, "x").steps.single()
            assertEquals(line, expected, step.durationSec)
        }
    }

    @Test
    fun `invalid complete amounts stay untimed and preserve all text`() {
        val cases = listOf(
            "煮43201秒", "煮721分钟", "炖12个半小时", "炖99个半小时",
            "炖9999个半小时", "炖12小时半", "炖1.5个半小时",
            "12个半h", "半小时半", "1个半h半", "两小时半半", "1.5小时半",
            "煮1.25秒", "煮0.001h", "煮0秒",
            "1.2.3分钟", "1..25分钟", "煮1e3秒", "煮1,000秒", "煮1 000秒",
            "煮1/2分钟", "煮5-10分钟", "煮5至10分钟", "煮5到10分钟",
            "煮1 000秒", "煮.5分钟", "-5分钟", "+5分钟",
            "- 5分钟", "- 5 minutes", "-\t5分钟", "- 5分钟", "- .5分钟", "- 半小时",
            "5 to 10 minutes", "5 TO 10 minutes", "2×5分钟", "2 x 5 minutes",
            "＋ 5分钟", "− 5分钟", "～ 5分钟", "~5分钟", "~ 5分钟",
            "煮５分钟", "煮十十分钟", "煮二三分钟", "煮1二分钟",
            "煮999999999999999999999999999999999999999999秒",
        )
        cases.forEach { line ->
            val step = RecipeParser.parse(line, "x").steps.single()
            assertEquals(line, 0, step.durationSec)
            assertEquals(line, line, step.title + step.note)
        }
    }

    @Test
    fun `first complete time wins and invalid first amount is not skipped`() {
        val valid = RecipeParser.parse("煮5分钟再焖半小时", "x").steps.single()
        assertEquals(300, valid.durationSec)
        assertEquals("再焖半小时", valid.note)
        listOf("焖12个半小时再煮5分钟", "~ 5分钟再煮10分钟", "半小时半再炒2分钟", "5 to 10 minutes then fry 2 minutes").forEach { invalid ->
            val step = RecipeParser.parse(invalid, "x").steps.single()
            assertEquals(invalid, 0, step.durationSec)
            assertEquals(invalid, invalid, step.title + step.note)
        }
        // Adjacent complete expressions remain a first timer plus an intact note;
        // this tranche does not invent combined-duration semantics.
        val adjacent = RecipeParser.parse("炖1小时30分钟", "x").steps.single()
        assertEquals(3600, adjacent.durationSec)
        assertEquals("30分钟", adjacent.note)
        val repeatedUnit = RecipeParser.parse("Rest 5 minutes to 10 minutes", "x").steps.single()
        assertEquals(300, repeatedUnit.durationSec)
        assertEquals("to 10 minutes", repeatedUnit.note)
    }

    @Test
    fun `untimed rejected long lines retain Unicode code points and notes`() {
        val malformed = "炖" + "🍲".repeat(65) + "12个半小时"
        val tooLong = "炖" + "食".repeat(4096) + "5分钟"
        listOf(malformed, tooLong).forEach { line ->
            val step = RecipeParser.parse(line, "x").steps.single()
            assertEquals(0, step.durationSec)
            assertEquals(60, step.title.codePointCount(0, step.title.length))
            assertEquals(line, step.title + step.note)
        }
    }

    @Test
    fun `public timer conversion rejects nonfinite overflow and inexact seconds`() {
        assertEquals(75, RecipeParser.toSeconds("1.25", "min"))
        assertEquals(43200, RecipeParser.toSeconds("43200", "seconds"))
        listOf("43201", "NaN", "Infinity", "-1", "1.25", "1e3").forEach {
            assertEquals(it, 0, RecipeParser.toSeconds(it, "seconds"))
        }
    }

    @Test
    fun explicitPastedLineBoundariesProduceTheSameOrderedRecipeAsLf() {
        val sourceLines = listOf(
            "酸辣汤",
            "1. 煮5分钟，盖盖",
            "2. Rest 30 seconds, then stir",
            "3. 炒5至10分钟，观察状态",
            "4. 撒香菜🍲",
            "5. 蒸1.25分钟后取出",
        )
        val expected = RecipeParser.ParsedRecipe(
            "酸辣汤",
            listOf(
                RecipeParser.ParsedStep("煮", 300, "盖盖"),
                RecipeParser.ParsedStep("Rest", 30, " then stir"),
                RecipeParser.ParsedStep("炒5至10分钟，观察状态", 0, ""),
                RecipeParser.ParsedStep("撒香菜🍲", 0, ""),
                RecipeParser.ParsedStep("蒸", 75, "后取出"),
            ),
        )
        val separators = listOf(
            "LF" to "\n", "CRLF" to "\r\n", "CR" to "\r",
            "NEL" to "\u0085", "LS" to "\u2028", "PS" to "\u2029",
        )
        separators.forEach { (label, separator) ->
            assertEquals(label, expected, RecipeParser.parse(sourceLines.joinToString(separator), "fallback"))
        }
        val mixed = "\u2029酸辣汤\r\n\r1. 煮5分钟，盖盖\u0085\u00852. Rest 30 seconds, then stir\r" +
            "3. 炒5至10分钟，观察状态\u20284. 撒香菜🍲\n5. 蒸1.25分钟后取出\r\n"
        assertEquals(expected, RecipeParser.parse(mixed, "fallback"))
    }

    @Test
    fun explicitPastedSeparatorsPreserveLongUntimedUnicodeAndLaterIndependentStep() {
        val fullBody = "检查" + "🍲".repeat(2050) + "5分钟"
        val sourceLines = listOf("Long recipe", "1. $fullBody", "2. Rest 59 seconds, keep covered")
        val lf = RecipeParser.parse(sourceLines.joinToString("\n"), "fallback")
        assertEquals("Long recipe", lf.name)
        assertEquals(2, lf.steps.size)
        assertEquals(0, lf.steps[0].durationSec)
        assertEquals(60, lf.steps[0].title.codePointCount(0, lf.steps[0].title.length))
        assertEquals(fullBody, lf.steps[0].title + lf.steps[0].note)
        assertEquals(RecipeParser.ParsedStep("Rest", 59, " keep covered"), lf.steps[1])
        listOf("\r\n", "\r", "\u0085", "\u2028", "\u2029").forEach { separator ->
            assertEquals(lf, RecipeParser.parse(sourceLines.joinToString(separator), "fallback"))
        }
    }

    @Test
    fun punctuationSpacesAndNonLineControlsDoNotBecomeStepBoundaries() {
        val body = "准备，混合；搅拌\t均匀\u00a0后\u200b放凉\u000b观察\u000c记录"
        val recipe = RecipeParser.parse("Soup\n1. $body", "fallback")
        assertEquals("Soup", recipe.name)
        assertEquals(1, recipe.steps.size)
        assertEquals(0, recipe.steps.single().durationSec)
        assertEquals(body, recipe.steps.single().title + recipe.steps.single().note)
    }

    @Test
    fun separatorOnlySourceRetainsExistingFallbackShapeWithoutPhantomSteps() {
        listOf("\n", "\r\n", "\r", "\u0085", "\u2028", "\u2029").forEach { separator ->
            val source = separator + separator
            assertEquals(
                RecipeParser.ParsedRecipe("fallback", listOf(RecipeParser.ParsedStep("fallback", 0, source.trim()))),
                RecipeParser.parse(source, "fallback"),
            )
        }
    }
}
