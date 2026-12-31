package cn.levanll.stoveside.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.Build
import android.os.Process
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Bounded reduced observations only, no callback/drain/launch authority.
 * Actual registry supplies exactly parsed current capability observations. */
internal class OriginalInstallCallbackObservations {
    private var pending:OriginalInstallCallbackParser.PendingRequest?=null
    private var terminal:OriginalInstallCallbackParser.Terminal?=null
    private var conflict=false
    private fun same(a:OriginalInstallCallbackParser.PendingRequest,b:OriginalInstallCallbackParser.PendingRequest)=
        a.action==b.action&&a.recipientPackage==b.recipientPackage&&a.sessionId==b.sessionId
    fun poison() { conflict=true;pending=null;terminal=null }
    fun observe(value:OriginalInstallCallbackParser.Observation) {
        if(conflict)return
        when(value) {
            is OriginalInstallCallbackParser.Observation.Pending -> {
                if(terminal!=null)return
                val old=pending
                if(old==null)pending=value.request else if(!same(old,value.request))poison()
            }
            is OriginalInstallCallbackParser.Observation.Finished -> {
                val old=terminal
                if(old==null)terminal=value.status else if(old!=value.status)poison()
                pending=null
            }
        }
    }
    fun pending():OriginalInstallCallbackParser.PendingRequest?=if(conflict||terminal!=null)null else pending
    fun terminal():OriginalInstallCallbackParser.Terminal?=if(conflict)null else terminal
    fun conflicted():Boolean=conflict
    enum class State { Empty, Pending, Terminal, Poisoned }
    fun state():State=when { conflict->State.Poisoned;terminal!=null->State.Terminal;pending!=null->State.Pending;else->State.Empty }
}

/** Pure terminal status gate only; exact actual Registration/Worker/ticket/
 * marker/PI authority is independent and still mandatory. */
internal object OriginalTerminalRecoveryPolicy {
    fun permits(result:OriginalInstallCallbackParser.Terminal?,completion:OriginalUpdateProcessSession.Completion?,
        request:OriginalPackageSessionStage.CommitResult?,conflict:Boolean):Boolean =
        !conflict&&result!=null&&result!=OriginalInstallCallbackParser.Terminal.Success&&
            completion==OriginalUpdateProcessSession.Completion.Completed&&
            request==OriginalPackageSessionStage.CommitResult.RequestReturned
}

/**
 * Inactive exact process callback lifecycle. Actual durable status admission,
 * same Worker and genuine independent Main drain required. No manifest
 * registration, Activity launch, permission/request/terminal cleanup or UI caller.
 * A terminal callback is an observation only, not installed-success.
 */
