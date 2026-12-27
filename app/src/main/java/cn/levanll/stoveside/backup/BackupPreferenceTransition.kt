package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import java.util.Collections
import java.util.concurrent.CancellationException

/**
 * Inactive pure strict preference transition oracle. This is not a
 * persistence receipt; a trusted future physical adapter must supply exact
 * owned before/after observations and the actual commit() return value.
 */
internal object BackupPreferenceTransition {
    enum class Key(val wire: String) { LANG("lang"), ALARM("alarm_mode") }
    private val stamp = Any()
    class Captured internal constructor(private val owner: Any, val prefs: Prefs) {
        internal fun belongsTo(expected: Any) = owner === expected
    }

    private fun valid(key: String, value: String): Boolean = when (key) {
        Key.LANG.wire -> value == "zh" || value == "en"
        Key.ALARM.wire -> value in listOf("sound_vibrate", "vibrate", "notification")
        else -> false
    }

    /** Bounded detached raw map: absent explicit defaults remain distinct. */
    fun capture(source: Map<*, *>): Captured? {
        try {
            val expected = source.size
            if (expected !in 0..2) return null
            val raw = LinkedHashMap<String, Cell>()
            val observed = source.entries.iterator()
            var count = 0
            while (observed.hasNext()) {
                if (count >= 2) return null
                val entry = observed.next()
                val key = entry.key as? String ?: return null
                val value = entry.value as? String ?: return null
                if (!valid(key,value) || raw.put(key,Cell.Text(value)) != null) return null
                count++
            }
            if (count != expected || source.size != expected || raw.size != expected) return null
            return Captured(stamp,state(raw))
        } catch (t: Exception) {
            if (t is CancellationException) throw t
            return null
        }
    }

    private fun state(raw: Map<String, Cell>): Prefs = Prefs(
        Collections.unmodifiableMap(LinkedHashMap(raw)),
        (raw[Key.LANG.wire] as? Cell.Text)?.value ?: "zh",
        (raw[Key.ALARM.wire] as? Cell.Text)?.value ?: "sound_vibrate"
    )

    /**
     * An ordinary explicit preference choice writes that exact key even
     * when its effective value equals the absent default. No other raw key
     * may change; a false physical result is never positive evidence.
     */
    fun verified(before: Captured?, after: Captured?, key: Key, value: String, committed: Boolean): Boolean {
        if (!committed || before == null || after == null || !valid(key.wire,value) ||
            !before.belongsTo(stamp) || !after.belongsTo(stamp)) return false
        val expected = LinkedHashMap(before.prefs.raw)
        expected[key.wire] = Cell.Text(value)
        return after.prefs == state(expected)
    }
}
