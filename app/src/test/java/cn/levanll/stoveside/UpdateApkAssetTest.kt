package cn.levanll.stoveside

import cn.levanll.stoveside.update.UpdateApkAsset
import cn.levanll.stoveside.update.selectCanonicalUpdateApk
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class UpdateApkAssetTest {
    private val official = UpdateApkAsset("StoveSide-1.0.8.apk", "https://example.invalid/official.apk", 17)
    private val unrelated = UpdateApkAsset("test.apk", "https://example.invalid/test.apk", 4)

    @Test
    fun picksTheCanonicalAssetInEitherOrder() {
        for (assets in listOf(
            listOf(official), listOf(official, unrelated), listOf(unrelated, official),
            listOf(unrelated.copy(url = ""), official)
        )) {
            assertSame(official, selectCanonicalUpdateApk("1.0.8", assets))
        }
    }

    @Test
    fun rejectsUnavailableOrAmbiguousCanonicalAssets() {
        val blank = official.copy(url = "  ")
        for (assets in listOf(
            emptyList(), listOf(unrelated, official.copy(name = "StoveSide-1.0.7.apk")),
            listOf(blank), listOf(official, blank), listOf(official, official.copy(url = unrelated.url)),
            listOf(official.copy(name = "stoveside-1.0.8.apk"))
        )) {
            assertNull(selectCanonicalUpdateApk("1.0.8", assets))
        }
    }
}
