package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupProcessFence.Service
import cn.levanll.stoveside.backup.BackupProcessFence.ServiceTicket
import cn.levanll.stoveside.backup.BackupProcessFence.Work
import cn.levanll.stoveside.backup.BackupProcessFence.WorkTicket
import cn.levanll.stoveside.backup.BackupProcessFence.RuntimeOrdinary
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * E2b1 process accounting only. No import reservation exposed, no
 * actual quiescence claim or production restore. Short ledger operations
 * never hold a monitor across application/Android/Room callbacks.
 */
internal class BackupRuntimeBridge(startupUpdatePending:Boolean=false) {
    private val ledger = BackupProcessFence(startupUpdatePending)
    private val _updateHeld=MutableStateFlow(startupUpdatePending)
    internal val updateHeld=_updateHeld.asStateFlow() // display only, never authority
    internal fun updateAdmissionHeld():Boolean=ledger.updateHeld()
    internal fun observeStartupUpdate(noSlots:Boolean) {
        ledger.observeStartupUpdate(noSlots)
        _updateHeld.value=ledger.updateHeld()
    }
    internal fun reserveOriginalUpdate(recovery:Boolean):BackupProcessFence.UpdateOwner? =
        ledger.reserveUpdate(recovery)
    internal fun ownsOriginalUpdate(owner:BackupProcessFence.UpdateOwner):Boolean=ledger.ownsUpdate(owner)
    internal fun reserveOriginalUpdateCommit(owner:BackupProcessFence.UpdateOwner,nativeReserve:()->Boolean):Boolean =
        ledger.reserveUpdateCommit(owner,nativeReserve)
    internal fun releaseOriginalUpdate(owner:BackupProcessFence.UpdateOwner,reconciled:Boolean):Boolean {
        if(!ledger.releaseUpdate(owner,reconciled))return false
        return true
    }
    internal fun publishOriginalUpdateStatus(){_updateHeld.value=ledger.updateHeld()}
    private val exportStamp=Any()
    /** Exact one-shot picker→actual worker transfer. No untracked fallback. */
    internal class ExportTicket internal constructor(private val stamp:Any,internal val tracked:WorkTicket) {
        private enum class Phase { Picker,Queued,Running,Returned,Finished }
        private val phase=AtomicReference(Phase.Picker)
        private val physical=AtomicBoolean(true)
        internal fun cancelPicker(s:Any)=stamp===s&&phase.compareAndSet(Phase.Picker,Phase.Finished)
        internal fun queue(s:Any)=stamp===s&&phase.compareAndSet(Phase.Picker,Phase.Queued)
        internal fun enter(s:Any){check(stamp===s&&phase.compareAndSet(Phase.Queued,Phase.Running))}
        internal fun leave(s:Any){check(stamp===s&&phase.compareAndSet(Phase.Running,Phase.Returned))}
        internal fun active(s:Any)=stamp===s&&phase.get()==Phase.Running
        internal fun beforePhysical(s:Any){check(active(s)&&physical.compareAndSet(true,false))}
        internal fun physicalDrained(s:Any){check(active(s)&&physical.compareAndSet(false,true))}
        internal fun finish(s:Any):Boolean? {
            if(stamp!==s)return null
            while(true) {
                val old=phase.get()
                if(old==Phase.Picker||old==Phase.Finished)return null
                if(phase.compareAndSet(old,Phase.Finished))
                    return (old==Phase.Queued||old==Phase.Returned)&&physical.get()
            }
        }
    }

    internal fun beginExportPicker():ExportTicket? =
        ledger.beginExport()?.let{ExportTicket(exportStamp,it)}
    internal fun cancelExportPicker(ticket:ExportTicket):Boolean =
        ticket.cancelPicker(exportStamp)&&ledger.finishWork(ticket.tracked,true)
    internal fun requireExportWriter(ticket:ExportTicket) {
        check(ticket.active(exportStamp)&&ledger.workStillOwned(ticket.tracked,Work.EXPORT))
    }
    internal fun exportBeforePhysical(ticket:ExportTicket) {
        requireExportWriter(ticket);ticket.beforePhysical(exportStamp)
    }
    internal fun exportPhysicalDrained(ticket:ExportTicket) {
        requireExportWriter(ticket);ticket.physicalDrained(exportStamp)
    }

