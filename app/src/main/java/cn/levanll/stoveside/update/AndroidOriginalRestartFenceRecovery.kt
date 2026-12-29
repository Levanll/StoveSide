package cn.levanll.stoveside.update

import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.Process
import cn.levanll.stoveside.BuildConfig
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Typed pure target predicate only. No marker/Session/PI clearance authority. */
internal object OriginalRestartTargetPolicy {
    fun accepts(held:OriginalInstallFenceWire.Observation.Held,installed:OriginalInstalledEvidence?,
        pin:OriginalSignerPin):Boolean {
        val known=held.known?:return false
        return held.stage==OriginalInstallFenceWire.Stage.CommitAttempted&&
            OriginalInstallFenceWire.encodeClaim(held.claim)!=null&&OriginalInstallFenceWire.encodeKnown(known)!=null&&
            known.token==held.claim.token&&installed!=null&&installed.packageName=="cn.levanll.stoveside"&&
            installed.versionName==held.claim.targetVersion&&installed.versionCode==held.claim.targetCode&&
            installed.currentSigners==pin.fullCurrent
    }
    fun acceptsArtifact(held:OriginalInstallFenceWire.Observation.Held,artifact:AndroidOriginalArchiveInspector.InstalledArtifact?,
        pin:OriginalSignerPin):Boolean =
        artifact!=null&&accepts(held,artifact.installed,pin)&&artifact.bytes==held.claim.size&&artifact.sha256==held.claim.sha256
}

/** Deterministic narrow restart-terminal status ordering. A caller is
 * responsible for actual same-marker/current Worker and native identity;
 * this seam itself grants no capability or terminal authority. */
internal object OriginalRestartStatusPolicy {
    fun <T:Any> settle(targetAndAbsent:()->Boolean,lookup:()->T?,owned:(T)->Boolean,
        same:(T,T)->Boolean,cancelOnce:(T)->Boolean):Boolean {
        if(!targetAndAbsent())return false
        val first=lookup()
        if(first==null)return lookup()==null
        if(!owned(first))return false
        val second=lookup()?:return false
        if(!same(first,second)||!targetAndAbsent())return false
        val latest=lookup()
        if(latest==null)return lookup()==null&&lookup()==null
        if(!same(first,latest)||!owned(latest)||!targetAndAbsent()||!cancelOnce(latest))return false
        return lookup()==null&&lookup()==null
    }
}

/**
 * Inactive fresh-process recovery only. No resumed installation, version
 * inference, guessed source path, Session abandon, generic risk reset or UI.
 * An explicit Check may eventually perform this exact preflight before network.
 */
