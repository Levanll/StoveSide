package cn.levanll.stoveside.ui

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RecipeDraftOwnerTest {
    private fun open(c: RecipeDraftOwner) = checkNotNull(c.begin(DraftLifetime()))
    private fun rows(c: RecipeDraftOwner, o: DraftOpening) = checkNotNull(c.snapshot(o)).rows
    private fun add(c: RecipeDraftOwner, o: DraftOpening, title: String): Long {
        val key = checkNotNull(c.add(o))
        checkNotNull(c.title(o, key, title))
        return key
    }
    private fun preview(c: RecipeDraftOwner, o: DraftOpening, source: String) =
        run {
            c.openPaste(o)
            val first = checkNotNull(c.snapshot(o)?.paste)
            c.editPaste(o, first, source)
            c.preview(o, checkNotNull(c.snapshot(o)?.paste), "Untitled")
            checkNotNull(c.snapshot(o)?.paste)
        }

    @Test fun survivingRowRemainsTargetAndDeletedIdenticalRowNeverRevives() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val a = add(c, o, "A")
        val b = add(c, o, "B")
        val third = add(c, o, "C")
        c.note(o, b, "original B")
        c.minutes(o, b, 120)
        val unchanged = rows(c, o).last()
        assertTrue(c.remove(o, a))
        val receipt = checkNotNull(c.title(o, b, "B latest"))
        assertTrue(c.accepts(receipt, "B latest"))
        c.note(o, b, "fresh note")
        assertTrue(c.accepts(receipt, "B latest"))
        assertEquals("fresh note", rows(c, o).first().step.note)
        assertEquals(120, rows(c, o).first().step.durationSec)
        assertEquals(unchanged, rows(c, o).last())
        assertTrue(c.remove(o, b))
        val replacement = add(c, o, "B latest")
        assertNotEquals(b, replacement)
        assertNull(c.title(o, b, "old B"))
        assertFalse(c.remove(o, b))
        assertEquals(listOf(third, replacement), rows(c, o).map { it.key })
    }

    @Test fun sameFieldReentryAndEqualValueAbaRefuseOldReceipt() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "start")
        var nested = false
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && view.rows.singleOrNull()?.step?.title == "X") {
                    nested = true
                    c.title(o, key, "Y")
                    c.title(o, key, "X")
                }
            }
        }
        try {
            val old = checkNotNull(c.title(o, key, "X"))
            assertTrue(nested)
            assertFalse(c.accepts(old, "X"))
            assertEquals("X", rows(c, o).single().step.title)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun unrelatedFieldReentryPreservesLatestAffectedReceipt() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "A")
        var nested = false
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && view.rows.singleOrNull()?.step?.title == "new") {
                    nested = true
                    c.note(o, key, "nested note")
                }
            }
        }
        try {
            val receipt = checkNotNull(c.title(o, key, "new"))
            assertTrue(nested)
            assertTrue(c.accepts(receipt, "new"))
            assertEquals("nested note", rows(c, o).single().step.note)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun minuteWarningAndValidEqualEventsAreReceiptedAndKeepDuration() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val opening = preview(c, o, "Dish\n1. stir 30 sec")
        checkNotNull(c.applyPaste(o, opening, opening.preview))
        val key = rows(c, o).single().key
        val invalid = checkNotNull(c.minutes(o, key, null))
        assertEquals(30, rows(c, o).single().step.durationSec)
        assertTrue(c.accepts(invalid))
        assertNull(c.minutes(o, key, -60))
        val valid = checkNotNull(c.minutes(o, key, 120))
        val equal = checkNotNull(c.minutes(o, key, 120))
        assertFalse(c.accepts(invalid))
        assertFalse(c.accepts(valid, seconds = 120))
        assertTrue(c.accepts(equal, seconds = 120))
        val warning = checkNotNull(c.minutes(o, key, null))
        assertFalse(c.accepts(equal, seconds = 120))
        assertTrue(c.accepts(warning))
        assertEquals(equal.id, warning.previousId)
        assertEquals(120, warning.durationSec)
        assertEquals(120, rows(c, o).single().step.durationSec)
    }

    @Test fun nestedMinuteEventCannotAttachOldWarning() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "A")
        var nested = false
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && (view.rows.singleOrNull()?.minuteReceipt ?: 0) > 0) {
                    nested = true
                    c.minutes(o, key, 60)
                }
            }
        }
        try {
            val warning = checkNotNull(c.minutes(o, key, null))
            assertTrue(nested)
            assertFalse(c.accepts(warning))
            assertEquals(60, rows(c, o).single().step.durationSec)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun preattachmentDisposalCannotClearSuccessorOpening() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val first = DraftLifetime()
        var successor: DraftOpening? = null
        var nested = false
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && view.owner?.lifetime === first) {
                    nested = true
                    c.retireLifetime(first)
                    successor = open(c)
                }
            }
        }
        try {
            val stale = checkNotNull(c.begin(first))
            assertTrue(nested)
            assertFalse(c.owns(stale))
            c.retire(stale)
            val live = checkNotNull(successor)
            assertTrue(c.owns(live))
            assertTrue(rows(c, live).isEmpty())
            assertNull(c.begin(first))
            assertNull(c.begin(live.lifetime))
        } finally { observer.cancelAndJoin() }
    }

    @Test fun nestedAddCannotRewindTemporaryOrderOrAttachOldScroll() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        var nested = false
        var nestedKey: Long? = null
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && view.rows.size == 1) {
                    nested = true
                    nestedKey = c.add(o)
                }
            }
        }
        try {
            val first = checkNotNull(c.add(o))
            assertTrue(nested)
            assertFalse(c.currentRevision(o, first))
            assertTrue(first != nestedKey)
            val third = checkNotNull(c.add(o))
            assertEquals(listOf(-1, -2, -3), rows(c, o).map { it.step.orderNo })
            assertTrue(c.currentRevision(o, third))
            c.remove(o, first)
            assertFalse(c.contains(o, first))
        } finally { observer.cancelAndJoin() }
    }

    @Test fun pasteSameSourceReparseAndReopenRejectStalePreview() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val first = preview(c, o, "Dish\n1. stir 30 sec")
        c.editPaste(o, first, "Other")
        c.editPaste(o, first, first.source)
        val fresh = checkNotNull(c.snapshot(o)?.paste)
        c.preview(o, fresh, "Untitled")
        assertNull(c.applyPaste(o, first, first.preview))
        val same = checkNotNull(c.snapshot(o)?.paste)
        checkNotNull(c.applyPaste(o, same, same.preview))
        val previous = rows(c, o).single()
        val later = preview(c, o, first.source)
        assertNull(c.applyPaste(o, first, first.preview))
        checkNotNull(c.applyPaste(o, later, later.preview))
        val new = rows(c, o).single()
        assertEquals(previous.step, new.step)
        assertNotEquals(previous.key, new.key)
        assertFalse(c.remove(o, previous.key))
        assertNull(c.title(o, previous.key, "stale"))
    }

    @Test fun nestedEqualPastePublicationCannotResurrectOuterNameOrSheet() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val opening = preview(c, o, "Dish\n1. stir 30 sec")
        var nested = false
        var inner: Long? = null
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (!nested && v.paste == null && v.rows.isNotEmpty()) {
                    nested = true
                    c.name(o, "newer name")
                    val next = preview(c, o, opening.source)
                    inner = c.applyPaste(o, next, next.preview)
                    c.openPaste(o)
                }
            }
        }
        try {
            val outer = checkNotNull(c.applyPaste(o, opening, opening.preview))
            assertTrue(nested)
            assertTrue(outer != inner)
            assertFalse(c.currentRevision(o, outer))
            assertEquals("newer name", c.snapshot(o)?.name)
            assertNotNull(c.snapshot(o)?.paste)
            assertEquals(30, rows(c, o).single().step.durationSec)
            assertNull(c.applyPaste(o, opening, opening.preview))
        } finally { observer.cancelAndJoin() }
    }

    @Test fun saveReservationReentryDisposalRefusesDispatchAndDoesNotClearNewOwner() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        add(c, o, "A")
        var newer: DraftOpening? = null
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (v.owner === o && v.saving) {
                    c.retire(o)
                    newer = open(c)
                }
            }
        }
        try {
            val reserved = checkNotNull(c.reserve(o, "Untitled"))
            assertFalse(c.dispatch(reserved))
            c.refuseUndispatched(reserved)
            val live = checkNotNull(newer)
            assertTrue(c.owns(live))
            assertTrue(rows(c, live).isEmpty())
        } finally { observer.cancelAndJoin() }
    }

    @Test fun saveSnapshotDispatchOnceAndTerminalFailureRetainsExactRows() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val paste = preview(c, o, "Dish\n1. stir 30 sec\n2. serve")
        c.applyPaste(o, paste, paste.preview)
        c.recipeNote(o, "full note")
        val old = rows(c, o).map { it.step }
        val save = checkNotNull(c.reserve(o, "Untitled"))
        assertEquals(old, save.steps)
        assertEquals("full note", save.recipe.note)
        assertEquals(30, save.steps.first().durationSec)
        assertNull(c.reserve(o, "Untitled"))
        assertTrue(c.dispatch(save))
        assertFalse(c.dispatch(save))
        assertNull(c.add(o))
        assertTrue(c.finish(save, success = false))
        assertTrue(c.terminalCurrent(save))
        assertFalse(c.finish(save, success = false))
        assertEquals(old, rows(c, o).map { it.step })
        val retry = checkNotNull(c.reserve(o, "Untitled"))
        assertFalse(c.terminalCurrent(save))
        assertTrue(c.dispatch(retry))
        assertTrue(c.finish(retry, success = true))
        assertTrue(c.terminalCurrent(retry))
        assertTrue(rows(c, o).isEmpty())
    }

    @Test fun dispatchedDetachedResultAndReentrantTerminalCannotAffectLaterOpening() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val first = open(c)
        add(c, first, "A")
        val detached = checkNotNull(c.reserve(first, "Untitled"))
        assertTrue(c.dispatch(detached))
        c.retire(first)
        val second = open(c)
        add(c, second, "B")
        assertFalse(c.finish(detached, true))
        val reserved = checkNotNull(c.reserve(second, "Untitled"))
        assertTrue(c.dispatch(reserved))
        var third: DraftOpening? = null
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (v.owner === second && v.terminal == reserved.terminalId) {
                    c.retire(second)
                    third = open(c)
                    add(c, checkNotNull(third), "C")
                }
            }
        }
        try {
            assertTrue(c.finish(reserved, true))
            assertFalse(c.terminalCurrent(reserved))
            assertEquals("C", rows(c, checkNotNull(third)).single().step.title)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun identityExhaustionDoesNotWrapOrPartiallyApplyAndCanRetire() {
        val c = RecipeDraftOwner(Long.MAX_VALUE - 2)
        val o = open(c)
        val key = checkNotNull(c.add(o))
        assertEquals(Long.MAX_VALUE, key)
        assertNull(c.add(o))
        assertFalse(c.remove(o, key))
        assertNull(c.title(o, key, "cannot wrap"))
        assertEquals(key, rows(c, o).single().key)
        c.retire(o)
        assertNull(c.begin(DraftLifetime()))
        assertNull(c.view.value.owner)

        val d = RecipeDraftOwner(Long.MAX_VALUE - 4)
        val p = open(d)
        val sheet = preview(d, p, "Dish\n1. stir 30 sec")
        // opening, edit and parse used all remaining identities.
        assertNull(d.applyPaste(p, sheet, sheet.preview))
        assertTrue(rows(d, p).isEmpty())
        assertSame(sheet, d.snapshot(p)?.paste)
    }

    @Test fun freshValidMinuteReceiptCannotAttachAfterNestedWarning() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "A")
        var nested = false
        var warning: DraftFieldReceipt? = null
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && view.rows.singleOrNull()?.step?.durationSec == 120) {
                    nested = true
                    warning = c.minutes(o, key, null)
                }
            }
        }
        try {
            val old = checkNotNull(c.minutes(o, key, 120))
            assertTrue(nested)
            assertFalse(c.accepts(old, seconds = 120))
            assertTrue(c.accepts(checkNotNull(warning)))
            assertEquals(120, rows(c, o).single().step.durationSec)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun reopenedIdenticalManualRowAndOldCloseAreNotCurrent() {
        val c = RecipeDraftOwner()
        val first = open(c)
        val key = add(c, first, "Same")
        val payload = rows(c, first).single().step
        c.retire(first)
        val second = open(c)
        val fresh = add(c, second, "Same")
        assertEquals(payload, rows(c, second).single().step)
        assertNotEquals(key, fresh)
        assertNull(c.title(first, key, "stale"))
        assertNull(c.add(first))
        assertFalse(c.remove(first, key))
        c.retire(first)
        assertTrue(c.owns(second))
        assertEquals("Same", rows(c, second).single().step.title)
    }

    @Test fun sameOwnerFailureTerminalReentryInvalidatesOldTerminalReceipt() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "original")
        val save = checkNotNull(c.reserve(o, "Untitled"))
        assertTrue(c.dispatch(save))
        var nested = false
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { view ->
                if (!nested && view.terminal == save.terminalId) {
                    nested = true
                    c.title(o, key, "newer")
                }
            }
        }
        try {
            assertTrue(c.finish(save, false))
            assertTrue(nested)
            assertFalse(c.terminalCurrent(save))
            assertEquals("newer", rows(c, o).single().step.title)
            assertEquals("original", save.steps.single().title)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun reserveCapacityIncludesTerminalAndSnapshotsAreDefensive() {
        val c = RecipeDraftOwner(Long.MAX_VALUE - 5)
        val o = open(c)
        add(c, o, "A")
        val old = rows(c, o)
        val save = checkNotNull(c.reserve(o, "Untitled"))
        assertEquals(Long.MAX_VALUE, save.terminalId)
        try {
            (save.steps as MutableList<*>).clear()
            fail("save snapshot must be immutable")
        } catch (_: UnsupportedOperationException) { }
        try {
            (old as MutableList<*>).clear()
            fail("row snapshot must be immutable")
        } catch (_: UnsupportedOperationException) { }
        assertTrue(c.dispatch(save))
        assertTrue(c.finish(save, false))
        assertTrue(c.terminalCurrent(save))
        assertEquals("A", save.steps.single().title)
        assertEquals("A", rows(c, o).single().step.title)
        assertNull(c.reserve(o, "Untitled"))
        c.retire(o)
        assertNull(c.begin(DraftLifetime()))
    }


    @Test fun productionSaveRunnerPrelaunchDisposalDoesNotLaunchOrPersist() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        add(c, o, "Original")
        val queue = mutableListOf<suspend () -> Unit>()
        var writes = 0
        var done = 0
        var refreshed = 0
        var successor: DraftOpening? = null
        val runner = RecipeDraftSaveRunner(c, { queue.add(it) },
            { writes++; DraftPersistResult.Completed }, { refreshed++ })
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (v.owner === o && v.saving) {
                    c.retireLifetime(o.lifetime)
                    successor = open(c)
                }
            }
        }
        try {
            runner.save(o, "Untitled", { true }) { done++ }
            assertTrue(queue.isEmpty())
            assertEquals(0, writes)
            assertEquals(0, done)
            assertEquals(0, refreshed)
            assertTrue(c.owns(checkNotNull(successor)))
        } finally { observer.cancelAndJoin() }
    }

    @Test fun productionSaveRunnerDispatchOnceAndDetachedCompletionStillRefreshes() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val first = open(c)
        val pasted = preview(c, first, "Dish\n1. stir 30 sec")
        c.applyPaste(first, pasted, pasted.preview)
        c.recipeNote(first, "exact note")
        val original = rows(c, first).map { it.step }
        val queue = mutableListOf<suspend () -> Unit>()
        var writes = 0
        var done = 0
        var refreshed = 0
        var persisted: DraftSave? = null
        val runner = RecipeDraftSaveRunner(c, { queue.add(it) },
            { reserved -> writes++; persisted = reserved; DraftPersistResult.Completed }, { refreshed++ })
        runner.save(first, "Untitled", { c.owns(first) }) { done++ }
        runner.save(first, "Untitled", { c.owns(first) }) { done++ }
        assertEquals(1, queue.size)
        assertEquals(0, writes)
        c.retire(first)
        val second = open(c)
        add(c, second, "Later")
        queue.removeAt(0).invoke()
        assertEquals(1, writes)
        assertEquals(1, refreshed)
        assertEquals(0, done)
        assertEquals(original, checkNotNull(persisted).steps)
        assertEquals("exact note", persisted?.recipe?.note)
        assertEquals("Later", rows(c, second).single().step.title)
    }

    @Test fun productionSaveRunnerOrdinarySuccessInvokesExactlyOneCompletion() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "A")
        c.note(o, key, "note")
        c.minutes(o, key, 120)
        c.name(o, "Name")
        val queue = mutableListOf<suspend () -> Unit>()
        var writes = 0
        var refreshed = 0
        val names = mutableListOf<String>()
        val runner = RecipeDraftSaveRunner(c, { queue.add(it) }, { reserved ->
            writes++
            assertEquals("A", reserved.steps.single().title)
            assertEquals(120, reserved.steps.single().durationSec)
            assertEquals("note", reserved.steps.single().note)
            DraftPersistResult.Completed
        }, { refreshed++ })
        runner.save(o, "Untitled", { c.owns(o) }) { names.add(it.name) }
        assertEquals(1, queue.size)
        queue.removeAt(0).invoke()
        assertEquals(1, writes)
        assertEquals(1, refreshed)
        assertEquals(listOf("Name"), names)
        assertTrue(rows(c, o).isEmpty())
    }

    @Test fun productionSaveRunnerSuppressesLateCompletionAfterTerminalPublication() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        add(c, o, "Old")
        val queue = mutableListOf<suspend () -> Unit>()
        var writes = 0
        var refreshed = 0
        var done = 0
        var successor: DraftOpening? = null
        val runner = RecipeDraftSaveRunner(c, { queue.add(it) },
            { writes++; DraftPersistResult.Completed }, { refreshed++ })
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (v.owner === o && v.terminal != null) {
                    c.retire(o)
                    successor = open(c)
                    add(c, checkNotNull(successor), "new row")
                }
            }
        }
        try {
            runner.save(o, "Untitled", { c.owns(o) }) { done++ }
            queue.removeAt(0).invoke()
            assertEquals(1, writes)
            assertEquals(1, refreshed)
            assertEquals(0, done)
            assertEquals("new row", rows(c, checkNotNull(successor)).single().step.title)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun productionSaveRunnerConstraintNoticePersistsThroughEditUntilNextSave() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "Original")
        val queue = mutableListOf<suspend () -> Unit>()
        var writes = 0
        var refreshed = 0
        var done = 0
        var nested = false
        val runner = RecipeDraftSaveRunner(c, { queue.add(it) },
            { writes++; DraftPersistResult.ConstraintRejected }, { refreshed++ })
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (!nested && v.owner === o && v.saveRejected) {
                    nested = true
                    c.title(o, key, "Edited after rejection")
                }
            }
        }
        try {
            runner.save(o, "Untitled", { c.owns(o) }) { done++ }
            queue.removeAt(0).invoke()
            assertTrue(nested)
            assertEquals(1, writes)
            assertEquals(0, refreshed)
            assertEquals(0, done)
            assertTrue(checkNotNull(c.snapshot(o)).saveRejected)
            assertEquals("Edited after rejection", rows(c, o).single().step.title)
            runner.save(o, "Untitled", { c.owns(o) }) { done++ }
            assertFalse(checkNotNull(c.snapshot(o)).saveRejected)
            assertEquals(1, queue.size)
            queue.removeAt(0).invoke()
            assertEquals(2, writes)
            assertTrue(checkNotNull(c.snapshot(o)).saveRejected)
            assertEquals(0, done)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun discardKeepDismissAndConfirmOnlyConsumeExactLiveRequest() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val key = add(c, o, "A")
        val first = checkNotNull(c.requestDiscard(o))
        assertNull(c.requestDiscard(o))
        assertNull(c.title(o, key, "behind dialog"))
        assertNull(c.reserve(o, "Untitled"))
        val keep = checkNotNull(c.consumeDiscard(o, first))
        assertTrue(c.currentRevision(o, keep))
        val second = checkNotNull(c.requestDiscard(o))
        assertNotEquals(first, second)
        assertNull(c.consumeDiscard(o, first))
        checkNotNull(c.consumeDiscard(o, second))
        val save = checkNotNull(c.reserve(o, "Untitled"))
        assertNull(c.consumeDiscard(o, second))
        assertNull(c.requestDiscard(o))
        assertTrue(c.dispatch(save))
        assertNull(c.consumeDiscard(o, first))
        assertNull(c.requestDiscard(o))
        assertTrue(c.finish(save, false))
        val third = checkNotNull(c.requestDiscard(o))
        assertNull(c.consumeDiscard(o, second))
        assertEquals(third, c.snapshot(o)?.discard)
    }

    @Test fun discardConsumptionPublicationCannotCloseNewConfirmationOrNewOwner() = runBlocking<Unit> {
        val c = RecipeDraftOwner()
        val o = open(c)
        add(c, o, "A")
        val first = checkNotNull(c.requestDiscard(o))
        var next: Long? = null
        var nested = false
        val observer = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            c.view.collect { v ->
                if (!nested && v.owner === o && v.discard == null) {
                    nested = true
                    next = c.requestDiscard(o)
                }
            }
        }
        try {
            val consumed = checkNotNull(c.consumeDiscard(o, first))
            assertTrue(nested)
            assertFalse(c.currentRevision(o, consumed))
            assertEquals(next, c.snapshot(o)?.discard)
            assertNull(c.consumeDiscard(o, first))
            c.retire(o)
            val newer = open(c)
            add(c, newer, "B")
            assertNull(c.consumeDiscard(o, checkNotNull(next)))
            assertEquals("B", rows(c, newer).single().step.title)
        } finally { observer.cancelAndJoin() }
    }

    @Test fun controllerReplacementWithEqualNumericIdsRejectsOldLifetimeAndRow() {
        val first = RecipeDraftOwner()
        val second = RecipeDraftOwner()
        val old = open(first)
        val oldKey = add(first, old, "A")
        val live = open(second)
        val liveKey = add(second, live, "B")
        assertEquals(old.id, live.id)
        assertEquals(oldKey, liveKey)
        assertFalse(second.owns(old))
        assertNull(second.title(old, oldKey, "stale"))
        second.retire(old)
        first.retireLifetime(old.lifetime)
        assertTrue(second.owns(live))
        assertEquals("B", rows(second, live).single().step.title)
    }

    @Test fun publishedPastePreviewHasFrozenStepsAndExactSnapshotIdentity() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val sheet = preview(c, o, "Dish\n1. stir 30 sec\n2. serve")
        val snapshot = checkNotNull(sheet.preview)
        val expected = snapshot.recipe.steps.toList()
        try {
            (snapshot.recipe.steps as MutableList<*>).clear()
            fail("preview steps must be immutable")
        } catch (_: UnsupportedOperationException) { }
        assertEquals(expected, snapshot.recipe.steps)
        val impostor = cn.levanll.stoveside.domain.RecipePasteSession.Snapshot(snapshot.source, snapshot.recipe)
        assertNull(c.applyPaste(o, sheet, impostor))
        assertSame(snapshot, c.snapshot(o)?.paste?.preview)
        checkNotNull(c.applyPaste(o, sheet, snapshot))
        assertEquals(expected.map { it.title }, rows(c, o).map { it.step.title })
        assertEquals(expected.map { it.note }, rows(c, o).map { it.step.note })
        assertEquals(expected.map { it.durationSec }, rows(c, o).map { it.step.durationSec })
    }

    @Test fun discardReservesCompletionCapacityAndDoesNotTrapAtExhaustion() {
        val c = RecipeDraftOwner(Long.MAX_VALUE - 5)
        val o = open(c)
        add(c, o, "A")
        val token = checkNotNull(c.requestDiscard(o))
        val consumed = checkNotNull(c.consumeDiscard(o, token))
        assertEquals(Long.MAX_VALUE, consumed)
        assertNull(c.snapshot(o)?.discard)
        c.retire(o)
        assertNull(c.begin(DraftLifetime()))
    }

    @Test fun appendedRowsRemainAtEndAndReachableByCurrentOrderWithoutIndexTargets() {
        val c = RecipeDraftOwner()
        val o = open(c)
        val first = add(c, o, "A")
        val second = add(c, o, "B")
        val third = add(c, o, "C")
        c.remove(o, first)
        val last = add(c, o, "D")
        assertEquals(listOf(second, third, last), rows(c, o).map { it.key })
        assertFalse(c.remove(o, first))
        assertEquals("D", rows(c, o).last().step.title)
    }

}
