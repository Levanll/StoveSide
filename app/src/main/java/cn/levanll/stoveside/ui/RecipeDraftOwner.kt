package cn.levanll.stoveside.ui

import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.RecipePasteSession
import java.util.Collections
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-confined, new-recipe draft only. Nothing here is persisted. */
internal class DraftLifetime {
    var alive = true
        private set
    fun retire() { alive = false }
}

internal class DraftOpening(val lifetime: DraftLifetime, val id: Long)

internal data class DraftRow(
    val key: Long,
    val step: Step,
    val titleReceipt: Long = 0,
    val noteReceipt: Long = 0,
    val minuteReceipt: Long = 0,
)

internal enum class DraftField { Title, Note, Minutes }
internal data class DraftFieldReceipt(val owner: DraftOpening, val key: Long, val field: DraftField, val id: Long,
                                      val previousId: Long, val durationSec: Int)

internal data class DraftView(
    val owner: DraftOpening? = null,
    val revision: Long = 0,
    val rows: List<DraftRow> = emptyList(),
    val name: String = "",
    val note: String = "",
    val paste: RecipePasteSession? = null,
    val discard: Long? = null,
    val nextManualOrderNo: Long = -1L,
    val saving: Boolean = false,
    val saveRejected: Boolean = false,
    val terminal: Long? = null,
) {
    val steps: List<Step> get() = rows.map { it.step }
}

internal class DraftSave(
    val owner: DraftOpening,
    val id: Long,
    val terminalId: Long,
    val recipe: Recipe,
    val steps: List<Step>,
)

/** The only mutation owner. Commit precedes publication; returned receipts can be stale. */
internal class RecipeDraftOwner(initialHighWater: Long = 0) {
    private var highWater = initialHighWater.also { require(it >= 0) }
    private var current = DraftView()
    private val _view = MutableStateFlow(current)
    val view = _view.asStateFlow()
    private var save: DraftSave? = null
    private var dispatched = false

    private fun allocate(count: Int): Long? {
        if (count <= 0 || highWater > Long.MAX_VALUE - count.toLong()) return null
        val first = highWater + 1
        highWater += count.toLong()
        return first
    }

