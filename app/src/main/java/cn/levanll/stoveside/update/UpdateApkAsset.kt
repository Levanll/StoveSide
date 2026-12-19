package cn.levanll.stoveside.update

internal data class UpdateApkAsset(val name: String, val url: String, val sizeBytes: Long)

internal fun selectCanonicalUpdateApk(versionName: String, assets: List<UpdateApkAsset>): UpdateApkAsset? {
    val expected = "StoveSide-$versionName.apk"
    return assets.singleOrNull { it.name == expected }?.takeIf { it.url.isNotBlank() }
}