    /** Exact tracked Job ends only after its structured Room/SAF body returns.
     * Output close failure remains unknown; never claim atomic SAF publication. */
    internal fun launchExport(scope:CoroutineScope,ticket:ExportTicket,body:suspend(ExportTicket)->Unit):Job? {
        if(!ticket.queue(exportStamp))return null
        var actual:Job?=null
        try {
            val worker=scope.launch(start=CoroutineStart.LAZY) {
                ticket.enter(exportStamp)
                try{body(ticket)}finally{ticket.leave(exportStamp)}
            }
            actual=worker
            worker.invokeOnCompletion {
                val known=ticket.finish(exportStamp)
                if(known==true&&ledger.workStillOwned(ticket.tracked,Work.EXPORT))ledger.finishWork(ticket.tracked,true)
                else if(known!=null)ledger.retireUnconfirmedWork(ticket.tracked)
            }
            worker.start()
            return worker
        }catch(t:Throwable) {
            if(ticket.finish(exportStamp)!=null)ledger.retireUnconfirmedWork(ticket.tracked)
            actual?.cancel()
            throw t
        }
    }

    private val writerStamp = Any()
    private val preferenceStamp = Any()
    private val preferenceWrites = Mutex()
    private val importReadStamp = Any()

    /** Point-in-time nonexclusive preflight capability, never a write owner. */
    class ImportPreflight internal constructor(private val stamp: Any, internal val epoch: BackupProcessFence.Epoch) {
        internal fun belongsTo(expected: Any) = stamp === expected
    }
    internal fun beginImportPreflight(): ImportPreflight? =
        ledger.importPreflightEpoch()?.let { ImportPreflight(importReadStamp,it) }
    internal fun importPreflightStillValid(probe: ImportPreflight): Boolean =
        probe.belongsTo(importReadStamp) && ledger.canUseImportPreflight(probe.epoch)

    private val originalImportStamp=Any()
    class OriginalProcessOwner internal constructor(private val stamp: Any,
        internal val observation: OriginalRoomBinding.ReadObservation,
        internal val owner: BackupProcessFence.ImportOwner,
        internal val epoch: BackupProcessFence.Epoch) {
        internal fun belongsTo(expected: Any)=stamp===expected
        private val commit=AtomicReference<BackupImportAdmission.CommitPermit?>(null)
        private val language=AtomicReference<OriginalLanguageTicket?>(null)
        private val released=AtomicReference<OriginalProcessRelease?>(null)
        internal fun setRelease(expected:Any,value:OriginalProcessRelease)=stamp===expected && released.compareAndSet(null,value)
        internal fun ownsRelease(expected:Any,value:OriginalProcessRelease)=stamp===expected && released.get()===value
        internal fun hasCommit(expected:Any)=stamp===expected && commit.get()!=null
        internal fun reserveLanguage(expected:Any,ticket:OriginalLanguageTicket)=stamp===expected && language.compareAndSet(null,ticket)
        internal fun ownsLanguage(expected:Any,ticket:OriginalLanguageTicket)=stamp===expected && language.get()===ticket
        internal fun reserveCommit(expected:Any,permit:BackupImportAdmission.CommitPermit)=stamp===expected && commit.compareAndSet(null,permit)
        internal fun ownsCommit(expected:Any,permit:BackupImportAdmission.CommitPermit)=stamp===expected && commit.get()===permit
    }
    private val originalOwner=AtomicReference<OriginalProcessOwner?>(null)
    private fun facts(state: BackupImportAdmission.LiveState)=BackupProcessFence.RuntimeFacts(
        state,state,state,state,state,state,state)

    /**
     * Actual original observation is minted by the fixed binding; no raw
     * RuntimeFacts/caller epoch can acquire this exclusive process owner.
     * Current inactive reader refuses until all competing old writers retire.
     */
    internal fun claimOriginalImport(observed: OriginalRoomBinding.ReadObservation): OriginalProcessOwner? {
        if(originalOwner.get()!=null || !OriginalRoomBinding.verifyPreflight(observed,this)) return null
        val owner=ledger.beginImport(observed.epoch.epoch,facts(BackupImportAdmission.LiveState.QUIESCENT)) ?: return null
        val epoch=ledger.importEpoch(owner)
        if(epoch==null) {
            ledger.finishPrecommit(owner,true) // no physical worker ever admitted
            return null
        }
        val lease=OriginalProcessOwner(originalImportStamp,observed,owner,epoch)
        check(originalOwner.compareAndSet(null,lease))
        if(!originalImportStillOwned(lease)) {
            // Only this immediate admission refusal has no physical worker.
            if(ledger.finishPrecommit(owner,true)) check(originalOwner.compareAndSet(lease,null))
            return null
        }
        return lease
    }

