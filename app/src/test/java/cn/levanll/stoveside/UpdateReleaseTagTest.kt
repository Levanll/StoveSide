package cn.levanll.stoveside

import cn.levanll.stoveside.update.parseCanonicalUpdateVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateReleaseTagTest {
    @Test
    fun acceptsCanonicalStableTagsWithinComparatorRange() {
        val versions = (0..7).map { "1.0.$it" } +
            listOf("1.0.10", "0.0.0", "2147483647.2147483647.2147483647")
        for (version in versions) assertEquals(version, parseCanonicalUpdateVersion("v$version"))
    }

    @Test
    fun rejectsMissingMalformedAndOverflowingTags() {
        val tags = listOf(
            null, Any(), 107, true, "", "1.0.7", "V1.0.7", "v1.0", "v1.0.7.0",
            " v1.0.7", "v1.0.7\n", "v1.0.07", "v1.0.7-beta", "v1.0.7+build",
            "v1.+0.7", "v１.0.7", "v2147483648.0.0", "v1.2147483648.0",
            "v1.0.2147483648", "v1234567890123.0.0",
        )
        for (tag in tags) assertNull("tag=$tag", parseCanonicalUpdateVersion(tag))
    }
}