    private fun <T> frozen(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
    private fun publish(next: DraftView) {
        current = next
        _view.value = next
    }

    fun owns(owner: DraftOpening): Boolean = owner.lifetime.alive && current.owner === owner
    fun editable(owner: DraftOpening): Boolean = owns(owner) && !current.saving
    private fun mutable(owner: DraftOpening): Boolean = editable(owner) && current.discard == null
    fun snapshot(owner: DraftOpening): DraftView? = current.takeIf { owns(owner) }
    fun currentRevision(owner: DraftOpening, revision: Long): Boolean = owns(owner) && current.revision == revision

    fun begin(lifetime: DraftLifetime): DraftOpening? {
        if (!lifetime.alive || current.owner != null) return null
        val id = allocate(1) ?: return null
        val owner = DraftOpening(lifetime, id)
        save = null
        dispatched = false
        publish(DraftView(owner = owner, revision = id))
        return owner
    }

    fun retire(owner: DraftOpening) {
        if (current.owner !== owner) return
        save = null
        dispatched = false
        // Do not allocate on retirement: even exhaustion must allow closing.
        publish(DraftView(revision = highWater))
    }

    fun retireLifetime(lifetime: DraftLifetime) {
        lifetime.retire()
        val owner = current.owner
        if (owner?.lifetime === lifetime) retire(owner)
    }

    fun requestDiscard(owner: DraftOpening): Long? {
        if (!mutable(owner) || current.paste != null ||
            (current.name.isEmpty() && current.note.isEmpty() && current.rows.isEmpty())) return null
        val id = allocate(2) ?: return null
        publish(current.copy(discard = id, revision = id, terminal = null))
        return id
    }

    /** Keep, dismiss and confirm all consume exactly the displayed request. */
    fun consumeDiscard(owner: DraftOpening, expected: Long): Long? {
        if (!editable(owner) || current.discard != expected || current.paste != null) return null
        val id = expected + 1L // completion capacity reserved when opening
        publish(current.copy(discard = null, revision = id, terminal = null))
        return id
    }

    fun add(owner: DraftOpening): Long? {
        if (!mutable(owner)) return null
        val old = current
        val minimum = old.rows.minOfOrNull { it.step.orderNo }?.toLong() ?: 0L
        val order = minOf(old.nextManualOrderNo, minimum - 1L)
        if (order < Int.MIN_VALUE.toLong()) return null
        val key = allocate(1) ?: return null
        val step = Step(recipeId = 0, orderNo = order.toInt(), title = "", durationSec = 0)
        publish(old.copy(
            rows = frozen(old.rows + DraftRow(key, step)), revision = key,
            nextManualOrderNo = order - 1L, terminal = null,
        ))
        return key
    }

    private fun rowIndex(key: Long): Int {
        val indices = current.rows.indices.filter { current.rows[it].key == key }
        return indices.singleOrNull() ?: -1
    }

    fun contains(owner: DraftOpening, key: Long): Boolean = owns(owner) && rowIndex(key) >= 0

    fun remove(owner: DraftOpening, key: Long): Boolean {
        if (!mutable(owner)) return false
        val index = rowIndex(key)
        if (index < 0) return false
        val id = allocate(1) ?: return false
        publish(current.copy(rows = frozen(current.rows.filterIndexed { i, _ -> i != index }),
            revision = id, terminal = null))
        return true
    }

    private fun field(owner: DraftOpening, key: Long, kind: DraftField,
                      text: String?, seconds: Int?): DraftFieldReceipt? {
        if (!mutable(owner)) return null
        val index = rowIndex(key)
        if (index < 0) return null
        val id = allocate(1) ?: return null
        val row = current.rows[index]
        val updated = when (kind) {
            DraftField.Title -> row.copy(step = row.step.copy(title = checkNotNull(text)), titleReceipt = id)
            DraftField.Note -> row.copy(step = row.step.copy(note = checkNotNull(text)), noteReceipt = id)
            DraftField.Minutes -> row.copy(step = if (seconds == null) row.step else row.step.copy(durationSec = seconds),
                minuteReceipt = id)
        }
        val rows = current.rows.toMutableList().apply { this[index] = updated }
        publish(current.copy(rows = frozen(rows), revision = id, terminal = null))
        val previous = when (kind) {
            DraftField.Title -> row.titleReceipt
            DraftField.Note -> row.noteReceipt
            DraftField.Minutes -> row.minuteReceipt
        }
        return DraftFieldReceipt(owner, key, kind, id, previous, updated.step.durationSec)
    }

    fun title(owner: DraftOpening, key: Long, value: String) = field(owner, key, DraftField.Title, value, null)
    fun note(owner: DraftOpening, key: Long, value: String) = field(owner, key, DraftField.Note, value, null)
    fun minutes(owner: DraftOpening, key: Long, seconds: Int?) =
        if (seconds != null && (seconds < 0 || seconds % 60 != 0)) null
        else field(owner, key, DraftField.Minutes, null, seconds)

    fun accepts(receipt: DraftFieldReceipt, text: String? = null, seconds: Int? = null): Boolean {
        if (!mutable(receipt.owner)) return false
        val i = rowIndex(receipt.key)
        if (i < 0) return false
        val row = current.rows[i]
        return when (receipt.field) {
            DraftField.Title -> row.titleReceipt == receipt.id && row.step.title == text
            DraftField.Note -> row.noteReceipt == receipt.id && row.step.note == text
            DraftField.Minutes -> row.minuteReceipt == receipt.id && row.step.durationSec == receipt.durationSec &&
                (seconds == null || seconds == receipt.durationSec)
        }
    }

    fun name(owner: DraftOpening, value: String) {
        if (!mutable(owner)) return
        val id = allocate(1) ?: return
        publish(current.copy(name = value, revision = id, terminal = null))
    }

    fun recipeNote(owner: DraftOpening, value: String) {
        if (!mutable(owner)) return
        val id = allocate(1) ?: return
        publish(current.copy(note = value, revision = id, terminal = null))
    }

    fun openPaste(owner: DraftOpening) {
        if (!mutable(owner) || current.paste != null) return
        val id = allocate(1) ?: return
        publish(current.copy(paste = RecipePasteSession(), revision = id, terminal = null))
    }

    fun dismissPaste(owner: DraftOpening, opening: RecipePasteSession) {
        if (!mutable(owner) || current.paste?.isSameOpening(opening) != true) return
        val id = allocate(1) ?: return
        publish(current.copy(paste = null, revision = id, terminal = null))
    }

    fun editPaste(owner: DraftOpening, opening: RecipePasteSession, text: String) {
        if (!mutable(owner)) return
        val paste = current.paste?.takeIf { it.isSameOpening(opening) } ?: return
        if (text == paste.source) return
        val id = allocate(1) ?: return
        publish(current.copy(paste = paste.edit(text), revision = id, terminal = null))
    }

    fun preview(owner: DraftOpening, opening: RecipePasteSession, fallback: String) {
        if (!mutable(owner)) return
        val paste = current.paste?.takeIf { it === opening } ?: return
        val id = allocate(1) ?: return
        val parsed = paste.parse(current.name.ifBlank { fallback })
        // The parser returns a list implementation which may be mutable. Freeze
        // before the sole published snapshot is exposed; preserve sheet identity.
        val snapshot = parsed.preview?.let {
            RecipePasteSession.Snapshot(it.source, it.recipe.copy(steps = frozen(it.recipe.steps)))
        }
        publish(current.copy(paste = parsed.copy(preview = snapshot), revision = id, terminal = null))
    }

    /** Replacement, fallback name and sheet closure are ONE canonical publication.
     * No post-publication attachment exists that can overwrite a nested operation. */
    fun applyPaste(owner: DraftOpening, opening: RecipePasteSession,
                   expected: RecipePasteSession.Snapshot?): Long? {
        if (!mutable(owner)) return null
        val old = current
        val paste = old.paste?.takeIf { it.isSameOpening(opening) } ?: return null
        val recipe = paste.recipeFor(expected) ?: return null
        if (recipe.steps.isEmpty() || recipe.steps.size == Int.MAX_VALUE) return null
        val epoch = allocate(recipe.steps.size + 1) ?: return null
        val rows = recipe.steps.mapIndexed { i, p ->
            DraftRow(epoch + 1L + i, Step(recipeId = 0, orderNo = i, title = p.title,
                durationSec = p.durationSec, note = p.note))
        }
        publish(old.copy(rows = frozen(rows), name = old.name.ifBlank { recipe.name },
            paste = null, revision = epoch, terminal = null))
        return epoch
    }

    fun reserve(owner: DraftOpening, fallback: String): DraftSave? {
        if (!mutable(owner) || current.paste != null) return null
        val old = current
        if (old.rows.none { it.step.title.isNotBlank() || it.step.note.isNotBlank() || it.step.durationSec > 0 }) return null
        val id = allocate(2) ?: return null
        val reserved = DraftSave(owner, id, id + 1,
            Recipe(name = old.name.ifBlank { fallback }, note = old.note), frozen(old.steps))
        save = reserved
        dispatched = false
        publish(old.copy(saving = true, saveRejected = false, revision = id, terminal = null))
        return reserved
    }

    /** No publication: reserved and dispatched share the same saving projection.
     * Caller must invoke existing launch immediately after a successful claim. */
    fun dispatch(reserved: DraftSave): Boolean {
        if (!owns(reserved.owner) || save !== reserved || dispatched ||
            current.revision != reserved.id || !current.saving) return false
        dispatched = true
        return true
    }

    fun refuseUndispatched(reserved: DraftSave) {
        if (!owns(reserved.owner) || save !== reserved || dispatched) return
        save = null
        publish(current.copy(saving = false, revision = reserved.terminalId, terminal = null))
    }

    fun finish(reserved: DraftSave, success: Boolean): Boolean {
        if (!owns(reserved.owner) || save !== reserved || !dispatched) return false
        val old = current
        save = null
        dispatched = false
        publish(old.copy(rows = if (success) emptyList() else old.rows, saving = false,
            saveRejected = !success, revision = reserved.terminalId, terminal = reserved.terminalId))
        return true
    }

    fun terminalCurrent(reserved: DraftSave): Boolean =
        owns(reserved.owner) && current.terminal == reserved.terminalId &&
            current.revision == reserved.terminalId && !current.saving
}

internal enum class DraftPersistResult { Completed, ConstraintRejected }

/** Used by the real ViewModel and synthetic tests. The launch invocation is the
 * first effect after a successful, non-publishing dispatch claim. */
internal class RecipeDraftSaveRunner(
    private val draft: RecipeDraftOwner,
    private val launch: (suspend () -> Unit) -> Unit,
    private val persist: suspend (DraftSave) -> DraftPersistResult,
    private val refresh: suspend () -> Unit,
) {
    fun save(owner: DraftOpening, fallbackName: String, eligible: () -> Boolean, onDone: (Recipe) -> Unit) {
        val reserved = draft.reserve(owner, fallbackName) ?: return
        if (!eligible() || !draft.dispatch(reserved)) {
            draft.refuseUndispatched(reserved)
            return
        }
        launch {
            when (persist(reserved)) {
                DraftPersistResult.ConstraintRejected -> {
                    if (eligible()) draft.finish(reserved, success = false)
                }
                DraftPersistResult.Completed -> {
                    if (eligible() && draft.finish(reserved, success = true) &&
                        eligible() && draft.terminalCurrent(reserved)
                    ) onDone(reserved.recipe)
                    refresh()
                }
            }
        }
    }
}