internal class OriginalInstallCallbackRegistry(
    private val process:OriginalUpdateProcessSession,
    private val requireMain:()->Unit,
) {
    private val current=AtomicReference<Registration?>(null)

    /** Opaque Main observation-change signal only, no status/Intent/authority. */
    internal class Signal internal constructor()

    /** Exact privately retained terminal admission, not a callback copy. */
    internal class TerminalAdmission internal constructor(
        internal val registration:Registration,
        internal val actor:AndroidOriginalPreparedUpdate,
        internal val result:OriginalInstallCallbackParser.Terminal,
    )

    internal class Registration internal constructor(
        private val registry:OriginalInstallCallbackRegistry,
        internal val admission:AndroidOriginalInstallFenceStore.StatusAdmission,
    ) {
        internal val worker get()=admission.worker
        internal val address get()=admission.address
        private val retired=AtomicBoolean(false)
        private val issueAttempted=AtomicBoolean(false)
        private enum class Acquisition { NotStarted, Lookup, Absent, Create, Retained, NoAcquisition }
        private val acquisition=AtomicReference(Acquisition.NotStarted)
        private val pendingCapability=AtomicReference<PendingIntent?>(null)
        private val unusedCancellationAttempted=AtomicBoolean(false)
        private val unusedCancellationVerified=AtomicBoolean(false)
        private val unusedCancellationConsumed=AtomicBoolean(false)
        private val unusedReleased=AtomicBoolean(false)
        private val requestResult=AtomicReference<OriginalPackageSessionStage.CommitResult?>(null)
        private val terminalActor=AtomicReference<AndroidOriginalPreparedUpdate?>(null)
        private val terminalAdmission=AtomicReference<TerminalAdmission?>(null)
        private val terminalWorker=AtomicReference<OriginalUpdateProcessSession.Worker?>(null)
        private val terminalValid=AtomicBoolean(false)
        private val terminalPiSettled=AtomicBoolean(false)
        private val terminalCancelAttempted=AtomicBoolean(false)
        private val terminalDropped=AtomicBoolean(false)

        // Main-only reduced state. Never keep an Intent, status text or component
        // obtained from a callback. The current private address is held above.
        private val observations=OriginalInstallCallbackObservations()
        private var drained:OriginalUpdateProcessSession.Completion?=null
        private var offered=false
        private var offer:PendingOffer?=null
        private val _signal=MutableStateFlow(Signal())
        internal val signal:StateFlow<Signal> = _signal.asStateFlow()
        private fun changed(){_signal.value=Signal()}

        private fun current()=registry.current.get()===this
        internal fun claimIssue(actual:OriginalUpdateProcessSession.Worker):Boolean {
            if(worker!==actual||!current()||retired.get()||!issueAttempted.compareAndSet(false,true))return false
            if(current()&&!retired.get())return true
            // Sole claim lost to exact Main retirement before it could enter
            // status risk/lookup/create. No native effect can follow false.
            if(acquisition.get()==Acquisition.NotStarted&&pendingCapability.get()==null&&
                !actual.hasCommitReservation()&&!registry.process.isStatusCapabilityHeld())unusedReleased.set(true)
            return false
        }
        internal fun hasStatusRisk(actual:OriginalUpdateProcessSession.Worker):Boolean =
            worker===actual&&current()&&registry.process.isStatusCapabilityHeld()
        internal fun issueClaimedBy(actual:OriginalUpdateProcessSession.Worker):Boolean =
            worker===actual&&current()&&!retired.get()&&issueAttempted.get()&&!unusedReleased.get()
        internal fun beginLookup(actual:OriginalUpdateProcessSession.Worker):Boolean =
            issueClaimedBy(actual)&&acquisition.compareAndSet(Acquisition.NotStarted,Acquisition.Lookup)
        internal fun confirmLookupAbsent(actual:OriginalUpdateProcessSession.Worker):Boolean =
            worker===actual&&current()&&acquisition.compareAndSet(Acquisition.Lookup,Acquisition.Absent)
        internal fun beginCreate(actual:OriginalUpdateProcessSession.Worker):Boolean =
            issueClaimedBy(actual)&&acquisition.compareAndSet(Acquisition.Absent,Acquisition.Create)
        internal fun retainCapability(actual:OriginalUpdateProcessSession.Worker,value:PendingIntent):Boolean =
            worker===actual&&current()&&acquisition.get()==Acquisition.Create&&
                pendingCapability.compareAndSet(null,value)&&acquisition.compareAndSet(Acquisition.Create,Acquisition.Retained)
        internal fun capabilityForTake(actual:OriginalUpdateProcessSession.Worker,value:PendingIntent):Boolean =
            issueClaimedBy(actual)&&acquisition.get()==Acquisition.Retained&&pendingCapability.get()===value
        internal fun recordRequestResult(actual:OriginalUpdateProcessSession.Worker,value:PendingIntent,
            result:OriginalPackageSessionStage.CommitResult):Boolean =
            worker===actual&&current()&&actual.hasCommitReservation()&&pendingCapability.get()===value&&
                requestResult.compareAndSet(null,result)

        /** No OS effect or status risk was entered. Never reopen this issue. */
        internal fun refuseBeforeRisk(actual:OriginalUpdateProcessSession.Worker) {
            if(worker===actual&&current()&&issueAttempted.get()&&acquisition.get()==Acquisition.NotStarted&&pendingCapability.get()==null&&
                !actual.hasCommitReservation()&&!registry.process.isStatusCapabilityHeld())unusedReleased.set(true)
        }

        /** Exact known no-create path only: no lookup started, or actual
         * NO_CREATE returned absent, and no creation was attempted. No OS cancel. */
        internal suspend fun verifyNoAcquisition(actual:OriginalUpdateProcessSession.Worker):Boolean {
            if(worker!==actual||!actual.exactActualJob()||!current()||actual.hasCommitReservation()||pendingCapability.get()!=null)
                return false
            val old=acquisition.get()
            if(old!=Acquisition.NotStarted&&old!=Acquisition.Absent)return false
            if(!acquisition.compareAndSet(old,Acquisition.NoAcquisition))return false
            retired.set(true)
            actual.invalidate()
            return unusedCancellationAttempted.compareAndSet(false,true)&&
                unusedCancellationVerified.compareAndSet(false,true)
        }
        internal fun hasUnusedCapability(actual:OriginalUpdateProcessSession.Worker):Boolean =
            worker===actual&&current()&&!actual.hasCommitReservation()&&pendingCapability.get()!=null

        /** Concrete actual exact unused cancellation; verified flag is private
         * and can only be established after these actual OS checks. */
        internal suspend fun cancelUnused(context:Context,actual:OriginalUpdateProcessSession.Worker):Boolean {
            val app=context.applicationContext
            if(Build.VERSION.SDK_INT!=34||app.packageName!="cn.levanll.stoveside"||
                app.packageName!=address.ownPackage||!AndroidOriginalArchiveInspector.knownOwnPackage(app)||
                app.applicationInfo.uid!=Process.myUid()||worker!==actual||!actual.exactActualJob()||
                !current()||actual.hasCommitReservation()||acquisition.get()!=Acquisition.Retained)return false
            val value=pendingCapability.get()?:return false
            retired.set(true)
            actual.invalidate()
            if(!unusedCancellationAttempted.compareAndSet(false,true))return false
            fun own()=value.creatorPackage==app.packageName&&value.creatorUid==Process.myUid()&&
                value.creatorUserHandle==Process.myUserHandle()&&!value.isImmutable&&value.isBroadcast
            fun existing()=PendingIntent.getBroadcast(app,0,address.baseIntent(),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE)
            try {
                if(!own()||existing()!=value) {actual.unconfirmed();return false}
                value.cancel() // exact actual unused capability, once
                if(existing()!=null||!pendingCapability.compareAndSet(value,null)||
                    !unusedCancellationVerified.compareAndSet(false,true)||
                    !actual.confirmUnusedStatusCancellation(this)) {
                    actual.unconfirmed();return false
                }
                markUnusedReleased(actual)
                return true
            } catch(t:Throwable) {
                actual.unconfirmed()
                if(t is CancellationException||t !is Exception)throw t
                return false
            }
        }
        internal fun consumeUnusedCancellation(actual:OriginalUpdateProcessSession.Worker):Boolean =
            worker===actual&&current()&&!actual.hasCommitReservation()&&pendingCapability.get()==null&&
                unusedCancellationVerified.get()&&unusedCancellationConsumed.compareAndSet(false,true)
        internal fun markUnusedReleased(actual:OriginalUpdateProcessSession.Worker) {
            if(worker===actual&&current()&&unusedCancellationConsumed.get()&&
                !registry.process.isStatusCapabilityHeld()&&!actual.hasCommitReservation())unusedReleased.set(true)
        }

        /** Bind exact concrete actor on Main before any actual status issue.
         * Holds no Activity/UI and survives root disposal while reserved. */
        internal fun bindTerminalActor(value:AndroidOriginalPreparedUpdate,
            expected:AndroidOriginalInstallFenceStore.StatusAdmission):Boolean {
            registry.requireMain()
            return current()&&admission===expected&&!issueAttempted.get()&&terminalActor.compareAndSet(null,value)
        }

        /** Actual typed non-success only after exact genuine reserved drain
         * and actual returned request. A copied terminal report is no permit.
         * Same-process Success waits for positive installed-target restart. */
        internal fun admitTerminal(actor:AndroidOriginalPreparedUpdate):TerminalAdmission? {
            registry.requireMain()
            if(!current()||terminalActor.get()!==actor||
                !OriginalTerminalRecoveryPolicy.permits(observations.terminal(),drained,requestResult.get(),observations.conflicted())||
                !registry.process.isTerminalReservedCurrent(worker,this))return null
            val result=observations.terminal()?:return null
            if(result==OriginalInstallCallbackParser.Terminal.Success)return null
            val permit=TerminalAdmission(this,actor,result)
            if(!terminalAdmission.compareAndSet(null,permit))return null
            terminalValid.set(true)
            return permit
        }

        internal fun claimTerminalWorker(admission:TerminalAdmission,actual:OriginalUpdateProcessSession.Worker):Boolean {
            registry.requireMain()
            return terminalAdmission.get()===admission&&terminalValid.get()&&current()&&
                registry.process.isTerminalReservedCurrent(worker,this)&&actual.ticket===worker.ticket&&
                actual.kind==OriginalUpdateProcessSession.Kind.TerminalCleanup&&terminalWorker.compareAndSet(null,actual)
        }

        /** Thread-safe exact terminal permit; raw Main conflict poisons before
         * later normal effects. Retired UI is not a cleanup revocation. */
        internal fun terminalCurrent(admission:TerminalAdmission,actual:OriginalUpdateProcessSession.Worker):Boolean =
            terminalAdmission.get()===admission&&terminalValid.get()&&terminalWorker.get()===actual&&
                current()&&worker.hasCommitReservation()&&!worker.isPhysicallyAttached()

        private fun <T> terminalEffect(admission:TerminalAdmission,actual:OriginalUpdateProcessSession.Worker,
            effect:()->T):T {
            actual.terminalSynchronousCheckpoint(admission)
            val result=try{effect()}catch(t:Throwable){
                try{actual.terminalSynchronousCheckpoint(admission)}catch(late:Throwable){
                    if(t===late)throw t
                    fun priority(x:Throwable)=when{x !is Exception->3;x is CancellationException->2;else->1}
                    if(priority(late)>priority(t)){late.addSuppressed(t);throw late}
                    t.addSuppressed(late)
                }
                throw t
            }
            actual.terminalSynchronousCheckpoint(admission)
            return result
        }

        private fun terminalExisting(context:Context,admission:TerminalAdmission,
            actual:OriginalUpdateProcessSession.Worker):PendingIntent? = terminalEffect(admission,actual) {
            PendingIntent.getBroadcast(context.applicationContext,0,address.baseIntent(),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE)
        }

        private fun terminalOwn(value:PendingIntent,app:Context,admission:TerminalAdmission,
            actual:OriginalUpdateProcessSession.Worker):Boolean = terminalEffect(admission,actual) {
            value.creatorPackage==app.packageName&&value.creatorUid==Process.myUid()&&
                value.creatorUserHandle==Process.myUserHandle()&&!value.isImmutable&&value.isBroadcast
        }

        /** Actual terminal (not unused) exact returned capability. Preserve
         * status risk until genuine dedicated terminal cleanup drain. */
        internal fun settleTerminalStatus(context:Context,admission:TerminalAdmission,
            actual:OriginalUpdateProcessSession.Worker,markerWitness:()->Unit):Boolean {
            val app=context.applicationContext
            if(Build.VERSION.SDK_INT!=34||app.packageName!="cn.levanll.stoveside"||
                app.packageName!=address.ownPackage||!AndroidOriginalArchiveInspector.knownOwnPackage(app)||
                app.applicationInfo.uid!=Process.myUid()||
                !terminalCurrent(admission,actual))return false
            try {
                actual.terminalSynchronousCheckpoint(admission)
                if(!terminalCancelAttempted.compareAndSet(false,true))return false
                val exact=pendingCapability.get()?:return false
                markerWitness()
                val first=OriginalTerminalAnchorBoundary.effect(markerWitness){terminalExisting(app,admission,actual)}
                if(first!=null) {
                    if(first!=exact||!terminalOwn(exact,app,admission,actual)||
                        terminalExisting(app,admission,actual)!=exact)return false
                    terminalEffect(admission,actual){
                        OriginalTerminalAnchorBoundary.effect(markerWitness){exact.cancel()} // exact capability, once
                    }
                }
                if(OriginalTerminalAnchorBoundary.effect(markerWitness){terminalExisting(app,admission,actual)}!=null||
                    OriginalTerminalAnchorBoundary.effect(markerWitness){terminalExisting(app,admission,actual)}!=null)return false
                markerWitness()
                if(!pendingCapability.compareAndSet(exact,null)||!terminalPiSettled.compareAndSet(false,true))return false
                markerWitness()
                return true
            } catch(t:Throwable){actual.unconfirmed();if(t is CancellationException||t !is Exception)throw t;return false}
        }

        internal fun terminalStatusAbsent(context:Context,admission:TerminalAdmission,
            actual:OriginalUpdateProcessSession.Worker):Boolean =
            terminalCurrent(admission,actual)&&terminalPiSettled.get()&&pendingCapability.get()==null&&
                terminalExisting(context,admission,actual)==null&&terminalExisting(context,admission,actual)==null

        internal fun terminalPhysicalProof(admission:TerminalAdmission,actual:OriginalUpdateProcessSession.Worker):Boolean =
            terminalCurrent(admission,actual)&&terminalPiSettled.get()&&pendingCapability.get()==null

        /** Only genuine dedicated Main release sequence may drop exact
         * post-reserve registration. Generic mayDrop remains unchanged. */
        internal fun dropAfterTerminalDrain(proof:AndroidOriginalInstallFenceStore.TerminalRelease):Boolean {
            registry.requireMain()
            if(proof.admission.registration!==this||!registry.process.terminalReleaseInFlight(proof)||
                proof.worker.isPhysicallyAttached()||!terminalPhysicalProof(proof.admission,proof.worker)||
                !registry.current.compareAndSet(this,null))return false
            return terminalDropped.compareAndSet(false,true)
        }

        internal fun isExactTerminalDropped(proof:AndroidOriginalInstallFenceStore.TerminalRelease):Boolean =
            proof.admission.registration===this&&terminalAdmission.get()===proof.admission&&
                terminalWorker.get()===proof.worker&&terminalValid.get()&&terminalPiSettled.get()&&
                pendingCapability.get()==null&&terminalDropped.get()&&!current()

        internal fun retireUi(publish:Boolean=true) {
            registry.requireMain()
            retired.set(true);offer=null
            if(publish)changed()
        }

        internal fun publishRetired() {
            registry.requireMain()
            check(retired.get())
            changed()
        }
        internal fun precommitDropped():Boolean=retired.get()&&!current()&&mayDrop()

        internal fun mayDrop():Boolean =
            !worker.hasCommitReservation()&&pendingCapability.get()==null&&
                (!issueAttempted.get()||unusedReleased.get())&&!registry.process.isStatusCapabilityHeld()

        /** Closed raw parser ingress only. No actual Registration method
         * accepts a constructible typed callback. Foreign nonce ignored;
         * exact private nonce with any malformed envelope is sticky held. */
        internal fun receiveExact(intent:Intent) {
            registry.requireMain()
            if(!current()||!worker.hasCommitReservation()||observations.conflicted())return
            val exactNonce=try { intent.data==address.data }
                catch(e:CancellationException){throw e}
                catch(_:Exception){return}
            if(!exactNonce)return
            try {
                val value=OriginalInstallCallbackParser.decode(address,intent)
                val permit=terminalAdmission.get()
                // Invalidate terminal authority BEFORE publishing the exact
                // malformed/conflicting decoded observation to Main state.
                if(permit!=null&&(value==null||
                    value is OriginalInstallCallbackParser.Observation.Finished&&value.status!=permit.result))
                    terminalValid.set(false)
                if(value==null)observations.poison() else observations.observe(value)
            } catch(t:Throwable) {
                if(terminalAdmission.get()!=null)terminalValid.set(false)
                observations.poison();offer=null
                if(t is CancellationException||t !is Exception)throw t
            } finally {
                if(observations.pending()==null)offer=null
                val permit=terminalAdmission.get()
                if(permit!=null&&(observations.conflicted()||observations.terminal()!=permit.result))
                    terminalValid.set(false)
                changed()
            }
        }

        internal fun actualDrain(report:OriginalUpdateProcessSession.Drained):Boolean {
            registry.requireMain()
            if(!current()||drained!=null||!registry.process.consumeReservedDrain(report,worker))return false
            drained=report.completion
            if(report.retired)retireUi() else changed()
            return true
        }

        private fun pendingEligible():Boolean=current()&&!retired.get()&&!observations.conflicted()&&observations.terminal()==null&&
            drained==OriginalUpdateProcessSession.Completion.Completed&&
            requestResult.get()==OriginalPackageSessionStage.CommitResult.RequestReturned&&
            registry.process.isReservedUiCurrent(worker)

        internal fun pendingOffer():PendingOffer? {
            registry.requireMain()
            if(!pendingEligible())return null
            val value=observations.pending()?:return null
            offer?.let { return it }
            if(offered)return null
            offered=true
            return PendingOffer(this,value).also { offer=it }
        }

        /** Future exact resumed owner must call only on a fresh explicit user
         * action against the referential displayed offer. No launch here. */
        internal fun consumeOffer(expected:PendingOffer):OriginalInstallCallbackParser.PendingRequest? {
            registry.requireMain()
            if(!pendingEligible()||offer!==expected||expected.registration!==this)return null
            offer=null
            return expected.request
        }

        internal fun terminalActorIfObserved():AndroidOriginalPreparedUpdate? {
            registry.requireMain()
            val result=observations.terminal()?:return null
            return terminalActor.get()?.takeIf{current()&&
                OriginalTerminalRecoveryPolicy.permits(result,drained,requestResult.get(),observations.conflicted())}
        }

        /** Bounded read-only diagnostic state, not a pending/terminal authority. */
        internal fun observationState():OriginalInstallCallbackObservations.State? {
            registry.requireMain()
            return if(current())observations.state() else null
        }

        internal fun terminalObservation():TerminalObservation? {
            registry.requireMain()
            if(!current()||drained==null||observations.conflicted())return null
            return observations.terminal()?.let { TerminalObservation(it,checkNotNull(drained)) }
        }
    }

    /** Reports only; exact current stored reference and actual drain gate
     * protect against fabricated/copy/stale UI callbacks. */
    internal class PendingOffer internal constructor(
        internal val registration:Registration,internal val request:OriginalInstallCallbackParser.PendingRequest,
    )
    internal data class TerminalObservation(val status:OriginalInstallCallbackParser.Terminal,
        val drain:OriginalUpdateProcessSession.Completion)

    internal fun heldTerminalActor():AndroidOriginalPreparedUpdate? {
        requireMain()
        val reg=current.get()?:return null
        return reg.terminalActorIfObserved()
    }

    /** Main-only actual durable Ready handoff. No OS capability acquired. */
    internal fun register(admission:AndroidOriginalInstallFenceStore.StatusAdmission):Registration? {
        requireMain()
        val worker=admission.worker
        if(current.get()!=null||!worker.belongsTo(process)||!process.isLive(worker.ticket)||
            !admission.claimRegistration())return null
        if(!process.isLive(worker.ticket))return null
        val registration=Registration(this,admission)
        return registration.takeIf { current.compareAndSet(null,it) }
    }

    /** Exact nonexported receiver body forwards only to the current private
     * registration. Process death or unrelated callback has no authority. */
    internal fun receive(intent:Intent) {
        requireMain()
        val registration=current.get()?:return
        if(current.get()===registration)registration.receiveExact(intent)
    }

    internal fun retire(registration:Registration) {
        requireMain()
        if(current.get()!==registration)return
        process.retire(registration.worker.ticket) // exact Worker invalidate vs final reserve CAS
        // Signal only after exact Main retirement and possible old current
        // drop. A synchronous observer cannot start cleanup in the gap.
        registration.retireUi(publish=false)
        if(registration.mayDrop())current.compareAndSet(registration,null)
        registration.publishRetired()
    }
}

/** Process object only. No manifest registration in this tranche. */
internal object AndroidOriginalInstallCallbacks {
    val registry:OriginalInstallCallbackRegistry by lazy {
        check(Looper.myLooper()===Looper.getMainLooper())
        OriginalInstallCallbackRegistry(AndroidOriginalUpdateProcess.session) {
            check(Looper.myLooper()===Looper.getMainLooper())
        }
    }
}

/** Dormant receiver class, deliberately not declared in the manifest. */
internal class OriginalInstallStatusReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        if(context.packageName!="cn.levanll.stoveside"||Looper.myLooper()!==Looper.getMainLooper())return
        AndroidOriginalInstallCallbacks.registry.receive(intent)
    }
}