    internal fun originalImportStillOwned(lease: OriginalProcessOwner): Boolean {
        if(originalOwner.get()!==lease || !lease.belongsTo(originalImportStamp)) return false
        val clear=try { OriginalRoomBinding.verifyOwnedExternal(lease.observation,this) }
        catch(t:Throwable) {
            ledger.importStillOwned(lease.owner,lease.epoch,facts(BackupImportAdmission.LiveState.UNKNOWN))
            throw t
        }
        return ledger.importStillOwned(lease.owner,lease.epoch,
            facts(if(clear) BackupImportAdmission.LiveState.QUIESCENT else BackupImportAdmission.LiveState.UNKNOWN))
    }

    internal fun reserveOriginalCommit(lease:OriginalProcessOwner,permit:BackupImportAdmission.CommitPermit):Boolean {
        if(!originalImportStillOwned(lease) || !OriginalImportActor.exactCommitFor(lease.observation.claim,permit)) return false
        if(!OriginalRoomBinding.advanceAlarmGeneration(lease.observation,this)) return false
        if(!ledger.reserveCommit(lease.owner,lease.epoch,facts(BackupImportAdmission.LiveState.QUIESCENT))) return false
        check(lease.reserveCommit(originalImportStamp,permit))
        return true
    }

    internal fun originalCommitStillReserved(lease:OriginalProcessOwner,permit:BackupImportAdmission.CommitPermit):Boolean =
        lease.ownsCommit(originalImportStamp,permit) && originalImportStillOwned(lease)

    class OriginalLanguageTicket internal constructor(private val stamp:Any,internal val lease:OriginalProcessOwner,
        internal val permit:BackupImportAdmission.LanguagePermit,internal val attempt:BackupImportAdmission.LanguageAttempt) {
        private val started=AtomicBoolean(false)
        internal fun belongsTo(expected:Any)=stamp===expected
        internal fun claimPhysical(expected:Any)=stamp===expected && started.compareAndSet(false,true)
        internal fun hasStarted(expected:Any)=stamp===expected && started.get()
    }

    internal fun reserveOriginalLanguage(lease:OriginalProcessOwner,permit:BackupImportAdmission.LanguagePermit,
        attempt:BackupImportAdmission.LanguageAttempt):OriginalLanguageTicket? {
        if(!lease.hasCommit(originalImportStamp) || !originalImportStillOwned(lease) ||
            !OriginalImportActor.exactLanguageFor(lease.observation.claim,permit,attempt)) return null
        val ticket=OriginalLanguageTicket(originalImportStamp,lease,permit,attempt)
        return ticket.takeIf { lease.reserveLanguage(originalImportStamp,it) }
    }

    internal fun claimOriginalLanguagePhysical(ticket:OriginalLanguageTicket):Boolean =
        originalLanguageOwned(ticket,false) && ticket.claimPhysical(originalImportStamp)

    internal fun originalLanguageOwned(ticket:OriginalLanguageTicket,started:Boolean=true):Boolean {
        val lease=ticket.lease
        return ticket.belongsTo(originalImportStamp) && lease.ownsLanguage(originalImportStamp,ticket) &&
            (!started || ticket.hasStarted(originalImportStamp)) && originalImportStillOwned(lease) &&
            OriginalImportActor.exactLanguageFor(lease.observation.claim,ticket.permit,ticket.attempt)
    }

    internal fun noOriginalImportClaim():Boolean = originalOwner.get()==null && !ledger.hasImportOwner()
    internal fun originalLeaseIdentical(lease:OriginalProcessOwner):Boolean =
        originalOwner.get()===lease && lease.belongsTo(originalImportStamp)

    class OriginalProcessRelease internal constructor(private val stamp:Any,internal val lease:OriginalProcessOwner,
        internal val seal:BackupDocumentReviewGate.TerminalSeal) {
        internal fun belongsTo(expected:Any)=stamp===expected
    }

