package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.Baseline
import cn.levanll.stoveside.backup.BackupImportAdmission.CancelResult
import cn.levanll.stoveside.backup.BackupImportAdmission.Choice
import cn.levanll.stoveside.backup.BackupImportAdmission.FinishResult
import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.Replacement
import cn.levanll.stoveside.backup.BackupImportAdmission.ReviewResult
import cn.levanll.stoveside.backup.BackupImportAdmission.Sequences
import cn.levanll.stoveside.backup.BackupImportAdmission.SnapshotReceipt
import cn.levanll.stoveside.backup.BackupImportAdmission.TableSequence
import cn.levanll.stoveside.backup.BackupImportAdmission.TransactionObservation
import com.google.gson.GsonBuilder
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BackupImportAdmissionTest {
    private val gson = GsonBuilder().create()
    private val sample = BackupFile(
        exportedAt = 100,
        recipes = listOf(BackupRecipe(10, "R", "", 1, listOf(BackupStep(11, 0, "S", 0, "")))),
        cooks = listOf(
            BackupCook(12, 10, "#1", "done", 2, 3,
                listOf(BackupCookStep(11, 0, "S", 0, "", "done", 2, null, 3))),
        ),
    )
    private val seq = TableSequence(0, null)
    private val base = Baseline("a".repeat(64), "b".repeat(64), LiveState.QUIESCENT, LiveState.QUIESCENT,
        Sequences(seq, seq, seq, seq))
    private fun wire(payload: BackupFile = sample): ByteArray = gson.toJson(payload).toByteArray(Charsets.UTF_8)
    private fun receipt(b: Baseline = base) = SnapshotReceipt(
        "12345678-1234-abcd-ef01-1234567890ab", true, true, "c".repeat(64),
        "c".repeat(64), b.v1ProjectionSha256, b.typedStateSha256,
    )

    private fun confirmed(a: BackupImportAdmission, payload: BackupFile = sample): BackupImportAdmission.Owner {
        val owner = a.beginSelection()!!
        val ready = a.reviewBytes(owner, wire(payload)) as ReviewResult.Ready
        assertTrue(a.confirm(owner, ready.review.choice))
        return owner
    }

    /** Synthetic receipt model only: emulate an exact claimed and drained writer capability. */
    private fun syntheticComplete(
        a: BackupImportAdmission,
        owner: BackupImportAdmission.Owner,
        ticket: BackupImportAdmission.SnapshotPermit,
        receipt: SnapshotReceipt,
    ): Boolean {
        val attempt = a.claimArchiveAttempt(owner,ticket) ?: return false
        val minted = a.finishArchiveAttempt(owner,ticket,attempt,receipt)
        return a.snapshotCompleted(owner,ticket,if(minted) receipt else null)
    }

    @Test fun selectionReviewAndExplicitEmptyConsentDistinct() {
        val a = BackupImportAdmission()
        val owner = a.beginSelection()!!
        assertNull(a.beginSelection())
        assertFalse(a.confirm(owner, Choice.REPLACE_WITH_V1))
        assertNull(a.reserveSnapshot(owner, base))
        val emptyBytes = wire(BackupFile(exportedAt = 4, settings = BackupSettings("en")))
        val ready = a.reviewBytes(owner, emptyBytes) as ReviewResult.Ready
        assertEquals(Choice.CLEAR_EXPLICIT_EMPTY, ready.review.choice)
        assertEquals(0, ready.review.recipes)
        assertEquals(0, ready.review.cooks)
        assertFalse(a.confirm(owner, Choice.REPLACE_WITH_V1))
        assertNull(a.reserveSnapshot(owner, base))
        assertTrue(a.confirm(owner, Choice.CLEAR_EXPLICIT_EMPTY))
        assertFalse(a.confirm(owner, Choice.CLEAR_EXPLICIT_EMPTY))
        val ticket = a.reserveSnapshot(owner, base)!!
        assertTrue(syntheticComplete(a, owner, ticket, receipt()))
        val permit = a.reserveCommit(owner, ticket, base)!!
        assertEquals(Replacement.ExplicitEmpty(4, BackupSettings("en")), permit.replacement)
        assertEquals(CancelResult.COMMIT_ALREADY_RESERVED, a.cancel(owner))
        assertNull(a.beginSelection())
    }

    @Test fun sourceIsDetachedAndCommitPermitIsReservedOnlyOnce() {
        val a = BackupImportAdmission()
        val owner = a.beginSelection()!!
        val source = wire()
        val hash = MessageDigest.getInstance("SHA-256").digest(source).joinToString("") { "%02x".format(it.toInt() and 255) }
        val result = a.reviewBytes(owner, source) as ReviewResult.Ready
        source.fill(0)
        assertEquals(Choice.REPLACE_WITH_V1, result.review.choice)
        assertEquals(1, result.review.recipes)
        assertEquals(1, result.review.cooks)
        assertEquals(ReviewResult.Stale, a.reviewBytes(owner, wire()))
        assertTrue(a.confirm(owner, Choice.REPLACE_WITH_V1))
        val ticket = a.reserveSnapshot(owner, base)!!
        assertNull(a.reserveSnapshot(owner, base))
        assertTrue(syntheticComplete(a, owner, ticket, receipt()))
        assertFalse(a.snapshotCompleted(owner, ticket, receipt()))
        val permit = a.reserveCommit(owner, ticket, base)!!
        assertEquals(hash, permit.sourceSha256)
        assertEquals(Replacement.NonEmpty(sample), permit.replacement)
        assertNull(a.reserveCommit(owner, ticket, base))
        assertNull(a.beginSelection())
    }

    @Test fun invalidSourceAndStaleOwnerDoNotAdvanceOrReuseReview() {
        val a = BackupImportAdmission()
        val first = a.beginSelection()!!
        assertTrue(a.reviewBytes(first, "{}".toByteArray()) is ReviewResult.Rejected)
        val second = a.beginSelection()!!
        assertTrue(first !== second)
        assertEquals(ReviewResult.Stale, a.reviewBytes(first, wire()))
        assertFalse(a.confirm(first, Choice.REPLACE_WITH_V1))
        assertEquals(CancelResult.STALE, a.cancel(first))
        assertTrue(a.reviewBytes(second, wire()) is ReviewResult.Ready)
        assertEquals(CancelResult.CANCELLED, a.cancel(second))
        assertNull(a.reserveSnapshot(second, base))
        assertNotNull(a.beginSelection())
    }

    @Test fun unknownOrActiveLiveStateAndMalformedWitnessRejectSnapshot() {
        for (bad in listOf(
            base.copy(cookState = LiveState.ACTIVE),
            base.copy(cookState = LiveState.UNKNOWN),
            base.copy(timerState = LiveState.ACTIVE),
            base.copy(timerState = LiveState.UNKNOWN),
            base.copy(typedStateSha256 = "A".repeat(64)),
            base.copy(v1ProjectionSha256 = ""),
        )) {
            val a = BackupImportAdmission()
            val owner = confirmed(a)
            assertNull(a.reserveSnapshot(owner, bad))
            assertNull(a.reserveSnapshot(owner, base))
            assertNotNull(a.beginSelection())
        }
    }

    @Test fun sequenceHeadroomReservesExplicitAndGeneratedIdsWithoutOverflow() {
        val headroom = BackupImportAdmission.SEQUENCE_HEADROOM
        val peak = Long.MAX_VALUE - headroom
        val s = base.sequences
        for (bad in listOf(
            s.copy(recipes = TableSequence(-1, 0)),
            s.copy(steps = TableSequence(1, null)),
            s.copy(cooks = TableSequence(2, 1)),
            s.copy(cookSteps = TableSequence(0, -1)),
            s.copy(recipes = TableSequence(1, peak + 1)),
            s.copy(cooks = TableSequence(0, Long.MAX_VALUE)),
            // A generated CookStep needs one ID in addition to the reserved headroom.
            s.copy(cookSteps = TableSequence(0, peak)),
        )) {
            val a = BackupImportAdmission()
            assertNull(a.reserveSnapshot(confirmed(a), base.copy(sequences = bad)))
        }
        val unsafe = sample.copy(recipes = listOf(BackupRecipe(peak + 1, "R", "", 1)), cooks = emptyList())
        val unsafeA = BackupImportAdmission()
        assertNull(unsafeA.reserveSnapshot(confirmed(unsafeA, unsafe), base))
        val safe = sample.copy(recipes = listOf(BackupRecipe(peak, "R", "", 1)), cooks = emptyList())
        val safeA = BackupImportAdmission()
        assertNotNull(safeA.reserveSnapshot(confirmed(safeA, safe), base))
        val generatedA = BackupImportAdmission()
        assertNotNull(generatedA.reserveSnapshot(confirmed(generatedA), base.copy(
            sequences = s.copy(cookSteps = TableSequence(0, peak - 1)))))
    }

    @Test fun readerCancellationDrainsBeforeFreshOwnerAndIgnoresTerminalStaleBytes() {
        val a = BackupImportAdmission()
        val first = a.beginSelection()!!
        assertEquals(CancelResult.DRAINING, a.cancel(first))
        assertNull(a.beginSelection())
        assertEquals(ReviewResult.Stale, a.reviewBytes(first, wire()))
        val second = a.beginSelection()!!
        assertFalse(a.readFinishedWithoutBytes(first))
        assertEquals(CancelResult.DRAINING, a.cancel(second))
        assertNull(a.beginSelection())
        assertTrue(a.readFinishedWithoutBytes(second))
        assertFalse(a.readFinishedWithoutBytes(second))
        assertNotNull(a.beginSelection())
    }

    @Test fun snapshotCancellationDrainsAndLateCompletionCannotAdvanceNewOwner() {
        val a = BackupImportAdmission()
        val first = confirmed(a)
        val ticket = a.reserveSnapshot(first, base)!!
        assertEquals(CancelResult.DRAINING, a.cancel(first))
        assertEquals(CancelResult.DRAINING, a.cancel(first))
        assertNull(a.beginSelection())
        assertFalse(a.snapshotCompleted(first, ticket, receipt())) // unclaimed forged receipt cannot drain
        assertNull(a.beginSelection())
        assertFalse(a.snapshotCompleted(first, ticket, null)) // actual synthetic terminal no-bytes drain
        val second = confirmed(a)
        val newTicket = a.reserveSnapshot(second, base)!!
        assertFalse(a.snapshotCompleted(first, ticket, receipt()))
        assertFalse(a.snapshotCompleted(second, ticket, receipt()))
        assertTrue(syntheticComplete(a, second, newTicket, receipt()))
        assertNull(a.reserveCommit(second, ticket, base))
        assertNotNull(a.reserveCommit(second, newTicket, base))
    }

    @Test fun snapshotReceiptRequiresFreshNoClobberIndependentReadbackAndExactBaseline() {
        for (bad in listOf(
            receipt().copy(newArchiveId = ""),
            receipt().copy(createdWithoutClobber = false),
            receipt().copy(closedSuccessfully = false),
            receipt().copy(writtenSha256 = "x".repeat(64)),
            receipt().copy(readbackSha256 = "d".repeat(64)),
            receipt().copy(verifiedV1ProjectionSha256 = "d".repeat(64)),
            receipt().copy(observedTypedBaselineSha256 = "d".repeat(64)),
        )) {
            val a = BackupImportAdmission()
            val owner = confirmed(a)
            val ticket = a.reserveSnapshot(owner, base)!!
            assertFalse(syntheticComplete(a, owner, ticket, bad))
            assertNull(a.reserveCommit(owner, ticket, base))
            assertNotNull(a.beginSelection())
        }
        for (fresh in listOf(
            base.copy(typedStateSha256 = "d".repeat(64)),
            base.copy(v1ProjectionSha256 = "d".repeat(64)),
            base.copy(timerState = LiveState.UNKNOWN),
            base.copy(sequences = base.sequences.copy(steps = TableSequence(0, 1))),
        )) {
            val a = BackupImportAdmission()
            val owner = confirmed(a)
            val ticket = a.reserveSnapshot(owner, base)!!
            assertTrue(syntheticComplete(a, owner, ticket, receipt()))
            assertNull(a.reserveCommit(owner, ticket, fresh))
            assertNull(a.reserveCommit(owner, ticket, base))
            assertNotNull(a.beginSelection())
        }
    }

    @Test fun onlyExactReportedRollbackReleasesOwnerAndOthersRemainHold() {
        val cases = listOf(
            Triple(TransactionObservation.ROLLED_BACK, base.typedStateSha256, FinishResult.ROLLBACK_REPORTED_EXACT),
            Triple(TransactionObservation.ROLLED_BACK, "d".repeat(64), FinishResult.UNCONFIRMED),
            Triple(TransactionObservation.ROLLED_BACK, null, FinishResult.UNCONFIRMED),
            Triple(TransactionObservation.UNKNOWN, base.typedStateSha256, FinishResult.UNCONFIRMED),
            Triple(TransactionObservation.COMMITTED, "d".repeat(64), FinishResult.CHECK_COMMITTED_STATE),
            Triple(TransactionObservation.COMMITTED, null, FinishResult.UNCONFIRMED),
        )
        for ((observation, hash, expected) in cases) {
            val a = BackupImportAdmission()
            val owner = confirmed(a)
            val ticket = a.reserveSnapshot(owner, base)!!
            assertTrue(syntheticComplete(a, owner, ticket, receipt()))
            val permit = a.reserveCommit(owner, ticket, base)!!
            assertEquals(expected, a.finishCommit(owner, permit, observation, hash))
            assertEquals(FinishResult.STALE, a.finishCommit(owner, permit, observation, hash))
            if (expected == FinishResult.ROLLBACK_REPORTED_EXACT) assertNotNull(a.beginSelection())
            else {
                assertEquals(CancelResult.COMMIT_ALREADY_RESERVED, a.cancel(owner))
                assertNull(a.beginSelection())
            }
        }
    }

    @Test fun concurrentOwnerAndCommitReservationsCannotDoubleAdmit() {
        val a = BackupImportAdmission()
        fun race(action: () -> Boolean): Int {
            val start = CountDownLatch(1)
            val done = CountDownLatch(8)
            val success = AtomicInteger()
            repeat(8) {
                Thread {
                    try {
                        if (start.await(10, TimeUnit.SECONDS) && action()) success.incrementAndGet()
                    } finally { done.countDown() }
                }.start()
            }
            start.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            return success.get()
        }
        val ownerRef = java.util.concurrent.atomic.AtomicReference<BackupImportAdmission.Owner>()
        assertEquals(1, race {
            val owner = a.beginSelection()
            if (owner == null) false else { ownerRef.set(owner); true }
        })
        val owner = ownerRef.get()
        assertTrue(a.reviewBytes(owner, wire()) is ReviewResult.Ready)
        assertTrue(a.confirm(owner, Choice.REPLACE_WITH_V1))
        val ticket = a.reserveSnapshot(owner, base)!!
        assertTrue(syntheticComplete(a, owner, ticket, receipt()))
        assertEquals(1, race { a.reserveCommit(owner, ticket, base) != null })
    }
}
