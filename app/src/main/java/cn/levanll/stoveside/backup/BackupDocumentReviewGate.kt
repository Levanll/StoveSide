package cn.levanll.stoveside.backup

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Inactive one-picker/one-worker review owner. The caller must bind every
 * ActivityResult callback to its original Picker, not a mutable latest
 * ticket. No Room, preference, archive, restore or UI effects here.
 */
internal class BackupDocumentReviewGate {
    class Picker internal constructor(private val route: Any? = null) {
        internal fun belongsTo(expected: Any)=route===expected
    }
    class Reader internal constructor()
    /** Opaque exact handoff; the gate retains the raw admission and its owner. */
    class Handoff internal constructor()
    sealed interface Result {
        data class Ready(val review: BackupImportAdmission.Review) : Result
        data class Rejected(val reason: BackupV1Decoder.Rejection) : Result
        data object Unreadable : Result
        data object Cancelled : Result
        data object Unconfirmed : Result
        data object Stale : Result
    }
    private enum class Phase { PICKING, QUEUED, READING, DECODING, REVIEW, CONFIRMED, HANDED_OFF, DRAIN, HOLD }
    private data class Operation(val picker: Picker, val owner: BackupImportAdmission.Owner,
        var phase: Phase = Phase.PICKING, var reader: Reader? = null,
        var published: Result.Ready? = null,var handoff: Handoff? = null)
    private val admission = BackupImportAdmission()
    private var current: Operation? = null

    @Synchronized fun begin(): Picker? = beginFor(null) // synthetic model tests only

    @Synchronized internal fun beginForRoute(route: Any): Picker? = beginFor(route)

    private fun beginFor(route: Any?): Picker? {
        if (current != null) return null
        val owner = admission.beginTrustedSelection() ?: return null
        return Picker(route).also { current = Operation(it,owner) }
    }

    @Synchronized internal fun routeOwns(route: Any,picker: Picker): Boolean =
        current?.picker===picker && picker.belongsTo(route)

    /** Exact preclaim route disposal; handed-off physical owner stays held. */
    @Synchronized internal fun cancelRoute(route: Any) {
        val picker=current?.picker ?: return
        if(picker.belongsTo(route)) cancel(picker)
    }

    /** Null/denied/cancelled result never opens the provider. */
    @Synchronized fun selected(picker: Picker, present: Boolean): Reader? {
        val op = current?.takeIf { it.picker === picker && it.phase == Phase.PICKING } ?: return null
        if (!present) {
            discardBeforeRead(op)
            return null
        }
        op.phase = Phase.QUEUED
        return Reader().also { op.reader = it }
    }

    /** Exact picker returned cancel or a URI outside supported SAF content. */
    @Synchronized fun declined(picker: Picker, unreadable: Boolean): Result {
        val op = current?.takeIf { it.picker === picker && it.phase == Phase.PICKING } ?: return Result.Stale
        discardBeforeRead(op)
        return if (unreadable) Result.Unreadable else Result.Cancelled
    }

    /** Lifecycle cancellation never releases an active physical reader. */
    @Synchronized fun cancel(picker: Picker) {
        val op = current?.takeIf { it.picker === picker } ?: return
        when (op.phase) {
            Phase.PICKING, Phase.QUEUED -> discardBeforeRead(op)
            Phase.READING, Phase.DECODING -> {
                op.phase = Phase.DRAIN
                admission.cancel(op.owner)
            }
            Phase.REVIEW, Phase.CONFIRMED -> {
                admission.cancel(op.owner)
                current = null
            }
            Phase.HANDED_OFF, Phase.DRAIN, Phase.HOLD -> Unit
        }
    }

    /** Cancelled dispatch that never entered the physical read body. */
    @Synchronized fun abandonUnstarted(reader: Reader) {
        val op = current?.takeIf { it.reader === reader && it.phase == Phase.QUEUED } ?: return
        discardBeforeRead(op)
    }

    private fun discardBeforeRead(op: Operation) {
        check(admission.readFinishedWithoutBytes(op.owner))
        current = null
    }

    @Synchronized private fun claim(reader: Reader): Operation? =
        current?.takeIf { it.reader === reader && it.phase == Phase.QUEUED }
            ?.also { it.phase = Phase.READING }

    @Synchronized private fun active(op: Operation): Boolean =
        current === op && op.phase == Phase.READING

    @Synchronized private fun closedWithoutReview(op: Operation): Result {
        check(current === op && (op.phase == Phase.READING || op.phase == Phase.DRAIN))
        val cancelled = op.phase == Phase.DRAIN
        check(admission.readFinishedWithoutBytes(op.owner))
        current = null
        return if (cancelled) Result.Stale else Result.Unreadable
    }

    @Synchronized private fun hold(op: Operation): Result {
        check(current === op)
        admission.cancel(op.owner)
        op.phase = Phase.HOLD
        return Result.Unconfirmed
    }

