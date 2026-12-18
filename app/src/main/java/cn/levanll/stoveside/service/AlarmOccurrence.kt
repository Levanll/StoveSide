package cn.levanll.stoveside.service

/** Identity for one expiration, or the explicit sound preview. */
internal data class AlarmOccurrence private constructor(val stepId: Long, val dueAt: Long) {
    val isPreview: Boolean get() = stepId == -1L
    val notificationKey: String get() = "$stepId/$dueAt"

    companion object {
        fun from(stepId: Long, dueAt: Long): AlarmOccurrence? = when {
            stepId >= -1L && dueAt > 0L -> AlarmOccurrence(stepId, dueAt)
            else -> null
        }
    }
}

/** Main-thread state for queued commands and the one active alarm. */
internal class AlarmDelivery {
    private val pending = mutableMapOf<AlarmOccurrence, String>()
    private val invalidated = mutableSetOf<AlarmOccurrence>()
    private var active: AlarmOccurrence? = null

    fun enqueue(occurrence: AlarmOccurrence, token: String): Boolean {
        if (occurrence in invalidated || occurrence in pending || active == occurrence) return false
        if (occurrence.isPreview && active?.isPreview == false) return false
        pending[occurrence] = token
        return true
    }

    fun discard(occurrence: AlarmOccurrence, token: String) {
        if (pending[occurrence] == token) pending.remove(occurrence)
    }

    fun deliver(occurrence: AlarmOccurrence?, token: String?): Boolean {
        if (occurrence == null || token == null || pending[occurrence] != token) return false
        pending.remove(occurrence)
        if (occurrence.isPreview && active?.isPreview == false) return false
        if (!occurrence.isPreview) pending.keys.removeAll { it.isPreview }
        active = occurrence
        return true
    }

    /** Cancel even before delivery, including a delayed timer snapshot not yet enqueued. */
    fun cancel(occurrence: AlarmOccurrence?): Boolean {
        if (occurrence == null) return false
        pending.remove(occurrence)
        if (!occurrence.isPreview) invalidated += occurrence
        if (active != occurrence) return false
        active = null
        return true
    }

    fun tracksPreview(occurrence: AlarmOccurrence): Boolean =
        occurrence.isPreview && (active == occurrence || pending.containsKey(occurrence))

    fun clearActive() {
        active = null
    }
}