internal class AndroidOriginalRestartFenceRecovery(
    context:Context,
    private val process:OriginalUpdateProcessSession,
    private val ticket:OriginalUpdateProcessSession.Ticket,
) {
    private val app=context.applicationContext
    private val gate=AtomicBoolean(false)
    private var origin:OriginalUpdateProcessSession.Worker?=null
    private var lease:AndroidOriginalInstallFenceStore.Lease?=null
    private var receipt:AndroidOriginalInstallFenceStore.Receipt?=null
    private var retained:Candidate?=null
    private var pending:Pending?=null
    private var cleanupWorker:OriginalUpdateProcessSession.Worker?=null
    private var cleanupAttempted=false
    private var cancelAttempted=false
    private var clearWorker:OriginalUpdateProcessSession.Worker?=null
    private var grantThread:Thread?=null
    private var grantAttempted=false
    private val fence=AndroidOriginalInstallFenceStore(app,process,
        AndroidOriginalInstallFenceStore.TerminalAuthority(::grant))

    internal class Candidate internal constructor(
        internal val marker:AndroidOriginalInstallFenceStore.Receipt,
        internal val held:OriginalInstallFenceWire.Observation.Held,
        internal val address:OriginalInstallCallbackParser.Address,
    )

    internal class Pending internal constructor(internal val lease:AndroidOriginalInstallFenceStore.Lease)

    internal sealed interface Result {
        class AwaitCleanup(val pending:Pending):Result
        data object Held:Result
        data object NotAdmitted:Result
    }

    private fun own(worker:OriginalUpdateProcessSession.Worker,kind:OriginalUpdateProcessSession.Kind)=
        worker.ticket===ticket&&worker.belongsTo(process)&&worker.kind==kind&&worker.isPhysicallyAttached()

    private fun merge(first:Throwable,next:Throwable):Throwable {
        if(first===next)return first
        fun priority(t:Throwable)=when{t !is Exception->3;t is CancellationException->2;else->1}
        return if(priority(next)>priority(first)){next.addSuppressed(first);next}
            else{first.addSuppressed(next);first}
    }

    private fun <T> checked(worker:OriginalUpdateProcessSession.Worker,effect:()->T):T {
        worker.checkpoint()
        val result=try{effect()}catch(t:Throwable){
            try{worker.checkpoint()}catch(late:Throwable){throw merge(t,late)}
            throw t
        }
        worker.checkpoint()
        return result
    }

    private fun target(worker:OriginalUpdateProcessSession.Worker,
        held:OriginalInstallFenceWire.Observation.Held,artifact:Boolean=true):Boolean {
        if(BuildConfig.VERSION_NAME!=held.claim.targetVersion||
            BuildConfig.VERSION_CODE.toLong()!=held.claim.targetCode)return false
        val pin=AndroidOriginalArchiveInspector.trustedOriginalPin()
        return if(artifact) OriginalRestartTargetPolicy.acceptsArtifact(held,
            AndroidOriginalArchiveInspector.installedOriginalArtifact(app,held.claim.size,worker::checkpoint),pin)
        else OriginalRestartTargetPolicy.accepts(held,AndroidOriginalArchiveInspector.installedOriginal(app,worker::checkpoint),pin)
    }

    /** Restart lacks historical full immutable SessionInfo creation identity.
     * Only two fresh exact known-ID nulls; any present/throw is HOLD. */
    private fun targetAndSessionAbsent(worker:OriginalUpdateProcessSession.Worker,
        held:OriginalInstallFenceWire.Observation.Held):Boolean {
        if(!target(worker,held))return false
        val id=held.known?.sessionId?:return false
        val installer=checked(worker){app.packageManager.packageInstaller}
        if(checked(worker){installer.getSessionInfo(id)}!=null||
            checked(worker){installer.getSessionInfo(id)}!=null)return false
        return target(worker,held,artifact=false)
    }

    /** Origin only acquires exclusive Lease. No first native marker/target
     * observation until independent Cleanup, after actual origin drain. */
    internal suspend fun begin(worker:OriginalUpdateProcessSession.Worker):Result {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Operation)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true))return Result.NotAdmitted
        try {
            if(origin!=null||Build.VERSION.SDK_INT!=34||app.packageName!="cn.levanll.stoveside"||
                !AndroidOriginalArchiveInspector.knownOwnPackage(app)||app.applicationInfo.uid!=Process.myUid()||
                process.isCommitRiskHeld()||process.isStatusCapabilityHeld())return Result.NotAdmitted
            origin=worker
            worker.beforePossibleResource()
            val owner=fence.acquire(worker)?:run{worker.unconfirmed();return Result.Held}
            lease=owner
            // No marker, installed identity, Session or PI observation here.
            // Exact exclusive lease is the only retained origin resource.
            val request=Pending(owner)
            pending=request
            worker.retained()
            return Result.AwaitCleanup(request)
        } catch(t:Throwable) {
            worker.unconfirmed()
            if(t is CancellationException||t !is Exception)throw t
            return Result.Held
        } finally {gate.set(false)}
    }

    private fun existing(worker:OriginalUpdateProcessSession.Worker,
        address:OriginalInstallCallbackParser.Address):PendingIntent? = checked(worker){
        PendingIntent.getBroadcast(app,0,address.baseIntent(),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE)
    }

    private fun owned(worker:OriginalUpdateProcessSession.Worker,value:PendingIntent):Boolean =
        checked(worker){
            value.creatorPackage==app.packageName&&value.creatorUid==Process.myUid()&&
                value.creatorUserHandle==Process.myUserHandle()&&!value.isImmutable&&value.isBroadcast
        }

    private fun statusAbsent(worker:OriginalUpdateProcessSession.Worker,address:OriginalInstallCallbackParser.Address):Boolean =
        existing(worker,address)==null&&existing(worker,address)==null

    /** Exact durable private address and currently observed same platform
     * token only. This is terminal cancellation after verified installed
     * target/Session absence, never an unused or guessed foreign cancellation.
     * No create, cancel-current, enumeration or retry. */
    private fun settleStatus(worker:OriginalUpdateProcessSession.Worker,current:Candidate,witness:()->Unit):Boolean =
        OriginalRestartStatusPolicy.settle({witness();targetAndSessionAbsent(worker,current.held)},
            {witness();existing(worker,current.address).also{witness()}},{owned(worker,it)},{first,second->first==second},
            {latest->
                if(cancelAttempted||existing(worker,current.address)!=latest||!owned(worker,latest))false else {
                    witness()
                    worker.checkpoint()
                    cancelAttempted=true
                    checked(worker){latest.cancel()}
                    witness()
                    true
                }
            })

    /** Actual independent cleanup worker only after the originating actual
     * operation physically drains. No prior-version restart recovery. */
    internal suspend fun cleanup(worker:OriginalUpdateProcessSession.Worker,current:Pending):Boolean {
        if(!own(worker,OriginalUpdateProcessSession.Kind.Cleanup)||!worker.exactActualJob()||
            !gate.compareAndSet(false,true)){worker.unconfirmed();return false}
        try {
            if(pending!==current||origin?.isPhysicallyAttached()!=false||cleanupAttempted||
                current.lease!==lease||
                process.isCommitRiskHeld()||process.isStatusCapabilityHeld()){
                worker.unconfirmed();return false
            }
            cleanupAttempted=true;cleanupWorker=worker
            grantThread=Thread.currentThread()
            val exact=lease?:run{worker.unconfirmed();return false}
            val done=try{exact.clearExactRestartTerminal(worker){marker,witness->
                    val held=marker.observation as? OriginalInstallFenceWire.Observation.Held
                        ?:return@clearExactRestartTerminal false
                    val id=held.known?.sessionId?:return@clearExactRestartTerminal false
                    val address=OriginalInstallCallbackParser.Address.create(app.packageName,id,held.claim.token)
                        ?:return@clearExactRestartTerminal false
                    val candidate=Candidate(marker,held,address)
                    receipt=marker;retained=candidate
                    settleStatus(worker,candidate,witness)
                }}
                finally{grantThread=null}
            if(!done){worker.unconfirmed();return false}
            worker.cleared()
            clearWorker=worker
            return true
        } catch(t:Throwable) {
            worker.unconfirmed()
            if(t is CancellationException||t !is Exception)throw t
            return false
        } finally {gate.set(false)}
    }

    /** Private synchronous exact terminal grant. Durable Ready lineage is
     * restart source-cleared evidence only; no guessed source path is read
     * or deleted. Reobserve target, known Session and private status absence. */
    private fun grant(expected:AndroidOriginalInstallFenceStore.Receipt,
        worker:OriginalUpdateProcessSession.Worker):AndroidOriginalInstallFenceStore.TerminalGrant? {
        val current=retained?:return null
        if(!gate.get()||cleanupWorker!==worker||grantThread!==Thread.currentThread()||
            grantAttempted||expected!==current.marker||expected!==receipt||expected.owner!==lease||
            process.isCommitRiskHeld()||process.isStatusCapabilityHeld())return null
        grantAttempted=true
        if(!targetAndSessionAbsent(worker,current.held)||!statusAbsent(worker,current.address)||
            !target(worker,current.held,artifact=false))return null
        return AndroidOriginalInstallFenceStore.TerminalGrant(expected,worker)
    }

    /** Existing genuine Main clean-drain proof; result reports are not release
     * authority. No new process allocation before the exact lease is released. */
    internal fun releaseAfterDrain(report:OriginalUpdateProcessSession.Drained):Boolean {
        check(Looper.myLooper()===Looper.getMainLooper())
        val worker=clearWorker?:return false
        if(report.worker!==worker||worker.isPhysicallyAttached()||report.retained||
            report.completion!=OriginalUpdateProcessSession.Completion.Completed)return false
        return lease?.releaseAfterDrain(report)==true
    }
}
