package cn.levanll.stoveside.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import androidx.lifecycle.Lifecycle
import cn.levanll.stoveside.MainActivity
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.backup.BackupProcessFence
import cn.levanll.stoveside.ui.screen.ORIGINAL_MANUAL_RELEASES_URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Manual original Check/Download and one actual API34 install continuation.
 * No network from opening Settings. First explicit Check verifies the local
 * restart fence before network admission. Exact physical cleanup outlives UI.
 */
internal class OriginalUpdateAssembly(
    private val process:OriginalUpdateProcessSession,
    private val backend:OriginalUpdateBackend,
    private val version:String,
    private val operationScope:CoroutineScope,
    private val cleanupScope:CoroutineScope,
    private val requireMain:()->Unit,
    private val main:CoroutineDispatcher=Dispatchers.Main.immediate,
    runtimeContext:Context?=null,
    foreground:()->Boolean={true},
    installationSafe:()->Boolean={true},
) {
    private val app=runtimeContext?.applicationContext
    private val runtime=(app as? StoveApp)?.backupRuntime
    private class CrossUpdate(val root:OriginalUpdateProcessSession.Ticket,val owner:BackupProcessFence.UpdateOwner)
    private var crossUpdate:CrossUpdate?=null

    private fun reserveCross(root:OriginalUpdateProcessSession.Ticket,recovery:Boolean):Boolean {
        val bridge=runtime?:return false
        if(crossUpdate!=null)return false
        val owner=bridge.reserveOriginalUpdate(recovery)?:return false
        crossUpdate=CrossUpdate(root,owner)
        return true
    }
    private fun ownsCross(root:OriginalUpdateProcessSession.Ticket):Boolean =
        crossUpdate?.let{it.root===root&&runtime?.ownsOriginalUpdate(it.owner)==true}==true
    private fun releaseCross(root:OriginalUpdateProcessSession.Ticket,reconciled:Boolean):Boolean {
        val bridge=runtime?:return false
        val exact=crossUpdate?:return false
        if(exact.root!==root||process.isQuarantined()||process.isCommitRiskHeld()||process.isStatusCapabilityHeld()||
            !bridge.releaseOriginalUpdate(exact.owner,reconciled))return false
        crossUpdate=null
        bridge.publishOriginalUpdateStatus();return true
    }
    // Cleared on retirement so a process-owned terminal collector does not
    // retain an Activity or Compose route.
    private var foregroundCurrent:(()->Boolean)?=foreground
    private var installationCurrent:(()->Boolean)?=installationSafe
    enum class Action { Check, Download, Cleanup, Restart, RestartCleanup, Install, InstallCleanup }
    enum class Message { Current, NoNewer, CheckFailed, DownloadFailed, Cancelled, Unavailable,
        RestartHeld, InstallHeld, InstallNotCompleted, ReopenToVerify, UpdateBlocked }

    // Each view is a unique reference. Stale Compose callback cannot act on
    // a later equivalent offer/status, even when the version text matches.
    sealed interface View {
        class Idle internal constructor():View
        class Busy internal constructor(val action:Action):View
        class Offer internal constructor(
            internal val ticket:OriginalArchiveEligibilityOwner.Offer,
            val versionName:String,
            val notes:String,
        ):View
        class Ready internal constructor(val versionName:String,val versionCode:Long):View
        class Pending internal constructor(internal val offer:OriginalInstallCallbackRegistry.PendingOffer):View
        class Reserved internal constructor():View
        class Status internal constructor(val message:Message):View
        class Retired internal constructor():View
    }
    private sealed interface Payload {
        class Checked(val check:OriginalArchiveEligibilityOwner.Check,
            val result:OriginalUpdateCheckProtocol.Result):Payload
        class Downloaded(val download:OriginalArchiveEligibilityOwner.Download?,
            val owned:OriginalUpdateBackend.Owned?):Payload
        class Restarted(val result:AndroidOriginalRestartFenceRecovery.Result):Payload
    }
    private class Operation(val action:Action,val holder:OriginalUpdateProcessSession.Ticket) {
        val payload=AtomicReference<Payload?>(null)
        val actor=AtomicReference<AndroidOriginalPreparedUpdate?>(null)
        var handle:OriginalUpdateProcessSession.Handle?=null
    }
    private class Retained(val owned:OriginalUpdateBackend.Owned) {
        var accepted:OriginalArchiveEligibilityOwner.Accepted?=null
    }

    private val c1=OriginalArchiveEligibilityOwner(requireMain)
    private val _view=MutableStateFlow<View>(View.Idle())
    val view:StateFlow<View> = _view.asStateFlow()
    private var holder:OriginalUpdateProcessSession.Ticket?=null
    private var active:Operation?=null
    private var retained:Retained?=null
    private var retired=false
    private var restartChecked=app==null // existing pure fake Check/Download tests
    private var restartAttempted=false
    private var restartActor:AndroidOriginalRestartFenceRecovery?=null
    private var nativeActor:AndroidOriginalPreparedUpdate?=null
    private var callbackJob:Job?=null
    private var terminalAttempted=false
    private var continueAttempted=false
    private var permissionAttempt:View?=null
    private var manualReleaseAttempt:View?=null

    /** Explicit check only. Ready file must be explicitly discarded first. */
    fun check(expected:View):Boolean {
        requireMain()
        if(!admit(expected) || retained!=null || nativeActor!=null) return false
        if(!restartChecked)return beginRestart()
        return startCheck()
    }

    private fun startCheck():Boolean {
        val root=holder ?: process.acquire()?.also { holder=it }
        if(root==null || !process.isLive(root)) {
            show(View.Status(Message.Unavailable));return false
        }
        val check=allowed(c1.beginCheck(version))
        if(check==null) { show(View.Status(Message.CheckFailed));return false }
        val op=Operation(Action.Check,root)
        return launch(op,OriginalUpdateProcessSession.Kind.Operation,operationScope) { worker ->
            val result=backend.check(worker,version)
            op.payload.set(Payload.Checked(check,result))
        }
    }

    /** Local restart fence admission precedes the same explicit Check. */
    private fun beginRestart():Boolean {
        val context=app?:return false
        if(restartAttempted||!nativeSupported(context))return false
        val root=holder?:process.acquire()?.also{holder=it}
        if(root==null||!process.isLive(root)) {show(View.Status(Message.Unavailable));return false}
        if(!installationAllowed()||!reserveCross(root,true)) {show(View.Status(Message.UpdateBlocked));return false}
        restartAttempted=true
        val actor=AndroidOriginalRestartFenceRecovery(context,process,root)
        restartActor=actor
        val op=Operation(Action.Restart,root)
        return launch(op,OriginalUpdateProcessSession.Kind.Operation,operationScope){worker->
            op.payload.set(Payload.Restarted(actor.begin(worker)))
        }
    }

    private fun finishRestart(op:Operation,report:OriginalUpdateProcessSession.Drained,payload:Payload.Restarted?) {
        val actor=restartActor
        if(actor!=null&&payload==null&&process.consumeCancelledNoEffectDrain(report,report.worker)) {
            // Actual callback of the exact unattached NoEffect cancellation,
            // not marker reconciliation. Preserve the cold-start hold if set.
            if(!releaseCross(op.holder,false)) {
                process.quarantineUnbound()
                if(!retired)show(View.Status(Message.RestartHeld))
                return
            }
            restartActor=null;restartAttempted=false
            if(report.retired)holder=null
            if(!retired)show(View.Status(Message.Cancelled))
            return
        }
        val pending=(payload?.result as? AndroidOriginalRestartFenceRecovery.Result.AwaitCleanup)?.pending
        if(actor==null||pending==null||!report.retained||process.isQuarantined()) {
            if(report.retained)process.quarantineUnbound()
            if(!retired)show(View.Status(Message.RestartHeld))
            return
        }
        val cleanup=Operation(Action.RestartCleanup,op.holder)
        if(!launch(cleanup,OriginalUpdateProcessSession.Kind.Cleanup,cleanupScope){worker->
            if(!actor.cleanup(worker,pending))worker.unconfirmed()
        }) {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.RestartHeld))
        }
    }

    private fun finishRestartCleanup(report:OriginalUpdateProcessSession.Drained) {
        val actor=restartActor
        if(actor==null||!actor.releaseAfterDrain(report)||!releaseCross(report.worker.ticket,true)) {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.RestartHeld))
            return
        }
        restartActor=null;restartChecked=true
        if(report.retired)holder=null
        if(!retired&&foregroundAllowed()&&holder?.let{process.isLive(it)}==true)startCheck()
        else if(!retired)show(View.Status(Message.Cancelled))
    }

    /** Explicit exact current verified newer offer, not a raw URL. */
    fun download(expected:View.Offer):Boolean {
        requireMain()
        if(!admit(expected) || retained!=null || !restartChecked || nativeActor!=null) return false
        val root=holder ?: return false
        if(!process.isLive(root)) return false
        val op=Operation(Action.Download,root)
        return launch(op,OriginalUpdateProcessSession.Kind.Operation,operationScope) { worker ->
            val installed=backend.installed(worker)
            val pin=backend.pin()
            worker.checkpoint()
            val ticket=withContext(main) {
                requireMain()
                worker.checkpoint()
                if(retired || active!==op || !process.isLive(root)) null
                else allowed(c1.beginDownload(expected.ticket,pin,installed))
            }
            worker.checkpoint()
            if(ticket==null) {
                op.payload.set(Payload.Downloaded(null,null))
            } else {
                // Store exact physical result before any suspension/next
                // checkpoint. Callback handles even cancellation at handoff.
                val owned=backend.download(worker,ticket)
                op.payload.set(Payload.Downloaded(ticket,owned))
            }
        }
    }

    /** Read-only platform permission, never change it. */
    fun permissionAllowed():Boolean {
        requireMain()
        val context=app?:return false
        if(!nativeSupported(context)||!foregroundAllowed())return false
        return try{context.packageManager.canRequestPackageInstalls()}catch(_:Exception){false}
    }

    /** Separate explicit system permission navigation. Leaving the foreground
     * retires this visit; returning requires a new user Check. */
    fun openPermission(expected:View,activity:MainActivity):Boolean {
        requireMain()
        val context=app?:return false
        if((expected !is View.Offer&&expected !is View.Ready)||!admit(expected)||
            !resumed(activity,context)||permissionAllowed()||permissionAttempt===expected)return false
        val intent=OriginalPermissionSettingsRecipient.resolve(context)?:return false
        if(!admit(expected)||!resumed(activity,context))return false
        val current=OriginalPermissionSettingsRecipient.resolve(context)?:return false
        if(intent!=current||!admit(expected)||!resumed(activity,context)||permissionAttempt===expected)return false
        permissionAttempt=expected
        return try {
            activity.startActivity(current.intent())
            true
        } catch(_:Exception){false}
    }

    /** Explicit user-only browser navigation after the local restart fence
     * has been verified and the exact update/backup/timer resources drained.
     * This is not a transport fallback, retry, APK download or install. */
    fun manualReleaseAllowed(expected:View):Boolean {
        requireMain()
        val context=app?:return false
        val bridge=runtime?:return false
        fun localClean()=manualReleaseViewEligible(expected)&&restartChecked&&manualReleaseAttempt==null&&
            retained==null&&nativeActor==null&&restartActor==null&&callbackJob==null&&crossUpdate==null&&
            !terminalAttempted&&!continueAttempted&&
            !bridge.updateAdmissionHeld()&&nativeSupported(context)&&
            process.cleanForManualReleaseNavigation(holder)
        fun clean()=localClean()&&admit(expected)&&localClean()
        return clean()&&installationAllowed()&&clean()
    }

    fun openManualRelease(expected:View,activity:MainActivity):Boolean {
        requireMain()
        val context=app?:return false
        if(!manualReleaseAllowed(expected)||!resumed(activity,context))return false
        val intent=Intent(Intent.ACTION_VIEW,Uri.parse(ORIGINAL_MANUAL_RELEASES_URL))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        if(!manualReleaseAllowed(expected)||!resumed(activity,context))return false
        // One exact click/visit. Even a failed browser launch does not
        // reauthorize a stale Check or another navigation from this view.
        manualReleaseAttempt=expected
        return try {activity.startActivity(intent);true}
        catch(_:Exception){false}
        finally{retire()}
    }

    fun installationAllowed():Boolean {
        requireMain()
        return foregroundAllowed()&&(installationCurrent?.invoke()==true)&&foregroundAllowed()
    }

    /** Actual explicit Install. Transfer the exact retained verified source
     * only inside an admitted Worker. Keep one Job through fresh verification,
     * consent, preparation, Main registration and irreversible request. */
    fun install(expected:View.Ready,activity:MainActivity):Boolean {
        requireMain()
        val context=app?:return false
        if(!admit(expected)||!restartChecked||nativeActor!=null||
            !resumed(activity,context)||!permissionAllowed()||!installationAllowed()||!admit(expected)||!resumed(activity,context))return false
        val root=holder?:return false
        val physical=retained?:return false
        val accepted=physical.accepted?:return false
        if(!process.isLive(root))return false
        if(!reserveCross(root,false))return false
        val op=Operation(Action.Install,root)
        return launch(op,OriginalUpdateProcessSession.Kind.Operation,operationScope){worker->
            var actor:AndroidOriginalPreparedUpdate?=null
            var primary:Throwable?=null
            try {
                worker.checkpoint()
                val actual=physical.owned.beginNativeInstall(accepted)?:return@launch
                actor=actual
                op.actor.set(actual) // retain transfer before any later checkpoint
                val fresh=actual.fresh(worker)?:return@launch
                val consent=withContext(main){
                    requireMain();worker.checkpoint()
                    if(!ownsInstall(op,physical,accepted))null else {
                        val marker=allowed(c1.prepareInstall(accepted,backend.pin(),fresh.installed,fresh.archive,fresh.file))
                        if(marker==null||!ownsInstall(op,physical,accepted))null
                        else OriginalArchiveEligibilityOwner.CommitConsent.consume(c1,marker)
                    }
                }?:return@launch
                worker.checkpoint()
                val prepared=(actual.prepare(worker,consent) as? AndroidOriginalPreparedUpdate.Result.Prepared)?.ready
                    ?:return@launch
                val registered=withContext(main){
                    requireMain();worker.checkpoint()
                    ownsInstall(op,physical,accepted)&&actual.registerStatus(prepared)
                }
                if(!registered)return@launch
                worker.checkpoint()
                actual.issueAndRequest(worker,prepared)
            } catch(t:Throwable){primary=t;throw t}
            finally {
                // Never generic-dispose after NativeOwned transfer. Actual
                // same Job finally retains pre-reserve cleanup or commit risk.
                val exact=actor
                if(exact!=null)exact.finishOperation(worker,primary) else worker.retained()
            }
        }
    }

    private fun ownsInstall(op:Operation,physical:Retained,accepted:OriginalArchiveEligibilityOwner.Accepted):Boolean =
        !retired&&active===op&&retained===physical&&physical.accepted===accepted&&
            process.isLive(op.holder)&&ownsCross(op.holder)&&installationAllowed()&&
            !retired&&active===op&&retained===physical&&physical.accepted===accepted&&process.isLive(op.holder)&&ownsCross(op.holder)

    private fun finishInstall(op:Operation,report:OriginalUpdateProcessSession.Drained) {
        val actor=op.actor.getAndSet(null)
        c1.invalidate()
        if(actor==null) {
            val physical=retained
            if(report.retained&&!process.isQuarantined()&&physical!=null&&!process.isCommitRiskHeld())
                cleanup(physical,Message.InstallNotCompleted)
            else {
                process.quarantineUnbound()
                if(!retired)show(View.Status(Message.InstallHeld))
            }
            return
        }
        retained=null
        nativeActor=actor
        if(report.worker.hasCommitReservation()||process.isCommitRiskHeld()) {
            // Deliver genuine Main reserved completion even after retirement.
            if(!actor.acceptReservedDrain(report)) {
                process.quarantineUnbound()
                if(!retired)show(View.Status(Message.InstallHeld))
                return
            }
            if(retired)actor.retireRegisteredUi()
            if(!retired)show(View.Reserved())
            observeReserved(actor)
            return
        }
        // Retire exact UI registration after same-Job unused status settlement.
        actor.retireRegisteredUi()
        process.retire(op.holder)
        if(!report.retained||process.isQuarantined()||process.isStatusCapabilityHeld()) {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.InstallHeld))
            return
        }
        val cleanup=Operation(Action.InstallCleanup,op.holder)
        if(!launch(cleanup,OriginalUpdateProcessSession.Kind.Cleanup,cleanupScope){worker->
            if(!actor.cleanup(worker))worker.unconfirmed()
        }) {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.InstallHeld))
        }
    }

    private fun finishInstallCleanup(report:OriginalUpdateProcessSession.Drained) {
        val actor=nativeActor
        if(actor==null||!actor.releaseAfterDrain(report)||!releaseCross(report.worker.ticket,false)) {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.InstallHeld))
            return
        }
        nativeActor=null;holder=null
        if(!retired)show(View.Status(Message.InstallNotCompleted))
    }

    /** Process-owned status observer; no Activity retained, no implicit UI launch. */
    private fun observeReserved(actor:AndroidOriginalPreparedUpdate) {
        val signal=actor.callbackSignal()?:run {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.InstallHeld))
            return
        }
        callbackJob=cleanupScope.launch(main){
            try {
                signal.collect{reservedSignal(actor)}
            } catch(cancelled:CancellationException) {
                throw cancelled
            } catch(failure:Exception) {
                process.quarantineUnbound()
                if(!retired)show(View.Status(Message.InstallHeld))
            }
        }
    }

    private fun reservedSignal(actor:AndroidOriginalPreparedUpdate) {
        requireMain()
        if(nativeActor!==actor)return
        val terminal=actor.observedTerminal()
        if(terminal!=null) {
            if(terminal.status==OriginalInstallCallbackParser.Terminal.Success) {
                if(!retired)show(View.Status(Message.ReopenToVerify))
            } else if(!terminalAttempted) {
                terminalAttempted=true
                if(!retired)show(View.Busy(Action.InstallCleanup))
                val started=actor.startTerminalRecovery(cleanupScope){done->
                    requireMain()
                    if(nativeActor!==actor)return@startTerminalRecovery
                    val exactRoot=crossUpdate?.root
                    if(done&&exactRoot!=null&&releaseCross(exactRoot,false)) {
                        nativeActor=null;holder=null
                        terminalAttempted=false;continueAttempted=false
                        callbackJob?.cancel();callbackJob=null
                        if(!retired)show(View.Status(Message.InstallNotCompleted))
                    } else if(!retired)show(View.Status(Message.InstallHeld))
                }
                if(!started&&!retired)show(View.Status(Message.InstallHeld))
            }
            return
        }
        if(retired||terminalAttempted)return
        val offer=if(!continueAttempted&&foregroundAllowed())actor.pendingOffer() else null
        val displayed=_view.value
        if(offer!=null) {
            if((displayed as? View.Pending)?.offer!==offer)show(View.Pending(offer))
        } else if(displayed is View.Pending || displayed is View.Status && displayed.message==Message.ReopenToVerify)
            show(View.Reserved())
    }

    /** One explicit current pending action, never automatic. */
    fun continueInstall(expected:View.Pending,activity:MainActivity):Boolean {
        requireMain()
        val context=app?:return false
        if(retired||_view.value!==expected||continueAttempted||!installationAllowed()||
            !resumed(activity,context)||_view.value!==expected)return false
        val actor=nativeActor?:return false
        val exactRoot=crossUpdate?.root?:return false
        if(!ownsCross(exactRoot))return false
        continueAttempted=true
        val result=actor.continueInstall(activity,expected.offer)
        if(!retired&&_view.value===expected)show(if(result==AndroidOriginalPreparedUpdate.ContinueResult.LaunchReturned)
            View.Reserved() else View.Status(Message.InstallHeld))
        return result==AndroidOriginalPreparedUpdate.ContinueResult.LaunchReturned
    }

    /** Explicit exact Ready discard; new Check requires fresh later click. */
    fun discardReady(expected:View.Ready):Boolean {
        requireMain()
        if(!admit(expected)) return false
        val current=retained ?: return false
        if(current.accepted==null) return false
        c1.invalidate()
        current.accepted=null
        return cleanup(current,Message.Cancelled)
    }

    /** Invalidate logical owner BEFORE cancelling actual exact Job; independent
     * completion drains old physical result even if the screen is disposed. */
    fun retire() {
        requireMain()
        if(retired) return
        retired=true
        foregroundCurrent=null
        installationCurrent=null
        c1.invalidate()
        val root=holder
        val pending=active
        if(root!=null) {
            val worker=process.retire(root)
            val handle=pending?.handle
            if(worker!=null && worker.kind==OriginalUpdateProcessSession.Kind.Operation &&
                handle?.worker===worker && !worker.hasCommitReservation()) handle.cancel()
        }
        (nativeActor?:pending?.actor?.get())?.retireRegisteredUi()
        show(View.Retired())
        if(active==null&&nativeActor==null) retained?.let { cleanup(it,Message.Cancelled) }
    }

    private fun foregroundAllowed():Boolean =
        !retired&&(foregroundCurrent?.invoke()==true)&&!retired

    private fun admit(expected:View):Boolean =
        !retired && manualReleaseAttempt==null && active==null && _view.value===expected && !process.isQuarantined() &&
            !process.isCommitRiskHeld() && !process.isStatusCapabilityHeld() && foregroundAllowed() &&
            !retired && manualReleaseAttempt==null && active==null && _view.value===expected && !process.isQuarantined() &&
            !process.isCommitRiskHeld() && !process.isStatusCapabilityHeld()

    private fun nativeSupported(context:Context):Boolean =
        Build.VERSION.SDK_INT==34&&context.packageName=="cn.levanll.stoveside"&&
            AndroidOriginalArchiveInspector.knownOwnPackage(context)

    private fun resumed(activity:MainActivity,context:Context):Boolean =
        Looper.myLooper()===Looper.getMainLooper()&&nativeSupported(context)&&
            activity.applicationContext===context&&activity.packageName=="cn.levanll.stoveside"&&
            !activity.isFinishing&&!activity.isDestroyed&&activity.lifecycle.currentState==Lifecycle.State.RESUMED

    private fun show(state:View) { _view.value=state }

    private fun launch(op:Operation,kind:OriginalUpdateProcessSession.Kind,scope:CoroutineScope,
        block:suspend(OriginalUpdateProcessSession.Worker)->Unit):Boolean {
        requireMain()
        check(active==null)
        active=op
        if(ownsCross(op.holder))runtime?.publishOriginalUpdateStatus()
        if(!retired) show(View.Busy(op.action))
        // Reentrant observer may retire during Busy publication before attach.
        if(active!==op || kind==OriginalUpdateProcessSession.Kind.Operation && !foregroundAllowed()) {
            if(active===op) {
                active=null
                if(!retired)retire()
                else if(kind==OriginalUpdateProcessSession.Kind.Operation&&nativeActor==null)
                    retained?.let{cleanup(it,Message.Cancelled)}
            }
            // No Worker was attached by this branch. Recovery uncertainty
            // remains a startup hold; an exact retained source still drains.
            if(op.action==Action.Restart&&ownsCross(op.holder)) {
                restartActor=null
                if(!releaseCross(op.holder,false))process.quarantineUnbound()
            }
            return false
        }
        val handle=try {
            if(op.action==Action.Install) {
                val exact=crossUpdate?:error("Missing cross-feature admission")
                val bridge=runtime?:error("Missing actual backup runtime")
                check(exact.root===op.holder&&bridge.ownsOriginalUpdate(exact.owner))
                process.launchWithCommitAdmission(op.holder,scope,block,
                    {nativeReserve->bridge.reserveOriginalUpdateCommit(exact.owner,nativeReserve)},
                    {report->drained(op,report)})
            }else process.launch(op.holder,kind,scope,block,{ report -> drained(op,report) })
        } catch(t:Throwable) {
            if(active===op) active=null
            process.quarantineUnbound()
            if(!retired) show(View.Status(Message.Unavailable))
            if(t !is Exception) throw t
            return false
        }
        if(handle==null) {
            if(active===op)active=null
            val physical=retained
            if(kind==OriginalUpdateProcessSession.Kind.Operation&&physical!=null&&nativeActor==null&&
                !process.isCommitRiskHeld()&&!process.isQuarantined())cleanup(physical,Message.Unavailable)
            else {
                if(op.action==Action.Restart&&ownsCross(op.holder)&&
                    !process.isQuarantined()&&!process.isCommitRiskHeld()&&!process.isStatusCapabilityHeld()) {
                    restartActor=null
                    if(!releaseCross(op.holder,false))process.quarantineUnbound()
                }
                if(!retired)show(View.Status(Message.Unavailable))
            }
            return false
        }
        if(active===op) {
            op.handle=handle
            // Root may have retired synchronously during registered completion.
            if(retired && kind==OriginalUpdateProcessSession.Kind.Operation && !handle.worker.hasCommitReservation()) handle.cancel()
        } else handle.cancel() // exact old returned Job only
        return true
    }

    private fun drained(op:Operation,report:OriginalUpdateProcessSession.Drained) {
        requireMain()
        if(active!==op || report.worker.ticket!==op.holder ||
            op.handle?.let { it.worker!==report.worker }==true) {
            // Actual physical result cannot be routed to a replacement operation.
            process.quarantineUnbound();return
        }
        active=null
        val payload=op.payload.getAndSet(null)
        when(op.action) {
            Action.Check -> finishCheck(op,report,payload as? Payload.Checked)
            Action.Download -> finishDownload(op,report,payload as? Payload.Downloaded)
            Action.Cleanup -> finishCleanup(report)
            Action.Restart -> finishRestart(op,report,payload as? Payload.Restarted)
            Action.RestartCleanup -> finishRestartCleanup(report)
            Action.Install -> finishInstall(op,report)
            Action.InstallCleanup -> finishInstallCleanup(report)
        }
    }

    private fun current(op:Operation,report:OriginalUpdateProcessSession.Drained):Boolean =
        !retired && report.publish && report.completion==OriginalUpdateProcessSession.Completion.Completed &&
            process.isLive(op.holder) && foregroundAllowed() && !retired && process.isLive(op.holder)

    private fun finishCheck(op:Operation,report:OriginalUpdateProcessSession.Drained,payload:Payload.Checked?) {
        if(report.retained) {
            process.quarantineUnbound()
            c1.invalidate()
            if(!retired) show(View.Status(Message.Unavailable))
            return
        }
        if(!current(op,report) || payload==null) {
            c1.invalidate()
            if(!retired) show(View.Status(if(process.isQuarantined()) Message.Unavailable
                else if(report.completion==OriginalUpdateProcessSession.Completion.Cancelled) Message.Cancelled
                else Message.CheckFailed))
            return
        }
        val result=payload.result
        if(result is OriginalUpdateCheckProtocol.Result.Verified) {
            val offer=allowed(c1.publishOffer(payload.check,result))
            if(offer!=null) {
                show(View.Offer(offer,result.descriptor.versionName,plainNotes(result.descriptor.notes)))
                return
            }
        }
        c1.invalidate()
        val message=when(result) {
            OriginalUpdateCheckProtocol.Result.UpToDate -> Message.Current
            OriginalUpdateCheckProtocol.Result.NoNewerRelease -> Message.NoNewer
            else -> Message.CheckFailed
        }
        show(View.Status(message))
    }

    private fun finishDownload(op:Operation,report:OriginalUpdateProcessSession.Drained,payload:Payload.Downloaded?) {
        val owned=payload?.owned
        if(owned==null) {
            if(report.retained) process.quarantineUnbound()
            c1.invalidate()
            if(!retired) show(View.Status(if(process.isQuarantined()) Message.Unavailable
                else if(report.completion==OriginalUpdateProcessSession.Completion.Cancelled) Message.Cancelled
                else Message.DownloadFailed))
            return
        }
        // Keep exact ownership even when Main admission is stale/denied.
        val physical=Retained(owned)
        retained=physical
        if(!report.retained || process.isQuarantined()) {
            process.quarantineUnbound()
            c1.invalidate()
            if(!retired) show(View.Status(Message.Unavailable))
            return
        }
        if(current(op,report) && payload?.download===owned.ticket) {
            val verified=owned.verified
            val accepted=try {
                allowed(c1.acceptDownload(owned.ticket,backend.pin(),verified.installed,verified.archive,verified.file))
            } catch(t:Throwable) {
                if(t !is Exception) {
                    process.quarantineUnbound()
                    throw t
                }
                null
            }
            if(accepted!=null) {
                physical.accepted=accepted
                show(View.Ready(checkNotNull(verified.archive.versionName),checkNotNull(verified.archive.versionCode)))
                return
            }
        }
        c1.invalidate()
        // Failed/stale/cancelled publication never drops the retained file.
        cleanup(physical,Message.DownloadFailed)
    }

    private var cleanupMessage=Message.Cancelled
    private fun cleanup(physical:Retained,message:Message):Boolean {
        requireMain()
        if(retained!==physical || active!=null) return false
        val root=holder ?: return false
        physical.accepted=null
        cleanupMessage=message
        val op=Operation(Action.Cleanup,root)
        return launch(op,OriginalUpdateProcessSession.Kind.Cleanup,cleanupScope) { worker ->
            physical.owned.dispose(worker)
        }.also { started ->
            if(!started && retained===physical) {
                process.quarantineUnbound()
                if(!retired) show(View.Status(Message.Unavailable))
            }
        }
    }

    private fun finishCleanup(report:OriginalUpdateProcessSession.Drained) {
        if(report.retained || process.isQuarantined()) {
            process.quarantineUnbound()
            if(!retired) show(View.Status(Message.Unavailable))
            return
        }
        retained=null
        if(crossUpdate!=null&&(!process.consumeCleanDrain(report,report.worker)||!releaseCross(report.worker.ticket,false))) {
            process.quarantineUnbound()
            if(!retired)show(View.Status(Message.InstallHeld))
            return
        }
        if(!retired) {
            show(View.Status(if(report.completion==OriginalUpdateProcessSession.Completion.Completed)
                cleanupMessage else Message.Cancelled))
        }
    }

    private fun <T> allowed(result:OriginalEligibility<T>):T?=
        (result as? OriginalEligibility.Allowed<T>)?.value

    /** Plain bounded display only; never interpret release notes as instructions/links. */
    private fun plainNotes(notes:String):String=buildString(minOf(notes.length,8192)) {
        val count=if(notes.length>8192 && notes[8191].isHighSurrogate() && notes[8192].isLowSurrogate()) 8191 else minOf(notes.length,8192)
        for(c in notes.take(count)) {
            append(when {
                c=='\n' -> c
                c=='\t' -> ' '
                c.isISOControl() || Character.getType(c)==Character.FORMAT.toInt() -> '\uFFFD'
                else -> c
            })
        }
    }
}

/** Narrow view allowlist; resource and lifecycle proof are separate. */
internal fun manualReleaseViewEligible(view:OriginalUpdateAssembly.View):Boolean =
    view is OriginalUpdateAssembly.View.Idle ||
        view is OriginalUpdateAssembly.View.Status &&
        (view.message==OriginalUpdateAssembly.Message.CheckFailed || view.message==OriginalUpdateAssembly.Message.Unavailable)