    internal fun finishOriginalProcess(lease:OriginalProcessOwner,seal:BackupDocumentReviewGate.TerminalSeal):OriginalProcessRelease? {
        if(originalOwner.get()!==lease || !lease.belongsTo(originalImportStamp) ||
            !OriginalImportActor.exactTerminalFor(lease.observation.claim,seal)) return null
        val finished=when(seal.kind) {
            BackupDocumentReviewGate.TerminalKind.PRECOMMIT ->
                !lease.hasCommit(originalImportStamp) && ledger.finishPrecommit(lease.owner,true)
            BackupDocumentReviewGate.TerminalKind.PRIOR,BackupDocumentReviewGate.TerminalKind.TARGET -> {
                if(!lease.hasCommit(originalImportStamp) || !originalImportStillOwned(lease)) return null
                ledger.finishCommit(lease.owner,lease.epoch,facts(BackupImportAdmission.LiveState.QUIESCENT),
                    if(seal.kind==BackupDocumentReviewGate.TerminalKind.PRIOR) BackupProcessFence.Terminal.VERIFIED_PRIOR
                    else BackupProcessFence.Terminal.VERIFIED_TARGET,true)
            }
        }
        if(!finished) return null
        val released=OriginalProcessRelease(originalImportStamp,lease,seal)
        check(lease.setRelease(originalImportStamp,released))
        check(originalOwner.compareAndSet(lease,null))
        return released
    }

    internal fun validOriginalRelease(release:OriginalProcessRelease,seal:BackupDocumentReviewGate.TerminalSeal):Boolean =
        release.belongsTo(originalImportStamp) && release.seal===seal &&
            release.lease.ownsRelease(originalImportStamp,release) && originalOwner.get()!==release.lease

    // Later concrete archive/Room/language actor owns terminal drain; no generic
    // caller-supplied completion Boolean or terminal release exposed here.

    /** Referenced capability also for overflow work; not an import lease. */
    class WriterTicket internal constructor(private val stamp: Any, internal val tracked: WorkTicket?) {
        private val active = AtomicBoolean(true)
        internal fun belongsTo(expected: Any) = stamp === expected && active.get()
        internal fun retire(expected: Any) { if (stamp === expected) active.set(false) }
    }

    fun launchCookWriter(scope: CoroutineScope, busy: () -> Unit,
                         body: suspend (WriterTicket) -> Unit): Job? = launchCookWriter(scope,busy,false,body)

    internal fun launchStopWriter(scope:CoroutineScope,busy:()->Unit,
        body:suspend (WriterTicket)->Unit):Job? = launchCookWriter(scope,busy,true,body)

    private fun launchCookWriter(scope:CoroutineScope,busy:()->Unit,stopOnly:Boolean,
        body:suspend (WriterTicket)->Unit):Job? {
        val tracked = when (val admission = if(stopOnly)ledger.admitRuntimeStop() else ledger.admitRuntimeOrdinary(Work.COOK_OR_RECIPE)) {
            is RuntimeOrdinary.Tracked -> admission.ticket
            RuntimeOrdinary.Untracked -> null // ordinary behavior continues, imports sticky HOLD
            RuntimeOrdinary.ImportBusy -> { busy(); return null }
        }
        val ticket=WriterTicket(writerStamp,tracked)
        return launch(scope,tracked,Work.COOK_OR_RECIPE,{ ticket.retire(writerStamp) }) { body(ticket) }
    }

    /** Exact immutable one-use physical edit reservation; not an import permit. */
    class PreferenceWritePermit internal constructor(
        internal val adapter: Any,
        internal val key: BackupPreferenceTransition.Key,
        internal val value: String,
    )

    /** Inactive exact capability for one physical preference callback only. */
    class PreferenceTicket internal constructor(private val stamp: Any, internal val tracked: WorkTicket?) {
        private val active = AtomicBoolean(false)
        private val reserved = AtomicReference<PreferenceWritePermit?>(null)
        internal fun activate(expected: Any) { check(stamp === expected && active.compareAndSet(false,true)) }
        internal fun belongsTo(expected: Any) = stamp === expected && active.get()
        internal fun retire(expected: Any) { if (stamp === expected) active.set(false) }

        internal fun reserve(expected: Any,adapter: Any,key: BackupPreferenceTransition.Key,
                             value: String): PreferenceWritePermit {
            check(belongsTo(expected))
            val permit=PreferenceWritePermit(adapter,key,value)
            check(reserved.compareAndSet(null,permit))
            // Never reset: even revoked/false/thrown physical work can have effects.
            check(belongsTo(expected))
            return permit
        }

