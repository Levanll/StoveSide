package cn.levanll.stoveside

import cn.levanll.stoveside.update.NextUpdateChannelUnavailable
import cn.levanll.stoveside.update.UpdateChecker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextUpdateUnavailableTest {
    @Test fun checkFailsClosedWithoutAnUpdateOffer() = runBlocking {
        repeat(2) {
            val result = UpdateChecker.check()
            assertTrue(result.isFailure)
            assertNull(result.getOrNull())
            assertTrue(result.exceptionOrNull() is NextUpdateChannelUnavailable)
            assertEquals("next_update_channel_unavailable", result.exceptionOrNull()?.message)
        }
    }
}
