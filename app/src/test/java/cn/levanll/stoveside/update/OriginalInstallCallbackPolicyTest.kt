package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test

/** Pure policy portions; actual Intent and PackageManager fixture separate. */
class OriginalInstallCallbackPolicyTest {
    @Test fun exactReviewedApiActionBoundaryAndUnsupportedVersions() {
        for(api in 24..28)assertEquals("android.content.pm.action.CONFIRM_PERMISSIONS",OriginalInstallCallbackParser.confirmAction(api))
        for(api in 29..34)assertEquals("android.content.pm.action.CONFIRM_INSTALL",OriginalInstallCallbackParser.confirmAction(api))
        for(api in listOf(Int.MIN_VALUE,-1,0,21,23,35,36,Int.MAX_VALUE))
            assertNull(OriginalInstallCallbackParser.confirmAction(api))
    }

    @Test fun boundedPackageNamesNoWhitespaceCoercionOrPath() {
        for(pkg in listOf("cn.levanll.stoveside","com.android.packageinstaller","a.b","A.b_2"))
            assertTrue(OriginalInstallCallbackParser.packageName(pkg))
        for(pkg in listOf(null,"","android","a.","a..b",".a.b","a.1b"," a.b","a.b ","a/b","a.b:provider",
            "a.b\n","a.b\u0000","a.\u200Bb","a."+"b".repeat(254)))
            assertFalse(OriginalInstallCallbackParser.packageName(pkg))
        assertTrue(OriginalInstallCallbackParser.packageName("a."+"b".repeat(253)))
    }
}
