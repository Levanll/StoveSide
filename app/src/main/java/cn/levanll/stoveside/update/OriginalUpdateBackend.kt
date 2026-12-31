package cn.levanll.stoveside.update

import android.content.Context
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/**
 * Exact synchronous binding of an inspector's retained physical file to the
 * actual currently attached process worker. Never a mutable unchecked "latest
 * worker" callback: each native/transport call runs inside one slot on one
 * thread, and detaches it before any suspension or worker completion.
 */
internal class OriginalUpdateWorkerBinding(private val unboundQuarantine: () -> Unit) {
    private class Slot(val worker:OriginalUpdateProcessSession.Worker,val thread:Thread,
        val guard:OriginalArchiveEligibilityOwner.CommitConsent?,val accepted:OriginalArchiveEligibilityOwner.Accepted?) {
        fun checkpoint() {
            worker.checkpoint()
            if(guard!=null)guard.requireLive(checkNotNull(accepted))
        }
    }
    private val active=AtomicReference<Slot?>(null)

    fun <T> normal(worker:OriginalUpdateProcessSession.Worker,block:()->T):T =
        bind(worker,false,null,null,block)

    /** Exact live C1 at each normal checkpoint through preparation only.
     * The later final commit path separately consumes its one-use consent;
     * mandatory cleanup deliberately never uses this revocable guard. */
    fun <T> normal(worker:OriginalUpdateProcessSession.Worker,
        consent:OriginalArchiveEligibilityOwner.CommitConsent,accepted:OriginalArchiveEligibilityOwner.Accepted,block:()->T):T =
        bind(worker,false,consent,accepted,block)

    /** Only caller's exact retained resource cleanup; no new acquisitions. */
    fun <T> cleanup(worker:OriginalUpdateProcessSession.Worker,block:()->T):T =
        bind(worker,true,null,null,block)

    private fun <T> bind(worker:OriginalUpdateProcessSession.Worker,cleanup:Boolean,
        consent:OriginalArchiveEligibilityOwner.CommitConsent?,accepted:OriginalArchiveEligibilityOwner.Accepted?,block:()->T):T {
        if (cleanup) {
            if (!worker.isPhysicallyAttached()) {
                worker.unconfirmed()
                throw CancellationException("Original update cleanup worker unavailable")
            }
        } else {worker.checkpoint();if(consent!=null)consent.requireLive(checkNotNull(accepted))}
        val slot=Slot(worker,Thread.currentThread(),consent,accepted)
        if (!active.compareAndSet(null,slot)) {
            worker.unconfirmed()
            throw IllegalStateException("Original update binding already active")
        }
        try {
            if (!cleanup) slot.checkpoint()
            // The exact returned object belongs to caller before its next
            // checkpoint. Do not throw after returning an acquired resource.
            return block()
        } finally {
            if (!active.compareAndSet(slot,null)) {
                worker.unconfirmed()
                throw IllegalStateException("Original update binding identity changed")
            }
        }
    }

    /** The only suspending-bound call sites are these concrete native
     * methods: their coroutine operations are exact current Job checks,
     * never Main handoff/withContext. Any actual thread/Job change holds. */
    internal suspend fun issueStatus(worker:OriginalUpdateProcessSession.Worker,
        consent:OriginalArchiveEligibilityOwner.CommitConsent,accepted:OriginalArchiveEligibilityOwner.Accepted,
        context:Context,registration:OriginalInstallCallbackRegistry.Registration,
        inspector:AndroidOriginalArchiveInspector):AndroidOriginalCommitStatusSender? =
        bindActual(worker,consent,accepted) {
            AndroidOriginalCommitStatusSender.issue(context,registration,worker,inspector,consent,accepted)
        }

    internal suspend fun requestCommit(worker:OriginalUpdateProcessSession.Worker,
        consent:OriginalArchiveEligibilityOwner.CommitConsent,accepted:OriginalArchiveEligibilityOwner.Accepted,
        inspector:AndroidOriginalArchiveInspector,retired:AndroidOriginalArchiveInspector.SourceRetirement,
        lease:AndroidOriginalInstallFenceStore.Lease,receipt:AndroidOriginalInstallFenceStore.Receipt,
        sender:AndroidOriginalCommitStatusSender):OriginalPackageSessionStage.CommitResult {
        worker.checkpoint();consent.requireLive(accepted)
        // Actual inspector consumes the one-use C1 inside its final gate;
        // do not apply the preclaim live predicate after that consumption.
        return bindActual(worker,null,null) {
            inspector.requestRetiredCommit(retired,consent,lease,receipt,worker,sender)
        }
    }

