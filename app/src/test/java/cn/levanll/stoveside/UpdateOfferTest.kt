package cn.levanll.stoveside

import cn.levanll.stoveside.update.UpdateOffer
import cn.levanll.stoveside.update.selectUpdateOffer
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateOfferTest {

    @Test
    fun sameOrOlderVersionIsNotOfferedEvenWithAnApk() {
        assertEquals(UpdateOffer.UP_TO_DATE, selectUpdateOffer(false, "https://example.test/app.apk"))
        assertEquals(UpdateOffer.UP_TO_DATE, selectUpdateOffer(false, ""))
    }

    @Test
    fun newerVersionWithoutAnApkHasADistinctStatus() {
        assertEquals(UpdateOffer.NO_APK, selectUpdateOffer(true, ""))
        assertEquals(UpdateOffer.NO_APK, selectUpdateOffer(true, "   "))
    }

    @Test
    fun onlyNewerVersionWithAnApkIsDownloadable() {
        assertEquals(UpdateOffer.DOWNLOADABLE, selectUpdateOffer(true, "https://example.test/app.apk"))
    }
}
