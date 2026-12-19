package cn.levanll.stoveside.update

private const val RELEASE_COMPONENT = "(?:0|[1-9][0-9]{0,9})"
private val canonicalReleaseTag = Regex("v$RELEASE_COMPONENT\\.$RELEASE_COMPONENT\\.$RELEASE_COMPONENT")

internal fun parseCanonicalUpdateVersion(rawTag: Any?): String? {
    val tag = rawTag as? String ?: return null
    if (!canonicalReleaseTag.matches(tag)) return null
    val version = tag.substring(1)
    return version.takeIf { it.split('.').all { component -> component.toIntOrNull() != null } }
}
