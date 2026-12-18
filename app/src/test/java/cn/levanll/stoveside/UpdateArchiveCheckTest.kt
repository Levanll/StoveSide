package cn.levanll.stoveside

import cn.levanll.stoveside.update.UpdateArchiveCheck
import cn.levanll.stoveside.update.UpdateArchiveMetadata
import cn.levanll.stoveside.update.checkUpdateArchive
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateArchiveCheckTest {
    private val pkg = "cn.levanll.stoveside"
    private val current = 8L

    @Test
    fun eligibilityUsesTheParsedPackageAndStrictLongVersionOrder() {
        assertEquals(UpdateArchiveCheck.READY,
            checkUpdateArchive(pkg, current, UpdateArchiveMetadata(pkg, current + 1)))
        assertEquals(UpdateArchiveCheck.NOT_NEWER,
            checkUpdateArchive(pkg, current, UpdateArchiveMetadata(pkg, current)))
        assertEquals(UpdateArchiveCheck.NOT_NEWER,
            checkUpdateArchive(pkg, current, UpdateArchiveMetadata(pkg, current - 1)))
        assertEquals(UpdateArchiveCheck.WRONG_PACKAGE,
            checkUpdateArchive(pkg, current, UpdateArchiveMetadata("example.fixture.other", current + 1)))

        // Codes can exceed the int range on newer Android versions.
        val longCode = 1L shl 32
        assertEquals(UpdateArchiveCheck.READY,
            checkUpdateArchive(pkg, longCode, UpdateArchiveMetadata(pkg, longCode + 1)))
        assertEquals(UpdateArchiveCheck.NOT_NEWER,
            checkUpdateArchive(pkg, longCode + 1, UpdateArchiveMetadata(pkg, longCode)))
    }

    @Test
    fun missingOrInvalidMetadataCannotOfferInstallation() {
        assertEquals(UpdateArchiveCheck.UNREADABLE, checkUpdateArchive(pkg, current, null))
        assertEquals(UpdateArchiveCheck.UNREADABLE,
            checkUpdateArchive(pkg, current, UpdateArchiveMetadata("", 9L)))
        assertEquals(UpdateArchiveCheck.UNREADABLE,
            checkUpdateArchive(pkg, current, UpdateArchiveMetadata(pkg, 0L)))
        assertEquals(UpdateArchiveCheck.UNREADABLE,
            checkUpdateArchive(pkg, 0L, UpdateArchiveMetadata(pkg, 9L)))
    }
}
