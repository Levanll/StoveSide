package cn.levanll.stoveside.update

internal data class UpdateArchiveMetadata(val packageName: String, val versionCode: Long)

internal enum class UpdateArchiveCheck {
    READY, UNREADABLE, WRONG_PACKAGE, NOT_NEWER,
}

internal fun checkUpdateArchive(
    expectedPackage: String,
    installedVersionCode: Long,
    archive: UpdateArchiveMetadata?,
): UpdateArchiveCheck {
    if (archive == null || archive.packageName.isBlank() || archive.versionCode <= 0L ||
        installedVersionCode <= 0L
    ) return UpdateArchiveCheck.UNREADABLE
    if (archive.packageName != expectedPackage) return UpdateArchiveCheck.WRONG_PACKAGE
    if (archive.versionCode <= installedVersionCode) return UpdateArchiveCheck.NOT_NEWER
    return UpdateArchiveCheck.READY
}
