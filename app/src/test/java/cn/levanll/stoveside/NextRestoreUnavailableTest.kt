package cn.levanll.stoveside

import cn.levanll.stoveside.backup.ImportResult
import cn.levanll.stoveside.backup.NextRestorePolicy
import org.junit.Assert.assertSame
import org.junit.Test

class NextRestoreUnavailableTest {
    @Test fun restorePolicyAlwaysReturnsTypedUnavailable() {
        repeat(2) {
            assertSame(ImportResult.Unavailable, NextRestorePolicy.reject())
        }
    }
}
