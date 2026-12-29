package cn.levanll.stoveside.update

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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fresh hosted original .debug package only. The exact production Worker and
 * Lease execute with a deliberately injected TEST-ONLY registry admission, not
 * a genuine callback or installer witness. Local reservation only; no PI,
 * PackageInstaller, install, network, Activity, production signer override,
 * user data or production state. Per-method fresh disposable AVD.
 */
class OriginalReservedTerminalScopeDeviceTest {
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
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_install_fence_store",value) })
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
    /** One deliberate fixture-owned claim disappearance, not terminal cleanup.
     * Keep exact directory and file RO anchors through unlink/check/readback. */
    private fun removeSynthetic(record:TestRecord,expectedRoot:Pair<Long,Long>) {
        check(record.file==File(root,slots[0])&&rootWitness()==expectedRoot)
        val dir=Os.open(root.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
            OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0)
        try {
            fun rootExact() {
                val own=Os.fstat(dir)
                check(OsConstants.S_ISDIR(own.st_mode)&&own.st_uid==Process.myUid()&&
                    (own.st_dev to own.st_ino)==expectedRoot&&rootWitness()==expectedRoot)
            }
            rootExact();check(same(record,exactRead(record.file)))
            val fd=Os.open(record.file.path,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0)
            try {
                val opened=Os.fstat(fd)
                check(opened.st_ino==record.ino&&opened.st_dev==record.dev&&opened.st_uid==Process.myUid()&&
                    opened.st_nlink==1L&&same(record,exactRead(record.file)))
                rootExact()
                Os.remove(record.file.path)
                val gone=Os.fstat(fd)
                check(gone.st_dev==record.dev&&gone.st_ino==record.ino&&gone.st_nlink==0L&&
                    gone.st_size==record.bytes.size.toLong()&&absent(record.file))
                Os.fsync(dir)
                check(Os.lseek(fd,0L,OsConstants.SEEK_SET)==0L)
                val actual=ByteArray(record.bytes.size+1);var count=0
                while(count<actual.size) {
                    val got=Os.read(fd,actual,count,actual.size-count)
                    check(got in 0..(actual.size-count));if(got==0)break;count+=got
                }
                val end=Os.fstat(fd)
                check(count==record.bytes.size&&actual.copyOf(count).contentEquals(record.bytes)&&
                    end.st_dev==record.dev&&end.st_ino==record.ino&&end.st_nlink==0L&&absent(record.file))
                rootExact()
            } finally { Os.close(fd) }
        } finally { Os.close(dir) }
    }
    private fun rootWitness():Pair<Long,Long> {
        val stat=Os.lstat(root.path)
        check(OsConstants.S_ISDIR(stat.st_mode)&&stat.st_uid==Process.myUid()&&(stat.st_mode and 0x1ff)==0x1c0&&
            root.canonicalFile.parentFile==context.noBackupFilesDir.canonicalFile)
        return stat.st_dev to stat.st_ino
    }
    private fun makeRoot():Pair<Long,Long> {
        check(absent(root));Os.mkdir(root.path,0x1c0);return rootWitness()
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
        fun <T> runTerminal(admission:OriginalInstallCallbackRegistry.TerminalAdmission,
            body:suspend (OriginalUpdateProcessSession.Worker)->T):WorkerResult<T> {
            val result=AtomicReference<Result<T>?>()
            val report=AtomicReference<OriginalUpdateProcessSession.Drained?>()
            val latch=CountDownLatch(1)
            main {
                checkNotNull(process.launchTerminal(admission,scope,{worker->
                    try { result.set(Result.success(body(worker))) }
                    catch(t:Throwable) {
                        if(t !is Exception)throw t
                        result.set(Result.failure(t))
                        if(t is CancellationException)throw t
                    }
                },{drained->report.set(drained);latch.countDown()}))
            }
            check(latch.await(25,TimeUnit.SECONDS))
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
    private fun grant(receipt:AndroidOriginalInstallFenceStore.Receipt,worker:OriginalUpdateProcessSession.Worker)=
        AndroidOriginalInstallFenceStore.TerminalGrant(receipt,worker)

    /** Test-only reflection into exactly named private AtomicReference fields.
     * No replacement fields, platform capability, or production actor execution. */
    @Suppress("UNCHECKED_CAST")
    private fun <T> injectedReference(owner:Any,name:String):AtomicReference<T?> {
        assertEquals("cn.levanll.stoveside.debug",context.packageName)
        val field=owner.javaClass.getDeclaredField(name).also { it.isAccessible=true }
        return field.get(owner) as AtomicReference<T?>
    }
    private fun syntheticActor(h:Harness):AndroidOriginalPreparedUpdate {
        // Construct inert typed placeholders solely for referential Admission.actor.
        // No trusted original signer, source, archive, network or permission proof.
        val signer=checkNotNull(OriginalSignerSet.capture(listOf("b".repeat(64))))
        val installed=OriginalInstalledEvidence("cn.levanll.stoveside.debug","1.0.7",8L,signer)
        val archive=OriginalArchiveEvidence("cn.levanll.stoveside.debug","1.0.10",11L,signer,true,false)
        val asset=OriginalReleaseMetadata.Asset(1L,"synthetic.apk",1000L,hash,"invalid","invalid")
        val checksum=OriginalReleaseMetadata.Asset(2L,"synthetic.sum",100L,hash,"invalid","invalid")
        val desc=OriginalReleaseMetadata.Descriptor(1L,"v1.0.10","1.0.10","",asset,checksum)
        val offer=OriginalArchiveEligibilityOwner.Offer(OriginalUpdateCheckProtocol.Result.Verified(desc),"1.0.7")
        val token=OriginalFileToken()
        val download=OriginalArchiveEligibilityOwner.Download(offer,signer,installed,token)
        val file=OriginalFileEvidence(token,false,false,false,false,1000L,hash)
        val accepted=OriginalArchiveEligibilityOwner.Accepted(download,archive,file)
        val source=OriginalPrivateApkStage.Receipt(download,file)
        val binding=OriginalUpdateWorkerBinding { error("Synthetic actor binding used") }
        val inspector=AndroidOriginalArchiveInspector(context,download,
            { error("Synthetic actor checkpoint used") },{ error("Synthetic actor clock used") },
            OriginalPrivateApkStage.ArtifactSource { error("Synthetic actor source used") })
        val verified=AndroidOriginalArchiveInspector.VerifiedInputs(installed,archive,file)
        return AndroidOriginalPreparedUpdate(context,h.process,h.ticket,accepted,verified,binding,inspector,source)
    }

    private data class SyntheticReserved(val lease:AndroidOriginalInstallFenceStore.Lease,
        val receipt:AndroidOriginalInstallFenceStore.Receipt,val dir:Pair<Long,Long>,
        val records:List<TestRecord>,val permit:OriginalInstallCallbackRegistry.TerminalAdmission)
    private fun reserveSynthetic(h:Harness,store:AndroidOriginalInstallFenceStore):SyntheticReserved {
        val registry=main { OriginalInstallCallbackRegistry(h.process) {
            check(android.os.Looper.myLooper()===android.os.Looper.getMainLooper())
        } }
        val actor=syntheticActor(h)
        main {
            check(h.process.launch(h.ticket,OriginalUpdateProcessSession.Kind.TerminalCleanup,h.scope,
                { error("Unexpected generic terminal launch") },{ error("Unexpected generic terminal drain") })==null)
        }
        val loaded=h.run(OriginalUpdateProcessSession.Kind.Operation){ origin->
            origin.beforePossibleResource()
            val lease=checkNotNull(store.acquire(origin))
            val c=lease.writeClaim(origin,lease.observe(origin),claim)
            val k=lease.writeKnown(origin,c,known)
            val r=lease.writeReady(origin,k,ready)
            val m=lease.writeCommitAttempted(origin,r,attempted)
            val records=slots.mapIndexed { i,name->exactRead(File(root,name)).also {
                check(it.bytes.contentEquals(expectedSlots[i]))
            } }
            val address=checkNotNull(OriginalInstallCallbackParser.Address.create(context.packageName,123,token))
            // Constructible status + registration are NOT accepted by production registry.register.
            val status=AndroidOriginalInstallFenceStore.StatusAdmission(lease,origin,address,r)
            val registration=OriginalInstallCallbackRegistry.Registration(registry,status)
            main {
                check(injectedReference<OriginalInstallCallbackRegistry.Registration>(registry,"current").compareAndSet(null,registration))
            }
            check(registration.claimIssue(origin))
            check(origin.beforeStatusCapability(registration)) // local risk latch only, NO PI acquisition
            check(origin.reserveIrreversibleCommit()) // local risk latch only, NO Session/commit
            val permit=OriginalInstallCallbackRegistry.TerminalAdmission(registration,actor,
                OriginalInstallCallbackParser.Terminal.Failure)
            SyntheticReserved(lease,m,rootWitness(),records,permit)
        }
        val f=loaded.result.getOrThrow()
        check(loaded.report.completion==OriginalUpdateProcessSession.Completion.Completed&&loaded.report.retained)
        main {
            check(h.process.isCommitRiskHeld()&&h.process.isStatusCapabilityHeld()&&!h.process.isQuarantined())
            check(h.process.acquire()==null)
            check(h.process.launch(h.ticket,OriginalUpdateProcessSession.Kind.TerminalCleanup,h.scope,
                { error("Unexpected generic reserved terminal launch") },{ error("Unexpected generic reserved terminal drain") })==null)
            // Explicit test fixture bypass of genuine request/callback/drain admission,
            // after actual local reservation and genuine structured drain only.
            val reg=f.permit.registration
            check(injectedReference<OriginalInstallCallbackRegistry.TerminalAdmission>(reg,"terminalAdmission").compareAndSet(null,f.permit))
            val field=reg.javaClass.getDeclaredField("terminalValid").also { it.isAccessible=true }
            check((field.get(reg) as AtomicBoolean).compareAndSet(false,true))
        }
        marker("GENERIC_TERMINAL_DENIED_BEFORE_AFTER_RESERVATION")
        marker("TEST_ONLY_TERMINAL_ADMISSION_NO_PI_SESSION")
        return f
    }

    private fun expectCancelled(message:String,body:()->Unit) {
        val error=runCatching(body).exceptionOrNull()
        check(error is CancellationException&&error.message==message) { "Unexpected cancellation: $error" }
    }

    @Test fun terminalSynchronousScopeExactJobThreadAndFinallyRevoke() {
        val (before,sentinel)=beginFixture()
        val h=Harness()
        var grants=0
        val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->grants++;error("Unexpected grant")}
        try {
            val f=reserveSynthetic(h,store)
            val done=h.runTerminal(f.permit){worker->
                check(worker.exactActualJob())
                expectCancelled("Original terminal synchronous owner unavailable") {
                    worker.terminalSynchronousCheckpoint(f.permit)
                }
                var wrongJobBody=0
                val wrongJob=withContext(NonCancellable) {
                    runCatching { worker.withTerminalSynchronousOwner(f.permit) { wrongJobBody++ } }.exceptionOrNull()
                }
                check(wrongJob is CancellationException&&wrongJob.message=="Original terminal Job mismatch"&&wrongJobBody==0)
                marker("WRONG_JOB_REFUSED")
                val result=worker.withTerminalSynchronousOwner(f.permit) {
                    worker.terminalSynchronousCheckpoint(f.permit)
                    val other=AtomicReference<Throwable?>()
                    val thread=Thread {
                        other.set(runCatching { worker.terminalSynchronousCheckpoint(f.permit) }.exceptionOrNull())
                    }
                    thread.start();thread.join(5000)
                    check(!thread.isAlive)
                    val denial=other.get()
                    check(denial is CancellationException&&denial.message=="Original terminal synchronous owner unavailable")
                    worker.terminalSynchronousCheckpoint(f.permit)
                    37
                }
                check(result==37)
                marker("EXACT_JOB_WRONG_THREAD_REFUSED")
                expectCancelled("Original terminal synchronous owner unavailable") {
                    worker.terminalSynchronousCheckpoint(f.permit)
                }
                val synthetic=IOException("fixture scope failure")
                val bodyFailure=runCatching {
                    worker.withTerminalSynchronousOwner(f.permit) {
                        worker.terminalSynchronousCheckpoint(f.permit);throw synthetic
                    }
                }.exceptionOrNull()
                check(bodyFailure===synthetic)
                expectCancelled("Original terminal synchronous owner unavailable") {
                    worker.terminalSynchronousCheckpoint(f.permit)
                }
                marker("SCOPE_FINALLY_RETIRED_NORMAL_AND_THROW")
                val revoked=runCatching {
                    worker.withTerminalSynchronousOwner(f.permit) {
                        worker.terminalSynchronousCheckpoint(f.permit)
                        worker.invalidate()
                        worker.terminalSynchronousCheckpoint(f.permit)
                    }
                }.exceptionOrNull()
                check(revoked is CancellationException&&revoked.message=="Original terminal recovery invalidated")
                expectCancelled("Original terminal synchronous owner unavailable") {
                    worker.terminalSynchronousCheckpoint(f.permit)
                }
                marker("SCOPE_REVOKE_AND_FINALLY_REFUSED")
            }
            done.result.getOrThrow()
            check(done.report.retained&&grants==0)
            check(f.records.all { same(it,exactRead(it.file)) })
            check(main { h.process.acquire()==null&&h.process.isCommitRiskHeld()&&h.process.isStatusCapabilityHeld() })
            finishFixture(before,sentinel,f.dir)
        } finally { h.closeHeld() }
    }

    @Test fun reservedEqualByteReplacementRefusesBeforeSyntheticStatusAndGrant() {
        val (before,sentinel)=beginFixture()
        val h=Harness()
        var grants=0
        var status=0
        var replacement:TestRecord?=null
        var firstWitnessReturned=false
        var secondWitnessEntered=false
        var secondWitnessReturned=false
        var nativeRefusal:IOException?=null
        val store=AndroidOriginalInstallFenceStore(context,h.process){receipt,worker->grants++;grant(receipt,worker)}
        try {
            val f=reserveSynthetic(h,store)
            val done=h.runTerminal(f.permit){worker->
                worker.withTerminalSynchronousOwner(f.permit) {
                    f.lease.clearExactReservedTerminal(worker,f.receipt,f.permit){witness->
                        witness()
                        firstWitnessReturned=true
                        check(rootWitness()==f.dir&&f.records.all{same(it,exactRead(it.file))})
                        removeSynthetic(f.records[0],f.dir)
                        val equal=createSynthetic(f.records[0].file,f.records[0].bytes)
                        // Establish fixture success independently before accepting the
                        // marker: any failed assertion here cannot satisfy the final gate.
                        check(equal.dev!=f.records[0].dev||equal.ino!=f.records[0].ino)
                        check(equal.bytes.contentEquals(f.records[0].bytes)&&same(equal,exactRead(equal.file)))
                        check(rootWitness()==f.dir&&f.records.drop(1).all{same(it,exactRead(it.file))})
                        replacement=equal
                        secondWitnessEntered=true
                        try {
                            witness() // actual pinned descriptor/path rejects substitution
                            secondWitnessReturned=true
                        } catch(e:IOException) {
                            nativeRefusal=e
                            throw e
                        }
                        status++ // purely synthetic counter, never a PI call
                        true
                    }
                }
            }
            val exactReplacement=checkNotNull(replacement)
            val failure=checkNotNull(nativeRefusal)
            check(firstWitnessReturned&&secondWitnessEntered&&!secondWitnessReturned)
            check(failure.javaClass===IOException::class.java&&failure.message=="Original update fence unavailable")
            check(done.result.exceptionOrNull()===failure&&done.report.retained&&h.process.isQuarantined())
            check(grants==0&&status==0)
            check(exactReplacement.dev!=f.records[0].dev||exactReplacement.ino!=f.records[0].ino)
            check(exactReplacement.bytes.contentEquals(f.records[0].bytes))
            check(same(exactReplacement,exactRead(f.records[0].file)))
            check(rootWitness()==f.dir&&f.records.drop(1).all { same(it,exactRead(it.file)) })
            check(main { h.process.acquire()==null&&h.process.isCommitRiskHeld()&&h.process.isStatusCapabilityHeld() })
            marker("RESERVED_SECOND_NATIVE_WITNESS_EXACT_IOEXCEPTION")
            marker("RESERVED_EQUAL_BYTES_HELD_ZERO_SYNTHETIC_STATUS_OR_GRANT")
            finishFixture(before,sentinel,f.dir)
        } finally { h.closeHeld() }
    }

    @Test fun reservedNativeClearOnlyWithSyntheticGrantNeverReleasesProcessRisk() {
        val (before,sentinel)=beginFixture()
        val h=Harness()
        var grants=0
        var status=0
        val store=AndroidOriginalInstallFenceStore(context,h.process){receipt,worker->grants++;grant(receipt,worker)}
        try {
            val f=reserveSynthetic(h,store)
            val done=h.runTerminal(f.permit){worker->
                val cleared=worker.withTerminalSynchronousOwner(f.permit) {
                    f.lease.clearExactReservedTerminal(worker,f.receipt,f.permit){witness->
                        witness()
                        status++ // purely synthetic counter, never a PI call
                        witness()
                        true
                    }
                }
                check(cleared&&grants==1&&status==1)
                // No real PI physical proof: genuine terminal process release remains denied.
                check(f.lease.terminalReleaseProof(worker,f.permit)==null)
                check(slots.all { absent(File(root,it)) })
                marker("RESERVED_NATIVE_CLEAR_SYNTHETIC_GRANT_NO_TERMINAL_RELEASE")
            }
            done.result.getOrThrow()
            check(done.report.retained&&grants==1&&status==1)
            check(slots.all { absent(File(root,it)) })
            check(main { h.process.acquire()==null&&h.process.isCommitRiskHeld()&&h.process.isStatusCapabilityHeld() })
            finishFixture(before,sentinel,f.dir)
        } finally { h.closeHeld() }
    }
}
