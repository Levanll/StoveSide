package cn.levanll.stoveside.update

internal enum class UpdateOffer {
    UP_TO_DATE,
    NO_APK,
    DOWNLOADABLE,
}

internal fun selectUpdateOffer(newerVersion: Boolean, apkUrl: String): UpdateOffer = when {
    !newerVersion -> UpdateOffer.UP_TO_DATE
    apkUrl.isBlank() -> UpdateOffer.NO_APK
    else -> UpdateOffer.DOWNLOADABLE
}