    private suspend fun <T> bindActual(worker:OriginalUpdateProcessSession.Worker,
        consent:OriginalArchiveEligibilityOwner.CommitConsent?,accepted:OriginalArchiveEligibilityOwner.Accepted?,
        block:suspend ()->T):T {
        if(!worker.exactActualJob())throw CancellationException("Original exact native worker unavailable")
        val slot=Slot(worker,Thread.currentThread(),consent,accepted)
        slot.checkpoint()
        if(!active.compareAndSet(null,slot)) {
            worker.unconfirmed();throw IllegalStateException("Original native binding already active")
        }
        var primary:Throwable?=null
        try {
            slot.checkpoint()
            return block()
        } catch(t:Throwable){primary=t;throw t}
        finally {
            val exact=slot.thread===Thread.currentThread()&&worker.exactActualJob()
            val detached=active.compareAndSet(slot,null)
            if(!exact||!detached) {
                worker.unconfirmed()
                val failure=IllegalStateException("Original native binding changed")
                val old=primary
                if(old!=null){old.addSuppressed(failure);throw old}
                throw failure
            }
        }
    }

    /** Exact bound worker, not merely an active handle from another actor.
     * Future native commit caller must keep this same non-suspending slot. */
    internal fun exactCommitWorker(worker:OriginalUpdateProcessSession.Worker):Boolean {
        val slot=active.get()
        return slot!=null&&slot.worker===worker&&slot.thread===Thread.currentThread()
    }

    fun checkpoint() {
        val slot=active.get()
        if(slot==null || slot.thread!==Thread.currentThread())
            throw CancellationException("Original update worker binding unavailable")
        slot.checkpoint()
    }

    fun unconfirmed() {
        val slot=active.get()
        if(slot==null) {
            unboundQuarantine()
            throw IllegalStateException("Original update cleanup unbound")
        }
        // Even a wrong-thread notification must preserve sticky physical
        // uncertainty; do not authorize a normal effect from that thread.
        slot.worker.unconfirmed()
        if(slot.thread!==Thread.currentThread())
            throw IllegalStateException("Original update cleanup thread changed")
    }
}

/** Small concrete effects boundary for real assembly and deterministic fake tests.
 * No UI or commit, no automatically enabled caller. */
internal interface OriginalUpdateBackend {
    fun pin(): OriginalSignerPin
    fun installed(worker:OriginalUpdateProcessSession.Worker): OriginalInstalledEvidence?
    fun check(worker:OriginalUpdateProcessSession.Worker,version:String): OriginalUpdateCheckProtocol.Result
    fun download(worker:OriginalUpdateProcessSession.Worker,ticket:OriginalArchiveEligibilityOwner.Download): Owned?

    interface Owned {
        val ticket:OriginalArchiveEligibilityOwner.Download
        val verified:AndroidOriginalArchiveInspector.VerifiedInputs
        /** Exact physical cleanup (including a consumed C2 receipt witness).
         * Must mark worker Cleared only when actually verified. */
        fun dispose(worker:OriginalUpdateProcessSession.Worker)
        /** Concrete one-use precommit ownership transfer; fake/unsupported
         * backends cannot synthesize a native actor. No acquisition here. */
        fun beginNativeInstall(accepted:OriginalArchiveEligibilityOwner.Accepted):AndroidOriginalPreparedUpdate?=null
    }
}

