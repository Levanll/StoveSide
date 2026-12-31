package cn.levanll.stoveside.update

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Exact storage witness brackets every terminal status mutation and the
 * final authority/removal boundary. Witness failures remain terminal. */
internal object OriginalTerminalAnchorBoundary {
    fun <T> effect(witness:()->Unit,body:()->T):T {
        witness()
        val value=try{body()}catch(t:Throwable){
            try{witness()}catch(late:Throwable){
                if(t===late)throw t
                fun priority(x:Throwable)=when{x !is Exception->3;x is CancellationException->2;else->1}
                if(priority(late)>priority(t)){late.addSuppressed(t);throw late}
                t.addSuppressed(late)
            }
            throw t
        }
        witness()
        return value
    }
}

/**
 * Inactive private marker store; no updater/Settings/Session caller.
 * Trusted future integration supplies actual exact terminal authority. Native
 * store never treats disk state as Session/commit/aggregate cleanup authority.
 * Same UID hostile concurrent path writers are outside the trust boundary.
 */
internal class AndroidOriginalInstallFenceStore(
    context:Context,
    private val process:OriginalUpdateProcessSession,
    private val terminalAuthority:TerminalAuthority,
) {
    private val app=context.applicationContext
    private val uid=Process.myUid()
    private val cloexec=if(Build.VERSION.SDK_INT>=27) OsConstants.O_CLOEXEC else 0

    /** Trusted future exact composite terminal bridge, not a disk/Boolean proof.
     * No production implementation/caller until actual handoff integration. */
    internal fun interface TerminalAuthority {
        fun grant(receipt:Receipt,worker:OriginalUpdateProcessSession.Worker):TerminalGrant?
    }
    internal class TerminalGrant internal constructor(
        internal val receipt:Receipt,internal val worker:OriginalUpdateProcessSession.Worker,
    )

    /** Actual consumed fixed-slot marker and exact terminal status proof.
     * Constructible copies are not the Lease's private retained reference. */
    internal class TerminalRelease internal constructor(
        internal val owner:Lease,
        internal val worker:OriginalUpdateProcessSession.Worker,
        internal val admission:OriginalInstallCallbackRegistry.TerminalAdmission,
    )

    internal class Receipt internal constructor(
        val observation:OriginalInstallFenceWire.Observation,
        internal val owner:Lease,
        records:List<Record?>,
    ) {
        internal val records:List<Record?> = java.util.Collections.unmodifiableList(records.toList())
        companion object {
            internal fun mint(owner:Lease,records:List<Record?>):Receipt {
                val b=records.map { it?.bytes }
                return Receipt(OriginalInstallFenceWire.observe(b[0],b[1],b[2],b[3]),owner,records)
            }
        }
    }

    /** Referential actual current Claim lease admission. This report is not
     * standalone authority: every effect verifies the Lease's private exact
     * admission, worker and latest receipt. Known ID is retained before disk
     * write and is never guessed, overwritten or retried. */
    internal class AllocationAdmission internal constructor(
        internal val owner:Lease,internal val worker:OriginalUpdateProcessSession.Worker,
        internal val receipt:Receipt,internal val claim:OriginalInstallFenceWire.Claim,
    ) {
        internal fun beforeCreate(bytes:Long):Boolean=owner.claimAllocationCreate(this,bytes)
        internal fun normalCheckpoint()=owner.allocationNormalCheckpoint(this)
        internal fun recordKnown(id:Int):Receipt=owner.writeKnownAfterAllocation(this,id)
        internal fun knownReceipt(id:Int):Receipt=owner.allocationKnownReceipt(this,id)
        /** Historical exact successful Known write/readback reference, even
         * after the old worker drains. No claim of current disk state. */
        internal fun retainedKnownReceipt():Receipt?=owner.retainedAllocationKnown(this)
    }

    /** Actual durable Ready admission to one process callback registration.
     * The Lease retains its exact private reference; neither a copied receipt
     * nor a fabricated admission can register a platform status capability. */
    internal class StatusAdmission internal constructor(
        internal val owner:Lease,internal val worker:OriginalUpdateProcessSession.Worker,
        internal val address:OriginalInstallCallbackParser.Address,
        internal val receipt:Receipt,
    ) {
        private val registrationClaimed=AtomicBoolean(false)
        internal fun claimOnce():Boolean=registrationClaimed.compareAndSet(false,true)
        internal fun claimRegistration():Boolean=owner.claimStatusRegistration(this)
    }

    internal data class Node(val dev:Long,val ino:Long)
    internal class Record(val node:Node,bytes:ByteArray) {
        private val raw=bytes.copyOf()
        val bytes:ByteArray get()=raw.copyOf()
        fun same(other:Record?)=other!=null && node==other.node && raw.contentEquals(other.raw)
    }
    private enum class Slot(val fileName:String) {
        Claim("claim-v1"),Known("known-v1"),Ready("ready-v1"),Commit("commit-attempted-v1")
    }
    private data class Dir(val file:File,val node:Node,val fd:FileDescriptor)

    /** Exact global per-process marker lease across all instances and roots. */
    internal inner class Lease internal constructor(
        private val ticket:OriginalUpdateProcessSession.Ticket,
        private val preparationConsent:Pair<OriginalArchiveEligibilityOwner.CommitConsent,OriginalArchiveEligibilityOwner.Accepted>?=null,
    ) {
        private val busy=AtomicBoolean(false)
        private var thread:Thread?=null
        private var boundWorker:OriginalUpdateProcessSession.Worker?=null
        private var normal=false
        private var normalConsentRequired=false
        @Volatile private var uncertain=false
        private var preexisting=false
        private var claimWritten=false
        private var allocationAttempted=false
        private var allocationAdmission:AllocationAdmission?=null
        private var allocationCreateClaimed=false
        private var allocationKnownId:Int?=null
        @Volatile private var allocationKnown:Receipt?=null
        private var statusAdmissionAttempted=false
        private val statusAdmission=AtomicReference<StatusAdmission?>(null)
        private var commitAdmissionAttempted=false
        private var last:Receipt?=null
        private var restartObserved=false
        private var reservedTerminalObserved=false
        private var restartReceipt:Receipt?=null
        @Volatile private var consumed=false
        @Volatile private var releaseWorker:OriginalUpdateProcessSession.Worker?=null
        @Volatile private var terminalRelease:TerminalRelease?=null
        @Volatile private var terminalReleased=false

        private fun safe(ok:Boolean) { if(!ok)throw IOException("Original update fence unavailable") }
        private fun ownerCheck() {
            val worker=boundWorker
            safe(active.get()===this && !consumed && !uncertain &&
                thread===Thread.currentThread() && worker!=null &&
                worker.ticket===ticket && worker.belongsTo(process) && worker.isPhysicallyAttached())
            val current=checkNotNull(worker)
            if(current.kind==OriginalUpdateProcessSession.Kind.TerminalCleanup) {
                current.terminalSynchronousCheckpoint(checkNotNull(current.terminalAdmission()))
            } else if(normal) {
                current.checkpoint()
                if(normalConsentRequired)requirePreparationConsent()
            }
        }
        private fun requirePreparationConsent() {
            preparationConsent?.let { (consent,accepted)->consent.requireLive(accepted) }
        }
        private fun markUnknown(worker:OriginalUpdateProcessSession.Worker) {
            uncertain=true;worker.unconfirmed()
        }

        private fun <T> effect(worker:OriginalUpdateProcessSession.Worker,cleanup:Boolean,
            requireConsent:Boolean=true,body:()->T):T {
            if(active.get()!==this || worker.ticket!==ticket || !worker.belongsTo(process) || !worker.isPhysicallyAttached())
                throw CancellationException("Original update fence owner unavailable")
            if(!busy.compareAndSet(false,true)) {
                uncertain=true // sticky even if the reentrant caller catches the error
                worker.unconfirmed()
                throw IOException("Original update fence already active")
            }
            thread=Thread.currentThread();boundWorker=worker;normal=!cleanup;normalConsentRequired=!cleanup&&requireConsent
            try {
                ownerCheck()
                if(!cleanup) safe(worker.kind==OriginalUpdateProcessSession.Kind.Operation)
                return body()
            } catch(t:Throwable) {
                // Fail closed across actual worker drain and root recreation;
                // do not release physical lease merely because callback threw.
                markUnknown(worker);throw t
            } finally {
                normal=false;normalConsentRequired=false;boundWorker=null;thread=null;busy.set(false)
            }
        }

        private fun <T> call(body:()->T):T {
            ownerCheck()
            val result=try { body() } catch(t:Throwable) {
                try { ownerCheck() } catch(late:Throwable) {throw merge(t,late)}
                throw t
            }
            ownerCheck()
            return result
        }

        private fun node(s:StructStat)=Node(s.st_dev,s.st_ino)
        private fun directory(s:StructStat)=OsConstants.S_ISDIR(s.st_mode)&&s.st_uid==uid&&
            (s.st_mode and 0x002)==0 && ((s.st_mode and 0x010)==0 || s.st_gid==uid)
        private fun dedicated(s:StructStat)=directory(s)&&(s.st_mode and 0x1ff)==0x1c0
        private fun regular(s:StructStat)=OsConstants.S_ISREG(s.st_mode)&&s.st_uid==uid&&
            s.st_nlink==1L&&(s.st_mode and 0x1ff)==0x180&&
            s.st_size in 0L..OriginalInstallFenceWire.MAX_SLOT_BYTES.toLong()

        private fun lstatOrAbsent(file:File):StructStat? = try { call { Os.lstat(file.path) } }
            catch(e:ErrnoException) { if(e.errno==OsConstants.ENOENT)null else throw e }

        private fun openDir(file:File,expected:StructStat,dirs:MutableList<Dir>,privateMode:Boolean):Dir {
            safe(if(privateMode)dedicated(expected) else directory(expected))
            ownerCheck()
            // Retain newly acquired descriptor before any later checkpoint.
            val fd=Os.open(file.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                OsConstants.O_NOFOLLOW or cloexec,0)
            val root=try { Dir(file,node(expected),fd).also { dirs.add(it) } }
            catch(t:Throwable) { closeOnce(fd,t);throw t }
            ownerCheck()
            val own=call { Os.fstat(fd) };val path=call { Os.lstat(file.path) }
            safe(node(own)==root.node&&node(path)==root.node&&directory(own)&&directory(path))
            if(privateMode)safe(dedicated(own)&&dedicated(path))
            return root
        }

        private fun rootsExact(dirs:List<Dir>) {
            for((index,d) in dirs.withIndex()) {
                val actual=call { Os.fstat(d.fd) };val path=call { Os.lstat(d.file.path) }
                safe(node(actual)==d.node&&node(path)==d.node&&directory(actual)&&directory(path))
                if(index==2)safe(dedicated(actual)&&dedicated(path))
            }
        }

        private fun <T> withRoots(create:Boolean,body:(List<Dir>,File?)->T):T {
            ownerCheck()
            safe(AndroidOriginalArchiveInspector.knownOwnPackage(app)&&
                app.applicationInfo.uid==uid&&!app.isDeviceProtectedStorage)
            val roots=ArrayList<Dir>(3)
            var primary:Throwable?=null
            try {
                val data=File(app.applicationInfo.dataDir).absoluteFile
                val dataStat=call { Os.lstat(data.path) }
                safe(directory(dataStat))
                val canonicalData=call { data.canonicalFile }
                safe(node(call { Os.lstat(canonicalData.path) })==node(dataStat))
                openDir(data,dataStat,roots,false)
                // Framework getter can initialize its own standard directory;
                // never create the dedicated marker directory in observation.
                val backup=call { app.noBackupFilesDir.absoluteFile }
                safe(backup.parentFile==data && backup.name=="no_backup")
                val backupStat=call { Os.lstat(backup.path) }
                safe(directory(backupStat)&&call { backup.canonicalFile.parentFile }==canonicalData)
                val backupDir=openDir(backup,backupStat,roots,false)
                val child=File(backup,"stoveside-original-install-fence-v1")
                rootsExact(roots)
                var found=lstatOrAbsent(child)
                if(found==null && create) {
                    // Exclusive fixed directory; no chmod or deletion of existing root.
                    try { call { Os.mkdir(child.path,0x1c0) } }
                    catch(e:ErrnoException) { if(e.errno!=OsConstants.EEXIST)throw e }
                    found=lstatOrAbsent(child)
                    safe(found!=null)
                }
                if(found==null) {
                    rootsExact(roots);safe(lstatOrAbsent(child)==null)
                    val value=body(roots,null)
                    rootsExact(roots);safe(lstatOrAbsent(child)==null)
                    return value
                }
                safe(dedicated(found)&&call { child.canonicalFile.parentFile }==call { backup.canonicalFile })
                val marker=openDir(child,found,roots,true)
                rootsExact(roots)
                if(create) {
                    call { Os.fsync(marker.fd) }
                    call { Os.fsync(backupDir.fd) }
                    call { Os.fsync(roots[0].fd) }
                    rootsExact(roots)
                }
                return body(roots,child)
            } catch(t:Throwable) { primary=t;throw t }
            finally {
                var failure=primary
                // Owned exact descriptors only; once each, even revoked.
                for(root in roots.asReversed()) try { Os.close(root.fd) }
                catch(t:Throwable) { failure=failure?.let { merge(it,t) }?:t }
                if(failure!=null && failure!==primary)throw checkNotNull(failure)
            }
        }

        private fun file(root:File,slot:Slot)=File(root,slot.fileName)

        private fun exactRecord(fd:FileDescriptor,path:File,expected:Node,dirs:List<Dir>):StructStat {
            rootsExact(dirs)
            val own=call { Os.fstat(fd) };val observed=call { Os.lstat(path.path) }
            safe(regular(own)&&regular(observed)&&node(own)==expected&&node(observed)==expected&&
                own.st_size==observed.st_size)
            return own
        }
        private fun readExact(fd:FileDescriptor,path:File,expected:Node,dirs:List<Dir>):ByteArray {
            val before=exactRecord(fd,path,expected,dirs)
            safe(before.st_size in 1L..OriginalInstallFenceWire.MAX_SLOT_BYTES.toLong())
            safe(call { Os.lseek(fd,0L,OsConstants.SEEK_SET) }==0L)
            val out=ByteArray(OriginalInstallFenceWire.MAX_SLOT_BYTES+1)
            var n=0
            while(n<out.size) {
                val got=call { Os.read(fd,out,n,out.size-n) }
                safe(got in 0..(out.size-n))
                if(got==0)break
                n+=got
            }
            safe(n==before.st_size.toInt()&&n<=OriginalInstallFenceWire.MAX_SLOT_BYTES)
            val after=exactRecord(fd,path,expected,dirs)
            safe(after.st_size==before.st_size)
            return out.copyOf(n)
        }

        private fun readSlot(root:File,slot:Slot,dirs:List<Dir>):Record? {
            val path=file(root,slot)
            rootsExact(dirs)
            val stat=lstatOrAbsent(path)?:return null
            safe(regular(stat))
            ownerCheck()
            val fd=Os.open(path.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                OsConstants.O_NOFOLLOW or cloexec,0)
            var primary:Throwable?=null
            try {
                ownerCheck()
                val result=Record(node(stat),readExact(fd,path,node(stat),dirs))
                return result
            } catch(t:Throwable) { primary=t;throw t }
            finally { closeOnce(fd,primary) }
        }

        private fun snapshot(dirs:List<Dir>,root:File?):Receipt {
            val records=if(root==null)List<Record?>(4){null} else Slot.entries.map { readSlot(root,it,dirs) }
            if(root!=null)for((index,slot) in Slot.entries.withIndex()) {
                val current=readSlot(root,slot,dirs);val old=records[index]
                safe(if(old==null)current==null else old.same(current))
            }
            rootsExact(dirs)
            val receipt=Receipt.mint(this,records)
            if(!claimWritten && receipt.observation!=OriginalInstallFenceWire.Observation.NoSlotsObserved)
                preexisting=true // sticky even if the path later disappears
            return receipt
        }

        fun observe(worker:OriginalUpdateProcessSession.Worker):Receipt=effect(worker,false) {
            withRoots(false) { dirs,root -> snapshot(dirs,root) }.also { last=it }
        }

        private fun same(a:Receipt,b:Receipt):Boolean =
            a.owner===this&&b.owner===this&&a.records.indices.all { i->
                val x=a.records[i];val y=b.records[i];if(x==null)y==null else x.same(y)
            }

        private fun writeExclusive(root:File,slot:Slot,bytes:ByteArray,dirs:List<Dir>) {
            safe(bytes.size in 1..OriginalInstallFenceWire.MAX_SLOT_BYTES)
            val path=file(root,slot);rootsExact(dirs);safe(lstatOrAbsent(path)==null)
            ownerCheck()
            var writer:FileDescriptor?=Os.open(path.path,OsConstants.O_CREAT or OsConstants.O_EXCL or
                OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or cloexec,0x180)
            var anchor:FileDescriptor?=null
            var primary:Throwable?=null
            try {
                ownerCheck()
                val write=checkNotNull(writer)
                val stat=call { Os.fstat(write) };safe(regular(stat)&&stat.st_size==0L)
                val identity=node(stat);exactRecord(write,path,identity,dirs)
                ownerCheck()
                val read=Os.open(path.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                    OsConstants.O_NOFOLLOW or cloexec,0)
                anchor=read
                ownerCheck()
                exactRecord(read,path,identity,dirs)
                var offset=0
                while(offset<bytes.size) {
                    val n=call { Os.write(write,bytes,offset,bytes.size-offset) }
                    safe(n in 1..(bytes.size-offset));offset+=n
                }
                call { Os.fsync(write) }
                safe(exactRecord(write,path,identity,dirs).st_size==bytes.size.toLong())
                safe(readExact(read,path,identity,dirs).contentEquals(bytes))
                // Retain RO inode anchor throughout close, directory sync and
                // final exact bytes/path/root observation. No closed-FD proof.
                exactRecord(write,path,identity,dirs)
                exactRecord(read,path,identity,dirs)
                ownerCheck();writer=null;Os.close(write);ownerCheck()
                call { Os.fsync(dirs.last().fd) }
                safe(readExact(read,path,identity,dirs).contentEquals(bytes))
                rootsExact(dirs)
            } catch(t:Throwable) { primary=t;throw t }
            finally {
                var failure=primary
                writer?.let { try { Os.close(it) } catch(t:Throwable){failure=failure?.let { old->merge(old,t) }?:t} }
                anchor?.let { try { Os.close(it) } catch(t:Throwable){failure=failure?.let { old->merge(old,t) }?:t} }
                if(failure!=null&&failure!==primary)throw checkNotNull(failure)
            }
        }

        private fun append(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,slot:Slot,bytes:ByteArray?,
            allocation:AllocationAdmission?=null,knownId:Int?=null):Receipt =
            effect(worker,allocation!=null) {
                // Exact Known identity must be recorded even if cancellation
                // arrived after actual create; this does not authorize new allocation.
                safe(expected===last&&expected.owner===this&&!preexisting&&bytes!=null)
                val exact=checkNotNull(bytes)
                if(slot==Slot.Known&&allocationAttempted) {
                    safe(allocation!=null&&allocationAdmission===allocation&&allocation.worker===worker&&
                        allocation.owner===this&&allocation.receipt===expected&&allocationCreateClaimed&&
                        allocationKnownId==null&&knownId!=null&&knownId>0)
                    allocationKnownId=checkNotNull(knownId) // exact actual positive ID before disk write
                } else safe(allocation==null&&knownId==null)
                safe(if(slot==Slot.Claim)!claimWritten&&
                    expected.observation==OriginalInstallFenceWire.Observation.NoSlotsObserved
                    else claimWritten)
                val result=withRoots(slot==Slot.Claim) { dirs,root->
                    val marker=checkNotNull(root)
                    val before=snapshot(dirs,marker)
                    safe(!preexisting&&same(before,expected))
                    val incoming=before.records.map { it?.bytes }.toMutableList()
                    safe(incoming[slot.ordinal]==null)
                    incoming[slot.ordinal]=exact
                    val parsed=OriginalInstallFenceWire.observe(incoming[0],incoming[1],incoming[2],incoming[3])
                    val stage=(parsed as? OriginalInstallFenceWire.Observation.Held)?.stage
                    safe(stage==when(slot) {
                        Slot.Claim->OriginalInstallFenceWire.Stage.ClaimOnly
                        Slot.Known->OriginalInstallFenceWire.Stage.Known
                        Slot.Ready->OriginalInstallFenceWire.Stage.ReadySourceCleared
                        Slot.Commit->OriginalInstallFenceWire.Stage.CommitAttempted
                    })
                    writeExclusive(marker,slot,exact,dirs)
                    if(slot==Slot.Claim)claimWritten=true // durable write, before observation
                    val after=snapshot(dirs,marker)
                    safe(after.observation==parsed&&after.records[slot.ordinal]?.bytes?.contentEquals(exact)==true)
                    for(i in before.records.indices)if(i!=slot.ordinal) {
                        val old=before.records[i];val fresh=after.records[i]
                        safe(if(old==null)fresh==null else old.same(fresh))
                    }
                    after
                }
                last=result
                if(allocation!=null)allocationKnown=result
                result
            }

        fun writeClaim(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,value:OriginalInstallFenceWire.Claim)=
            append(worker,expected,Slot.Claim,OriginalInstallFenceWire.encodeClaim(value))
        fun writeKnown(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,value:OriginalInstallFenceWire.Known)=
            append(worker,expected,Slot.Known,OriginalInstallFenceWire.encodeKnown(value))
        fun writeReady(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,value:OriginalInstallFenceWire.Ready)=
            append(worker,expected,Slot.Ready,OriginalInstallFenceWire.encodeReady(value))
        fun writeCommitAttempted(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,value:OriginalInstallFenceWire.CommitAttempted)=
            append(worker,expected,Slot.Commit,OriginalInstallFenceWire.encodeCommit(value))

        /** Admit exact live ClaimOnly receipt against actual fixed-slot readback
         * before any Session allocation. Never use a preexisting disk marker. */
        internal fun beginSessionAllocation(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,
            claim:OriginalInstallFenceWire.Claim):AllocationAdmission =
            effect(worker,false) {
                safe(!allocationAttempted&&claimWritten&&!preexisting&&expected===last&&expected.owner===this)
                allocationAttempted=true
                val held=expected.observation as? OriginalInstallFenceWire.Observation.Held
                safe(held!=null&&held.stage==OriginalInstallFenceWire.Stage.ClaimOnly&&held.claim==claim&&held.known==null)
                withRoots(false) { dirs,root->safe(same(snapshot(dirs,checkNotNull(root)),expected)) }
                ownerCheck()
                AllocationAdmission(this,worker,expected,claim).also { allocationAdmission=it }
            }

        /** The concrete production port consumes this immediately before its
         * one createSession call. A forged/replayed admission cannot allocate. */
        internal fun claimAllocationCreate(admission:AllocationAdmission,bytes:Long):Boolean =
            effect(admission.worker,false) {
                safe(allocationAdmission===admission&&admission.owner===this&&
                    !allocationCreateClaimed&&allocationKnownId==null&&
                    admission.receipt===last&&bytes==admission.claim.size)
                allocationCreateClaimed=true
                withRoots(false) { dirs,root->safe(same(snapshot(dirs,checkNotNull(root)),admission.receipt)) }
                ownerCheck()
                true
            }

        /** Exact originating actual Worker and live C1 after the durable
         * Claim readback and immediately before native create/open or write.
         * Mandatory Known recording/close/abandon do not use this guard. */
        internal fun allocationNormalCheckpoint(admission:AllocationAdmission) {
            safe(active.get()===this&&!uncertain&&!consumed&&allocationAdmission===admission&&
                admission.owner===this&&allocationCreateClaimed&&admission.worker.isPhysicallyAttached())
            admission.worker.checkpoint()
            requirePreparationConsent()
        }

        /** Actual returned positive Session ID only, then durable exact Known.
         * A generic writeKnown cannot bypass a live production allocation. */
        internal fun writeKnownAfterAllocation(admission:AllocationAdmission,id:Int):Receipt =
            append(admission.worker,admission.receipt,Slot.Known,
                OriginalInstallFenceWire.encodeKnown(OriginalInstallFenceWire.Known(admission.claim.token,id)),
                allocation=admission,knownId=id)

        /** Referential report for the exact original actor, not standalone
         * mutation/cleanup authority. Only successful Known readback is returned. */
        internal fun allocationKnownReceipt(admission:AllocationAdmission,id:Int):Receipt =
            effect(admission.worker,false) {
                safe(allocationAdmission===admission&&admission.owner===this&&allocationKnownId==id)
                val result=checkNotNull(allocationKnown)
                safe(result===last)
                withRoots(false) { dirs,root->safe(same(snapshot(dirs,checkNotNull(root)),result)) }
                ownerCheck()
                result
            }

        internal fun retainedAllocationKnown(admission:AllocationAdmission):Receipt? {
            val result=allocationKnown?:return null // volatile publication before exact lineage fields
            return if(allocationAdmission===admission&&admission.owner===this&&active.get()===this&&!consumed)result else null
        }

        /** Exact current durable Ready and actual production Known lineage.
         * Read only; no PendingIntent acquisition or callback registration yet. */
        internal fun admitStatusAfterReady(worker:OriginalUpdateProcessSession.Worker,known:Receipt,
            expected:Receipt):StatusAdmission =
            effect(worker,false) {
                safe(!statusAdmissionAttempted&&!preexisting&&expected===last&&expected.owner===this&&
                    allocationKnown===known&&known.owner===this&&allocationKnownId!=null)
                statusAdmissionAttempted=true
                val held=expected.observation as? OriginalInstallFenceWire.Observation.Held
                val prior=known.observation as? OriginalInstallFenceWire.Observation.Held
                safe(held!=null&&held.stage==OriginalInstallFenceWire.Stage.ReadySourceCleared&&
                    prior!=null&&prior.stage==OriginalInstallFenceWire.Stage.Known&&
                    held.claim==prior.claim&&held.known==prior.known&&held.known?.sessionId==allocationKnownId)
                val exact=checkNotNull(held)
                val address=checkNotNull(OriginalInstallCallbackParser.Address.create("cn.levanll.stoveside",
                    checkNotNull(exact.known).sessionId,exact.claim.token))
                withRoots(false) { dirs,root->safe(same(snapshot(dirs,checkNotNull(root)),expected)) }
                ownerCheck()
                StatusAdmission(this,worker,address,expected).also { safe(statusAdmission.compareAndSet(null,it)) }
            }

        /** Main registration is a referential handoff of the actual worker's
         * readback, not a second disk effect or a constructible Boolean proof. */
        internal fun claimStatusRegistration(admission:StatusAdmission):Boolean {
            if(statusAdmission.get()!==admission||admission.owner!==this||active.get()!==this||uncertain||consumed||
                !admission.worker.isPhysicallyAttached())return false
            admission.worker.checkpoint();requirePreparationConsent()
            if(!admission.claimOnce())return false
            admission.worker.checkpoint();requirePreparationConsent()
            return true
        }

        /** Exact live receipt and durable readback, consumed once before final reservation.
         * No disk mutation or terminal/installer authority. A copied receipt is not admitted. */
        internal fun consumeCommitAdmission(worker:OriginalUpdateProcessSession.Worker,expected:Receipt,
            claim:OriginalInstallFenceWire.Claim,sessionId:Int):Boolean =
            // This exact existing final readback follows actual C1 one-use claim.
            // Its independent Worker and durable lineage checks remain unchanged.
            effect(worker,false,requireConsent=false) {
                safe(!commitAdmissionAttempted&&claimWritten&&!preexisting&&expected===last&&
                    expected.owner===this)
                commitAdmissionAttempted=true
                val held=expected.observation as? OriginalInstallFenceWire.Observation.Held
                safe(held!=null&&held.stage==OriginalInstallFenceWire.Stage.CommitAttempted&&held.claim==claim&&
                    held.known?.sessionId==sessionId)
                withRoots(false) { dirs,root->safe(same(snapshot(dirs,checkNotNull(root)),expected)) }
                ownerCheck()
                true
            }

        private fun detachedExact(fd:FileDescriptor,path:File,record:Record,dirs:List<Dir>) {
            rootsExact(dirs)
            val expected=record.bytes
            fun witness() {
                val stat=call { Os.fstat(fd) }
                safe(node(stat)==record.node&&OsConstants.S_ISREG(stat.st_mode)&&stat.st_uid==uid&&
                    (stat.st_mode and 0x1ff)==0x180&&stat.st_nlink==0L&&
                    stat.st_size==expected.size.toLong()&&lstatOrAbsent(path)==null)
            }
            witness()
            safe(call { Os.lseek(fd,0L,OsConstants.SEEK_SET) }==0L)
            val actual=ByteArray(expected.size+1)
            var count=0
            while(count<actual.size) {
                val n=call { Os.read(fd,actual,count,actual.size-count) }
                safe(n in 0..(actual.size-count))
                if(n==0)break
                count+=n
            }
            safe(count==expected.size&&actual.copyOf(count).contentEquals(expected))
            witness();rootsExact(dirs)
        }

        private fun removeExact(root:File,slot:Slot,record:Record,dirs:List<Dir>) {
            val path=file(root,slot);rootsExact(dirs)
            ownerCheck()
            val fd=Os.open(path.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or cloexec,0)
            var primary:Throwable?=null
            try {
                ownerCheck()
                safe(readExact(fd,path,record.node,dirs).contentEquals(record.bytes))
                exactRecord(fd,path,record.node,dirs)
                call { Os.remove(path.path) }
                val after=call { Os.fstat(fd) }
                safe(node(after)==record.node&&OsConstants.S_ISREG(after.st_mode)&&after.st_uid==uid&&
                    after.st_nlink==0L&&lstatOrAbsent(path)==null)
                call { Os.fsync(dirs.last().fd) }
                detachedExact(fd,path,record,dirs)
            } catch(t:Throwable){primary=t;throw t}
            finally { closeOnce(fd,primary) }
        }

        /** Native exact storage cleanup only; future composite terminal authority required.
         * No automatic restart reconciliation, caller/Session mutation or aggregate clear. */
        private fun removeTerminalSlots(dirs:List<Dir>,marker:File,expected:Receipt) {
            val remaining=expected.records.toMutableList()
            for(slot in Slot.entries.asReversed()) {
                remaining[slot.ordinal]?.let { removeExact(marker,slot,it,dirs) }
                remaining[slot.ordinal]=null
                for(checkSlot in Slot.entries) {
                    val original=remaining[checkSlot.ordinal];val current=readSlot(marker,checkSlot,dirs)
                    safe(if(original==null)current==null else original.same(current))
                }
            }
            safe(snapshot(dirs,marker).observation==OriginalInstallFenceWire.Observation.NoSlotsObserved)
        }

        fun clearExactTerminal(worker:OriginalUpdateProcessSession.Worker,expected:Receipt):Boolean =
            effect(worker,true) {
                safe(worker.kind!=OriginalUpdateProcessSession.Kind.TerminalCleanup&&expected===last&&
                    expected.owner===this&&expected.observation is OriginalInstallFenceWire.Observation.Held&&
                    restartReceipt!==expected)
                val grant=terminalAuthority.grant(expected,worker)
                ownerCheck()
                safe(grant!=null&&grant.receipt===expected&&grant.worker===worker)
                withRoots(false) { dirs,root->
                    val marker=checkNotNull(root)
                    safe(same(snapshot(dirs,marker),expected))
                    removeTerminalSlots(dirs,marker,expected)
                }
                last=null;consumed=true;releaseWorker=worker
                true
            }

        /**
         * Reserved terminal non-success only. The commit receipt identifies
         * this private process-exclusive lease and nonce, not a descriptor
         * retained from commit time. From the first terminal observation keep
         * the actual root and every fixed record read-only fd until exact
         * removal/readback and mandatory close. No re-open or unanchored PI
         * cancellation, no ordinary cleanup authority.
         */
        internal fun clearExactReservedTerminal(worker:OriginalUpdateProcessSession.Worker,
            expected:Receipt,admission:OriginalInstallCallbackRegistry.TerminalAdmission,
            beforeClear:(()->Unit)->Boolean):Boolean = effect(worker,true) {
            safe(worker.kind==OriginalUpdateProcessSession.Kind.TerminalCleanup&&
                worker.terminalAdmission()===admission&&!reservedTerminalObserved&&
                expected===last&&expected.owner===this&&claimWritten&&!preexisting&&restartReceipt!==expected&&
                (expected.observation as? OriginalInstallFenceWire.Observation.Held)?.stage==
                    OriginalInstallFenceWire.Stage.CommitAttempted)
            reservedTerminalObserved=true
            withRoots(false){dirs,root->
                val marker=checkNotNull(root)
                val captured=dirs.map{it.node}
                safe(captured.size==3&&expected.records.all{it!=null})
                val anchors=ArrayList<Triple<Slot,Record,FileDescriptor>>(4)
                val ownedFds=ArrayList<FileDescriptor>(4)
                var primary:Throwable?=null
                try {
                    for(slot in Slot.entries) {
                        rootsExact(dirs)
                        val path=file(marker,slot)
                        val record=checkNotNull(expected.records[slot.ordinal])
                        val stat=checkNotNull(lstatOrAbsent(path))
                        safe(regular(stat)&&node(stat)==record.node)
                        ownerCheck()
                        val fd=Os.open(path.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                            OsConstants.O_NOFOLLOW or cloexec,0)
                        ownedFds.add(fd)
                        val pinned=call{Os.fstat(fd)}
                        safe(regular(pinned)&&node(pinned)==record.node&&
                            readExact(fd,path,record.node,dirs).contentEquals(record.bytes))
                        anchors.add(Triple(slot,record,fd))
                    }
                    val removed=mutableSetOf<Slot>()
                    fun witness() {
                        ownerCheck();rootsExact(dirs)
                        safe(restartRootsMatch(captured,dirs.map{it.node})&&anchors.size==4)
                        for((slot,record,fd) in anchors) {
                            val path=file(marker,slot)
                            if(slot in removed)detachedExact(fd,path,record,dirs)
                            else safe(readExact(fd,path,record.node,dirs).contentEquals(record.bytes))
                        }
                        ownerCheck()
                    }
                    safe(OriginalTerminalAnchorBoundary.effect(::witness){beforeClear(::witness)})
                    val grant=OriginalTerminalAnchorBoundary.effect(::witness){terminalAuthority.grant(expected,worker)}
                    safe(grant!=null&&grant.receipt===expected&&grant.worker===worker)
                    // Remove only with the exact same retained fd; no path
                    // reopen after the anchored status effect or authority.
                    for((slot,record,fd) in anchors.asReversed()) {
                        witness()
                        val path=file(marker,slot)
                        exactRecord(fd,path,record.node,dirs)
                        call{Os.remove(path.path)}
                        removed.add(slot)
                        call{Os.fsync(dirs.last().fd)}
                        witness()
                    }
                    safe(removed.size==4)
                    witness()
                } catch(t:Throwable){primary=t;throw t}
                finally {
                    var failure=primary
                    for(fd in ownedFds.asReversed())try{Os.close(fd)}
                    catch(close:Throwable){failure=failure?.let{merge(it,close)}?:close}
                    if(failure!=null&&failure!==primary)throw checkNotNull(failure)
                }
            }
            last=null;consumed=true;releaseWorker=worker
            true
        }

        internal fun clearExactRestartTerminal(worker:OriginalUpdateProcessSession.Worker,
            beforeClear:(Receipt,()->Unit)->Boolean):Boolean = effect(worker,true) {
            safe(worker.kind==OriginalUpdateProcessSession.Kind.Cleanup&&!restartObserved&&last==null)
            restartObserved=true
            withRoots(false){dirs,root->
                // First actual fixed-slot read uses the very descriptors
                // retained through every subsequent status and clear effect.
                if(root==null) {
                    val empty=snapshot(dirs,null)
                    safe(empty.observation==OriginalInstallFenceWire.Observation.NoSlotsObserved&&!claimWritten&&!preexisting)
                    return@withRoots
                }
                val captured=dirs.map{it.node}
                safe(captured.size==3)
                val anchors=ArrayList<Triple<Slot,Record,FileDescriptor>>(4)
                val ownedFds=ArrayList<FileDescriptor>(4)
                var primary:Throwable?=null
                try {
                    val records=Slot.entries.map{slot->
                        val path=file(root,slot)
                        rootsExact(dirs)
                        val stat=lstatOrAbsent(path)?:return@map null
                        safe(regular(stat));ownerCheck()
                        val fd=Os.open(path.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or cloexec,0)
                        ownedFds.add(fd)
                        val pinned=call {Os.fstat(fd)}
                        safe(regular(pinned)&&node(pinned)==node(stat))
                        val record=Record(node(pinned),readExact(fd,path,node(pinned),dirs))
                        anchors.add(Triple(slot,record,fd))
                        record
                    }
                    rootsExact(dirs)
                    for(slot in Slot.entries) if(records[slot.ordinal]==null)
                        safe(lstatOrAbsent(file(root,slot))==null)
                    val expected=Receipt.mint(this,records)
                    last=expected
                    if(expected.observation==OriginalInstallFenceWire.Observation.NoSlotsObserved) {
                        safe(!claimWritten&&!preexisting)
                        for(slot in Slot.entries)safe(lstatOrAbsent(file(root,slot))==null)
                        return@withRoots
                    }
                    preexisting=true
                    safe((expected.observation as? OriginalInstallFenceWire.Observation.Held)?.stage==
                        OriginalInstallFenceWire.Stage.CommitAttempted)
                    restartReceipt=expected
                    val marker=root
                    fun witness() {
                        ownerCheck();rootsExact(dirs)
                        safe(restartRootsMatch(captured,dirs.map{it.node})&&anchors.size==4)
                        for((slot,record,fd) in anchors)
                            safe(readExact(fd,file(marker,slot),record.node,dirs).contentEquals(record.bytes))
                        ownerCheck()
                    }
                    witness()
                    val prepared=try{beforeClear(expected,::witness)}catch(t:Throwable){
                        try{witness()}catch(late:Throwable){throw merge(t,late)}
                        throw t
                    }
                    witness();safe(prepared)
                    val grant=terminalAuthority.grant(expected,worker)
                    witness()
                    safe(grant!=null&&grant.receipt===expected&&grant.worker===worker)
                    removeTerminalSlots(dirs,marker,expected)
                    for((slot,record,fd) in anchors)detachedExact(fd,file(marker,slot),record,dirs)
                    rootsExact(dirs)
                } catch(t:Throwable){primary=t;throw t}
                finally {
                    var failure=primary
                    for(fd in ownedFds.asReversed())try{Os.close(fd)}
                    catch(close:Throwable){failure=failure?.let{merge(it,close)}?:close}
                    if(failure!=null&&failure!==primary)throw checkNotNull(failure)
                }
            }
            last=null;consumed=true;releaseWorker=worker
            true
        }

        /** Read-only no-slot release only for an exact lease that never wrote
         * a claim and never observed preexisting presence. */
        fun releaseEmpty(worker:OriginalUpdateProcessSession.Worker,expected:Receipt):Boolean =
            effect(worker,true) {
                safe(!claimWritten&&!preexisting&&expected===last&&
                    expected.observation==OriginalInstallFenceWire.Observation.NoSlotsObserved)
                withRoots(false) { dirs,root->safe(same(snapshot(dirs,root),expected)&&!preexisting) }
                last=null;consumed=true;releaseWorker=worker;true
            }
        /** Exact post-reserve actual terminal cleanup has already consumed
         * fixed slots with the private terminal grant. Keep storage and both
         * process risks until genuine dedicated Main completion. */
        internal fun terminalReleaseProof(worker:OriginalUpdateProcessSession.Worker,
            admission:OriginalInstallCallbackRegistry.TerminalAdmission):TerminalRelease? {
            if(active.get()!==this||!consumed||uncertain||busy.get()||releaseWorker!==worker||
                worker.kind!=OriginalUpdateProcessSession.Kind.TerminalCleanup||
                worker.ticket!==ticket||!worker.isPhysicallyAttached()||terminalRelease!=null||
                !admission.registration.terminalPhysicalProof(admission,worker))return null
            worker.terminalCheckpoint(admission)
            return TerminalRelease(this,worker,admission).also{terminalRelease=it}
        }

        internal fun exactTerminalRelease(proof:TerminalRelease):Boolean =
            terminalRelease===proof&&proof.owner===this&&active.get()===this&&consumed&&!uncertain&&!busy.get()&&
                !terminalReleased&&releaseWorker===proof.worker&&
                proof.admission.registration.terminalPhysicalProof(proof.admission,proof.worker)

        internal fun terminalLeaseReleased(proof:TerminalRelease):Boolean =
            terminalRelease===proof&&proof.owner===this&&terminalReleased&&active.get()!==this&&consumed&&!uncertain&&
                releaseWorker===proof.worker

        internal fun releaseAfterTerminalDrain(report:OriginalUpdateProcessSession.Drained,proof:TerminalRelease):Boolean {
            if(android.os.Looper.myLooper()!==android.os.Looper.getMainLooper()||
                !exactTerminalRelease(proof)||proof.worker.isPhysicallyAttached()||
                !process.beginTerminalRelease(report,proof))return false
            // Synchronous exact Main order: storage release, registry drop,
            // final process latch release. No publication between these steps.
            if(!active.compareAndSet(this,null)){process.quarantineUnbound();return false}
            terminalReleased=true
            if(!proof.admission.registration.dropAfterTerminalDrain(proof)||
                !process.finishTerminalRelease(proof)){process.quarantineUnbound();return false}
            terminalRelease=null;releaseWorker=null
            return true
        }

        /** Actual exact independent Handler completion only. Keep global
         * storage lease through worker drain and aggregate physical proof. */
        fun releaseAfterDrain(report:OriginalUpdateProcessSession.Drained):Boolean {
            if(android.os.Looper.myLooper()!==android.os.Looper.getMainLooper())return false
            val worker=releaseWorker?:return false
            if (active.get()!==this || !consumed || uncertain || busy.get() ||terminalRelease!=null||
                worker.ticket!==ticket || !worker.belongsTo(process) || worker.isPhysicallyAttached()) return false
            // Report fields/copies are not authority. Consume the exact actual
            // private coordinator delivery while its Main callback is live.
            if(!process.consumeCleanDrain(report,worker))return false
            if(!active.compareAndSet(this,null))return false
            releaseWorker=null
            return true
        }
    }

    fun acquire(worker:OriginalUpdateProcessSession.Worker):Lease? = acquire(worker,null)

    internal fun acquireForPreparation(worker:OriginalUpdateProcessSession.Worker,
        consent:OriginalArchiveEligibilityOwner.CommitConsent,accepted:OriginalArchiveEligibilityOwner.Accepted):Lease? =
        acquire(worker,consent to accepted)

    private fun acquire(worker:OriginalUpdateProcessSession.Worker,
        guard:Pair<OriginalArchiveEligibilityOwner.CommitConsent,OriginalArchiveEligibilityOwner.Accepted>?):Lease? {
        if(!worker.belongsTo(process))return null
        worker.checkpoint()
        guard?.let{(consent,accepted)->consent.requireLive(accepted)}
        val owner=Lease(worker.ticket,guard)
        if(!active.compareAndSet(null,owner))return null
        // Exact active owner acquired before further callbacks; if cancellation
        // here, retain global hold rather than invent an empty observation.
        try {worker.checkpoint();guard?.let{(consent,accepted)->consent.requireLive(accepted)}}
        catch(t:Throwable) {worker.unconfirmed();throw t}
        return owner
    }

    companion object {
        /** Bounded read-only cold-process gate. No slot reads, creation,
         * Session/PI access, or cleanup authority. Any fixed slot, malformed
         * root, non-ENOENT error or changed parent identity is held. The exact
         * Worker recovery must independently reopen and verify before release. */
        internal fun noSlotsAtStartup(context:Context):Boolean {
            val app=context.applicationContext
            val uid=Process.myUid()
            fun stat(file:File):StructStat?=try{Os.lstat(file.path)}
                catch(e:ErrnoException){if(e.errno==OsConstants.ENOENT)null else throw e}
            fun node(s:StructStat)=Node(s.st_dev,s.st_ino)
            fun directory(s:StructStat)=OsConstants.S_ISDIR(s.st_mode)&&s.st_uid==uid&&
                (s.st_mode and 0x002)==0&&((s.st_mode and 0x010)==0||s.st_gid==uid)
            fun scan():List<Node?>? {
                val data=File(app.applicationInfo.dataDir).absoluteFile
                val d=stat(data)?:return null
                if(!directory(d)||stat(data.canonicalFile)?.let(::node)!=node(d))return null
                // The native store independently checks the framework getter
                // is exactly this standard child. Startup never creates it.
                val backup=File(data,"no_backup")
                val b=stat(backup)?:return listOf(node(d),null,null)
                if(!directory(b)||backup.canonicalFile.parentFile!=data.canonicalFile)return null
                val root=File(backup,"stoveside-original-install-fence-v1")
                val r=stat(root)?:return listOf(node(d),node(b),null)
                if(!directory(r)||(r.st_mode and 0x1ff)!=0x1c0||
                    root.canonicalFile.parentFile!=backup.canonicalFile)return null
                if(Slot.entries.any{stat(File(root,it.fileName))!=null})return null
                return listOf(node(d),node(b),node(r))
            }
            return try {
                val first=scan()
                first!=null&&scan()==first
            } catch(e:CancellationException){throw e}
              catch(e:Exception){false}
        }

        internal fun restartRootsMatch(expected:List<Node>,observed:List<Node>):Boolean =
            expected.size==3&&observed.size==3&&expected==observed
        private val active=AtomicReference<Lease?>(null)
        fun priority(t:Throwable)=when {t !is Exception->3;t is CancellationException->2;else->1}
        fun merge(a:Throwable,b:Throwable):Throwable {
            if(a===b)return a
            return if(priority(b)>priority(a)){b.addSuppressed(a);b}else{a.addSuppressed(b);a}
        }
        fun closeOnce(fd:FileDescriptor,primary:Throwable?) {
            try { Os.close(fd) } catch(t:Throwable) {throw primary?.let { merge(it,t) }?:t}
        }
    }
}
