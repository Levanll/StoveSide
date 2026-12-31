package cn.levanll.stoveside.update

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext

/**
 * Inactive exact process update lease and actual structured worker drain.
 * No Context, View, URI, receipt, body, file or credentials held directly.
 * Worker binds exact Job for cancellation checkpoints until actual completion;
 * caller owns Handle and exact physical resource reference.
 * Retire before cancel; release only on actual registered completion and a
 * verified resource disposition. Unconfirmed cleanup quarantines this process.
 */
internal class OriginalUpdateProcessSession(
    private val requireMain: () -> Unit,
    private val postMain: (() -> Unit) -> Boolean,
) {
    internal class Ticket internal constructor()
    enum class Kind { Operation, Cleanup, TerminalCleanup }
    enum class Disposition { NoEffect, PossibleResource, Retained, Cleared, Unconfirmed }
    enum class Completion { Completed, Cancelled, Failed, Unconfirmed }

    internal class Worker internal constructor(
        val ticket: Ticket,
        val kind: Kind,
        initial: Disposition,
        private val processQuarantined: AtomicBoolean,
        private val processCommitRisk: AtomicBoolean,
        private val statusCapabilityRisk:AtomicReference<OriginalInstallCallbackRegistry.Registration?>,
        private val coordinator:OriginalUpdateProcessSession,
        private val terminalAdmission:OriginalInstallCallbackRegistry.TerminalAdmission?=null,
        private val crossCommit:((()->Boolean)->Boolean)?=null,
    ) {
        private enum class Authority { Active, Revoked, CommitReserved }
        private val authority = AtomicReference(Authority.Active)
        private val disposition = AtomicReference(initial)
        private val attachedJob = AtomicReference<Job?>(null)
        private val terminalClear=AtomicReference<AndroidOriginalInstallFenceStore.TerminalRelease?>(null)
        internal fun attachJob(job:Job) { check(attachedJob.compareAndSet(null,job)) }
        internal fun detachJob(job:Job) { check(attachedJob.compareAndSet(job,null)) }
        /** Cleanup may run after cancellation but only before exact physical Job completion. */
        internal fun isPhysicallyAttached(): Boolean = attachedJob.get() != null
        internal fun belongsTo(session:OriginalUpdateProcessSession):Boolean = coordinator===session

        internal suspend fun exactActualJob():Boolean {
            val actual=currentCoroutineContext()[Job] ?: return false
            return attachedJob.get()===actual
        }

        // This scope bridges the suspend-only actual Job identity check to
        // the synchronous native marker/PI effect. It is not a reusable permit:
        // only this worker, attached Job and thread, for this dynamic extent.
        private data class TerminalSynchronousOwner(val job:Job,val thread:Thread)
        private val terminalSynchronousOwner=AtomicReference<TerminalSynchronousOwner?>(null)

        internal suspend fun <T> withTerminalSynchronousOwner(
            admission:OriginalInstallCallbackRegistry.TerminalAdmission,body:()->T):T {
            val actual=currentCoroutineContext()[Job]
                ?:throw CancellationException("Original terminal Job unavailable")
            if(attachedJob.get()!==actual)
                throw CancellationException("Original terminal Job mismatch")
            terminalCheckpoint(admission)
            val owner=TerminalSynchronousOwner(actual,Thread.currentThread())
            if(!terminalSynchronousOwner.compareAndSet(null,owner))
                throw CancellationException("Original terminal synchronous owner already active")
            try {
                terminalSynchronousCheckpoint(admission)
                val result=body() // deliberately non-suspending
                terminalSynchronousCheckpoint(admission)
                return result
            } finally {
                check(terminalSynchronousOwner.compareAndSet(owner,null))
            }
        }

        internal fun terminalSynchronousCheckpoint(admission:OriginalInstallCallbackRegistry.TerminalAdmission) {
            val owner=terminalSynchronousOwner.get()
            if(owner==null||owner.thread!==Thread.currentThread()||attachedJob.get()!==owner.job)
                throw CancellationException("Original terminal synchronous owner unavailable")
            terminalCheckpoint(admission)
        }

        /** Dedicated actual terminal cleanup only; ordinary checkpoint
         * never ignores irreversible risk. No new acquisitions here. */
        internal fun terminalCheckpoint(admission:OriginalInstallCallbackRegistry.TerminalAdmission) {
            if(terminalAdmission!==admission||kind!=Kind.TerminalCleanup||authority.get()!=Authority.Active||
                processQuarantined.get()||!processCommitRisk.get()||statusCapabilityRisk.get()!==admission.registration||
                attachedJob.get()?.isActive!=true||!admission.registration.terminalCurrent(admission,this))
                throw CancellationException("Original terminal recovery invalidated")
        }

        internal suspend fun markTerminalClear(proof:AndroidOriginalInstallFenceStore.TerminalRelease):Boolean {
            val admission=terminalAdmission?:return false
            if(!exactActualJob()||proof.admission!==admission||proof.worker!==this)return false
            terminalCheckpoint(admission)
            return proof.owner.exactTerminalRelease(proof)&&terminalClear.compareAndSet(null,proof)
        }

        internal fun terminalClearProof():AndroidOriginalInstallFenceStore.TerminalRelease?=terminalClear.get()
        internal fun terminalAdmission():OriginalInstallCallbackRegistry.TerminalAdmission?=terminalAdmission

        /** Exact private status acquisition risk, retained independently of a
         * caller's generic resource disposition. Must precede any PI lookup/create. */
        internal suspend fun beforeStatusCapability(registration:OriginalInstallCallbackRegistry.Registration):Boolean {
            if(!exactActualJob()||!registration.issueClaimedBy(this))return false
            beforePossibleResource()
            if(!statusCapabilityRisk.compareAndSet(null,registration))return false
            checkpoint()
            return true
        }

        /** Only exact unused same-worker cancellation proof can remove this
         * additional risk. Generic cleared/actual drain cannot do so. */
        internal suspend fun confirmUnusedStatusCancellation(registration:OriginalInstallCallbackRegistry.Registration):Boolean {
            if(!exactActualJob()||hasCommitReservation()||statusCapabilityRisk.get()!==registration||
                !registration.consumeUnusedCancellation(this))return false
            if(!statusCapabilityRisk.compareAndSet(registration,null)) {unconfirmed();return false}
            return true
        }

        /** Used only for normal effects; cleanup must not depend on a live UI. */
        fun checkpoint() {
            if (authority.get()!=Authority.Active || processQuarantined.get() || processCommitRisk.get() || attachedJob.get()?.isActive != true)
                throw CancellationException("Original update operation invalidated")
        }

        /**
         * Final local reservation, NOT an installer or consent authority.
         * Trusted future caller must first persist/read back CommitAttempted and
         * prove exact fresh staged session/source/installed identity and explicit
         * live consent. No Android call is made here.
         * Active->CommitReserved is the linearization against explicit retire or
         * Handle.cancel. If reserve wins, later cancellation cannot authorize
         * abandon, retry, generic cleanup, or another root. A concurrent direct
         * Job cancellation observed on the second check denies the call while
         * retaining the risk latch; an unobserved cancellation after success
         * cannot be treated as a proven no-effect outcome.
         */
        internal suspend fun reserveIrreversibleCommit():Boolean {
            if(!exactActualJob())return false
            fun nativeReserve():Boolean {
                if(kind!=Kind.Operation || disposition.get()!=Disposition.PossibleResource ||
                    processQuarantined.get() || processCommitRisk.get() ||
                    attachedJob.get()?.isActive!=true) return false
                if(!authority.compareAndSet(Authority.Active,Authority.CommitReserved))return false
                // Actual Worker CAS/latch only, no suspension or external effect.
                processCommitRisk.set(true)
                return !processQuarantined.get() && attachedJob.get()?.isActive==true
            }
            return crossCommit?.invoke(::nativeReserve) ?: nativeReserve()
        }

        /** Call BEFORE any acquisition that may leave a physical resource. */
        fun beforePossibleResource() {
            check(kind==Kind.Operation) // cleanup cannot acquire a new resource
            checkpoint()
            while (true) {
                val old = disposition.get()
                if (old == Disposition.PossibleResource) return
                check(old == Disposition.NoEffect || old == Disposition.Cleared || old == Disposition.Retained)
                if (disposition.compareAndSet(old,Disposition.PossibleResource)) return
            }
        }

        /** Exact known resource remains owned by caller for later explicit action. */
        fun retained() = finish(Disposition.Retained)

        /** Only after exact physically verified cleanup (also after cancellation). */
        fun cleared() = finish(Disposition.Cleared)

        private fun finish(target: Disposition) {
            while (true) {
                val old = disposition.get()
                if (old == Disposition.Unconfirmed || processQuarantined.get() || processCommitRisk.get() ||
                    target==Disposition.Cleared&&statusCapabilityRisk.get()!=null) return
                check(old == Disposition.PossibleResource)
                if (disposition.compareAndSet(old,target)) return
            }
        }

        /** Sticky before any later callback; never reset by a later close/success. */
        fun unconfirmed() {
            disposition.set(Disposition.Unconfirmed)
            processQuarantined.set(true)
            invalidate()
        }

        internal fun invalidate() { authority.compareAndSet(Authority.Active,Authority.Revoked) }
        internal fun hasCommitReservation():Boolean = authority.get()==Authority.CommitReserved
        internal fun hasStatusCapabilityRisk():Boolean=statusCapabilityRisk.get()!=null
        internal fun mayStart(): Boolean =
            authority.get()==Authority.Active&&!processQuarantined.get()&&
                (if(kind==Kind.TerminalCleanup)terminalAdmission?.let {
                    processCommitRisk.get()&&statusCapabilityRisk.get()===it.registration&&it.registration.terminalCurrent(it,this)
                }==true else !processCommitRisk.get())
        internal fun disposition(): Disposition = disposition.get()
    }

    internal class Handle internal constructor(val worker: Worker, val job: Job) {
        /** Caller retires/invalidate exact worker first, then cancels only this job. */
        fun cancel() { worker.invalidate(); job.cancel() }
    }

    internal data class Drained(
        val worker: Worker,
        val completion: Completion,
        val retained: Boolean,
        val retired: Boolean,
        /** True only for this exact still-live root, never after retirement/quarantine. */
        val publish: Boolean,
    )

    private class Holder(val ticket: Ticket) {
        var retired = false
        var retained = false
        var worker: Worker? = null
    }
    private var holder: Holder? = null
    private val quarantined = AtomicBoolean(false)
    // Distinct from cleanup uncertainty: irreversible commit may already have
    // been requested. Never cleared by generic drain or resource disposition.
    // Terminal durable/physical reconciliation is deliberately not present yet.
    private val commitRisk = AtomicBoolean(false)
    private val statusCapabilityRisk=AtomicReference<OriginalInstallCallbackRegistry.Registration?>(null)

    // Only this coordinator can issue a referential actual Main delivery.
    // Drained is a report, not authority: copies/forgeries are never accepted.
    private var cleanDelivery:Drained?=null
    private var cancelledNoEffectDelivery:Drained?=null
    private var reservedDelivery:Drained?=null
    private var terminalDelivery:Drained?=null
    private var terminalReleasing:AndroidOriginalInstallFenceStore.TerminalRelease?=null
    private var terminalCompletedRelease:AndroidOriginalInstallFenceStore.TerminalRelease?=null

    /** Actual reserved worker drain only, not clean-release authority. One-use
     * exact callback-scoped identity, copies/forgeries/replays refused. */
    internal fun consumeReservedDrain(report:Drained,expected:Worker):Boolean {
        requireMain()
        if(reservedDelivery!==report||report.worker!==expected||expected.isPhysicallyAttached()||
            !expected.hasCommitReservation()||!commitRisk.get()||!report.retained)return false
        reservedDelivery=null
        return true
    }

    /** One-use within the actual independent Main completion callback only.
     * No later replay, copied report, failed/cancelled/retained completion,
     * or quarantined process can release a storage/physical lease. */
    internal fun consumeCleanDrain(report:Drained,expected:Worker):Boolean {
        requireMain()
        if(cleanDelivery!==report || report.worker!==expected || expected.isPhysicallyAttached() ||
            report.completion!=Completion.Completed || report.retained || quarantined.get() || commitRisk.get() || statusCapabilityRisk.get()!=null) return false
        cleanDelivery=null
        return true
    }

    /** One-use actual callback witness of a cancelled Operation whose exact
     * physical disposition never left NoEffect. This is not a clean storage
     * drain or a marker reconciliation. Copies, wrong workers and replay
     * outside the callback cannot consume it. */
    internal fun consumeCancelledNoEffectDrain(report:Drained,expected:Worker):Boolean {
        requireMain()
        if(cancelledNoEffectDelivery!==report||report.worker!==expected||!expected.belongsTo(this)||
            expected.kind!=Kind.Operation||expected.isPhysicallyAttached()||
            expected.disposition()!=Disposition.NoEffect||report.completion!=Completion.Cancelled||
            report.retained||quarantined.get()||commitRisk.get()||statusCapabilityRisk.get()!=null)return false
        cancelledNoEffectDelivery=null
        return true
    }

    /** Exact reserved old holder after genuine drain, even if its UI
     * retired. No generic new root/ordinary operation authority. */
    internal fun isTerminalReservedCurrent(expected:Worker,registration:OriginalInstallCallbackRegistry.Registration):Boolean {
        requireMain()
        val h=holder?:return false
        return h.ticket===expected.ticket&&h.worker==null&&h.retained&&
            expected.belongsTo(this)&&expected.hasCommitReservation()&&!expected.isPhysicallyAttached()&&
            commitRisk.get()&&!quarantined.get()&&statusCapabilityRisk.get()===registration
    }

    internal fun beginTerminalRelease(report:Drained,proof:AndroidOriginalInstallFenceStore.TerminalRelease):Boolean {
        requireMain()
        if(terminalDelivery!==report||terminalReleasing!=null||report.worker!==proof.worker||
            report.completion!=Completion.Completed||!report.retained||proof.worker.isPhysicallyAttached()||
            proof.worker.terminalClearProof()!==proof||quarantined.get()||!commitRisk.get()||
            statusCapabilityRisk.get()!==proof.admission.registration||!proof.owner.exactTerminalRelease(proof))return false
        terminalDelivery=null;terminalReleasing=proof
        return true
    }

    internal fun terminalReleaseInFlight(proof:AndroidOriginalInstallFenceStore.TerminalRelease):Boolean {
        requireMain()
        return terminalReleasing===proof&&!quarantined.get()&&commitRisk.get()&&
            statusCapabilityRisk.get()===proof.admission.registration
    }

    /** Last synchronous Main step, only after exact marker lease and exact
     * terminal registry dropped. No generic latch reset. */
    internal fun finishTerminalRelease(proof:AndroidOriginalInstallFenceStore.TerminalRelease):Boolean {
        requireMain()
        val h=holder?:return false
        val reg=proof.admission.registration
        if(!terminalReleaseInFlight(proof)||h.ticket!==proof.worker.ticket||h.worker!=null||
            !h.retained||!reg.isExactTerminalDropped(proof)||!proof.owner.terminalLeaseReleased(proof))return false
        if(!statusCapabilityRisk.compareAndSet(reg,null)||!commitRisk.compareAndSet(true,false)) {
            quarantined.set(true);return false
        }
        terminalReleasing=null;terminalCompletedRelease=proof
        h.retained=false;h.retired=true;holder=null
        return true
    }

    /** Main only. No new root on cancellation request or uncertain physical cleanup. */
    fun acquire(): Ticket? {
        requireMain()
        if (holder != null || quarantined.get() || commitRisk.get() || statusCapabilityRisk.get()!=null) return null
        return Ticket().also { holder = Holder(it) }
    }

    fun isLive(ticket: Ticket): Boolean {
        requireMain()
        val h = holder ?: return false
        return h.ticket === ticket && !h.retired && !quarantined.get() && !commitRisk.get()
    }

    /** A navigation read never acquires or releases process authority.
     * A clean root can be absent or exactly the current drained holder. A
     * foreign/retired holder, physical worker/resource, or dynamic delivery
     * and reconciliation state must not authorize browser navigation. */
    internal fun cleanForManualReleaseNavigation(ticket:Ticket?):Boolean {
        requireMain()
        if(quarantined.get()||commitRisk.get()||statusCapabilityRisk.get()!=null||
            cleanDelivery!=null||cancelledNoEffectDelivery!=null||reservedDelivery!=null||
            terminalDelivery!=null||terminalReleasing!=null||terminalCompletedRelease!=null)return false
        val h=holder
        return if(ticket==null) h==null
        else h!=null&&h.ticket===ticket&&!h.retired&&h.worker==null&&!h.retained
    }

    fun isQuarantined(): Boolean = quarantined.get()
    internal fun isCommitRiskHeld():Boolean = commitRisk.get()
    internal fun isStatusCapabilityHeld():Boolean=statusCapabilityRisk.get()!=null

    /** Current same reserved root may display a fresh explicit Continue only
     * after genuine drain; retirement/quarantine never reauthorizes a UI. */
    internal fun isReservedUiCurrent(expected:Worker):Boolean {
        requireMain()
        val h=holder?:return false
        return h.ticket===expected.ticket&&!h.retired&&h.worker==null&&h.retained&&
            expected.belongsTo(this)&&expected.hasCommitReservation()&&!expected.isPhysicallyAttached()&&
            commitRisk.get()&&!quarantined.get()
    }

    /** Impossible/unbound physical uncertainty must still block this process. */
    internal fun quarantineUnbound() { quarantined.set(true) }

    /** Invalidate before caller cancels exact handle. Does not fake completion. */
    fun retire(ticket: Ticket): Worker? {
        requireMain()
        val h = holder ?: return null
        if (h.ticket !== ticket) return null
        h.retired = true
        val worker = h.worker
        if (worker?.kind == Kind.Operation) worker.invalidate()
        if (worker == null && !h.retained && !quarantined.get() && !commitRisk.get() && statusCapabilityRisk.get()==null) holder = null
        return worker
    }

    /**
     * Launch real structured LAZY worker. Attach token before actual Job start,
     * register invokeOnCompletion before start, post independently to Main.
     * Cleanup scope must be an independent caller-owned live scope, not a
     * disposed root scope. The block's exact cleanup belongs in its structured
     * finally. Caller does not store result/receipt in this coordinator.
     */
    fun launch(
        ticket: Ticket,
        kind: Kind,
        scope: CoroutineScope,
        block: suspend (Worker) -> Unit,
        onDrained: (Drained) -> Unit,
    ): Handle? = launchOperation(ticket,kind,scope,block,null,onDrained)

    internal fun launchWithCommitAdmission(ticket:Ticket,scope:CoroutineScope,
        block:suspend (Worker)->Unit,crossCommit:((()->Boolean)->Boolean),onDrained:(Drained)->Unit):Handle? =
        launchOperation(ticket,Kind.Operation,scope,block,crossCommit,onDrained)

    private fun launchOperation(ticket:Ticket,kind:Kind,scope:CoroutineScope,
        block:suspend (Worker)->Unit,crossCommit:((()->Boolean)->Boolean)?,onDrained:(Drained)->Unit):Handle? {
        requireMain()
        val h = holder ?: return null
        if (h.ticket !== ticket || h.worker != null || quarantined.get() || commitRisk.get() || statusCapabilityRisk.get()!=null ||
            kind==Kind.TerminalCleanup || (kind == Kind.Operation && h.retired) ||
            (kind == Kind.Cleanup && !h.retained)) return null
        val worker = Worker(ticket,kind,
            if (h.retained) Disposition.PossibleResource else Disposition.NoEffect,quarantined,commitRisk,statusCapabilityRisk,this,crossCommit=crossCommit)
        h.worker = worker
        return launchAttached(h,worker,scope,block,onDrained)
    }

    internal fun launchTerminal(admission:OriginalInstallCallbackRegistry.TerminalAdmission,
        scope:CoroutineScope,block:suspend (Worker)->Unit,onDrained:(Drained)->Unit):Handle? {
        requireMain()
        val reg=admission.registration
        val origin=reg.worker
        if(!isTerminalReservedCurrent(origin,reg))return null
        val h=holder?:return null
        val worker=Worker(h.ticket,Kind.TerminalCleanup,Disposition.PossibleResource,
            quarantined,commitRisk,statusCapabilityRisk,this,admission)
        if(!reg.claimTerminalWorker(admission,worker))return null
        h.worker=worker
        return launchAttached(h,worker,scope,block,onDrained)
    }

    private fun launchAttached(h:Holder,worker:Worker,scope:CoroutineScope,
        block:suspend (Worker)->Unit,onDrained:(Drained)->Unit):Handle? {
        var job: Job? = null
        try {
            val actual = scope.launch(start = CoroutineStart.LAZY) {
                if (worker.kind == Kind.Operation) worker.checkpoint()
                if (worker.kind == Kind.TerminalCleanup) worker.terminalCheckpoint(checkNotNull(worker.terminalAdmission()))
                block(worker)
            }
            job = actual
            worker.attachJob(actual) // exact actual Job before body can start
            actual.invokeOnCompletion { cause ->
                worker.detachJob(actual) // only actual completion; holder remains until Main
                // Handler is deliberately independent of the cancelled root scope.
                val result = when {
                    cause == null -> Completion.Completed
                    cause is CancellationException -> Completion.Cancelled
                    else -> Completion.Failed
                }
                // Do not carry raw Throwable/URL or resource into the Main queue.
                val posted = try {
                    postMain { complete(worker,result,onDrained) }
                } catch (t: Throwable) {
                    worker.unconfirmed()
                    if (t !is Exception || t is CancellationException) throw t
                    false
                }
                if (!posted) worker.unconfirmed()
            }
            // Already-cancelled parent may complete synchronously during hook
            // registration. Never start a stale worker or cancel a replacement.
            if (holder !== h || h.worker !== worker || !worker.mayStart()) {
                actual.cancel()
                return Handle(worker,actual)
            }
            if (!actual.start()) actual.cancel()
            return Handle(worker,actual)
        } catch (t: Throwable) {
            // No invented physical completion if hook registration/start failed.
            worker.unconfirmed()
            job?.cancel()
            throw t
        }
    }

    private fun complete(worker: Worker, result: Completion, callback: (Drained) -> Unit) {
        requireMain()
        val h = holder ?: return
        if (h.ticket !== worker.ticket || h.worker !== worker) return
        val state = worker.disposition()
        val risk = commitRisk.get()
        val statusRisk=statusCapabilityRisk.get()!=null
        if (!risk && (state == Disposition.PossibleResource || state == Disposition.Unconfirmed ||
            (worker.kind == Kind.Cleanup && state == Disposition.Retained))) worker.unconfirmed()
        val uncertain = quarantined.get()
        val completion = if (uncertain) Completion.Unconfirmed else result
        h.retained = state == Disposition.Retained || uncertain || risk || statusRisk
        h.worker = null
        val publish = !h.retired && !uncertain && !risk && !statusRisk && result != Completion.Cancelled && worker.mayStart()
        worker.invalidate()
        val report = Drained(worker,completion,h.retained,h.retired,publish)
        // Release exact old holder before callback; callback may be reentrant.
        if (h.retired && !h.retained && !uncertain && !risk && !statusRisk) holder = null
        // Replace any previous delivery without making it replayable after a
        // reentrant completion. Only the exact callback's dynamic extent owns
        // this one-use clean witness, independent of publish/retired UI state.
        cleanDelivery=if(completion==Completion.Completed && !h.retained && !uncertain &&
            !worker.isPhysicallyAttached())report else null
        cancelledNoEffectDelivery=if(completion==Completion.Cancelled&&worker.kind==Kind.Operation&&
            state==Disposition.NoEffect&&!h.retained&&!uncertain&&!risk&&!statusRisk&&
            !worker.isPhysicallyAttached())report else null
        reservedDelivery=if(risk&&worker.hasCommitReservation()&&!worker.isPhysicallyAttached())report else null
        val terminalProof=worker.terminalClearProof()
        terminalDelivery=if(worker.kind==Kind.TerminalCleanup&&completion==Completion.Completed&&risk&&!uncertain&&
            terminalProof!=null&&terminalProof.owner.exactTerminalRelease(terminalProof)&&!worker.isPhysicallyAttached())report else null
        try { callback(report) }
        catch (t: Throwable) {
            // If publication/retired cleanup routing failed with retained exact
            // authority, leave the process conservatively held.
            if (report.retained && (terminalProof==null||terminalCompletedRelease!==terminalProof)) worker.unconfirmed()
            throw t
        } finally {
            if(cleanDelivery===report)cleanDelivery=null
            if(cancelledNoEffectDelivery===report)cancelledNoEffectDelivery=null
            if(reservedDelivery===report)reservedDelivery=null
            if(terminalDelivery===report)terminalDelivery=null
            if(terminalProof!=null&&terminalCompletedRelease===terminalProof)terminalCompletedRelease=null
            if(terminalReleasing?.worker===worker) {terminalReleasing=null;quarantined.set(true)}
        }
    }
}

/** Construct lazily on actual Main only; no automatic network action. */
internal object AndroidOriginalUpdateProcess {
    // Process-owned structured children. Retiring a Settings visit cancels
    // its exact Operation handle, not independent cleanup/terminal children.
    // No Activity, navigation or credential retained by this scope.
    val workerScope:CoroutineScope by lazy {
        check(Looper.myLooper()===Looper.getMainLooper())
        CoroutineScope(SupervisorJob()+Dispatchers.IO+CoroutineExceptionHandler { _,failure ->
            if(failure !is Exception)throw failure
            // Actual independently delivered Worker completion owns routing;
            // ordinary failure is never exposed as raw exception text.
        })
    }
    val session: OriginalUpdateProcessSession by lazy {
        check(Looper.myLooper() === Looper.getMainLooper())
        val handler = Handler(Looper.getMainLooper())
        OriginalUpdateProcessSession(
            requireMain = { check(Looper.myLooper() === Looper.getMainLooper()) },
            postMain = { block -> handler.post { block() } },
        )
    }
}