/** Real Android backend; not yet reachable from Settings or any lifecycle hook. */
internal class AndroidOriginalUpdateBackend(
    context:Context,
    private val process:OriginalUpdateProcessSession,
) : OriginalUpdateBackend {
    private val app=context.applicationContext
    override fun pin():OriginalSignerPin=AndroidOriginalArchiveInspector.trustedOriginalPin()

    override fun installed(worker:OriginalUpdateProcessSession.Worker):OriginalInstalledEvidence? {
        worker.checkpoint()
        return AndroidOriginalArchiveInspector.installedOriginal(app,worker::checkpoint)
    }

    override fun check(worker:OriginalUpdateProcessSession.Worker,version:String):OriginalUpdateCheckProtocol.Result {
        // Check protocol owns/cleans exact acquired connections; sticky callback
        // is the physical uncertainty branch, including terminal CE/fatal.
        worker.beforePossibleResource()
        var transport: OriginalHttpsTransport? = null
        try {
            val actual=OriginalHttpsTransport(worker::checkpoint,onUnconfirmedClose=worker::unconfirmed)
            transport=actual
            return OriginalUpdateCheckProtocol.check(version,actual,System::nanoTime,worker::checkpoint)
        } finally {
            // Exact local connection admission witness in addition to callback;
            // no clean claim if a terminal exception left an active response.
            if(transport==null || transport.physicallyIdle()) worker.cleared()
            else worker.unconfirmed()
        }
    }

    override fun download(worker:OriginalUpdateProcessSession.Worker,
        ticket:OriginalArchiveEligibilityOwner.Download):OriginalUpdateBackend.Owned? {
        worker.beforePossibleResource()
        val binding=OriginalUpdateWorkerBinding(process::quarantineUnbound)
        var transport:OriginalHttpsTransport?=null
        var inspector:AndroidOriginalArchiveInspector?=null
        var receipt:OriginalPrivateApkStage.Receipt?=null
        var retained=false
        var primary:Throwable?=null
        try {
            worker.checkpoint()
            val actualTransport=OriginalHttpsTransport(binding::checkpoint,onUnconfirmedClose=binding::unconfirmed)
            transport=actualTransport
            val native=AndroidOriginalArchiveInspector(app,ticket,binding::checkpoint,System::nanoTime,
                actualTransport.artifactSource(ticket),binding::unconfirmed,binding)
            inspector=native
            val result=binding.normal(worker) { native.download() }
            val local=(result as? OriginalPrivateApkStage.Result.Ready)?.receipt ?: return null
            receipt=local // retain exact acquired receipt before checkpoint
            worker.checkpoint()
            val verified=binding.normal(worker) { native.verify(local) } ?: return null
            worker.checkpoint()
            if(!actualTransport.physicallyIdle()) {
                worker.unconfirmed()
                return null
            }
            val owned=NativeOwned(app,process,worker.ticket,ticket,verified,binding,native,local)
            worker.retained()
            retained=true
            return owned
        } catch(t:Throwable) { primary=t;throw t }
        finally {
            if(!retained) {
                try {
                    if(transport?.physicallyIdle()==false) worker.unconfirmed()
                    val native=inspector
                    if(native==null) worker.cleared() // no native stage ever constructed/acquired
                    else cleanExact(worker,binding,native,receipt)
                } catch(cleanup:Throwable) { throw primary?.let { merge(it,cleanup) } ?: cleanup }
            }
        }
    }

    private class NativeOwned(
        private val app:Context,
        private val process:OriginalUpdateProcessSession,
        private val owner:OriginalUpdateProcessSession.Ticket,
        override val ticket:OriginalArchiveEligibilityOwner.Download,
        override val verified:AndroidOriginalArchiveInspector.VerifiedInputs,
        private val binding:OriginalUpdateWorkerBinding,
        private val inspector:AndroidOriginalArchiveInspector,
        private val receipt:OriginalPrivateApkStage.Receipt,
    ) : OriginalUpdateBackend.Owned {
        private val ownership=AtomicReference<Any?>(null)
        private object Disposed
        override fun beginNativeInstall(accepted:OriginalArchiveEligibilityOwner.Accepted):AndroidOriginalPreparedUpdate? {
            if(accepted.download!==ticket||accepted.archive!=verified.archive||accepted.file!=verified.file)return null
            val actor=AndroidOriginalPreparedUpdate(app,process,owner,accepted,verified,binding,inspector,receipt)
            return if(ownership.compareAndSet(null,actor))actor else null
        }
        override fun dispose(worker:OriginalUpdateProcessSession.Worker) {
            // No generic source-only disposal may bypass transferred ownership.
            if(worker.ticket!==owner||!worker.belongsTo(process)||!ownership.compareAndSet(null,Disposed)) {
                worker.unconfirmed();return
            }
            cleanExact(worker,binding,inspector,receipt)
        }
    }

    private companion object {
        private fun cleanExact(worker:OriginalUpdateProcessSession.Worker,
            binding:OriginalUpdateWorkerBinding,inspector:AndroidOriginalArchiveInspector,
            receipt:OriginalPrivateApkStage.Receipt?) {
            try {
                binding.cleanup(worker) {
                    var primary:Throwable?=null
                    try {
                        if(receipt!=null && inspector.physicalDisposition(receipt)==OriginalPrivateApkStage.PhysicalDisposition.Retained)
                            inspector.discard(receipt)
                    } catch(t:Throwable) { primary=t }
                    // Read the exact stage witness even if discard/recheck threw.
                    // NotAdmitted by itself never supplies cleanup evidence.
                    try {
                        val physical=inspector.physicalDisposition(receipt)
                        if (physical==OriginalPrivateApkStage.PhysicalDisposition.Cleared ||
                            receipt==null && physical==OriginalPrivateApkStage.PhysicalDisposition.NoAttempt)
                            worker.cleared()
                        else worker.unconfirmed()
                    } catch(t:Throwable) {
                        worker.unconfirmed()
                        primary=primary?.let { merge(it,t) } ?: t
                    }
                    primary?.let { throw it }
                }
            } catch(t:Throwable) {
                // If binding or cleanup proof itself failed, no false release.
                // A terminal throw after a verified clean disposition does not
                // need quarantine merely because caller was cancelled.
                if (t !is CancellationException) {
                    // cleanup's own typed witness may already have been clean,
                    // but an unexpected ordinary/fatal routing failure is held.
                    worker.unconfirmed()
                }
                throw t
            }
        }

        private fun priority(t:Throwable)=when {
            t !is Exception -> 3
            t is CancellationException -> 2
            else -> 1
        }
        private fun merge(first:Throwable,later:Throwable):Throwable {
            if(first===later)return first
            return if(priority(later)>priority(first)) { later.addSuppressed(first);later }
            else { first.addSuppressed(later);first }
        }
    }
}
