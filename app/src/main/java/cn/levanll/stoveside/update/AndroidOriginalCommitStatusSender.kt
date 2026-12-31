package cn.levanll.stoveside.update

import android.app.PendingIntent
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.Process
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/**
 * Inactive exact private mutable status capability. Actual durable Ready and
 * current process registration first; independent possible-resource/risk latch
 * before any lookup/create. No manifest receiver, OS send or production caller.
 */
internal class AndroidOriginalCommitStatusSender private constructor(
    private val registration:OriginalInstallCallbackRegistry.Registration,
    private val pending:PendingIntent,
) {
    /** A report, not standalone authority; exact current inspector stores it. */
    internal class Taken internal constructor(internal val sender:IntentSender,
        private val registration:OriginalInstallCallbackRegistry.Registration,
        private val pending:PendingIntent,
    ) {
        internal fun stillCurrent(worker:OriginalUpdateProcessSession.Worker):Boolean =
            registration.capabilityForTake(worker,pending)
    }
    private val taken=AtomicReference<Taken?>(null)
    private val use=java.util.concurrent.atomic.AtomicBoolean(false)
    private val address get()=registration.address
    private val worker get()=registration.worker
    private fun exact(expected:OriginalInstallCallbackParser.Address,current:OriginalUpdateProcessSession.Worker):Boolean =
        worker===current&&address.ownPackage=="cn.levanll.stoveside"&&address.ownPackage==expected.ownPackage&&
            address.sessionId==expected.sessionId&&address.component==expected.component&&
            address.action==expected.action&&address.data==expected.data

    internal fun boundAdmission(expected:AndroidOriginalInstallFenceStore.StatusAdmission):Boolean =
        registration.admission===expected

    internal fun take(expected:OriginalInstallCallbackParser.Address,current:OriginalUpdateProcessSession.Worker):Taken? {
        if(Build.VERSION.SDK_INT!=34||!exact(expected,current)||!registration.capabilityForTake(current,pending)||
            !use.compareAndSet(false,true))return null
        try {
            current.checkpoint()
            if(!own(pending,address.ownPackage)) {current.unconfirmed();return null}
            val sender=pending.intentSender
            current.checkpoint()
            return Taken(sender,registration,pending).also { check(taken.compareAndSet(null,it)) }
        } catch(t:Throwable) {
            // Exact retained capability remains available to the structured
            // unused cleanup actor; CE alone is not a successful release.
            if(t !is CancellationException)current.unconfirmed()
            if(t is CancellationException||t !is Exception)throw t
            return null
        }
    }

    internal fun recordRequestResult(actual:Taken,result:OriginalPackageSessionStage.CommitResult) {
        // Called only by the concrete inspector immediately after its actual
        // reserved stage return. No success/clean proof, no launch.
        if(taken.get()!==actual||!registration.recordRequestResult(worker,pending,result))worker.unconfirmed()
    }

    companion object {
        private fun own(pending:PendingIntent,pkg:String):Boolean =
            pending.creatorPackage==pkg&&pending.creatorUid==Process.myUid()&&
                pending.creatorUserHandle==Process.myUserHandle()&&!pending.isImmutable&&pending.isBroadcast

        private fun validContext(app:Context,address:OriginalInstallCallbackParser.Address):Boolean =
            Build.VERSION.SDK_INT==34&&app.packageName=="cn.levanll.stoveside"&&address.ownPackage==app.packageName&&
                AndroidOriginalArchiveInspector.knownOwnPackage(app)&&app.applicationInfo.uid==Process.myUid()

        private fun existing(app:Context,address:OriginalInstallCallbackParser.Address):PendingIntent? =
            PendingIntent.getBroadcast(app,0,address.baseIntent(),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_NO_CREATE)

        /** Only exact actor on its actual attached Job. A future nonexported
         * manifest receiver must independently be installed and enabled.
         * No update/cancel-current, implicit address, one-shot or retry. */
        /** Exact live C1 before/after ordinary effects, including throw.
         * Acquisitions below separately retain exact physical evidence before
         * their next revocation checkpoint. No guard on mandatory cleanup. */
        internal fun <T> normalEffect(checkpoint:()->Unit,effect:()->T):T {
            checkpoint()
            val value=try{effect()}catch(t:Throwable){
                try{checkpoint()}catch(late:Throwable){throw merge(t,late)}
                throw t
            }
            checkpoint()
            return value
        }

        private fun merge(first:Throwable,next:Throwable):Throwable {
            if(first===next)return first
            fun priority(t:Throwable)=when{t !is Exception->3;t is CancellationException->2;else->1}
            return if(priority(next)>priority(first)){next.addSuppressed(first);next}
                else{first.addSuppressed(next);first}
        }

        internal suspend fun issue(context:Context,registration:OriginalInstallCallbackRegistry.Registration,
            worker:OriginalUpdateProcessSession.Worker,inspector:AndroidOriginalArchiveInspector,
            consent:OriginalArchiveEligibilityOwner.CommitConsent,accepted:OriginalArchiveEligibilityOwner.Accepted):AndroidOriginalCommitStatusSender? {
            val app=context.applicationContext
            val address=registration.address
            fun checkpoint(){worker.checkpoint();consent.requireLive(accepted)}
            if(!worker.exactActualJob()||!normalEffect(::checkpoint){validContext(app,address)}||
                !registration.claimIssue(worker))return null
            try {
                val info=try {
                    normalEffect(::checkpoint){
                        @Suppress("DEPRECATION")
                        app.packageManager.getReceiverInfo(address.component,0)
                    }
                } catch(e:CancellationException) {throw e}
                catch(_:Exception) {registration.refuseBeforeRisk(worker);return null}
                if(info.packageName!=app.packageName||info.name!=address.component.className||
                    !info.enabled||info.exported||info.applicationInfo?.enabled!=true||
                    info.applicationInfo?.uid!=Process.myUid()||info.applicationInfo?.packageName!=app.packageName||
                    info.permission!=null) {
                    registration.refuseBeforeRisk(worker);return null
                }
                if(!normalEffect(::checkpoint){inspector.canIssueStatus(registration.admission,worker)}) {
                    registration.refuseBeforeRisk(worker);return null
                }
                checkpoint()
                if(!worker.beforeStatusCapability(registration)) {
                    registration.refuseBeforeRisk(worker);return null
                }
                checkpoint()
                if(!registration.beginLookup(worker))throw CancellationException("Original status lookup invalidated")
                // NO_CREATE lookup has no acquisition. Record its exact null
                // before a later consent/Worker checkpoint can revoke.
                val prior=try{existing(app,address)}catch(t:Throwable){
                    try{checkpoint()}catch(late:Throwable){throw merge(t,late)}
                    throw t
                }
                if(prior!=null){checkpoint();throw IOException("Original status address occupied")}
                val recorded=registration.confirmLookupAbsent(worker)
                checkpoint()
                if(!recorded)throw IOException("Original status lookup unconfirmed")
                val base=address.baseIntent()
                checkpoint()
                if(!registration.beginCreate(worker))throw CancellationException("Original status issue invalidated")
                // Last consent check precedes the exact local acquisition CAS
                // and immediately following actual call; no callback/suspension.
                val pending=try{checkNotNull(PendingIntent.getBroadcast(app,0,base,PendingIntent.FLAG_MUTABLE))}
                catch(t:Throwable){
                    try{checkpoint()}catch(late:Throwable){throw merge(t,late)}
                    throw t
                }
                // Retain exact returned object BEFORE validation/checkpoint so
                // structured cleanup can still find it if issue is cancelled.
                if(!registration.retainCapability(worker,pending)){worker.unconfirmed();throw IOException("Original status ownership unconfirmed")}
                if(!normalEffect(::checkpoint){own(pending,app.packageName)})throw IOException("Original status creator unavailable")
                return AndroidOriginalCommitStatusSender(registration,pending)
            } catch(t:Throwable) {
                var terminal=t
                try {
                    if(registration.hasStatusRisk(worker)) {
                        if(registration.verifyNoAcquisition(worker)) {
                            if(worker.confirmUnusedStatusCancellation(registration))registration.markUnusedReleased(worker)
                            else worker.unconfirmed()
                        } else if(t !is CancellationException||!registration.hasUnusedCapability(worker))worker.unconfirmed()
                    } else registration.refuseBeforeRisk(worker)
                } catch(cleanup:Throwable){worker.unconfirmed();terminal=merge(terminal,cleanup)}
                if(terminal is CancellationException||terminal !is Exception)throw terminal
                return null
            }
        }

        /** Exact actual unused cancellation belongs to the concrete retained
         * registry object, not a caller-supplied confirmation or raw sender. */
        internal suspend fun cancelUnused(context:Context,registration:OriginalInstallCallbackRegistry.Registration,
            worker:OriginalUpdateProcessSession.Worker):Boolean = registration.cancelUnused(context,worker)
    }
}
