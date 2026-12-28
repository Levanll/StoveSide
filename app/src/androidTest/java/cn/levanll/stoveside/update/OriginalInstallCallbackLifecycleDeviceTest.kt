package cn.levanll.stoveside.update

import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Fresh hosted isolated original .debug package only. Actual native store with
 * harmless synthetic marker bytes, no PackageInstaller/commit/prompt/grant,
 * network, Activity, production signer override, real user data or install.
 * Each method requires its own fresh owned disposable AVD; terminal checks
 * leave synthetic files/links/root in place for whole-AVD teardown.
 */
class OriginalInstallCallbackLifecycleDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext
    private val args=InstrumentationRegistry.getArguments()
    private val source get()=File(context.applicationInfo.sourceDir)
    private fun arg(key:String):String=args.getString(key) ?: error("Missing fixture argument")
    private fun expectedBytes():Long {
        val raw=arg("appBytes")
        require(raw.matches(Regex("[1-9][0-9]{0,8}")))
        return raw.toLong().also { require(it in 1L..64L*1024*1024) }
    }
    private fun shaArg(key:String):String=arg(key).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
    private fun digest(input:InputStream,bytes:Long):String {
        require(bytes in 1L..64L*1024*1024)
        val hash=MessageDigest.getInstance("SHA-256")
        input.use {
            var count=0L
            val buffer=ByteArray(8192)
            while (true) {
                val limit=minOf(buffer.size.toLong(),bytes-count+1L).toInt()
                val n=it.read(buffer,0,limit)
                if(n == -1) break
                require(n in 1..limit && n.toLong()<=bytes-count)
                hash.update(buffer,0,n);count+=n
            }
            assertEquals(bytes,count)
        }
        return hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private data class Identity(val packageName:String,val version:String,val code:Long,val uid:Int,
        val signer:String,val installPermission:Boolean?)

    @Suppress("DEPRECATION")
    private fun identity():Identity {
        val info=context.packageManager.getPackageInfo(context.packageName,
            AndroidOriginalArchiveInspector.signingFlags())
        val application=checkNotNull(info.applicationInfo)
        val signers=if(Build.VERSION.SDK_INT>=28) {
            val signing=checkNotNull(info.signingInfo)
            assertFalse(signing.hasMultipleSigners())
            signing.apkContentsSigners
        } else info.signatures
        val current=checkNotNull(signers)
        assertEquals(1,current.size)
        val cert=checkNotNull(current[0]).toByteArray()
        require(cert.size in 1..32768)
        val digest=MessageDigest.getInstance("SHA-256").digest(cert)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(shaArg("debugCert"),digest)
        assertNotEquals("c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a",digest)
        val code=if(Build.VERSION.SDK_INT>=28) info.longVersionCode else info.versionCode.toLong()
        // Read-only permission observation; no PackageInstaller session or setting mutation.
        val allowed=if(Build.VERSION.SDK_INT>=26) context.packageManager.canRequestPackageInstalls() else null
        assertEquals("cn.levanll.stoveside.debug",info.packageName)
        assertEquals("1.0.10",info.versionName)
        assertEquals(11L,code)
        assertEquals(Process.myUid(),application.uid)
        assertTrue(application.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        return Identity(info.packageName,checkNotNull(info.versionName),code,application.uid,digest,allowed)
    }

    private fun preflight():Identity {
        val api=arg("expectedApi").also { require(it=="34") }.toInt()
        assertEquals(api,Build.VERSION.SDK_INT)
        assertEquals("ranchu",Build.HARDWARE)
        assertEquals(arg("expectedHardware"),Build.HARDWARE)
        val model=if(api==34) "sdk_gphone64_x86_64" else "Android SDK built for x86_64"
        val fingerprint=if(api==34)
            "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
            else "Android/sdk_google_phone_x86_64/generic_x86_64:7.0/NYC/6696031:userdebug/dev-keys"
        assertEquals(model,Build.MODEL);assertEquals(model,arg("expectedModel"))
        assertEquals(fingerprint,Build.FINGERPRINT);assertEquals(fingerprint,arg("expectedFingerprint"))
        assertEquals("cn.levanll.stoveside.debug",context.packageName)
        assertEquals("cn.levanll.stoveside.debug.test",instrumentation.context.packageName)
        assertEquals(24,context.applicationInfo.minSdkVersion)
        assertEquals(34,context.applicationInfo.targetSdkVersion)
        assertTrue(AndroidOriginalArchiveInspector.knownOwnPackage(context))
        assertTrue(context.databaseList().isEmpty())
        assertEquals(expectedBytes(),source.length())
        assertEquals(shaArg("appSha256"),digest(FileInputStream(source),expectedBytes()))
        val before=identity()
        marker("IDENTITY")
        return before
    }

    private fun terminal(before:Identity) {
        assertEquals(before,identity()) // including read-only install permission state
        assertTrue(context.databaseList().isEmpty())
        assertEquals(expectedBytes(),source.length())
        assertEquals(shaArg("appSha256"),digest(FileInputStream(source),expectedBytes()))
        marker("TERMINAL_IDENTITY_PERMISSION_UNCHANGED")
    }

    private fun marker(value:String) {
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_install_callback_lifecycle",value) })
    }

    private data class TestRecord(val file:File,val dev:Long,val ino:Long,val bytes:ByteArray)
    private val slots=listOf("claim-v1","known-v1","ready-v1","commit-attempted-v1")
    private val root get()=File(context.noBackupFilesDir,"stoveside-original-install-fence-v1")
    private val sibling get()=File(context.noBackupFilesDir,"stove-fence-qa-sibling-v1")
    private val token="0123456789abcdef0123456789abcdef"
    private val hash="a".repeat(64)
    private val claim=OriginalInstallFenceWire.Claim(token,"1.0.7",8,"1.0.10",11,1000,hash)
    private val known=OriginalInstallFenceWire.Known(token,123)
    private val ready=OriginalInstallFenceWire.Ready(token,123,1000,hash)
    private val attempted=OriginalInstallFenceWire.CommitAttempted(token,123)
    private val expectedSlots get()=listOf(checkNotNull(OriginalInstallFenceWire.encodeClaim(claim)),
        checkNotNull(OriginalInstallFenceWire.encodeKnown(known)),
        checkNotNull(OriginalInstallFenceWire.encodeReady(ready)),
        checkNotNull(OriginalInstallFenceWire.encodeCommit(attempted)))

    private fun absent(file:File):Boolean=try { Os.lstat(file.path);false }
        catch(e:ErrnoException) { if(e.errno==OsConstants.ENOENT)true else throw e }
    private fun exactRead(file:File,expectedLinks:Long=1L):TestRecord {
        val at=Os.lstat(file.path)
        check(OsConstants.S_ISREG(at.st_mode)&&at.st_uid==Process.myUid()&&at.st_nlink==expectedLinks&&
            (at.st_mode and 0x1ff)==0x180&&at.st_size in 1L..1024L)
        val fd=Os.open(file.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
            OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0)
        try {
            val own=Os.fstat(fd)
            check(own.st_dev==at.st_dev&&own.st_ino==at.st_ino&&own.st_size==at.st_size&&own.st_nlink==expectedLinks)
            val buf=ByteArray(1025);var count=0
            while(count<buf.size) {
                val n=Os.read(fd,buf,count,buf.size-count)
                check(n in 0..(buf.size-count));if(n==0)break;count+=n
            }
            check(count==at.st_size.toInt()&&count<=1024)
            val end=Os.lstat(file.path)
            check(end.st_dev==at.st_dev&&end.st_ino==at.st_ino&&end.st_size==at.st_size&&end.st_nlink==expectedLinks)
            return TestRecord(file,at.st_dev,at.st_ino,buf.copyOf(count))
        } finally { Os.close(fd) }
    }
    private fun same(a:TestRecord,b:TestRecord)=a.file==b.file&&a.dev==b.dev&&a.ino==b.ino&&a.bytes.contentEquals(b.bytes)
    private fun createSynthetic(file:File,bytes:ByteArray):TestRecord {
        check(bytes.size in 1..1024&&absent(file))
        val fd=Os.open(file.path,OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_WRONLY or
            OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0x180)
        try {
            var count=0
            while(count<bytes.size) {
                val n=Os.write(fd,bytes,count,bytes.size-count);check(n in 1..(bytes.size-count));count+=n
            }
            Os.fsync(fd)
        } finally { Os.close(fd) }
        return exactRead(file).also { check(it.bytes.contentEquals(bytes)) }
    }
    private fun rootWitness():Pair<Long,Long> {
        val stat=Os.lstat(root.path)
        check(OsConstants.S_ISDIR(stat.st_mode)&&stat.st_uid==Process.myUid()&&(stat.st_mode and 0x1ff)==0x1c0&&
            root.canonicalFile.parentFile==context.noBackupFilesDir.canonicalFile)
        return stat.st_dev to stat.st_ino
    }
    private fun beginFixture():Pair<Identity,TestRecord> {
        val before=preflight()
        check(absent(root)&&absent(sibling))
        val sentinel=createSynthetic(sibling,byteArrayOf(17,34,51,68))
        marker("FRESH_SYNTHETIC_STORAGE")
        return before to sentinel
    }
    private fun finishFixture(before:Identity,sentinel:TestRecord,dir:Pair<Long,Long>,links:Long=1L) {
        // Read-only terminal witness. No per-path fixture cleanup or reset;
        // exact owned whole AVD teardown is the only cleanup after this test.
        check(rootWitness()==dir&&same(sentinel,exactRead(sibling,links)))
        marker("SYNTHETIC_ROOT_AND_SIBLING_EXACT_READ_ONLY")
        terminal(before)
    }

    private data class WorkerResult<T>(val result:Result<T>,val report:OriginalUpdateProcessSession.Drained)
    private inner class Harness {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO+
            kotlinx.coroutines.CoroutineExceptionHandler { _,_ -> })
        val process=main { AndroidOriginalUpdateProcess.session }
        val ticket=main { checkNotNull(process.acquire()) }
        fun <T> run(kind:OriginalUpdateProcessSession.Kind,
            onDrain:(OriginalUpdateProcessSession.Drained)->Unit={},
            body:suspend (OriginalUpdateProcessSession.Worker)->T):WorkerResult<T> {
            val result=AtomicReference<Result<T>?>()
            val report=AtomicReference<OriginalUpdateProcessSession.Drained?>()
            val latch=CountDownLatch(1)
            val drainFailure=AtomicReference<Throwable?>()
            main {
                checkNotNull(process.launch(ticket,kind,scope,{ worker->
                    try { result.set(Result.success(body(worker))) }
                    catch(t:Throwable) {
                        if(t !is Exception)throw t
                        result.set(Result.failure(t))
                        if(t is CancellationException)throw t
                    }
                },{ drained->
                    try { onDrain(drained) } catch(t:Throwable){drainFailure.set(t)}
                    finally { report.set(drained);latch.countDown() }
                }))
            }
            check(latch.await(25,TimeUnit.SECONDS))
            drainFailure.get()?.let { throw it }
            return WorkerResult(checkNotNull(result.get()),checkNotNull(report.get()))
        }
        fun closeClean() { main { process.retire(ticket) };scope.cancel() }
        fun closeHeld() { main { process.retire(ticket) };scope.cancel() }
    }
    private fun <T> main(body:()->T):T {
        val result=AtomicReference<Result<T>?>()
        instrumentation.runOnMainSync { result.set(runCatching(body)) }
        return checkNotNull(result.get()).getOrThrow()
    }


    private data class TerminalDisk(val dir:Pair<Long,Long>,val records:List<TestRecord>)
    private fun terminalDiskExact(value:TerminalDisk) {
        check(value.records.size==4&&value.records.all { same(it,exactRead(it.file)) }&&rootWitness()==value.dir)
    }
    private data class SyntheticReady(val lease:AndroidOriginalInstallFenceStore.Lease,
        val receipt:AndroidOriginalInstallFenceStore.Receipt,
        val admission:AndroidOriginalInstallFenceStore.StatusAdmission,
        val dir:Pair<Long,Long>,val records:List<TestRecord>)

    /** Actual marker I/O with synthetic ID only, no PackageInstaller/PI/OS send. */
    private fun syntheticReady(store:AndroidOriginalInstallFenceStore,worker:OriginalUpdateProcessSession.Worker):SyntheticReady {
        worker.beforePossibleResource()
        val lease=checkNotNull(store.acquire(worker))
        val c=lease.writeClaim(worker,lease.observe(worker),claim)
        val allocation=lease.beginSessionAllocation(worker,c,claim)
        check(allocation.beforeCreate(claim.size))
        val k=allocation.recordKnown(known.sessionId)
        check(allocation.knownReceipt(known.sessionId)===k)
        val readyReceipt=lease.writeReady(worker,k,ready)
        val admission=lease.admitStatusAfterReady(worker,k,readyReceipt)
        val records=slots.take(3).mapIndexed { index,name->exactRead(File(root,name)).also {
            check(it.bytes.contentEquals(expectedSlots[index]))
        } }
        check(absent(File(root,slots[3])))
        return SyntheticReady(lease,readyReceipt,admission,rootWitness(),records)
    }
    private fun committedMarker(value:SyntheticReady,worker:OriginalUpdateProcessSession.Worker):TestRecord {
        val m=value.lease.writeCommitAttempted(worker,value.receipt,attempted)
        check(value.lease.consumeCommitAdmission(worker,m,claim,known.sessionId))
        check(value.records.all { same(it,exactRead(it.file)) })
        return exactRead(File(root,slots[3])).also { check(it.bytes.contentEquals(expectedSlots[3])) }
    }
    private fun pending(address:OriginalInstallCallbackParser.Address):Intent=
        address.baseIntent().putExtra(PackageInstaller.EXTRA_SESSION_ID,known.sessionId)
            .putExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_PENDING_USER_ACTION)
            .putExtra(Intent.EXTRA_INTENT,Intent("android.content.pm.action.CONFIRM_INSTALL")
                .setPackage("cn.example.synthetic.installer").putExtra(PackageInstaller.EXTRA_SESSION_ID,known.sessionId))
    private fun terminalStatus(address:OriginalInstallCallbackParser.Address):Intent=
        address.baseIntent().putExtra(PackageInstaller.EXTRA_SESSION_ID,known.sessionId)
            .putExtra(PackageInstaller.EXTRA_STATUS,PackageInstaller.STATUS_SUCCESS)
            .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME,address.ownPackage)

    @Test fun exactNonceMalformedPoisonsAndForeignNonceCannotClearPending() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->null}
        val registry=main { OriginalInstallCallbackRegistry(h.process) {
            check(android.os.Looper.myLooper()===android.os.Looper.getMainLooper())
        } }
        val current=AtomicReference<OriginalInstallCallbackRegistry.Registration?>()
        try {
            val result=h.run(OriginalUpdateProcessSession.Kind.Operation,onDrain={report->
                val reg=checkNotNull(current.get())
                check(!reg.actualDrain(report.copy()))
                check(reg.actualDrain(report))
                check(!reg.actualDrain(report))
                check(reg.pendingOffer()==null&&reg.terminalObservation()==null&&
                    reg.observationState()==OriginalInstallCallbackObservations.State.Poisoned)
            }){worker->
                val prepared=syntheticReady(store,worker)
                val reg=main { checkNotNull(registry.register(prepared.admission)) }
                current.set(reg)
                val address=reg.address
                val typed=OriginalInstallCallbackParser.Observation::class.java
                check(OriginalInstallCallbackRegistry.Registration::class.java.declaredMethods.none { method->
                    method.parameterTypes.any { typed.isAssignableFrom(it) }
                })
                main {
                    registry.receive(pending(address))
                    check(reg.observationState()==OriginalInstallCallbackObservations.State.Empty)
                    check(reg.pendingOffer()==null)
                }
                val commit=committedMarker(prepared,worker)
                // Pure process reservation only. No actual PackageInstaller/PI/OS send.
                check(worker.reserveIrreversibleCommit())
                main {
                    registry.receive(pending(address))
                    check(reg.observationState()==OriginalInstallCallbackObservations.State.Pending)
                    check(reg.pendingOffer()==null) // no actual request/drain
                    val foreign=checkNotNull(OriginalInstallCallbackParser.Address.create(address.ownPackage,
                        address.sessionId,"f".repeat(32)))
                    registry.receive(foreign.baseIntent())
                    check(reg.observationState()==OriginalInstallCallbackObservations.State.Pending)
                    registry.receive(address.baseIntent().putExtra(PackageInstaller.EXTRA_SESSION_ID,
                        known.sessionId.toLong()).putExtra(PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_PENDING_USER_ACTION)) // exact nonce, malformed typed envelope
                    check(reg.observationState()==OriginalInstallCallbackObservations.State.Poisoned)
                    check(reg.pendingOffer()==null&&reg.terminalObservation()==null)
                    registry.receive(pending(address));registry.receive(terminalStatus(address))
                    check(reg.observationState()==OriginalInstallCallbackObservations.State.Poisoned)
                    check(reg.pendingOffer()==null&&reg.terminalObservation()==null)
                }
                check(prepared.records.all { same(it,exactRead(it.file)) }&&same(commit,exactRead(commit.file)))
                TerminalDisk(prepared.dir,prepared.records+commit)
            }
            val disk=result.result.getOrThrow()
            check(result.report.completion==OriginalUpdateProcessSession.Completion.Completed&&result.report.retained)
            check(main { h.process.acquire()==null })
            terminalDiskExact(disk)
            marker("FOREIGN_NONCE_IGNORED_EXACT_MALFORMED_STICKY_POISON_NO_OFFER")
            finishFixture(before,sentinel,disk.dir)
        } finally { h.closeHeld() }
    }

    @Test fun registryRetireInvalidatesExactWorkerBeforeSyntheticReservation() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->null}
        val registry=main { OriginalInstallCallbackRegistry(h.process) {
            check(android.os.Looper.myLooper()===android.os.Looper.getMainLooper())
        } }
        try {
            val result=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                val prepared=syntheticReady(store,worker)
                val reg=main { checkNotNull(registry.register(prepared.admission)) }
                val commit=committedMarker(prepared,worker)
                main { registry.retire(reg) }
                check(!worker.reserveIrreversibleCommit())
                check(!worker.hasCommitReservation())
                check(!h.process.isCommitRiskHeld())
                check(prepared.records.all { same(it,exactRead(it.file)) }&&same(commit,exactRead(commit.file)))
                worker.retained()
                TerminalDisk(prepared.dir,prepared.records+commit)
            }
            val disk=result.result.getOrThrow()
            check(result.report.retired&&result.report.retained&&!result.report.publish)
            check(main { h.process.acquire()==null })
            terminalDiskExact(disk)
            marker("REGISTRY_RETIRE_REVOKES_EXACT_WORKER_NO_RESERVATION")
            finishFixture(before,sentinel,disk.dir)
        } finally { h.closeHeld() }
    }

    @Test fun terminalCallbackOnlyHeldReadOnlyAfterGenuineSyntheticDrain() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->null}
        val registry=main { OriginalInstallCallbackRegistry(h.process) {
            check(android.os.Looper.myLooper()===android.os.Looper.getMainLooper())
        } }
        val current=AtomicReference<OriginalInstallCallbackRegistry.Registration?>()
        try {
            val result=h.run(OriginalUpdateProcessSession.Kind.Operation,onDrain={report->
                val reg=checkNotNull(current.get())
                check(!reg.actualDrain(report.copy()))
                check(reg.actualDrain(report))
                val held=checkNotNull(reg.terminalObservation())
                check(held.status==OriginalInstallCallbackParser.Terminal.Success&&
                    held.drain==OriginalUpdateProcessSession.Completion.Completed)
                check(reg.pendingOffer()==null)
            }){worker->
                val prepared=syntheticReady(store,worker)
                val reg=main { checkNotNull(registry.register(prepared.admission)) }
                current.set(reg)
                val commit=committedMarker(prepared,worker)
                check(worker.reserveIrreversibleCommit()) // synthetic process CAS only
                main {
                    registry.receive(terminalStatus(reg.address))
                    check(reg.observationState()==OriginalInstallCallbackObservations.State.Terminal)
                    check(reg.terminalObservation()==null) // actual drain not yet delivered
                    registry.receive(pending(reg.address)) // late pending cannot revive terminal
                    check(reg.pendingOffer()==null&&reg.observationState()==OriginalInstallCallbackObservations.State.Terminal)
                }
                check(prepared.records.all { same(it,exactRead(it.file)) }&&same(commit,exactRead(commit.file)))
                TerminalDisk(prepared.dir,prepared.records+commit)
            }
            val disk=result.result.getOrThrow()
            check(result.report.retained&&main { h.process.acquire()==null })
            terminalDiskExact(disk)
            marker("TERMINAL_OBSERVATION_HELD_ONLY_AFTER_GENUINE_DRAIN")
            finishFixture(before,sentinel,disk.dir)
        } finally { h.closeHeld() }
    }
}
