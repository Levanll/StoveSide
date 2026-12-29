package cn.levanll.stoveside.update

import android.content.Context
import android.os.Build
import android.os.Looper
import androidx.lifecycle.Lifecycle
import cn.levanll.stoveside.MainActivity
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Inactive concrete original updater pre-reservation actor. One retained C2
 * resource, one actual operation Worker, one independent pre-reserve Cleanup.
 * Concrete private status/commit and explicit Continue methods remain dormant:
 * no manifest receiver declaration, Settings/AppRoot caller or startup recovery.
 */
internal class AndroidOriginalPreparedUpdate internal constructor(
    context:Context,
    private val process:OriginalUpdateProcessSession,
    private val ticket:OriginalUpdateProcessSession.Ticket,
    private val accepted:OriginalArchiveEligibilityOwner.Accepted,
    private val expected:AndroidOriginalArchiveInspector.VerifiedInputs,
    private val binding:OriginalUpdateWorkerBinding,
    private val inspector:AndroidOriginalArchiveInspector,
    private val source:OriginalPrivateApkStage.Receipt,
) {
    private val app=context.applicationContext
    private val gate=AtomicBoolean(false)
    private var origin:OriginalUpdateProcessSession.Worker?=null
    private var fresh:AndroidOriginalArchiveInspector.VerifiedInputs?=null
    private var attempt:AndroidOriginalArchiveInspector.PreparationAttempt?=null
    private var prepared:AndroidOriginalArchiveInspector.PreparedInstallSession?=null
    private var latest:AndroidOriginalInstallFenceStore.Receipt?=null
    private var known:AndroidOriginalInstallFenceStore.Receipt?=null
    private var lease:AndroidOriginalInstallFenceStore.Lease?=null
    private var ownClaim:OriginalInstallFenceWire.Claim?=null
    private var prepareAttempted=false
    private var cleanupAttempted=false
    private var cleanupComplete=false
    private var cleanupWorker:OriginalUpdateProcessSession.Worker?=null
    private var grantExpected:AndroidOriginalInstallFenceStore.Receipt?=null
    private var grantThread:Thread?=null
    private var grantIssued=false
    private var ownerReady:Ready?=null
    private var registrationAttempted=false
    @Volatile private var registration:OriginalInstallCallbackRegistry.Registration?=null
    private var requestAttempted=false
    private var issuedSender:AndroidOriginalCommitStatusSender?=null
    private var commitMarker:AndroidOriginalInstallFenceStore.Receipt?=null
    private var statusSettled=false
    private var terminalCleanupWorker:OriginalUpdateProcessSession.Worker?=null
    private var terminalGrantAdmission:OriginalInstallCallbackRegistry.TerminalAdmission?=null
    private var terminalGrantThread:Thread?=null
    private var terminalGrantAttempted=false
    @Volatile private var terminalRelease:AndroidOriginalInstallFenceStore.TerminalRelease?=null
    private val fence=AndroidOriginalInstallFenceStore(app,process,
        AndroidOriginalInstallFenceStore.TerminalAuthority(::grant))

    /** Same-worker admitted preparation, not a commit/PI or installed receipt. */
    internal class Ready internal constructor(
        internal val retired:AndroidOriginalArchiveInspector.SourceRetirement,
        internal val lease:AndroidOriginalInstallFenceStore.Lease,
        internal val receipt:AndroidOriginalInstallFenceStore.Receipt,
        internal val status:AndroidOriginalInstallFenceStore.StatusAdmission,
        internal val consent:OriginalArchiveEligibilityOwner.CommitConsent,
    )
    internal sealed interface Result {
        class Prepared(val ready:Ready):Result
        data object Refused:Result
        data object NotAdmitted:Result
    }

    private fun own(worker:OriginalUpdateProcessSession.Worker,kind:OriginalUpdateProcessSession.Kind)=
        worker.ticket===ticket&&worker.belongsTo(process)&&worker.kind==kind&&worker.isPhysicallyAttached()

    /** Verify exact retained source again before Main may mint one explicit
     * current C1 consent. Never consume C1 or allocate anything during this call. */
    internal suspend fun fresh(worker:OriginalUpdateProcessSession.Worker):
        AndroidOriginalArchiveInspector.VerifiedInputs? {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Operation)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true))return null
        try {
            if(origin!=null||cleanupAttempted)return null
            origin=worker // before any effect or unsupported refusal
            if(Build.VERSION.SDK_INT!=34||
                accepted.download!==source.download||accepted.archive!=expected.archive||
                accepted.file!=expected.file||source.file!=expected.file)return null
            worker.checkpoint()
            val value=binding.normal(worker){inspector.verify(source)}?:return null
            worker.checkpoint()
            if(value!=expected)return null
            fresh=value
            return value
        } finally {gate.set(false)}
    }

    /** Only the exact originating still-live actual worker and explicit C1
     * consent may enter acquisition. Claim is durable before actual create.
     * This method does not acquire/issue a PendingIntent or request commit. */
    internal suspend fun prepare(worker:OriginalUpdateProcessSession.Worker,
        consent:OriginalArchiveEligibilityOwner.CommitConsent):Result {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Operation)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true))return Result.NotAdmitted
        var primary:Throwable?=null
        try {
            if(origin!==worker||fresh!=expected||prepareAttempted||cleanupAttempted||
                !consent.matchesLive(accepted))return Result.NotAdmitted
            prepareAttempted=true
            checkConsent(worker,consent)
            val permission=try {app.packageManager.canRequestPackageInstalls()}
            catch(t:Throwable){try{checkConsent(worker,consent)}catch(late:Throwable){throw merge(t,late)};throw t}
            checkConsent(worker,consent)
            if(!permission)return Result.Refused
            val token=binding.normal(worker,consent,accepted){inspector.beginPreparation(accepted,source,worker)}
                ?:return Result.Refused
            attempt=token // exact origin disposition retained before Claim
            checkConsent(worker,consent)
            val nonce=try{UUID.randomUUID().toString().replace("-","")}
            catch(t:Throwable){try{checkConsent(worker,consent)}catch(late:Throwable){throw merge(t,late)};throw t}
            checkConsent(worker,consent)
            val claim=OriginalInstallFenceWire.Claim(nonce,
                expected.installed.versionName?:return Result.Refused,expected.installed.versionCode?:return Result.Refused,
                expected.archive.versionName?:return Result.Refused,expected.archive.versionCode?:return Result.Refused,
                expected.file.length?:return Result.Refused,expected.file.sha256?:return Result.Refused)
            if(OriginalInstallFenceWire.encodeClaim(claim)==null)return Result.Refused
            ownClaim=claim
            worker.beforePossibleResource()
            checkConsent(worker,consent)
            val owner=fence.acquireForPreparation(worker,consent,accepted)?:run{worker.unconfirmed();return Result.Refused}
            lease=owner // retained before observe
            checkConsent(worker,consent)
            val empty=owner.observe(worker)
            latest=empty
            checkConsent(worker,consent)
            if(empty.observation!=OriginalInstallFenceWire.Observation.NoSlotsObserved) {
                // Preexisting/invalid marker never cleared or resumed in this actor.
                worker.unconfirmed()
                return Result.Refused
            }
            checkConsent(worker,consent)
            val claimed=owner.writeClaim(worker,empty,claim)
            latest=claimed // exact durable Claim before prepare can allocate
            checkConsent(worker,consent)
            val result=binding.normal(worker,consent,accepted){inspector.prepareInstallSession(token,worker,owner,claimed)}
            if(result !is AndroidOriginalArchiveInspector.PreparationResult.Ready)return Result.Refused
            prepared=result.prepared // exact acquired Session ownership before next effect
            known=result.known
            latest=result.known
            val held=result.known.observation as? OriginalInstallFenceWire.Observation.Held
                ?:run{worker.unconfirmed();return Result.Refused}
            val id=held.known?.sessionId?:run{worker.unconfirmed();return Result.Refused}
            if(result.known.owner!==owner||held.stage!=OriginalInstallFenceWire.Stage.Known||held.claim!=claim||id<=0) {
                worker.unconfirmed();return Result.Refused
            }
            checkConsent(worker,consent)
            val retired=binding.normal(worker,consent,accepted){inspector.retireSourceForPrepared(result.prepared,source)}
                ?:return Result.Refused
            checkConsent(worker,consent)
            val readyReceipt=owner.writeReady(worker,result.known,OriginalInstallFenceWire.Ready(
                claim.token,id,claim.size,claim.sha256))
            latest=readyReceipt
            checkConsent(worker,consent)
            val status=binding.normal(worker,consent,accepted){inspector.admitStatusForRetired(retired,worker,owner,readyReceipt)}
                ?:return Result.Refused
            checkConsent(worker,consent)
            val ready=Ready(retired,owner,readyReceipt,status,consent)
            ownerReady=ready
            return Result.Prepared(ready)
        } catch(e:CancellationException){primary=e;throw e}
        catch(_:Exception){return Result.Refused}
        catch(t:Throwable){primary=t;throw t}
        finally {
            // Known write/readback can precede a cancellation/failure return.
            // Capture actual historical reference before any later owner observes.
            try {
                if(origin===worker&&!captureKnown(worker)&&primary==null)
                    throw CancellationException("Original update preparation held")
            } catch(t:Throwable) {
                worker.unconfirmed()
                throw primary?.let{merge(it,t)}?:t
            } finally {gate.set(false)}
        }
    }

    private fun checkConsent(worker:OriginalUpdateProcessSession.Worker,consent:OriginalArchiveEligibilityOwner.CommitConsent) {
        worker.checkpoint()
        consent.requireLive(accepted)
    }

    private fun merge(first:Throwable,next:Throwable):Throwable {
        if(first===next)return first
        fun priority(t:Throwable)=when{t !is Exception->3;t is CancellationException->2;else->1}
        return if(priority(next)>priority(first)){next.addSuppressed(first);next}
            else {first.addSuppressed(next);first}
    }

    private fun captureKnown(worker:OriginalUpdateProcessSession.Worker):Boolean {
        val current=attempt?:return true
        val report=inspector.preparationDisposition(current)
        val observed=report.known
        if(report.session==OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed||
            report.session==OriginalPackageSessionStage.PhysicalDisposition.Unavailable||
            report.session==OriginalPackageSessionStage.PhysicalDisposition.Acquiring||
            report.session is OriginalPackageSessionStage.PhysicalDisposition.CommitRisk||
            (report.session is OriginalPackageSessionStage.PhysicalDisposition.Retained||
                report.session is OriginalPackageSessionStage.PhysicalDisposition.Cleared)&&observed==null||
            report.session is OriginalPackageSessionStage.PhysicalDisposition.Retained&&prepared==null||
            (report.session==OriginalPackageSessionStage.PhysicalDisposition.NoAttempt||
                report.session==OriginalPackageSessionStage.PhysicalDisposition.NoAllocation)&&(observed!=null||prepared!=null)) {
            worker.unconfirmed();return false
        }
        if(observed==null)return true
        val held=observed.observation as? OriginalInstallFenceWire.Observation.Held
        if(observed.owner!==lease||held==null||held.stage!=OriginalInstallFenceWire.Stage.Known||
            held.claim!=ownClaim||held.known==null||known?.let{it!==observed}==true) {
            worker.unconfirmed();return false
        }
        known=observed
        val last=latest
        val old=last?.observation as? OriginalInstallFenceWire.Observation.Held
        if(old?.stage==OriginalInstallFenceWire.Stage.ClaimOnly)latest=observed
        else if(old==null||old.claim!=ownClaim||old.known!=held.known){worker.unconfirmed();return false}
        return true
    }

    /** Main handoff while the exact originating operation is still attached.
     * Retain actual private registry before returning to the cancellable IO
     * worker. No PI, marker mutation or commit on Main. */
    internal fun registerStatus(current:Ready):Boolean {
        if(Looper.myLooper()!==Looper.getMainLooper()||!gate.compareAndSet(false,true))return false
        try {
            val worker=origin?:return false
            if(ownerReady!==current||registrationAttempted||cleanupAttempted||
                current.status.worker!==worker||!own(worker,OriginalUpdateProcessSession.Kind.Operation)||
                process!==AndroidOriginalUpdateProcess.session||!process.isLive(ticket))return false
            registrationAttempted=true
            checkConsent(worker,current.consent)
            val actual=AndroidOriginalInstallCallbacks.registry.register(current.status)?:return false
            registration=actual // retained before any later checkpoint/handoff
            if(!actual.bindTerminalActor(this,current.status)){worker.unconfirmed();return false}
            checkConsent(worker,current.consent)
            return true
        } finally {gate.set(false)}
    }

    /** Same exact originating Job, exact registered Ready and one actual PI.
     * Durable CommitAttempted precedes the existing irreversible reservation;
     * no UI launch or installed result from this call. */
    internal suspend fun issueAndRequest(worker:OriginalUpdateProcessSession.Worker,current:Ready):
        OriginalPackageSessionStage.CommitResult {
        val denied=OriginalPackageSessionStage.CommitResult.NotAdmitted
        if(!own(worker,OriginalUpdateProcessSession.Kind.Operation)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true))return denied
        try {
            val reg=registration?:return denied
            val claim=ownClaim?:return denied
            if(ownerReady!==current||origin!==worker||requestAttempted||cleanupAttempted||
                current.status!==reg.admission||reg.worker!==worker||
                current.lease!==lease||current.receipt!==latest||!current.consent.matchesLive(accepted))return denied
            requestAttempted=true
            checkConsent(worker,current.consent)
            val sender=binding.issueStatus(worker,current.consent,accepted,app,reg,inspector)?:return denied
            issuedSender=sender // actual registry retains PI even if handoff is later cancelled
            checkConsent(worker,current.consent)
            val held=current.receipt.observation as? OriginalInstallFenceWire.Observation.Held?:return denied
            val id=held.known?.sessionId?:return denied
            if(held.stage!=OriginalInstallFenceWire.Stage.ReadySourceCleared||held.claim!=claim||
                id!=reg.address.sessionId)return denied
            checkConsent(worker,current.consent)
            val receipt=current.lease.writeCommitAttempted(worker,current.receipt,
                OriginalInstallFenceWire.CommitAttempted(claim.token,id))
            commitMarker=receipt;latest=receipt // exact durable result BEFORE revoke check
            checkConsent(worker,current.consent)
            return binding.requestCommit(worker,current.consent,accepted,inspector,current.retired,
                current.lease,receipt,sender)
        } finally {gate.set(false)}
    }

    /** Caller invokes in the originating actual Job's structured finally,
     * even after cancellation. Exact unused capability is physically settled
     * on that same Job. A reserved result is always held, never generic cleanup. */
    internal suspend fun finishOperation(worker:OriginalUpdateProcessSession.Worker,primary:Throwable?=null) {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Operation)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true)){worker.unconfirmed();return}
        try {
            if(origin!==worker){worker.unconfirmed();return}
            val reg=registration
            if(worker.hasCommitReservation()) {
                if(reg==null||commitMarker==null||issuedSender==null||
                    !worker.hasStatusCapabilityRisk()||!process.isCommitRiskHeld())worker.unconfirmed()
                return // irreversible, no source/session/PI/marker cleanup
            }
            if(process.isCommitRiskHeld()){worker.unconfirmed();return}
            if(reg!=null) {
                if(worker.hasStatusCapabilityRisk()) {
                    val cleared=if(reg.hasUnusedCapability(worker))
                        AndroidOriginalCommitStatusSender.cancelUnused(app,reg,worker)
                    else if(reg.verifyNoAcquisition(worker)) {
                        val exact=worker.confirmUnusedStatusCancellation(reg)
                        if(exact)reg.markUnusedReleased(worker)
                        exact
                    } else false
                    if(!cleared){worker.unconfirmed();return}
                }
                // A claimIssue/retire interleaving before any risk was entered
                // must not invent a capability or reopen issuance.
                reg.refuseBeforeRisk(worker)
                if(!reg.mayDrop()){worker.unconfirmed();return}
                statusSettled=true
            } else if(worker.hasStatusCapabilityRisk()) {
                worker.unconfirmed();return
            }
            if(!captureKnown(worker))return
            worker.retained()
        } catch(t:Throwable) {
            worker.unconfirmed()
            throw primary?.let{merge(it,t)}?:t
        } finally {gate.set(false)}
    }

    /** Main exact registration revocation before actual Cleanup or root
     * disposal; safe precommit old registration can drop, reserved stays. */
    internal fun retireRegisteredUi() {
        check(Looper.myLooper()===Looper.getMainLooper())
        registration?.let{AndroidOriginalInstallCallbacks.registry.retire(it)}
    }

    /** Only genuine coordinator-delivered reserved completion can unlock
     * presentation of an explicit pending offer. No terminal clearance. */
    internal fun acceptReservedDrain(report:OriginalUpdateProcessSession.Drained):Boolean {
        check(Looper.myLooper()===Looper.getMainLooper())
        val reg=registration?:return false
        return report.worker===origin&&report.worker.hasCommitReservation()&&reg.actualDrain(report)
    }

    internal fun callbackSignal():StateFlow<OriginalInstallCallbackRegistry.Signal>? {
        check(Looper.myLooper()===Looper.getMainLooper())
        return registration?.signal
    }

    internal fun pendingOffer():OriginalInstallCallbackRegistry.PendingOffer? {
        check(Looper.myLooper()===Looper.getMainLooper())
        return registration?.pendingOffer()
    }

    internal fun observedTerminal():OriginalInstallCallbackRegistry.TerminalObservation? {
        check(Looper.myLooper()===Looper.getMainLooper())
        return registration?.terminalObservation()
    }

    enum class ContinueResult { NotAdmitted, Unavailable, LaunchReturned }

    private fun resumed(activity:MainActivity):Boolean =
        Looper.myLooper()===Looper.getMainLooper()&&Build.VERSION.SDK_INT==34&&
            activity.applicationContext===app&&activity.packageName=="cn.levanll.stoveside"&&
            !activity.isFinishing&&!activity.isDestroyed&&activity.lifecycle.currentState==Lifecycle.State.RESUMED

    /** Future exact current Settings view invokes this ONLY on a fresh explicit
     * user click. No automatic/pending callback launch, no broad resolver
     * fallback. Returned Activity request is not installed-success. */
    internal fun continueInstall(activity:MainActivity,expectedOffer:OriginalInstallCallbackRegistry.PendingOffer):ContinueResult {
        if(!resumed(activity))return ContinueResult.NotAdmitted
        val reg=registration?:return ContinueResult.NotAdmitted
        if(expectedOffer.registration!==reg||reg.pendingOffer()!==expectedOffer)return ContinueResult.NotAdmitted
        val recipient=AndroidOriginalInstallerRecipient(app)
        return try {
            val request=expectedOffer.request
            val exact=recipient.resolve(request)?:return ContinueResult.Unavailable
            val intent=recipient.confirmationIntent(request,exact)?:return ContinueResult.Unavailable
            if(!resumed(activity)||reg.pendingOffer()!==expectedOffer)return ContinueResult.NotAdmitted
            if(reg.consumeOffer(expectedOffer)!==request)return ContinueResult.NotAdmitted
            // No observer callback between consuming the private exact offer
            // and this current resumed Activity call. Never retry on throw.
            if(!resumed(activity))return ContinueResult.NotAdmitted
            activity.startActivity(intent)
            ContinueResult.LaunchReturned
        } catch(e:CancellationException){throw e}
        catch(_:Exception){ContinueResult.Unavailable}
    }

    /** Main exact typed non-success terminal after genuine reserved drain.
     * May be a retired/recreated root; independent scope retains no Activity.
     * Callback reports cleanup only, never installed-success. */
    internal fun startTerminalRecovery(scope:CoroutineScope,onFinished:(Boolean)->Unit):Boolean {
        check(Looper.myLooper()===Looper.getMainLooper())
        val reg=registration?:return false
        val admission=reg.admitTerminal(this)?:return false
        val handle=process.launchTerminal(admission,scope,{worker->terminalCleanup(worker,admission)},{report->
            val proof=terminalRelease
            val owner=lease
            val done=proof!=null&&owner!=null&&proof.worker===report.worker&&
                owner.releaseAfterTerminalDrain(report,proof)
            onFinished(done)
        })
        return handle!=null
    }

    /** Current exact prior installed original identity, same source-cleared
     * receipt and actual Stage's passive exact known-ID terminal absence. */
    private fun terminalPriorAndAbsence(worker:OriginalUpdateProcessSession.Worker,
        admission:OriginalInstallCallbackRegistry.TerminalAdmission):Boolean {
        val current=attempt?:return false
        val historicalKnown=known?:return false
        val reg=registration?:return false
        val marker=commitMarker?:return false
        val held=marker.observation as? OriginalInstallFenceWire.Observation.Held?:return false
        val report=inspector.preparationDisposition(current)
        val risk=report.session as? OriginalPackageSessionStage.PhysicalDisposition.CommitRisk?:return false
        if(admission.actor!==this||admission.registration!==reg||origin?.hasCommitReservation()!=true||
            origin?.isPhysicallyAttached()!=false||marker!==latest||held.stage!=OriginalInstallFenceWire.Stage.CommitAttempted||
            held.claim!=ownClaim||held.known?.sessionId!=risk.knownSessionId||risk.closeUnconfirmed||
            report.known!==historicalKnown||sourceState()!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return false
        worker.terminalCheckpoint(admission)
        if(AndroidOriginalArchiveInspector.installedOriginal(app){worker.terminalCheckpoint(admission)}!=expected.installed)return false
        if(!binding.cleanup(worker){inspector.verifyReservedTerminalAbsence(current,worker,admission,historicalKnown)})return false
        if(sourceState()!=OriginalPrivateApkStage.PhysicalDisposition.Cleared)return false
        return AndroidOriginalArchiveInspector.installedOriginal(app){worker.terminalCheckpoint(admission)}==expected.installed
    }

    /** Dedicated actual terminal cleanup only. Origin reservation remains
     * held, exact status capability physically settled but risk not reset
     * until genuine terminal Main drain of the exact consumed marker. */
    private suspend fun terminalCleanup(worker:OriginalUpdateProcessSession.Worker,
        admission:OriginalInstallCallbackRegistry.TerminalAdmission):Boolean {
        if(!own(worker,OriginalUpdateProcessSession.Kind.TerminalCleanup)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true)){worker.unconfirmed();return false}
        try {
            if(terminalCleanupWorker!=null||cleanupAttempted||admission.actor!==this||
                registration!==admission.registration||!admission.registration.terminalCurrent(admission,worker)){
                worker.unconfirmed();return false
            }
            terminalCleanupWorker=worker
            val exact=lease?:run{worker.unconfirmed();return false}
            val marker=commitMarker?:run{worker.unconfirmed();return false}
            terminalGrantAdmission=admission;terminalGrantThread=Thread.currentThread()
            val cleared=try {
                worker.withTerminalSynchronousOwner(admission) {
                    exact.clearExactReservedTerminal(worker,marker,admission){witness->
                        // Native marker/root/slot descriptors are already pinned.
                        // Fresh prior installation and exact Session absence precede
                        // the only actual status capability cancellation.
                        witness()
                        if(!terminalPriorAndAbsence(worker,admission))false
                        else {
                            witness()
                            admission.registration.settleTerminalStatus(app,admission,worker,witness)
                        }
                    }
                }
            } finally{terminalGrantAdmission=null;terminalGrantThread=null}
            if(!cleared){worker.unconfirmed();return false}
            val proof=exact.terminalReleaseProof(worker,admission)?:run{worker.unconfirmed();return false}
            terminalRelease=proof
            if(!worker.markTerminalClear(proof)){worker.unconfirmed();return false}
            return true
        } catch(t:Throwable){worker.unconfirmed();if(t is CancellationException||t !is Exception)throw t;return false}
        finally {gate.set(false)}
    }

    private fun grantTerminal(receipt:AndroidOriginalInstallFenceStore.Receipt,
        worker:OriginalUpdateProcessSession.Worker,admission:OriginalInstallCallbackRegistry.TerminalAdmission):
        AndroidOriginalInstallFenceStore.TerminalGrant? {
        if(!gate.get()||terminalCleanupWorker!==worker||terminalGrantThread!==Thread.currentThread()||
            terminalGrantAttempted||admission.actor!==this||receipt!==commitMarker||receipt!==latest||
            receipt.owner!==lease||!admission.registration.terminalPhysicalProof(admission,worker))return null
        terminalGrantAttempted=true
        if(!terminalPriorAndAbsence(worker,admission)||
            !admission.registration.terminalStatusAbsent(app,admission,worker)||
            AndroidOriginalArchiveInspector.installedOriginal(app){worker.terminalCheckpoint(admission)}!=expected.installed)return null
        return AndroidOriginalInstallFenceStore.TerminalGrant(receipt,worker)
    }

    private fun sourceState():OriginalPrivateApkStage.PhysicalDisposition =
        attempt?.let{inspector.preparationSourceDisposition(it)}?:inspector.physicalDisposition(source)

    private fun cleanSession(worker:OriginalUpdateProcessSession.Worker):Boolean {
        val current=attempt?:return prepared==null&&known==null
        val before=inspector.preparationDisposition(current)
        if(before.known!==known)return false
        if(before.session is OriginalPackageSessionStage.PhysicalDisposition.Retained) {
            val exact=prepared?:return false
            inspector.discardInstallSession(exact)
        }
        return inspector.verifyPreparationAbsence(current,worker,known)
    }

    private fun cleanSource():Boolean {
        if(sourceState()==OriginalPrivateApkStage.PhysicalDisposition.Retained)inspector.discard(source)
        return sourceState()==OriginalPrivateApkStage.PhysicalDisposition.Cleared
    }

    /** Private composite proof supplied only from the same exact cleanup
     * actor while the marker store invokes its authority synchronously. */
    private fun grant(receipt:AndroidOriginalInstallFenceStore.Receipt,
        worker:OriginalUpdateProcessSession.Worker):AndroidOriginalInstallFenceStore.TerminalGrant? {
        terminalGrantAdmission?.let{return grantTerminal(receipt,worker,it)}
        if(!gate.get()||cleanupWorker!==worker||grantExpected!==receipt||grantThread!==Thread.currentThread()||
            grantIssued||worker.hasCommitReservation()||worker.hasStatusCapabilityRisk())return null
        grantIssued=true
        val current=attempt?:return null
        val held=receipt.observation as? OriginalInstallFenceWire.Observation.Held?:return null
        if(receipt!==latest||receipt.owner!==lease||held.claim!=ownClaim||
            held.known!=(known?.observation as? OriginalInstallFenceWire.Observation.Held)?.known)return null
        if(held.stage==OriginalInstallFenceWire.Stage.CommitAttempted&&
            (commitMarker!==receipt||!statusSettled||origin?.hasCommitReservation()!=false||
                process.isCommitRiskHeld()||registration?.precommitDropped()!=true))return null
        if(!binding.cleanup(worker){
            sourceState()==OriginalPrivateApkStage.PhysicalDisposition.Cleared&&
                inspector.installedObservation()==expected.installed&&
                inspector.verifyPreparationAbsence(current,worker,known)
            })return null
        return AndroidOriginalInstallFenceStore.TerminalGrant(receipt,worker)
    }

    /** Exact independent Cleanup only after actual originating operation drain.
     * No retry/guessed delete, no generic marker clear after reservation. */
    internal suspend fun cleanup(worker:OriginalUpdateProcessSession.Worker):Boolean {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Cleanup)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true)){worker.unconfirmed();return false}
        try {
            if(cleanupAttempted||origin?.isPhysicallyAttached()==true||origin?.hasCommitReservation()==true||
                registration?.let{!statusSettled||!it.precommitDropped()}==true||
                worker.hasCommitReservation()||worker.hasStatusCapabilityRisk()||process.isCommitRiskHeld()) {
                worker.unconfirmed();return false
            }
            cleanupAttempted=true;cleanupWorker=worker
            if(!binding.cleanup(worker){
                    cleanSession(worker)&&cleanSource()&&inspector.installedObservation()==expected.installed
                }) {worker.unconfirmed();return false}
            val currentLease=lease
            val receipt=latest
            val done=if(currentLease==null)receipt==null&&known==null
                else if(receipt==null||receipt.owner!==currentLease)false
                else if(receipt.observation==OriginalInstallFenceWire.Observation.NoSlotsObserved)
                    currentLease.releaseEmpty(worker,receipt)
                else {
                    grantExpected=receipt;grantThread=Thread.currentThread()
                    try {currentLease.clearExactTerminal(worker,receipt)}
                    finally {grantExpected=null;grantThread=null}
                }
            if(!done){worker.unconfirmed();return false}
            worker.cleared()
            cleanupComplete=true
            return true
        } catch(t:Throwable){worker.unconfirmed();throw t}
        finally {gate.set(false)}
    }

    /** Consume the actual independent Main completion witness once. */
    internal fun releaseAfterDrain(report:OriginalUpdateProcessSession.Drained):Boolean {
        val worker=cleanupWorker?:return false
        if(!cleanupComplete||report.worker!==worker||report.retained||
            report.completion!=OriginalUpdateProcessSession.Completion.Completed||worker.isPhysicallyAttached())return false
        return lease?.releaseAfterDrain(report)?:process.consumeCleanDrain(report,worker)
    }
}
