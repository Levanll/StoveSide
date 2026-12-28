package cn.levanll.stoveside.backup

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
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
        var published: Result.Ready? = null,var handoff: Handoff? = null,
        var physicalStarted:Boolean=false,var physicalRunning:Boolean=false,
        var physicalCommit:BackupImportAdmission.CommitPermit?=null,
        var languagePermit:BackupImportAdmission.LanguagePermit?=null,
        var languageAttempt:BackupImportAdmission.LanguageAttempt?=null,
        var terminal:TerminalSeal?=null)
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

    @Synchronized internal fun exactCommitFor(handoff:Handoff,permit:BackupImportAdmission.CommitPermit):Boolean {
        val op=current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff } ?: return false
        return admission.isTrustedRoomCommit(op.owner,permit)
    }
    @Synchronized internal fun exactStageFor(handoff:Handoff,actualAdmission:BackupImportAdmission,
        actualOwner:BackupImportAdmission.Owner,permit:BackupImportAdmission.CommitPermit):Boolean {
        val op=current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff } ?: return false
        return actualAdmission===admission && actualOwner===op.owner && admission.isTrustedRoomCommit(op.owner,permit)
    }

    enum class PhysicalStatus { NOT_IMPORTED, ROLLED_BACK_EXACT, IMPORTED, UNCONFIRMED, DATA_COMMITTED_LANGUAGE_UNCONFIRMED }
    enum class TerminalKind { PRECOMMIT, PRIOR, TARGET }
    class TerminalSeal internal constructor(val kind:TerminalKind)
    sealed interface PhysicalResult {
        data class Terminal(val status:PhysicalStatus,val seal:TerminalSeal):PhysicalResult
        data class Hold(val status:PhysicalStatus):PhysicalResult
    }

    @Synchronized internal fun abortBeforeProcess(handoff:Handoff,claim:OriginalImportActor.Claim):Boolean {
        if(!OriginalImportActor.exactHandoffFor(claim,handoff,false) || !claim.route.app.backupRuntime.noOriginalImportClaim()) return false
        val op=current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff && !it.physicalStarted } ?: return false
        if(admission.cancel(op.owner)!=BackupImportAdmission.CancelResult.CANCELLED) return false
        current=null
        return true
    }

    @Synchronized internal fun abortAfterProcessBeforePhysical(handoff:Handoff,
        lease:BackupRuntimeBridge.OriginalProcessOwner):PhysicalResult.Terminal? {
        val op=current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff && !it.physicalStarted } ?: return null
        if(!OriginalImportActor.exactHandoffFor(lease.observation.claim,handoff,false) ||
            !lease.observation.claim.route.app.backupRuntime.originalLeaseIdentical(lease) ||
            admission.cancel(op.owner)!=BackupImportAdmission.CancelResult.CANCELLED) return null
        return terminal(op,TerminalKind.PRECOMMIT,PhysicalStatus.NOT_IMPORTED) as? PhysicalResult.Terminal
    }

    @Synchronized internal fun exactLanguageFor(handoff:Handoff,permit:BackupImportAdmission.LanguagePermit,
        attempt:BackupImportAdmission.LanguageAttempt):Boolean {
        val op=current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff && it.physicalRunning } ?: return false
        val commit=op.physicalCommit ?: return false
        return op.languagePermit===permit && op.languageAttempt===attempt &&
            admission.languageAttemptStillOwned(op.owner,commit,permit,attempt)
    }

    @Synchronized internal fun exactLanguageReceipt(handoff:Handoff,receipt:BackupImportAdmission.TrustedLanguageReceipt):Boolean {
        val op=current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff && it.physicalRunning } ?: return false
        return admission.languageReceiptStillOwned(op.owner,op.physicalCommit ?: return false,
            op.languagePermit ?: return false,receipt)
    }

    @Synchronized private fun beginPhysical(handoff:Handoff):Operation? =
        current?.takeIf { it.phase==Phase.HANDED_OFF && it.handoff===handoff && !it.physicalStarted }
            ?.also { it.physicalStarted=true; it.physicalRunning=true }

    @Synchronized private fun terminal(op:Operation,kind:TerminalKind,status:PhysicalStatus):PhysicalResult {
        if(current!==op || op.terminal!=null || !admission.ownerFinished(op.owner)) return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
        return PhysicalResult.Terminal(status,TerminalSeal(kind).also { op.terminal=it })
    }

    @Synchronized internal fun exactTerminal(handoff:Handoff,seal:TerminalSeal):Boolean =
        current?.let { it.phase==Phase.HANDED_OFF && it.handoff===handoff && !it.physicalRunning &&
            it.terminal===seal && admission.ownerFinished(it.owner) }==true

    @Synchronized internal fun clearTerminal(handoff:Handoff,seal:TerminalSeal,
        release:BackupRuntimeBridge.OriginalProcessRelease):Boolean {
        if(!exactTerminal(handoff,seal) || !release.lease.observation.claim.route.app.backupRuntime.validOriginalRelease(release,seal))
            return false
        current=null
        return true
    }

    /** Actual single process-owned physical sequence. No Stage B owner/admission escapes the gate. */
    internal suspend fun runPhysical(handoff:Handoff,lease:BackupRuntimeBridge.OriginalProcessOwner,
        adapter:BackupRoomReplacement):PhysicalResult {
        val app=lease.observation.claim.route.app
        val bridge=app.backupRuntime
        if(!OriginalImportActor.exactHandoffFor(lease.observation.claim,handoff) || !adapter.isOriginalFor(lease) ||
            !bridge.originalImportStillOwned(lease)) return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
        val op=beginPhysical(handoff) ?: return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
        var targetCommitted=false
        fun own() { check(bridge.originalImportStillOwned(lease) && OriginalImportActor.exactHandoffFor(lease.observation.claim,handoff)) }
        fun precommit():PhysicalResult {
            if(!admission.ownerFinished(op.owner) && admission.cancel(op.owner)!=BackupImportAdmission.CancelResult.CANCELLED)
                return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
            return terminal(op,TerminalKind.PRECOMMIT,PhysicalStatus.NOT_IMPORTED)
        }
        try {
            own()
            val prior=adapter.capturePrior()
            own()
            val snapshot=admission.reserveTrustedSnapshot(op.owner,prior) ?: return precommit()
            val store=PrivateSnapshotArchiveStore(app)
            val archived=withContext(Dispatchers.IO) {
                val io=currentCoroutineContext()
                io.ensureActive()
                own()
                store.scoped { port ->
                    BackupSnapshotArchive(admission,op.owner,snapshot).write(
                        prior,System.currentTimeMillis(),UUID.randomUUID().toString(),port,
                        pairedAuthority={
                            io.ensureActive()
                            bridge.originalImportStillOwned(lease) &&
                                OriginalImportActor.exactHandoffFor(lease.observation.claim,handoff)
                        })
                }
            }
            if(!store.drainConfirmed) return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
            own()
            if(archived !is BackupSnapshotArchive.Result.Archived) {
                admission.snapshotCompleted(op.owner,snapshot,null)
                return precommit()
            }
            if(!admission.snapshotCompleted(op.owner,snapshot,archived.receipt))
                return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
            val fresh=adapter.capturePrior()
            own()
            val commit=admission.reserveTrustedCommit(op.owner,snapshot,fresh) ?: return precommit()
            if(!bridge.reserveOriginalCommit(lease,commit)) {
                if(!admission.abortUnstartedTrustedCommit(op.owner,commit)) return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
                return precommit()
            }
            synchronized(this) { op.physicalCommit=commit }
            when(val result=adapter.execute(admission,op.owner,commit,prior)) {
                is BackupRoomReplacement.Outcome.TrustedPriorVerified -> {
                    val restored=adapter.capturePrior()
                    own()
                    if(admission.finishTrustedPrior(op.owner,commit,result.receipt,restored)!=BackupImportAdmission.FinishResult.ROLLBACK_REPORTED_EXACT)
                        return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
                    return terminal(op,TerminalKind.PRIOR,PhysicalStatus.ROLLED_BACK_EXACT)
                }
                is BackupRoomReplacement.Outcome.TrustedTargetVerified -> {
                    targetCommitted=true
                    val partial=PhysicalResult.Hold(PhysicalStatus.DATA_COMMITTED_LANGUAGE_UNCONFIRMED)
                    own()
                    if(admission.acceptTrustedTarget(op.owner,commit,result.receipt)!=BackupImportAdmission.FinishResult.CHECK_COMMITTED_STATE) return partial
                    val language=admission.reserveTrustedLanguage(op.owner,commit,result.receipt) ?: return partial
                    val attempt=admission.claimTrustedLanguageAttempt(op.owner,commit,language) ?: return partial
                    synchronized(this) { op.languagePermit=language; op.languageAttempt=attempt }
                    var minted:BackupImportAdmission.TrustedLanguageReceipt?=null
                    try {
                        val ticket=bridge.reserveOriginalLanguage(lease,language,attempt) ?: return partial
                        val writer=AndroidBackupPreferenceWriter.originalOwned() ?: return partial
                        val observed=writer.persistOriginalLanguage(ticket) ?: return partial
                        own()
                        minted=admission.mintTrustedLanguageTerminal(op.owner,commit,language,attempt,observed.before,observed.after,true) ?: return partial
                    } finally {
                        if(minted==null) admission.markTrustedLanguageUnconfirmed(op.owner,commit,language,attempt)
                    }
                    val receipt=checkNotNull(minted)
                    if(!OriginalImportActor.publishImportedLanguage(lease,receipt,adapter)) return partial
                    val final=adapter.capturePrior()
                    own()
                    if(admission.finishTrustedLanguage(op.owner,commit,language,receipt,final)!=BackupImportAdmission.LanguageFinish.VERIFIED_TARGET) return partial
                    return terminal(op,TerminalKind.TARGET,PhysicalStatus.IMPORTED)
                }
                else -> return PhysicalResult.Hold(PhysicalStatus.UNCONFIRMED)
            }
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) {
            return PhysicalResult.Hold(if(targetCommitted) PhysicalStatus.DATA_COMMITTED_LANGUAGE_UNCONFIRMED else PhysicalStatus.UNCONFIRMED)
        } finally {
            synchronized(this) { check(current===op); op.physicalRunning=false }
        }
    }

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
