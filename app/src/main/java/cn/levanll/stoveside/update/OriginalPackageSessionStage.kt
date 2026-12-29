package cn.levanll.stoveside.update

import android.content.Context
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.SystemClock
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Inactive PackageInstaller staging and exact commit boundary. No actual caller,
 * user prompt, permission setting, callback registration or UI integration.
 * Future exact C3 accepted receipt supplies the anchored source; never a path.
 * A prepared session is not consent or an install permit.
 */
internal class OriginalPackageSessionStage(
    private val bytes: Long,
    private val sha256: String,
    private val checkpoint: () -> Unit,
    private val source: () -> InputStream,
    private val onUnconfirmed: () -> Unit,
    private val port: Port,
    private val commitInspector:AndroidOriginalArchiveInspector?=null,
) {
    enum class PreparedIdentity { Exact, Unsupported, ChangedOrUnknown }

    interface Port {
        /** If this throws, allocation identity is unknown: no enumeration/retry. */
        fun create(bytes: Long): Int
        fun open(id: Int): Session
        /** Fresh positive native full prepared-session identity before and after readback. */
        fun preparedIdentity(id:Int):PreparedIdentity
        fun abandon(id: Int)
        fun absent(id: Int): Boolean
        /** Post-reserve passive exact known-ID absence, never abandon. */
        fun terminalAbsent(id:Int,terminalCheckpoint:()->Unit):Boolean=false
    }

    interface Session : Closeable {
        val id: Int
        fun openWriter(bytes: Long): OutputStream
        fun fsync(output: OutputStream)
        fun names(): Array<String>
        fun openReader(): InputStream
    }

    /** Only the actual native Session implementation supplies this boundary. */
    internal interface CommitSession:Session {
        fun commit(sender:IntentSender,worker:OriginalUpdateProcessSession.Worker)
    }
    enum class CommitResult { NotAdmitted, HeldWithoutRequest, RequestReturned, RequestOutcomeUnknown }

    /** Exact stage-local physical witness, independent of a typed return or
     * logical cancellation. No global cleanup/terminal/commit authority. */
    sealed interface PhysicalDisposition {
        data object NoAttempt:PhysicalDisposition
        data object NoAllocation:PhysicalDisposition
        data object Acquiring:PhysicalDisposition
        class Retained internal constructor(val prepared:Prepared):PhysicalDisposition
        data class Cleared(val knownSessionId:Int):PhysicalDisposition
        data object Unconfirmed:PhysicalDisposition
        data class CommitRisk(val knownSessionId:Int,val closeUnconfirmed:Boolean):PhysicalDisposition
        data object Unavailable:PhysicalDisposition
    }

    class Prepared internal constructor(val sessionId: Int,val bytes: Long,val sha256: String)
    /** Fresh bounded independent readback, not a commit/install permit. */
    class FreshReadback internal constructor(internal val prepared:Prepared,internal val ordinal:Int)
    sealed interface Result {
        class Ready(val prepared: Prepared): Result
        data class Rejected(val cleanupVerified: Boolean): Result
        data class Discarded(val cleanupVerified: Boolean): Result
        data object NotAdmitted: Result
    }

    private val gate = AtomicBoolean(false)
    private var attempted = false
    private var unknown = false
    private var id: Int? = null
    private var session: Session? = null
    private var prepared: Prepared? = null
    private var sourceIdentity:InputStream?=null
    private val readbackIdentities=ArrayList<InputStream>(3)
    private var recheckCount=0
    private var recheckFailed=false
    private var lastFresh:FreshReadback?=null
    private var commitAdmissionAttempted=false
    private var physical:PhysicalDisposition=PhysicalDisposition.NoAttempt

    private fun requireSafe(ok:Boolean) {
        if (!ok) throw IOException("Original install session refused")
    }

    /** Actual exact stage readback even after ordinary/CE/fatal return path.
     * Busy is unavailable, never assumed cleared. */
    internal fun physicalDisposition():PhysicalDisposition {
        if(!gate.compareAndSet(false,true))return PhysicalDisposition.Unavailable
        try {return physical} finally {gate.set(false)}
    }

    /** Read-only exact post-reserve known Session absence. Current
     * irreversible stage close uncertainty can never become terminal proof. */
    internal fun verifyTerminalAbsence(id:Int,terminalCheckpoint:()->Unit):Boolean {
        if(!gate.compareAndSet(false,true))return false
        try {
            val current=physical as? PhysicalDisposition.CommitRisk?:return false
            if(current.knownSessionId!=id||current.closeUnconfirmed||id<=0)return false
            terminalCheckpoint()
            val absent=port.terminalAbsent(id,terminalCheckpoint)
            terminalCheckpoint()
            return absent&&physical===current
        } finally {gate.set(false)}
    }

    fun prepare(): Result {
        if (!gate.compareAndSet(false,true)) return Result.NotAdmitted
        try {
            if (attempted) return Result.NotAdmitted
            attempted = true
            physical=PhysicalDisposition.NoAllocation
            try {
                checkpoint()
                requireSafe(bytes in 1L..OriginalReleaseMetadata.MAX_APK_BYTES && DIGEST.matches(sha256))
                // The actual create may allocate even if it subsequently throws.
                physical=PhysicalDisposition.Acquiring
                val created = try { port.create(bytes) } catch (t:Throwable) { throw markUnconfirmed(t) }
                if (created <= 0) throw markUnconfirmed(IOException("Original session identity unavailable"))
                id = created
                checkpoint()
                val opened = try { port.open(created) } catch (t:Throwable) { throw markUnconfirmed(t) }
                // A mismatched handle is not authority to close a foreign
                // session. Quarantine and clean only the exact created ID.
                val observedId = try { opened.id } catch (t:Throwable) { throw markUnconfirmed(t) }
                if (observedId != created) throw markUnconfirmed(IOException("Original session handle mismatch"))
                session = opened // retain exact handle before owner callback
                checkpoint()
                val input = try { source() } catch (t:Throwable) { throw markUnconfirmed(t) }
                sourceIdentity=input
                withClose(input) {
                    checkpoint()
                    val output = try { opened.openWriter(bytes) }
                        catch (t:Throwable) { throw markUnconfirmed(t) }
                    withClose(output) {
                        checkpoint()
                        copyExact(input,output)
                        checkpoint()
                        opened.fsync(output)
                        checkpoint()
                    }
                }
                checkpoint()
                exactNames(opened)
                val readback = try { opened.openReader() } catch (t:Throwable) { throw markUnconfirmed(t) }
                // A trusted platform port must return an independent stream, never
                // the prior source (which has already had its sole close).
                if (readback === input) throw markUnconfirmed(IOException("Original session readback reused"))
                withClose(readback) {
                    readbackIdentities.add(readback)
                    checkpoint()
                    copyExact(readback,null)
                }
                exactNames(opened)
                checkpoint()
                val ready=Prepared(created,bytes,sha256)
                prepared=ready
                physical=PhysicalDisposition.Retained(ready)
                return Result.Ready(ready)
            } catch (t:Throwable) {
                return reject(t,true)
            }
        } finally { gate.set(false) }
    }

    private fun requirePreparedIdentity(current:Prepared) {
        val observed=try { port.preparedIdentity(current.sessionId) } catch(t:Throwable) {
            session=null
            throw markUnconfirmed(t)
        }
        when(observed) {
            PreparedIdentity.Exact->Unit
            PreparedIdentity.Unsupported->throw IOException("Original session full identity unsupported")
            PreparedIdentity.ChangedOrUnknown->{
                session=null
                throw markUnconfirmed(IOException("Original session identity changed"))
            }
        }
    }

    /** Read-only full current prepared identity for the exact retained
     * status-capability actor. No stream, write, abandon or commit. */
    internal fun exactPreparedForStatus(current:Prepared):Boolean {
        if(!gate.compareAndSet(false,true))return false
        try {
            if(prepared!==current||unknown||recheckFailed||id!=current.sessionId)return false
            checkpoint()
            val opened=session?:return false
            val observed=try { opened.id } catch(t:Throwable) {session=null;throw markUnconfirmed(t)}
            if(observed!=current.sessionId) {
                session=null;throw markUnconfirmed(IOException("Original session handle mismatch"))
            }
            requirePreparedIdentity(current)
            checkpoint()
            return true
        } catch(t:Throwable) {
            if(t is CancellationException||t !is Exception)throw t
            return false
        } finally { gate.set(false) }
    }

    /** Exact current prepared handle, independent closed staged-byte readback.
     * At most two deliberate fresh checks: source retirement and future final
     * admission. Any failed attempt blocks later fresh checks; no retry.
     * No abandonment/commit or source-file mutation here. Caller retains
     * exact cleanup responsibility for prepared Session. */
    internal fun recheckPrepared(current:Prepared):FreshReadback? {
        if(!gate.compareAndSet(false,true))return null
        try {
            if(prepared!==current||recheckFailed||recheckCount>=2||unknown)return null
            recheckCount++
            try {
                checkpoint()
                if(id!=current.sessionId)throw markUnconfirmed(IOException("Original session identity unavailable"))
                val opened=session?:throw markUnconfirmed(IOException("Original session handle unavailable"))
                val observedId=try { opened.id } catch(t:Throwable) {
                    // Previously exact handle can no longer be independently
                    // identified. Never guess a close of an uncertain handle.
                    session=null
                    throw markUnconfirmed(t)
                }
                if(observedId!=current.sessionId) {
                    session=null
                    throw markUnconfirmed(IOException("Original session handle mismatch"))
                }
                checkpoint()
                requirePreparedIdentity(current)
                checkpoint()
                exactNames(opened)
                val input=try { opened.openReader() } catch(t:Throwable) {throw markUnconfirmed(t)}
                if(input===sourceIdentity || readbackIdentities.any { it===input })
                    throw markUnconfirmed(IOException("Original session readback reused"))
                // Retain exact fresh stream identity before checkpoint. Any
                // later failure still owes it one actual close.
                withClose(input) { readbackIdentities.add(input);checkpoint();copyExact(input,null) }
                exactNames(opened)
                checkpoint()
                requirePreparedIdentity(current)
                checkpoint()
                return FreshReadback(current,recheckCount).also { lastFresh=it }
            } catch(t:Throwable) {
                recheckFailed=true
                if(t is CancellationException || t !is Exception)throw t
                return null
            }
        } finally { gate.set(false) }
    }

    /**
     * Exact final reread and native identity, after actual durable receipt and
     * consent checks in the inspector. No raw external sender is accepted.
     * The Worker reservation must occur in its exact actual Job.
     * If reservation wins, even a failed final availability check retains risk;
     * detach from abandon BEFORE the single actual request, then close the exact
     * handle once. Neither a synchronous return nor throw proves installation.
     */
    internal suspend fun requestCommit(current:Prepared,fresh:FreshReadback,
        worker:OriginalUpdateProcessSession.Worker,
        taken:AndroidOriginalCommitStatusSender.Taken):CommitResult {
        if(!gate.compareAndSet(false,true))return CommitResult.NotAdmitted
        try {
            if(prepared!==current||lastFresh!==fresh||fresh.prepared!==current||fresh.ordinal!=2||
                unknown||recheckFailed||commitAdmissionAttempted||commitInspector==null)
                return CommitResult.NotAdmitted
            commitAdmissionAttempted=true
            checkpoint()
            val opened=session as? CommitSession ?:return CommitResult.NotAdmitted
            if(id!=current.sessionId)return CommitResult.NotAdmitted
            val observed=try { opened.id } catch(t:Throwable) {
                session=null;throw markUnconfirmed(t)
            }
            if(observed!=current.sessionId) {
                session=null;throw markUnconfirmed(IOException("Original session handle mismatch"))
            }
            val request={opened.commit(taken.sender,worker)}
            val close={opened.close()}
            val closeUnknown:(Throwable)->Throwable={t->markUnconfirmed(t)}
            checkpoint()
            requirePreparedIdentity(current)
            checkpoint()
            if(!commitInspector.finalCommitIdentity(this,current,fresh,worker,taken))return CommitResult.NotAdmitted
            val admitted=worker.reserveIrreversibleCommit()
            if(!worker.hasCommitReservation())return CommitResult.NotAdmitted
            // No external callback/suspension/checkpoint after reservation before
            // the potential native commit. Even false after CAS is held.
            physical=PhysicalDisposition.CommitRisk(current.sessionId,false)
            id=null;session=null;prepared=null;lastFresh=null
            sourceIdentity=null;readbackIdentities.clear()
            return finishReserved(admitted,request,close,closeUnknown)
        } finally { gate.set(false) }
    }

    /** Exact prepared session only; cleanup allowed after revocation, no path or retry. */
    fun discard(current:Prepared): Result {
        if (!gate.compareAndSet(false,true)) return Result.NotAdmitted
        try {
            if (prepared !== current) return Result.NotAdmitted
            val result=reject(IOException("Original session retired"),false)
            return Result.Discarded(result.cleanupVerified)
        } finally { gate.set(false) }
    }

    private fun exactNames(opened:Session) {
        checkpoint()
        val names=opened.names()
        requireSafe(names.size==1 && names[0]=="base.apk")
        checkpoint()
    }

    private fun copyExact(input:InputStream,output:OutputStream?) {
        val buffer=ByteArray(8192)
        val digest=MessageDigest.getInstance("SHA-256")
        var count=0L
        while (true) {
            checkpoint()
            val requested=minOf(buffer.size.toLong(),bytes-count+1L).toInt()
            val n=input.read(buffer,0,requested)
            checkpoint()
            if (n == -1) break
            requireSafe(n in 1..requested && n.toLong() <= bytes-count)
            digest.update(buffer,0,n)
            if (output != null) {
                checkpoint()
                output.write(buffer,0,n)
                checkpoint()
            }
            count += n
        }
        requireSafe(count==bytes && hex(digest.digest())==sha256)
        checkpoint()
    }

    private fun <T:Closeable> withClose(resource:T,block:()->Unit) {
        var failure:Throwable?=null
        try { block() } catch (t:Throwable) { failure=t }
        try { resource.close() } catch (t:Throwable) {
            val previous=failure
            failure=markUnconfirmed(if(previous==null)t else merge(previous,t))
        }
        try { checkpoint() } catch (stale:Throwable) {
            failure=failure?.let { merge(it,stale) } ?: stale
        }
        failure?.let { throw it }
    }

    private fun reject(t:Throwable,recheckOwner:Boolean): Result.Rejected {
        val ownedId=id
        val opened=session
        // Detach exact refs before the only cleanup attempt.
        id=null;session=null;prepared=null;lastFresh=null
        sourceIdentity=null;readbackIdentities.clear()
        var failure=t
        if (opened != null) {
            try { opened.close() }
            catch (close:Throwable) { failure=markUnconfirmed(merge(failure,close)) }
        }
        if (ownedId != null) {
            // Known exact created session ID only. No getMySessions enumeration,
            // no abandon by a foreign/opened handle identity, no retry.
            try {
                port.abandon(ownedId)
                if (!port.absent(ownedId)) throw IOException("Original session cleanup unconfirmed")
            } catch (cleanup:Throwable) { failure=markUnconfirmed(merge(failure,cleanup)) }
        }
        // The physical proof precedes a final logical checkpoint/throw. A
        // canceled owner cannot erase exact known absence, nor unknown cleanup
        // be converted to clean by a later callback.
        physical=if(unknown)PhysicalDisposition.Unconfirmed
            else if(ownedId!=null)PhysicalDisposition.Cleared(ownedId)
            else PhysicalDisposition.NoAllocation
        if (recheckOwner) try { checkpoint() } catch (stale:Throwable) { failure=merge(failure,stale) }
        if (failure is CancellationException || failure !is Exception) throw failure
        return Result.Rejected(!unknown)
    }

    private fun markUnconfirmed(t:Throwable):Throwable {
        val risk=physical as? PhysicalDisposition.CommitRisk
        physical=if(risk!=null)PhysicalDisposition.CommitRisk(risk.knownSessionId,true)
            else PhysicalDisposition.Unconfirmed
        if (unknown) return t
        unknown=true
        return try { onUnconfirmed();t } catch (notification:Throwable) { merge(t,notification) }
    }

    private fun priority(t:Throwable)=when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun merge(first:Throwable,next:Throwable):Throwable {
        if (first===next) return first
        return if (priority(next)>priority(first)) { next.addSuppressed(first);next }
        else { first.addSuppressed(next);first }
    }

    internal companion object {
        /** Pure effect-order seam used only after reservation and exact detach.
         * No abandonment/retry; any close failure marks sticky uncertainty.
         * CE/fatal survives actual close, ordinary request throw is unknown. */
        internal fun finishReserved(admitted:Boolean,request:()->Unit,close:()->Unit,
            onCloseUnknown:(Throwable)->Throwable):CommitResult {
            var failure:Throwable?=null
            if(admitted)try { request() } catch(t:Throwable) { failure=t }
            try { close() } catch(t:Throwable) {
                val observed=try { onCloseUnknown(t) } catch(signal:Throwable) { combine(t,signal) }
                failure=failure?.let { combine(it,observed) } ?: observed
            }
            val terminal=failure
            if(terminal is CancellationException||terminal!=null&&terminal !is Exception)throw checkNotNull(terminal)
            return if(!admitted) CommitResult.HeldWithoutRequest
                else if(terminal!=null) CommitResult.RequestOutcomeUnknown else CommitResult.RequestReturned
        }
        private fun priorityOf(t:Throwable)=when {
            t !is Exception->3;t is CancellationException->2;else->1
        }
        private fun combine(first:Throwable,next:Throwable):Throwable {
            if(first===next)return first
            return if(priorityOf(next)>priorityOf(first)){next.addSuppressed(first);next}
            else {first.addSuppressed(next);first}
        }
        private val DIGEST=Regex("[0-9a-f]{64}")
        private const val HEX="0123456789abcdef"
        private fun hex(data:ByteArray):String=buildString(data.size*2) {
            for (b in data) { val u=b.toInt() and 255;append(HEX[u ushr 4]);append(HEX[u and 15]) }
        }
    }
}