    /** Exactly one previously claimed Reader may invoke exactly one opener and one close. */
    fun read(reader: Reader, checkActive: () -> Unit, open: () -> InputStream?): Result {
        val op = claim(reader) ?: return Result.Stale
        var stream: InputStream? = null
        var openAttempted = false
        var openReturned = false
        var bytes: ByteArray? = null
        var oversized = false
        val body = try {
            checkActive()
            if (active(op)) {
                openAttempted = true
                stream = open()
                openReturned = true
                val input = stream
                if (input != null) {
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (active(op)) {
                        checkActive()
                        val count = input.read(buffer,0,minOf(buffer.size,BackupV1Decoder.MAX_BYTES + 1 - out.size()))
                        if (count == -1) { bytes = out.toByteArray(); break }
                        check(count in 1..buffer.size && count <= BackupV1Decoder.MAX_BYTES + 1 - out.size())
                        if (count > BackupV1Decoder.MAX_BYTES - out.size()) { oversized = true; break }
                        out.write(buffer,0,count)
                    }
                }
            }
            null
        } catch (t: Throwable) { t }
        val close = try { stream?.close(); null } catch (t: Throwable) { t }
        val failure = choose(body,close)
        if (close != null || openAttempted && !openReturned) {
            // A thrown opener may have acquired provider resources before
            // returning any wrapper. Neither this nor failed close proves drain.
            val result = hold(op)
            if (failure != null && rank(failure) > 1) throw failure
            return result
        }
        if (failure != null) {
            val result = closedWithoutReview(op)
            if (rank(failure) > 1) throw failure
            return result
        }
        try { checkActive() }
        catch (t: Throwable) {
            val result = closedWithoutReview(op)
            if (rank(t) > 1) throw t
            return result
        }
        if (!active(op) || bytes == null && !oversized) return closedWithoutReview(op)
        if (oversized) {
            val result = closedWithoutReview(op)
            return if (result == Result.Stale) result else Result.Rejected(BackupV1Decoder.Rejection.SIZE_LIMIT)
        }
        synchronized(this) {
            if (!active(op)) return closedWithoutReview(op)
            op.phase = Phase.DECODING
        }
        val decoded = try { admission.reviewBytes(op.owner,checkNotNull(bytes)) }
        catch (t: Throwable) {
            val result = hold(op)
            if (rank(t) > 1) throw t
            return result
        }
        // The decoder is synchronous and can finish after Job cancellation.
        // Its stream is already closed; revoke the exact decoded admission,
        // not the earlier reading phase, before exposing any review.
        try { checkActive() }
        catch (e: CancellationException) {
            revokeDecoded(op)
            throw e
        } catch (t: Throwable) {
            val result = hold(op)
            if (rank(t) > 1) throw t
            return result
        }
        return synchronized(this) {
            check(current === op)
            when {
                op.phase == Phase.DRAIN -> {
                    // A cancel after admission returned Ready can have already
                    // cleared its review; cancelled exact callback stays stale.
                    current = null
                    Result.Stale
                }
                decoded is BackupImportAdmission.ReviewResult.Ready -> {
                    op.phase = Phase.REVIEW
                    Result.Ready(decoded.review).also { op.published = it }
                }
                decoded is BackupImportAdmission.ReviewResult.Rejected -> {
                    current = null
                    Result.Rejected(decoded.reason)
                }
                else -> hold(op)
            }
        }
    }

    @Synchronized private fun revokeDecoded(op: Operation) {
        check(current === op)
        when (admission.cancel(op.owner)) {
            BackupImportAdmission.CancelResult.CANCELLED,
            BackupImportAdmission.CancelResult.STALE -> current = null
            else -> op.phase = Phase.HOLD // never manufacture a terminal drain
        }
    }

    /** A live Job alone cannot authorize an already disposed logical picker. */
    @Synchronized fun activeDelivery(picker: Picker,result: Result): Result {
        if (result !is Result.Ready) return result
        val op = current
        return if (op != null && op.picker === picker && op.phase == Phase.REVIEW && op.published === result)
            result else Result.Stale
    }

    /** Choice must match the exact reviewed nonempty/explicit-empty document. */
    @Synchronized fun confirm(picker: Picker, choice: BackupImportAdmission.Choice): Boolean {
        val op = current?.takeIf { it.picker === picker && it.phase == Phase.REVIEW } ?: return false
        if (!admission.confirm(op.owner,choice)) return false
        op.phase = Phase.CONFIRMED // no commit or handoff exposed here
        return true
    }

    @Synchronized internal fun claimConfirmedForRoute(route: Any,picker: Picker): Handoff? =
        if(routeOwns(route,picker)) claimConfirmed(picker) else null

    /** Exactly one confirmed document moves to the process actor, not the route lifetime. */
    @Synchronized internal fun claimConfirmed(picker: Picker): Handoff? {
        val op=current?.takeIf { it.picker===picker && it.phase==Phase.CONFIRMED } ?: return null
        return Handoff().also { op.handoff=it; op.phase=Phase.HANDED_OFF }
    }

    @Synchronized internal fun isHandedOff(handoff: Handoff): Boolean =
        current?.let { it.phase==Phase.HANDED_OFF && it.handoff===handoff } == true

    private fun rank(t: Throwable) = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun choose(a: Throwable?,b: Throwable?): Throwable? = when {
        a == null -> b
        b == null || rank(a) >= rank(b) -> a
        else -> b
    }
}

/** Caller-side delivery gate, including same-dispatcher withContext returns. */
internal suspend fun requireActiveSafReviewDelivery(gate: BackupDocumentReviewGate,
    picker: BackupDocumentReviewGate.Picker, result: BackupDocumentReviewGate.Result): BackupDocumentReviewGate.Result {
    try { currentCoroutineContext().ensureActive() }
    catch (e: CancellationException) {
        gate.cancel(picker)
        throw e
    }
    return gate.activeDelivery(picker,result)
}
