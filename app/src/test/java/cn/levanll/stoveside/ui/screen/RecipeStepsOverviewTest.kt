package cn.levanll.stoveside.ui.screen

import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.TimeText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecipeStepsOverviewTest {
    private val zh: (String, String) -> String = { chinese, _ -> chinese }
    private val en: (String, String) -> String = { _, english -> english }

    private fun steps(vararg durations: Int): List<Step> = durations.mapIndexed { index, seconds ->
        Step(
            id = index.toLong() + 1L,
            recipeId = 1L,
            orderNo = index,
            title = "Step ${index + 1}",
            durationSec = seconds,
        )
    }

    @Test
    fun notLoadedAndEmptyDoNotPretendToHaveZeroSteps() {
        assertNull(recipeStepsOverview(null) { _, _ -> error("no translation before loaded") })
        assertNull(recipeStepsOverview(emptyList()) { _, _ -> error("no translation for empty list") })
    }

    @Test
    fun exactStoredPositiveDurationsCountAndNonpositiveRemainUntimed() {
        val source = steps(Int.MIN_VALUE, -1, 0, 1, 59, 60, 3723, Int.MAX_VALUE)
        val before = source.toList()
        assertEquals("Steps: 8 · With duration: 5 · Untimed: 3", recipeStepsOverview(source, en))
        assertEquals("步骤：8 · 已设时长：5 · 不计时：3", recipeStepsOverview(source, zh))
        assertEquals(before, source)
        assertEquals("Steps: 2 · With duration: 0 · Untimed: 2", recipeStepsOverview(steps(-1, 0), en))
        assertEquals("Steps: 2 · With duration: 2 · Untimed: 0", recipeStepsOverview(steps(1, 60), en))
    }

    @Test
    fun overviewIgnoresLongTitlesAndNotesAndNeverPrunesOrEditsThem() {
        val longTitle = "准备食材🍅".repeat(300)
        val longNote = "Keep the full note. ".repeat(300)
        val source = listOf(steps(60).single().copy(title = longTitle, note = longNote))
        assertEquals("Steps: 1 · With duration: 1 · Untimed: 0", recipeStepsOverview(source, en))
        assertEquals(longTitle, source.single().title)
        assertEquals(longNote, source.single().note)
    }

    @Test
    fun configuredTimerSumNotLoadedAndEmptyDoNotInventAValue() {
        assertNull(recipeConfiguredTimerSum(null) { _, _ -> error("no translation before loaded") })
        assertNull(recipeConfiguredTimerSum(emptyList()) { _, _ -> error("no translation for empty list") })
    }

    @Test
    fun configuredTimerSumAllUntimedIsExplicitInBothLanguages() {
        val source = steps(Int.MIN_VALUE, -1, 0)
        assertEquals(
            "Configured timer sum: none (all steps untimed). Not total cooking time.",
            recipeConfiguredTimerSum(source, en),
        )
        assertEquals(
            "配置计时合计：无（所有步骤均不计时）。不代表实际烹饪总耗时。",
            recipeConfiguredTimerSum(source, zh),
        )
    }

    @Test
    fun configuredTimerSumIsAnExactPositiveSumAndNotACompletionEstimate() {
        val source = steps(Int.MIN_VALUE, -1, 0, 1, 59, 61)
        val before = source.map { it.copy() }
        assertEquals(
            "Configured timer sum: 2 minutes 1 second. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time.",
            recipeConfiguredTimerSum(source, en),
        )
        assertEquals(
            "配置计时合计：2 分钟 1 秒。不代表实际烹饪总耗时；未计时步骤、重叠计时等会影响实际耗时。",
            recipeConfiguredTimerSum(source, zh),
        )
        assertEquals(
            "Configured timer sum: 1 hour 1 minute 1 second. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time.",
            recipeConfiguredTimerSum(steps(3661), en),
        )
        assertEquals(
            "配置计时合计：1 小时 1 分钟 1 秒。不代表实际烹饪总耗时；未计时步骤、重叠计时等会影响实际耗时。",
            recipeConfiguredTimerSum(steps(3661), zh),
        )
        assertEquals(
            "Configured timer sum: 1 second. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time.",
            recipeConfiguredTimerSum(steps(1), en),
        )
        assertEquals(
            "Configured timer sum: 1 hour. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time.",
            recipeConfiguredTimerSum(steps(3600), en),
        )
        assertEquals(before, source)
    }

    @Test
    fun configuredTimerSumExceedingIntMaxDoesNotOverflowOrDropSeconds() {
        val source = steps(Int.MAX_VALUE, Int.MAX_VALUE, 0)
        assertEquals(
            "Configured timer sum: 1193046 hours 28 minutes 14 seconds. Not total cooking time; untimed work and overlapping timers can affect actual elapsed time.",
            recipeConfiguredTimerSum(source, en),
        )
        assertEquals(
            "配置计时合计：1193046 小时 28 分钟 14 秒。不代表实际烹饪总耗时；未计时步骤、重叠计时等会影响实际耗时。",
            recipeConfiguredTimerSum(source, zh),
        )
    }

    @Test
    fun sameExactDurationFormatterUsesBilingualUnitsWithoutRounding() {
        val cases = listOf(
            Triple(Int.MIN_VALUE, "不计时", "No timer"),
            Triple(-1, "不计时", "No timer"),
            Triple(0, "不计时", "No timer"),
            Triple(1, "1 秒", "1s"),
            Triple(59, "59 秒", "59s"),
            Triple(60, "1 分", "1m"),
            Triple(61, "1 分 1 秒", "1m 1s"),
            Triple(3600, "1 小时", "1h"),
            Triple(3723, "1 小时 2 分 3 秒", "1h 2m 3s"),
            Triple(Int.MAX_VALUE, "596523 小时 14 分 7 秒", "596523h 14m 7s"),
        )
        cases.forEach { (seconds, chinese, english) ->
            assertEquals("Chinese duration $seconds", chinese, TimeText.durationWithTranslation(seconds, zh))
            assertEquals("English duration $seconds", english, TimeText.durationWithTranslation(seconds, en))
        }
    }
}