        internal fun owns(expected: Any,permit: PreferenceWritePermit): Boolean =
            belongsTo(expected) && reserved.get() === permit
    }

    fun requirePreferenceWriter(ticket: PreferenceTicket) {
        check(ticket.belongsTo(preferenceStamp) &&
            (ticket.tracked == null || ledger.workStillOwned(ticket.tracked,Work.PREFERENCE)))
    }

    /** One physical reservation across every adapter instance and thread. */
    fun reservePreferenceWrite(ticket: PreferenceTicket,adapter: Any,
                               key: BackupPreferenceTransition.Key,value: String): PreferenceWritePermit {
        requirePreferenceWriter(ticket)
        require(BackupPreferenceTransition.capture(mapOf(key.wire to value)) != null)
        val permit=ticket.reserve(preferenceStamp,adapter,key,value)
        requirePreferenceWrite(ticket,permit,adapter,key,value)
        return permit
    }

    fun requirePreferenceWrite(ticket: PreferenceTicket,permit: PreferenceWritePermit,adapter: Any,
                               key: BackupPreferenceTransition.Key,value: String) {
        requirePreferenceWriter(ticket)
        check(ticket.owns(preferenceStamp,permit) &&
            permit.adapter === adapter && permit.key == key && permit.value == value)
    }

