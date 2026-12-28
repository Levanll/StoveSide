package cn.levanll.stoveside.update

import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Inactive concrete original updater pre-reservation actor. One retained C2
 * resource, one actual operation Worker, one independent precommit Cleanup.
 * No receiver, platform status capability, commit, UI, or startup recovery here.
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

    /** Caller must invoke in the actual operation's structured finally, not
     * publish Ready as a finished operation. Future same-worker commit path
     * must first independently settle unused status capability or hold. */
    internal suspend fun finishPrecommitOperation(worker:OriginalUpdateProcessSession.Worker) {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Operation)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true)){worker.unconfirmed();return}
        try {
            if(origin!==worker||worker.hasCommitReservation()||worker.hasStatusCapabilityRisk()) {
                worker.unconfirmed();return
            }
            if(!captureKnown(worker))return
            worker.retained()
        } finally {gate.set(false)}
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
        if(!gate.get()||cleanupWorker!==worker||grantExpected!==receipt||grantThread!==Thread.currentThread()||
            grantIssued||worker.hasCommitReservation()||worker.hasStatusCapabilityRisk())return null
        grantIssued=true
        val current=attempt?:return null
        val held=receipt.observation as? OriginalInstallFenceWire.Observation.Held?:return null
        if(receipt!==latest||receipt.owner!==lease||held.claim!=ownClaim||
            held.stage==OriginalInstallFenceWire.Stage.CommitAttempted||
            held.known!=(known?.observation as? OriginalInstallFenceWire.Observation.Held)?.known)return null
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
            if(cleanupAttempted||origin?.isPhysicallyAttached()==true||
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
