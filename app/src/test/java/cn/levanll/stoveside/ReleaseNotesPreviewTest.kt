package cn.levanll.stoveside

import cn.levanll.stoveside.ui.screen.ReleaseNotesPreview
import cn.levanll.stoveside.ui.screen.releaseNotesPreview
import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseNotesPreviewTest {
    @Test fun shortOrEmptyNotesDoNotNeedExpansion() {
        assertEquals(ReleaseNotesPreview("", false), releaseNotesPreview(""))
        assertEquals(ReleaseNotesPreview("短说明", false), releaseNotesPreview("短说明"))
    }

    @Test fun exactLimitDoesNotTruncateAstralCodePoint() {
        val exact = "a".repeat(399) + "🍲"
        assertEquals(ReleaseNotesPreview(exact, false), releaseNotesPreview(exact))
        assertEquals(ReleaseNotesPreview(exact, true), releaseNotesPreview(exact + "English marker"))
    }

    @Test fun longPreviewCountsCodePointsRatherThanUtf16Units() {
        val prefix = "🍲".repeat(400)
        assertEquals(ReleaseNotesPreview(prefix, true), releaseNotesPreview(prefix + "中文"))
    }
}
