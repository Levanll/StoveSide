package cn.levanll.stoveside.update

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Original updater C2, inactive pure/fake staging seam.
 * No actual HTTP, path/file, package manager, signature verification or installer.
 * Future trusted adapters must bind the exact current selection to an exclusive private file
 * and validate transport identity, status, size/encoding and policy before returning the stream.
 */
internal class OriginalPrivateApkStage(
    private val ticket: OriginalArchiveEligibilityOwner.Download,
    /** Must throw CancellationException on revoked current C1 Download; future owner binds physical drain. */
    private val checkpoint: () -> Unit,
    private val clock: () -> Long,
    private val source: ArtifactSource,
    private val store: PrivateStore,
    /** Exact physical cleanup uncertainty must reach the process latch even
     * when the terminal result is cancellation or fatal rather than Rejected. */
    private val onUnconfirmedCleanup: () -> Unit = {},
) {
    class SelectedApk internal constructor(
        val releaseId: Long,
        val assetId: Long,
        val canonicalApiUrl: String,
        val versionName: String,
        val bytes: Long,
        val sha256: String,
    )

    fun interface ArtifactSource {
        /** Trusted adapter: exact selected asset, no arbitrary caller URL/fallback; new input. */
        fun openSelectedApk(request: SelectedApk): InputStream
    }

    fun interface PrivateStore {
        /** Newly created exclusive object for exact token. Failure owns its own partial create cleanup. */
        fun createExclusive(token: OriginalFileToken): Lease
    }

    interface Lease {
        val token: OriginalFileToken
        /** One writer to this exact object. Close must finish buffered writes or throw. */
        fun openWriter(): OutputStream
        /** True only when fully closed and sealed against adapter writes. No durable TOCTOU claim. */
        fun seal(): Boolean
        /** Trusted observation of exact sealed object, not a remote name or substitute path. */
        fun observeSealed(): SealedObservation
        /** New independent read-only stream for exact sealed object, not prior source/stream. */
        fun openSealedRead(): InputStream
        /** Discard exact owned object only; false means cleanup unconfirmed, never retry. */
        fun discard(): Boolean
        /** Explicit normal source retirement, not mandatory cleanup. Actual
         * native store checks again immediately before its owned unlink. */
        fun discardForRetirement(checkpoint:()->Unit):Boolean {
            checkpoint()
            return discard()
        }
    }

    data class SealedObservation(
        val token: OriginalFileToken,
        val canonicalDirectChild: Boolean?,
        val regularNonLink: Boolean?,
        val fullyClosed: Boolean?,
        val length: Long?,
    )

    /** Reference-owned pure file witness; not an archive/signature/install receipt. */
    class Receipt internal constructor(
        val download: OriginalArchiveEligibilityOwner.Download,
        val file: OriginalFileEvidence,
    )

    enum class Failure { InvalidSelection, Ownership, ByteMismatch, ReadContract, Deadline, Effect }
    /** Local exact stage ownership witness, not proof of global file absence. */
    enum class PhysicalDisposition { NoAttempt, Retained, Cleared, Unconfirmed, Unavailable }
    sealed interface Result {
        class Ready(val receipt: Receipt) : Result
        data class Rejected(val reason: Failure, val cleanupVerified: Boolean) : Result
        data class Discarded(val cleanupVerified: Boolean) : Result
        data object NotAdmitted : Result
    }

    private class Refusal(val reason: Failure) : RuntimeException()

    private val gate = AtomicBoolean(false)
    private var attempted = false
    private var lease: Lease? = null
    private var receipt: Receipt? = null
    private var terminalReceipt: Receipt? = null
    private var terminalCleanup: Boolean? = null
    private var identityUncertain = false
    private var retainingVerification=false
    private var retainedResourceUncertain=false
    private var retainedFailureNotified=false
    // Bounded reference identities prevent reusing any already closed input for readback.
    private val seenInputs = Collections.newSetFromMap(IdentityHashMap<InputStream,Boolean>())
    private val token = ticket.fileToken
    private val descriptor = ticket.offer.check.descriptor

    /** Checkpoint/clock each guarded separately once an owned lease exists. */
    private inner class Budget(owned: Lease? = null) {
        private val start = if (owned == null) clock() else ownedEffect(owned) { clock() }
        fun check(owned: Lease? = null) {
            if (owned == null) checkpoint() else ownedEffect(owned) { checkpoint() }
            val now = if (owned == null) clock() else ownedEffect(owned) { clock() }
            val elapsed = now - start
            requireSafe(elapsed >= 0 && elapsed < 300_000_000_000L, Failure.Deadline)
        }
    }

    private fun requireSafe(ok: Boolean, failure: Failure) {
        if (!ok) throw Refusal(failure)
    }

    // Observe before and immediately after every injected callback/effect; a later
    // owner/clock/close restoring the token cannot clear an observed mismatch or query failure.
    // This is observable identity evidence, not proof against unobservable ABA in a real adapter.
    private fun exactToken(owned: Lease): Boolean {
        if (identityUncertain) return false
        return try {
            (owned.token === token).also { if (!it) identityUncertain = true }
        } catch (failure: Throwable) {
            identityUncertain = true
            throw failure
        }
    }

    private fun requireExact(owned: Lease) = requireSafe(exactToken(owned), Failure.Ownership)

    private inline fun <T> observeAfterFailure(owned: Lease, block: () -> T): T {
        try { return block() }
        catch (failure: Throwable) {
            try { exactToken(owned) }
            catch (observation: Throwable) { throw combine(failure, observation) }
            throw failure
        }
    }

    private inline fun <T> ownedEffect(owned: Lease, block: () -> T): T {
        requireExact(owned)
        val result = observeAfterFailure(owned, block)
        requireExact(owned)
        return result
    }

    // Opening a resource must not lose it on a post-open identity failure: the caller
    // immediately enters closeWithPriority(owned, resource), which checks before its block.
    private inline fun <C : Closeable> openOwned(owned: Lease, block: () -> C): C {
        requireExact(owned)
        return try{observeAfterFailure(owned,block)}
        catch(t:Throwable){if(retainingVerification)retainedResourceUncertain=true;throw t}
    }

    private fun requireOwner(owned: Lease, budget: Budget) {
        requireExact(owned)
        budget.check(owned)
    }

    private fun request(): SelectedApk {
        val apk = descriptor.apk
        requireSafe(descriptor.id > 0 && apk.id > 0 && descriptor.checksum.id > 0 && apk.id != descriptor.checksum.id &&
            parseCanonicalUpdateVersion(descriptor.tag) == descriptor.versionName &&
            apk.name == "StoveSide-${descriptor.versionName}.apk" &&
            apk.apiUrl == "https://api.github.com/repos/Levanll/StoveSide/releases/assets/${apk.id}" &&
            apk.size in 1L..OriginalReleaseMetadata.MAX_APK_BYTES && DIGEST.matches(apk.sha256),
            Failure.InvalidSelection)
        return SelectedApk(descriptor.id, apk.id, apk.apiUrl, descriptor.versionName, apk.size, apk.sha256)
    }

    /**
     * One staging attempt across all instances for the exact C1 token. A stale or concurrent
     * caller has no second claim. Real worker/job ownership and UI publication remain separate.
     */
    fun stage(): Result {
        if (!gate.compareAndSet(false,true)) return Result.NotAdmitted
        try {
            if (attempted) return Result.NotAdmitted
            attempted = true
            if (!token.claimStage()) {
                // This exact instance acquired nothing; never claims another
                // instance's object was cleared.
                terminalCleanup = true
                return Result.NotAdmitted
            }
            var createAttempted = false
            try {
                val budget = Budget()
                budget.check()
                val selected = request()
                budget.check()
                createAttempted = true
                val owned = store.createExclusive(token)
                // A mismatched returned token is not authority to discard that object.
                requireExact(owned)
                lease = owned
                requireOwner(owned,budget)
                val input = openOwned(owned) { source.openSelectedApk(selected) }
                closeWithPriority(owned,input) { stream ->
                    seenInputs.add(stream)
                    requireOwner(owned,budget)
                    closeWithPriority(owned,openOwned(owned) { owned.openWriter() }) { output ->
                        requireOwner(owned,budget)
                        streamAndVerify(stream, output, owned, budget)
                    }
                    requireOwner(owned,budget)
                }
                requireOwner(owned,budget)
                requireSafe(ownedEffect(owned) { owned.seal() },Failure.Ownership)
                requireOwner(owned,budget)
                val observed = readback(owned,budget)
                requireOwner(owned,budget)
                val ready = Receipt(ticket,OriginalFileEvidence(
                    token,observed.canonicalDirectChild,observed.regularNonLink,
                    observed.fullyClosed,true,observed.length,descriptor.apk.sha256,
                ))
                receipt = ready
                return Result.Ready(ready)
            } catch (failure: Throwable) {
                return rejectAndDiscard(failure,!createAttempted,true)
            }
        } finally {
            gate.set(false)
        }
    }

    /** Fresh independent sealed readback of the same current receipt before a future install check. */
    fun recheck(current: Receipt): Result {
        if (!gate.compareAndSet(false,true)) return Result.NotAdmitted
        try {
            if (receipt !== current) return Result.NotAdmitted
            try {
                val owned = lease ?: throw Refusal(Failure.Ownership)
                val budget = Budget(owned)
                requireOwner(owned,budget)
                readback(owned,budget)
                requireOwner(owned,budget)
                return Result.Ready(current)
            } catch (failure: Throwable) {
                return rejectAndDiscard(failure,false,true)
            }
        } finally {
            gate.set(false)
        }
    }

    /** Verification while an exact PackageInstaller Session is retained.
     * Never discard/unlink the source on any refusal, CE or fatal here.
     * Mandatory already-acquired reader close is still performed; observed
     * identity/resource uncertainty is sticky and independently notified. */
    internal fun recheckRetained(current:Receipt):Result {
        if(!gate.compareAndSet(false,true))return Result.NotAdmitted
        try {
            if(receipt!==current||identityUncertain||retainedResourceUncertain)return Result.NotAdmitted
            retainingVerification=true
            try {
                val owned=lease?:throw Refusal(Failure.Ownership)
                val budget=Budget(owned)
                requireOwner(owned,budget)
                readback(owned,budget)
                requireOwner(owned,budget)
                return Result.Ready(current)
            } catch(failure:Throwable) {
                var terminal=failure
                // A clean checkpoint CancellationException does not by itself
                // lose ownership; a failed native resource/close or any other
                // verification error is conservative uncertainty, no unlink.
                if(identityUncertain||retainedResourceUncertain||failure !is CancellationException) {
                    identityUncertain=true
                    if(!retainedFailureNotified) {
                        retainedFailureNotified=true
                        try {onUnconfirmedCleanup()}catch(t:Throwable){terminal=combine(terminal,t)}
                    }
                }
                if(terminal is CancellationException||terminal !is Exception)throw terminal
                return Result.NotAdmitted
            } finally {retainingVerification=false}
        } finally {gate.set(false)}
    }

    /** Same exact current receipt, no token getter, readback or unlink.
     * The real native inspector calls this only on observed retained PM
     * resource uncertainty before any later C1/Worker checkpoint. */
    internal fun markRetainedUnconfirmed(current:Receipt):Boolean {
        if(!gate.compareAndSet(false,true))return false
        try {
            if(receipt!==current||lease==null)return false
            identityUncertain=true
            retainedResourceUncertain=true
            if(!retainedFailureNotified) {
                retainedFailureNotified=true
                onUnconfirmedCleanup()
            }
            return true
        } finally {gate.set(false)}
    }

    /** Cleanup allowed after cancellation/invalidation, but only for this exact owned receipt. */
    fun discard(current: Receipt): Result {
        if (!gate.compareAndSet(false,true)) return Result.NotAdmitted
        try {
            if (receipt !== current) return Result.NotAdmitted
            return Result.Discarded(rejectAndDiscard(Refusal(Failure.Ownership),false,false).cleanupVerified)
        } finally {
            gate.set(false)
        }
    }

    /** Distinct normal source retirement. A guard refusal before consuming the
     * exact retained receipt leaves it owned for independent mandatory cleanup.
     * A later native identity/close/unlink failure remains sticky uncertainty. */
    fun retire(current:Receipt,retirementCheckpoint:()->Unit):Result {
        if(!gate.compareAndSet(false,true))return Result.NotAdmitted
        try {
            if(receipt!==current)return Result.NotAdmitted
            val owned=lease?:return Result.NotAdmitted
            ownedEffect(owned){retirementCheckpoint()}
            return Result.Discarded(rejectAndDiscard(Refusal(Failure.Ownership),false,false,retirementCheckpoint).cleanupVerified)
        } finally {gate.set(false)}
    }

    /** Exact known receipt, or this sole attempt before it minted any receipt.
     * No token getter/effect and no cleanup retry; remains available after
     * terminal CE/fatal or a failed recheck consumed the minted receipt. */
    fun physicalDisposition(current: Receipt?): PhysicalDisposition {
        if (!gate.compareAndSet(false,true)) return PhysicalDisposition.Unavailable
        try {
            if (current != null && receipt === current && lease != null)
                return if (identityUncertain) PhysicalDisposition.Unconfirmed else PhysicalDisposition.Retained
            if (current != null && terminalReceipt !== current) return PhysicalDisposition.Unavailable
            if (current == null && (receipt != null || terminalReceipt != null)) return PhysicalDisposition.Unavailable
            return when (terminalCleanup) {
                true -> PhysicalDisposition.Cleared
                false -> PhysicalDisposition.Unconfirmed
                null -> if (!attempted) PhysicalDisposition.NoAttempt else PhysicalDisposition.Unavailable
            }
        } finally { gate.set(false) }
    }

    private fun streamAndVerify(input: InputStream, output: OutputStream?, owned: Lease, budget: Budget) {
        val expected = descriptor.apk
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(8192)
        var count = 0L
        while (true) {
            requireOwner(owned,budget)
            // Read at most requested size + one sentinel; never write the sentinel.
            val limit = minOf(buffer.size.toLong(),expected.size-count+1L).toInt()
            val read = ownedEffect(owned) {
                try{input.read(buffer,0,limit)}catch(t:Throwable){if(retainingVerification)retainedResourceUncertain=true;throw t}
            }
            requireOwner(owned,budget)
            if (read == -1) break
            requireSafe(read in 1..limit,Failure.ReadContract)
            requireSafe(read.toLong() <= expected.size-count,Failure.ByteMismatch)
            digest.update(buffer,0,read)
            if (output != null) {
                requireOwner(owned,budget)
                ownedEffect(owned) { output.write(buffer,0,read) }
                requireOwner(owned,budget)
            }
            count += read
        }
        requireOwner(owned,budget)
        requireSafe(count == expected.size && hex(digest.digest()) == expected.sha256,Failure.ByteMismatch)
    }

    private fun observe(owned: Lease,budget: Budget): SealedObservation {
        requireOwner(owned,budget)
        val value = observeAfterFailure(owned) {
            try{owned.observeSealed()}catch(t:Throwable){if(retainingVerification)retainedResourceUncertain=true;throw t}
        }
        // A foreign observation is independently sticky, before any later callback.
        if (value.token !== token) {
            identityUncertain = true
            throw Refusal(Failure.Ownership)
        }
        requireExact(owned)
        requireOwner(owned,budget)
        requireSafe(value.canonicalDirectChild == true &&
            value.regularNonLink == true && value.fullyClosed == true &&
            value.length == descriptor.apk.size,Failure.Ownership)
        return value
    }

    private fun readback(owned: Lease,budget: Budget): SealedObservation {
        val before = observe(owned,budget)
        requireOwner(owned,budget)
        // Bound retained closed references across repeated explicit checks. A new download is
        // required after this conservative limit, not unbounded identity storage or stream reuse.
        requireSafe(seenInputs.size < 16,Failure.ReadContract)
        val input = openOwned(owned) { owned.openSealedRead() }
        // Reject any prior stream instance, even if its implementation ignored close.
        // Do not close an already closed resource twice; the store owes a new independent input.
        if (seenInputs.contains(input)) {
            requireExact(owned)
            throw Refusal(Failure.Ownership)
        }
        closeWithPriority(owned,input) { stream ->
            seenInputs.add(stream)
            requireOwner(owned,budget)
            streamAndVerify(stream,null,owned,budget)
        }
        requireOwner(owned,budget)
        val after = observe(owned,budget)
        requireSafe(after == before,Failure.Ownership)
        return after
    }

    private fun rejectAndDiscard(failure: Throwable,noKnownObject: Boolean,recheckCurrent: Boolean,
        retirementCheckpoint:(()->Unit)?=null): Result.Rejected {
        val old = lease
        val oldReceipt = receipt
        lease = null
        receipt = null
        terminalReceipt = oldReceipt
        seenInputs.clear()
        var primary = failure
        var cleaned = noKnownObject
        if (old != null) {
            cleaned = false
            try {
                // Sole cleanup call, even after owner cancellation, only exact token.
                if (exactToken(old)) cleaned = ownedEffect(old) {
                    if(retirementCheckpoint==null)old.discard() else old.discardForRetirement(retirementCheckpoint)
                }
            } catch (cleanup: Throwable) {
                primary = combine(primary,cleanup)
            }
        }
        var notified = false
        fun notifyUnconfirmed() {
            if (identityUncertain) cleaned = false
            if (!cleaned && !notified) {
                notified = true // sticky notification before any later owner callback
                try { onUnconfirmedCleanup() }
                catch (notification: Throwable) { primary = combine(primary,notification) }
            }
        }
        notifyUnconfirmed()
        // A stale owner discovered after failing close/cleanup still cannot publish an ordinary
        // result; explicit discard remains allowed after revocation without a checkpoint.
        if (recheckCurrent && primary is Exception && primary !is CancellationException) {
            // Observe sticky ownership before and after the final checkpoint separately,
            // but still invoke it to preserve cancellation/fatal precedence when already uncertain.
            if (old != null) {
                try { requireExact(old) } catch (observation: Throwable) { primary = combine(primary,observation) }
            }
            try { checkpoint() } catch (stale: Throwable) { primary = combine(primary,stale) }
            if (old != null) {
                try { requireExact(old) } catch (observation: Throwable) { primary = combine(primary,observation) }
            }
        }
        notifyUnconfirmed()
        // Actual terminal physical evidence recorded BEFORE a terminal throw.
        // Never rewrite unknown into clean due a later caller or repeated discard.
        terminalCleanup = cleaned
        if (primary is CancellationException || primary !is Exception) throw primary
        return Result.Rejected((primary as? Refusal)?.reason ?: Failure.Effect,cleaned)
    }

    private fun priority(t: Throwable) = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }

    private fun combine(first: Throwable,later: Throwable): Throwable {
        if (first === later) return first
        return if (priority(later) > priority(first)) {
            later.addSuppressed(first)
            later
        } else {
            first.addSuppressed(later)
            first
        }
    }

    private inline fun <C: Closeable,T> closeWithPriority(owned: Lease,resource:C,block:(C)->T):T {
        var primary:Throwable? = null
        try {
            // First post-open token observation before any checkpoint/clock or next effect.
            requireExact(owned)
            return block(resource)
        } catch (failure:Throwable) {
            primary=failure
            throw failure
        } finally {
            // Closing an already acquired stream is mandatory even after token drift.
            // Observe before close can restore an old token, and immediately after success/throw.
            var closing:Throwable? = null
            try { requireExact(owned) } catch (observation:Throwable) { closing=observation }
            try { resource.close() } catch (close:Throwable) {
                if(retainingVerification)retainedResourceUncertain=true
                closing=closing?.let { combine(it,close) } ?: close
            }
            try { requireExact(owned) } catch (observation:Throwable) {
                closing=closing?.let { combine(it,observation) } ?: observation
            }
            closing?.let { throw primary?.let { prior -> combine(prior,it) } ?: it }
        }
    }

    companion object {
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val HEX = "0123456789abcdef"
        private fun hex(bytes:ByteArray):String = buildString(bytes.size*2) {
            for (b in bytes) {
                val u=b.toInt() and 255
                append(HEX[u ushr 4]); append(HEX[u and 15])
            }
        }
    }
}