/**
 * Actual public Android PackageInstaller port. The known own .debug package
 * is permitted only for isolated stage/hash/abandon diagnostics; production
 * C3 acceptance still requires exact original package/signature/nondebug.
 * Exact native commit is dormant behind the reviewed final stage gate.
 */
internal class AndroidOriginalPackageSessionPort(context:Context,
    private val productionAllocation:AndroidOriginalInstallFenceStore.AllocationAdmission?=null,
): OriginalPackageSessionStage.Port {
    private val app=context.applicationContext
    private val installer=app.packageManager.packageInstaller
    private var attempted=false
    private var ownedId:Int?=null
    private var opened=false
    private var abandoned=false
    private var expectedBytes:Long?=null
    private var initialWitness:SessionWitness?=null
    private var witnessFailure:Throwable?=null

    private data class SessionWitness(val id:Int,val created:Long,val pkg:String,val installer:String,
        val uid:Int,val user:android.os.UserHandle,val size:Long,val mode:Int,val userAction:Int)

    // Full public immutable witness available on API34. Older APIs retain
    // strict immediate absence checks; do not wait on partial identity.
    @androidx.annotation.RequiresApi(34)
    private fun fullWitness(info:PackageInstaller.SessionInfo,id:Int,requireUnsealed:Boolean,
        allowCommitted:Boolean=false):SessionWitness {
        val pkg=info.appPackageName
        val owner=info.installerPackageName
        check(info.sessionId==id && info.createdMillis>0L && pkg==app.packageName &&
            owner==app.packageName && info.installerUid==android.os.Process.myUid() &&
            info.user==android.os.Process.myUserHandle() && (!requireUnsealed || !info.isSealed) &&
            info.size==expectedBytes && info.mode==PackageInstaller.SessionParams.MODE_FULL_INSTALL &&
            info.requireUserAction==PackageInstaller.SessionParams.USER_ACTION_REQUIRED &&
            (allowCommitted || !info.isCommitted) && !info.isMultiPackage && !info.isStaged)
        return SessionWitness(id,info.createdMillis,checkNotNull(pkg),checkNotNull(owner),
            info.installerUid,info.user,info.size,info.mode,info.requireUserAction)
    }


    override fun create(bytes:Long):Int {
        check(!attempted && AndroidOriginalArchiveInspector.knownOwnPackage(app) &&
            app.applicationInfo.uid==android.os.Process.myUid() &&
            bytes in 1L..OriginalReleaseMetadata.MAX_APK_BYTES)
        attempted=true
        val original=app.packageName=="cn.levanll.stoveside"
        if(original)check(Build.VERSION.SDK_INT==34&&productionAllocation!=null)
        else check(app.packageName=="cn.levanll.stoveside.debug"&&productionAllocation==null)
        val params=PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(bytes)
            if (Build.VERSION.SDK_INT >= 31)
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
        // No hidden downgrade flag, preapproval, silent installer/device-owner
        // or multi-package configuration. Future commit separately reviewed.
        // Exact durable production Claim readback is consumed immediately before
        // the sole allocation. Debug diagnostic port retains its prior behavior.
        if(original) {
            val admission=checkNotNull(productionAllocation)
            check(admission.beforeCreate(bytes))
            admission.normalCheckpoint() // after durable Claim readback, immediately before create
        }
        val id=installer.createSession(params)
        check(id>0)
        ownedId=id // retain positive actual ID BEFORE any marker/witness callback
        expectedBytes=bytes
        if(original) {
            try { checkNotNull(productionAllocation).recordKnown(id) }
            catch(t:Throwable) {
                // Return the exact created ID to the stage even when durable Known
                // cannot be confirmed. No native witness/open or guessed abandon.
                witnessFailure=t
                return id
            }
        }
        if(Build.VERSION.SDK_INT>=34) {
            // Keep exact allocated ID visible to the stage even if this
            // subsequent observation throws. No open or guessed abandon when
            // immutable initial witness could not be established.
            try { initialWitness=fullWitness(checkNotNull(installer.getSessionInfo(id)),id,requireUnsealed=true) }
            catch(t:Throwable) { witnessFailure=t }
        }
        return id
    }

    override fun open(id:Int):OriginalPackageSessionStage.Session {
        check(ownedId==id && !opened && !abandoned)
        if(Build.VERSION.SDK_INT>=34) {
            witnessFailure?.let { throw it }
            val before=checkNotNull(initialWitness)
            check(fullWitness(checkNotNull(installer.getSessionInfo(id)),id,requireUnsealed=true)==before)
        }
        productionAllocation?.normalCheckpoint()
        opened=true
        val exactId=id
        val native=installer.openSession(exactId)
        try { return object:OriginalPackageSessionStage.CommitSession {
            override val id=exactId
            private val closed=AtomicBoolean(false)
            private val commitAttempted=AtomicBoolean(false)
            override fun openWriter(bytes:Long):OutputStream {
                check(!closed.get())
                productionAllocation?.normalCheckpoint()
                return native.openWrite("base.apk",0L,bytes)
            }
            override fun fsync(output:OutputStream) {
                check(!closed.get());productionAllocation?.normalCheckpoint();native.fsync(output)
            }
            override fun names():Array<String> {
                check(!closed.get());return native.names
            }
            override fun openReader():InputStream {
                check(!closed.get());return native.openRead("base.apk")
            }
            override fun commit(sender:IntentSender,worker:OriginalUpdateProcessSession.Worker) {
                check(!closed.get()&&worker.hasCommitReservation()&&app.packageName=="cn.levanll.stoveside"&&Build.VERSION.SDK_INT==34&&
                    commitAttempted.compareAndSet(false,true))
                native.commit(sender)
            }
            override fun close() { if (closed.compareAndSet(false,true)) native.close() }
        } } catch (t:Throwable) {
            // Returned native object is already owned; wrapper allocation
            // failure still owes its single actual close attempt.
            try { native.close() } catch (close:Throwable) {
                if (close !== t) {
                    fun priority(e:Throwable)=when {
                        e !is Exception -> 3
                        e is CancellationException -> 2
                        else -> 1
                    }
                    if (priority(close)>priority(t)) { close.addSuppressed(t);throw close }
                    t.addSuppressed(close)
                }
            }
            throw t
        }
    }

    override fun preparedIdentity(id:Int):OriginalPackageSessionStage.PreparedIdentity {
        check(ownedId==id && opened && !abandoned)
        // New source-retirement/commit prerequisites require full positive
        // immutable SessionInfo. No weaker fallback on older APIs.
        if(Build.VERSION.SDK_INT<34)return OriginalPackageSessionStage.PreparedIdentity.Unsupported
        witnessFailure?.let { throw it }
        val before=initialWitness?:return OriginalPackageSessionStage.PreparedIdentity.ChangedOrUnknown
        val info=installer.getSessionInfo(id)?:return OriginalPackageSessionStage.PreparedIdentity.ChangedOrUnknown
        return if(fullWitness(info,id,requireUnsealed=true)==before)
            OriginalPackageSessionStage.PreparedIdentity.Exact
        else OriginalPackageSessionStage.PreparedIdentity.ChangedOrUnknown
    }

    override fun abandon(id:Int) {
        check(ownedId==id && !abandoned)
        if(Build.VERSION.SDK_INT>=34) {
            witnessFailure?.let { throw it }
            val before=checkNotNull(initialWitness)
            val current=fullWitness(checkNotNull(installer.getSessionInfo(id)),id,requireUnsealed=true)
            check(current==before)
        }
        abandoned=true
        installer.abandonSession(id)
    }

    override fun absent(id:Int):Boolean {
        check(ownedId==id && abandoned)
        val before=if(Build.VERSION.SDK_INT>=34) checkNotNull(initialWitness) else null
        return OriginalSessionAbsence.settle(before!=null,SystemClock::elapsedRealtime,{ Thread.sleep(it) }) {
            val info=installer.getSessionInfo(id)
            when {
                info==null -> OriginalSessionAbsence.Observation.Absent
                Build.VERSION.SDK_INT>=34 && before!=null && fullWitness(info,id,requireUnsealed=false)==before ->
                    OriginalSessionAbsence.Observation.PresentExact
                else -> OriginalSessionAbsence.Observation.ChangedOrUnknown
            }
        }
    }
    override fun terminalAbsent(id:Int,terminalCheckpoint:()->Unit):Boolean {
        if(Build.VERSION.SDK_INT!=34||app.packageName!="cn.levanll.stoveside"||
            ownedId!=id||!opened||abandoned)return false
        witnessFailure?.let {throw it}
        val before=initialWitness?:return false
        fun <T> checked(effect:()->T):T {
            terminalCheckpoint()
            val result=try{effect()}catch(t:Throwable){
                try{terminalCheckpoint()}catch(late:Throwable){
                    if(t===late)throw t
                    fun priority(x:Throwable)=when{x !is Exception->3;x is CancellationException->2;else->1}
                    if(priority(late)>priority(t)){late.addSuppressed(t);throw late}
                    t.addSuppressed(late)
                }
                throw t
            }
            terminalCheckpoint()
            return result
        }
        return OriginalSessionAbsence.settle(true,
            {checked{SystemClock.elapsedRealtime()}},
            {delay->checked{Thread.sleep(delay)}}) {
            val info=checked{installer.getSessionInfo(id)}
            when {
                info==null->OriginalSessionAbsence.Observation.Absent
                fullWitness(info,id,requireUnsealed=false,allowCommitted=true)==before->
                    OriginalSessionAbsence.Observation.PresentExact
                else->OriginalSessionAbsence.Observation.ChangedOrUnknown
            }
        }
    }

}
