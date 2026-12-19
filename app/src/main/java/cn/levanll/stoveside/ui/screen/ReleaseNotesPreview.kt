package cn.levanll.stoveside.ui.screen

internal data class ReleaseNotesPreview(val text: String, val hasMore: Boolean)

internal fun releaseNotesPreview(notes: String): ReleaseNotesPreview {
    var end = 0
    var count = 0
    while (end < notes.length && count < 400) {
        end += Character.charCount(notes.codePointAt(end))
        count++
    }
    return ReleaseNotesPreview(notes.substring(0, end), end < notes.length)
}