    /**
     * Inactive until an app-owned, Main-only caller and trusted physical
     * commit/readback adapter exist. No actual preference or import entry.
     * Queue before publishing, including reentrant UI publication, so
     * immediate logical state does not reorder the shared disk writer.
     */
    fun launchPreferenceWriter(scope: CoroutineScope, busy: () -> Unit,
                               publish: () -> Unit,
                               persist: suspend (PreferenceTicket) -> Boolean,
                               onResult: (Boolean) -> Unit): Job? {
        val tracked = when (val admission = ledger.admitRuntimeOrdinary(Work.PREFERENCE)) {
            is RuntimeOrdinary.Tracked -> admission.ticket
            RuntimeOrdinary.Untracked -> null
            RuntimeOrdinary.ImportBusy -> { busy(); return null }
        }
        val ticket = PreferenceTicket(preferenceStamp,tracked)
        val published = CompletableDeferred<Boolean>()
        val verified = AtomicBoolean(false)
        val job = try {
            // The first caller owns/waits for the mutex before running any
            // application callback. Later Main/reentrant callers queue FIFO.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                preferenceWrites.withLock {
                    if (!published.await()) return@withLock
                    currentCoroutineContext().ensureActive()
                    ticket.activate(preferenceStamp)
                    val known = try { persist(ticket) }
                    finally { ticket.retire(preferenceStamp) }
                    currentCoroutineContext().ensureActive()
                    onResult(known) // status only; future UI never rewrites old effective state
                    currentCoroutineContext().ensureActive()
                    verified.set(known)
                }
            }.also { worker ->
                worker.invokeOnCompletion { cause ->
                    ticket.retire(preferenceStamp)
                    if (tracked != null) {
                        if (cause == null && verified.get() && ledger.workStillOwned(tracked,Work.PREFERENCE))
                            ledger.finishWork(tracked,true)
                        else ledger.retireUnconfirmedWork(tracked)
                    }
                }
            }
        } catch (t: Throwable) {
            published.complete(false)
            ticket.retire(preferenceStamp)
            if (tracked != null) ledger.retireUnconfirmedWork(tracked)
            ledger.markUntrackedSafety()
            throw t
        }
        try {
            // Process-owned scope must not depend on an Activity. Any
            // canceled/failed admission conservatively holds import/read
            // authority even if no physical commit occurred.
            if (!job.isActive) {
                published.complete(false)
                return job
            }
            publish()
            published.complete(true)
            return job
        } catch (t: Throwable) {
            published.complete(false)
            throw t
        }
    }

    /** Failed actual startup observation never licenses import idle. */
    internal fun startupObservationUnconfirmed() { ledger.markUntrackedSafety() }

    fun launchStartup(scope: CoroutineScope, body: suspend () -> Unit): Job {
        val ordinary = ledger.beginOrdinary(Work.STARTUP)
        val ticket = ordinary ?: ledger.beginSafety()
        return launch(scope,ticket,ticket?.kind ?: Work.SAFETY,{},body)
    }

    private fun launch(scope: CoroutineScope, ticket: WorkTicket?, kind: Work,
                       done: () -> Unit, body: suspend () -> Unit): Job {
        val entered = AtomicBoolean()
        val returned = AtomicBoolean()
        return try {
            scope.launch {
                entered.set(true)
                try {
                    body()
                    returned.set(true)
                } finally {
                    done() // revoke writer authority before completion callbacks
                }
            }.also { job ->
                job.invokeOnCompletion {
                    done()
                    if (ticket != null) {
                        // A canceled-before-start job has no effects. A
                        // returned uncertain operation retires accounting
                        // into sticky HOLD, never asserting physical drain.
                        val known = !entered.get() ||
                            (returned.get() && ledger.workStillOwned(ticket,kind))
                        if (known) ledger.finishWork(ticket,true)
                        else ledger.retireUnconfirmedWork(ticket)
                    }
                }
            }
        } catch (t: Throwable) {
            // Launch registration itself is uncertain; no writer capability
            // survives even if the coroutine was already queued.
            done()
            if (ticket != null) ledger.retireUnconfirmedWork(ticket)
            throw t
        }
    }

    fun requireCookWriter(ticket: WriterTicket) {
        check(ticket.belongsTo(writerStamp) &&
            (ticket.tracked == null || ledger.workStillOwned(ticket.tracked,Work.COOK_OR_RECIPE)))
    }

    fun writerUnconfirmed(ticket: WriterTicket) {
        if (!ticket.belongsTo(writerStamp)) return
        ticket.retire(writerStamp)
        ticket.tracked?.let { ledger.finishWork(it,false) }
        ledger.markUntrackedSafety()
    }

    /** Optional alarm preview cannot begin while update admission is held. */
    internal fun preview(body:()->Unit) {
        val ticket=when(val admission=ledger.admitOptionalPreview()) {
            is RuntimeOrdinary.Tracked->admission.ticket
            RuntimeOrdinary.Untracked->null
            RuntimeOrdinary.ImportBusy->return
        }
        var returned=false
        try{body();returned=true}
        finally {
            if(ticket!=null) {
                if(returned)ledger.finishWork(ticket,true) else ledger.retireUnconfirmedWork(ticket)
            }
        }
    }

    /** Real safety action always runs, even if no accounting slot remains. */
    fun <T> safety(body: () -> T): T {
        val ticket = ledger.beginSafety()
        var returned = false
        try {
            return body().also { returned = true }
        } finally {
            if (ticket != null) {
                if (returned) ledger.finishWork(ticket,true)
                else ledger.retireUnconfirmedWork(ticket)
            }
        }
    }

    class Request internal constructor(val nonce: String, internal val ticket: ServiceTicket)
    private val pending = LinkedHashMap<String,Request>()
    private val serviceTickets = LinkedHashSet<ServiceTicket>()

    data class Accounting(val ledger: BackupProcessFence.Accounting, val pending: Int, val serviceTokens: Int)
    @Synchronized internal fun accounting() = Accounting(ledger.accounting(),pending.size,serviceTickets.size)

    /** Before handing request to Android. Null means run safety untracked. */
    @Synchronized fun prepareService(kind: Service): Request? {
        val ticket = ledger.beginServiceRequest(kind) ?: return null
        var prepared: Request? = null
        try {
            val nonce = UUID.randomUUID().toString()
            check(!pending.containsKey(nonce))
            val r = Request(nonce,ticket)
            prepared = r
            pending[nonce] = r
            serviceTickets.add(ticket)
            return r
        } catch (t: Throwable) {
            prepared?.let { if (pending[it.nonce] === it) pending.remove(it.nonce) }
            ledger.serviceRequestFailed(ticket,true) // no OS request yet
            serviceTickets.remove(ticket)
            ledger.markUntrackedSafety()
            if (t !is Exception || t is java.util.concurrent.CancellationException) throw t
            return null // ordinary accounting failure cannot suppress safety dispatch
        }
    }

    @Synchronized fun requestFailed(request: Request?, definitelyNotEnqueued: Boolean) {
        if (request == null || pending[request.nonce] !== request) return
        pending.remove(request.nonce)
        if (ledger.serviceRequestFailed(request.ticket,definitelyNotEnqueued))
            serviceTickets.remove(request.ticket)
        // Unknown enqueue retains ticket; a later callback gets its own
        // unknown token. Never clear the unresolved request by guess.
    }

    /** Preserve the original dispatch error unless a stronger terminal accounting failure occurs. */
    fun rethrowServiceFailure(request: Request?, definitelyNotEnqueued: Boolean, original: Throwable): Nothing {
        val failure = runCatching { requestFailed(request,definitelyNotEnqueued) }.exceptionOrNull()
        fun rank(t:Throwable) = when {
            t !is Exception -> 3
            t is java.util.concurrent.CancellationException -> 2
            else -> 1
        }
        throw if (failure != null && rank(failure) > rank(original)) failure else original
    }

    @Synchronized private fun instanceStart(kind: Service, nonce: String?): ServiceTicket? {
        val request = nonce?.let { pending[it] }
        if (request != null && request.ticket.kind == kind) {
            pending.remove(request.nonce)
            // A late callback after stop still belongs to this exact token;
            // it remains stopping/unknown until real instance drain.
            ledger.serviceStarted(request.ticket)
            return request.ticket
        }
        return ledger.unexpectedService(kind)?.also { serviceTickets.add(it) }
    }

    @Synchronized fun stopRequested(kind: Service) {
        for (ticket in serviceTickets) if (ticket.kind == kind) ledger.serviceStopRequested(ticket)
    }

    @Synchronized private fun instanceDrain(ticket: ServiceTicket, known: Boolean) {
        if (ledger.serviceDrained(ticket,known)) serviceTickets.remove(ticket)
    }

    class WorkerToken internal constructor()

    /** Each actual Android Service object owns independent lifecycle tickets. */
    fun serviceInstance(kind: Service) = Instance(kind)

    inner class Instance internal constructor(private val kind: Service) {
        private val tickets = LinkedHashSet<ServiceTicket>()
        private var created = false
        private var ended = false
        private var worker: WorkerToken? = null
        private var workerEnded = false
        private var resourcesKnown = true
        private var reported = false

        /** Actual onCreate can arrive before any identifiable start callback. */
        @Synchronized fun created() {
            if (created) {
                resourcesKnown = false
                ledger.markUntrackedSafety()
                return
            }
            created = true
            started(null) // unknown instance lifecycle is held until exact physical drain
        }

        @Synchronized fun started(nonce: String?) {
            // Invalidate even if new safety observation overflows accounting.
            val afterWorker = ended || workerEnded
            if (afterWorker) resourcesKnown = false
            val ticket = instanceStart(kind,nonce) ?: return
            tickets.add(ticket)
            // Single worker generation per service object. A new Android
            // start after completion cannot inherit its old drain receipt.
            if (afterWorker) instanceDrain(ticket,false)
        }

        /** Native setup can partly succeed before throwing; no later clean callback clears this. */
        @Synchronized fun markResourcesUnconfirmed() {
            resourcesKnown = false
            // A late observation after positive terminal accounting cannot
            // resurrect retired tokens; permanently deny import/read authority.
            ledger.markUntrackedSafety()
        }

        @Synchronized fun stopRequested() {
            for (ticket in tickets) ledger.serviceStopRequested(ticket)
        }

        /**
         * Exactly one worker/lifetime token per instance. A synchronous
         * service also claims one lifetime token before its real work.
         * Another worker may still run ordinary safety, but never inherits
         * positive drain for this instance.
         */
        @Synchronized fun workerStarted(): WorkerToken? {
            if (worker != null || ended) {
                resourcesKnown = false
                ledger.markUntrackedSafety()
                return null
            }
            return WorkerToken().also { worker = it }
        }

        @Synchronized fun workerCompleted(token: WorkerToken, known: Boolean): Boolean {
            if (worker !== token || workerEnded) return false
            workerEnded = true
            resourcesKnown = resourcesKnown && known
            reportIfDrained()
            return true
        }

        @Synchronized fun destroyed(resourcesDrained: Boolean) {
            ended = true
            resourcesKnown = resourcesKnown && resourcesDrained
            reportIfDrained()
        }

        private fun reportIfDrained() {
            if (!ended || !workerEnded || reported) return
            reported = true
            for (ticket in tickets) instanceDrain(ticket,resourcesKnown)
        }
    }

    companion object {
        // Private process mapping; old/sticky/null callbacks are unknown.
        const val EXTRA_REQUEST_NONCE = "cn.levanll.stoveside.backup.REQUEST_NONCE"
    }
}
