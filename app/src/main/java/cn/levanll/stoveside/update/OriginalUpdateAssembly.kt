package cn.levanll.stoveside.update

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

/**
 * Inactive original Check/Download assembly. No Settings caller, package
 * installation, permission UI, timer/backup or automatic update. Actual
 * Android backend binds existing B2/C1/C2/C3 and structured process owner.
 * Later exact install continuation must consume the same retained Ready.
 */
internal class OriginalUpdateAssembly(
    private val process:OriginalUpdateProcessSession,
    private val backend:OriginalUpdateBackend,
    private val version:String,
    private val operationScope:CoroutineScope,
    private val cleanupScope:CoroutineScope,
    private val requireMain:()->Unit,
    private val main:CoroutineDispatcher=Dispatchers.Main.immediate,
) {
    enum class Action { Check, Download, Cleanup }
    enum class Message { Current, NoNewer, CheckFailed, DownloadFailed, Cancelled, Unavailable }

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
        class Status internal constructor(val message:Message):View
        class Retired internal constructor():View
    }
    private sealed interface Payload {
        class Checked(val check:OriginalArchiveEligibilityOwner.Check,
            val result:OriginalUpdateCheckProtocol.Result):Payload
        class Downloaded(val download:OriginalArchiveEligibilityOwner.Download?,
            val owned:OriginalUpdateBackend.Owned?):Payload
    }
    private class Operation(val action:Action,val holder:OriginalUpdateProcessSession.Ticket) {
        val payload=AtomicReference<Payload?>(null)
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

    /** Explicit check only. Ready file must be explicitly discarded first. */
    fun check(expected:View):Boolean {
        requireMain()
        if(!admit(expected) || retained!=null) return false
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

    /** Explicit exact current verified newer offer, not a raw URL. */
    fun download(expected:View.Offer):Boolean {
        requireMain()
        if(!admit(expected) || retained!=null) return false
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
        c1.invalidate()
        val root=holder
        val pending=active
        if(root!=null) {
            val worker=process.retire(root)
            val handle=pending?.handle
            if(worker!=null && worker.kind==OriginalUpdateProcessSession.Kind.Operation &&
                handle?.worker===worker) handle.cancel()
        }
        show(View.Retired())
        if(active==null) retained?.let { cleanup(it,Message.Cancelled) }
    }

    private fun admit(expected:View):Boolean =
        !retired && active==null && _view.value===expected && !process.isQuarantined()

    private fun show(state:View) { _view.value=state }

    private fun launch(op:Operation,kind:OriginalUpdateProcessSession.Kind,scope:CoroutineScope,
        block:suspend(OriginalUpdateProcessSession.Worker)->Unit):Boolean {
        requireMain()
        check(active==null)
        active=op
        if(!retired) show(View.Busy(op.action))
        // Reentrant observer may retire during Busy publication before attach.
        if(active!==op || retired && kind==OriginalUpdateProcessSession.Kind.Operation) {
            if(active===op) active=null
            return false
        }
        val handle=try {
            process.launch(op.holder,kind,scope,block,{ report -> drained(op,report) })
        } catch(t:Throwable) {
            if(active===op) active=null
            process.quarantineUnbound()
            if(!retired) show(View.Status(Message.Unavailable))
            if(t !is Exception) throw t
            return false
        }
        if(handle==null) {
            if(active===op) active=null
            if(!retired) show(View.Status(Message.Unavailable))
            return false
        }
        if(active===op) {
            op.handle=handle
            // Root may have retired synchronously during registered completion.
            if(retired && kind==OriginalUpdateProcessSession.Kind.Operation) handle.cancel()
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
        }
    }

    private fun current(op:Operation,report:OriginalUpdateProcessSession.Drained):Boolean =
        !retired && report.publish && report.completion==OriginalUpdateProcessSession.Completion.Completed &&
            process.isLive(op.holder)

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
