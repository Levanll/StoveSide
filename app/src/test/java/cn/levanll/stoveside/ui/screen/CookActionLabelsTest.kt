package cn.levanll.stoveside.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookActionLabelsTest {
    private val zh: (String, String) -> String = { chinese, _ -> chinese }
    private val en: (String, String) -> String = { _, english -> english }

    @Test
    fun exactDisplayedTitleCollisionUsesStableIdRankNotUrgencyOrder() {
        // Naturally reachable: #1 disappeared; count-based numbering reuses #2.
        val older = CookTitleIdentity(50, "Soup", "#2")
        val newer = CookTitleIdentity(91, "Soup", "#2")
        val distinct = CookTitleIdentity(60, "Soup", "#3")
        val expected = mapOf(50L to CookTitlePosition(1, 2), 91L to CookTitlePosition(2, 2))
        assertEquals(expected, duplicateCookTitlePositions(listOf(newer, distinct, older)))
        assertEquals(expected, duplicateCookTitlePositions(listOf(older, newer, distinct)))
        assertEquals(expected, duplicateCookTitlePositions(listOf(distinct, older, newer)))
        assertTrue(duplicateCookTitlePositions(listOf(newer, distinct)).isEmpty())
    }

    @Test
    fun collisionKeyIsExactVisibleConcatenationNotRawFieldTupleOrNormalizedText() {
        val rows = listOf(
            CookTitleIdentity(1, "A B", "C"),
            CookTitleIdentity(2, "A", "B C"),
            CookTitleIdentity(3, "a", "B C"),
            CookTitleIdentity(4, "A ", "B C"),
        )
        assertEquals("A B C", cookVisibleTitle("A B", "C"))
        assertEquals("A B C", cookVisibleTitle("A", "B C"))
        assertEquals(mapOf(1L to CookTitlePosition(1, 2), 2L to CookTitlePosition(2, 2)),
            duplicateCookTitlePositions(rows))
    }

    @Test
    fun distinctTitlesRemainExactAndCollisionBadgeIsSeparateBilingualText() {
        val normal = cookDisplayIdentity("红烧肉", "#1", null, zh)
        assertEquals("红烧肉 #1", normal.title)
        assertNull(normal.collisionBadge)
        assertEquals("红烧肉 #1", normal.actionContext)
        val a = cookDisplayIdentity("红烧肉", "#2", CookTitlePosition(1, 2), zh)
        val b = cookDisplayIdentity("Soup", "#2", CookTitlePosition(2, 2), en)
        assertEquals("红烧肉 #2", a.title)
        assertEquals("同名流程（当前显示 1/2）", a.collisionBadge)
        assertEquals("红烧肉 #2；同名流程（当前显示 1/2）", a.actionContext)
        assertEquals("Soup #2", b.title)
        assertEquals("Same label (shown 2/2)", b.collisionBadge)
        assertEquals("Soup #2; Same label (shown 2/2)", b.actionContext)
    }

    @Test
    fun blankAndLiteralLongUserTextArePreservedWithoutRawIdsOrFormatting() {
        val blank = cookDisplayIdentity("", "", null, en)
        assertEquals(" ", blank.title)
        assertNull(blank.collisionBadge)
        assertEquals("Unnamed cooking session", blank.actionContext)
        val rows = listOf(CookTitleIdentity(123456789, "", ""), CookTitleIdentity(987654321, "", ""))
        val rank = duplicateCookTitlePositions(rows)
        val a = cookDisplayIdentity("", "", rank[123456789L], zh)
        assertEquals(" ", a.title)
        assertEquals("未命名烹饪流程；同名流程（当前显示 1/2）", a.actionContext)
        assertFalse(a.actionContext.contains("123456789"))
        val raw = "菜谱\n%\$ {literal} 🍅".repeat(100)
        val long = cookDisplayIdentity(raw, "#2", null, en)
        assertEquals(raw+" #2", long.title)
        assertEquals(raw+" #2", long.actionContext)
    }

    @Test
    fun contextualIconDescriptionsRetainActionAndVisibleSessionStepContext() {
        val a = cookDisplayIdentity("Soup", "#2", CookTitlePosition(1, 2), en)
        val b = cookDisplayIdentity("Soup", "#2", CookTitlePosition(2, 2), en)
        val labels = cookStepIconDescriptions(a, 0, en)
        assertEquals("Start step 1: Soup #2; Same label (shown 1/2)", labels.start)
        assertEquals("Pause step 1: Soup #2; Same label (shown 1/2)", labels.pause)
        assertEquals("Complete step 1: Soup #2; Same label (shown 1/2)", labels.done)
        assertNotEquals(labels.start, cookStepIconDescriptions(b, 0, en).start)
        assertNotEquals(labels.start, cookStepIconDescriptions(a, 1, en).start)
        assertEquals("Delete cooking session: Soup #2; Same label (shown 1/2)", cookDeleteDescription(a, en))
        assertNotEquals(cookDeleteDescription(a, en), cookDeleteDescription(b, en))
        val c = cookDisplayIdentity("汤", "#1", null, zh)
        val chinese = cookStepIconDescriptions(c, 1, zh)
        assertEquals("开始第 2 步：汤 #1", chinese.start)
        assertEquals("暂停第 2 步：汤 #1", chinese.pause)
        assertEquals("完成第 2 步：汤 #1", chinese.done)
        assertEquals("删除烹饪流程：汤 #1", cookDeleteDescription(c, zh))
        assertEquals("Start step 2147483648: Soup #2; Same label (shown 1/2)",
            cookStepIconDescriptions(a, Int.MAX_VALUE, en).start)
    }

    @Test
    fun malformedIdentitySetDoesNotInventPositions() {
        assertTrue(duplicateCookTitlePositions(listOf(CookTitleIdentity(1, "A", "#1"),
            CookTitleIdentity(1, "A", "#1"))).isEmpty())
        assertTrue(duplicateCookTitlePositions(listOf(CookTitleIdentity(0, "A", "#1"),
            CookTitleIdentity(2, "A", "#1"))).isEmpty())
    }
}
