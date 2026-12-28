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

/**
 * Fresh hosted isolated original .debug package only. Actual native store with
 * harmless synthetic marker bytes, no PackageInstaller/commit/prompt/grant,
 * network, Activity, production signer override, real user data or install.
 * Each method requires its own fresh owned disposable AVD; terminal checks
 * leave synthetic files/links/root in place for whole-AVD teardown.
 */
class OriginalInstallClaimKnownDeviceTest {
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
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_install_claim_known",value) })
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
            body:(OriginalUpdateProcessSession.Worker)->T):WorkerResult<T> {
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

    private fun noLaterSlots() {
        check(slots.drop(2).all { absent(File(root,it)) })
    }
    private fun exactClaim():TestRecord=exactRead(File(root,slots[0])).also {
        check(it.bytes.contentEquals(expectedSlots[0]))
    }
    private fun exactKnown():TestRecord=exactRead(File(root,slots[1])).also {
        check(it.bytes.contentEquals(expectedSlots[1]))
    }

    @Test fun exactDurableClaimBeforeSyntheticPositiveIdAndKnownReadback() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->null}
        try {
            val done=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                worker.beforePossibleResource()
                val lease=checkNotNull(store.acquire(worker))
                val c=lease.writeClaim(worker,lease.observe(worker),claim)
                val record=exactClaim()
                val dir=rootWitness()
                check(slots.drop(1).all { absent(File(root,it)) })
                val allocation=lease.beginSessionAllocation(worker,c,claim)
                check(allocation.beforeCreate(claim.size))
                check(same(record,exactClaim())&&slots.drop(1).all { absent(File(root,it)) })
                // Deliberately synthetic positive ID only; no PackageInstaller.
                val k=allocation.recordKnown(known.sessionId)
                check(allocation.knownReceipt(known.sessionId)===k)
                check((k.observation as? OriginalInstallFenceWire.Observation.Held)?.stage==OriginalInstallFenceWire.Stage.Known)
                check((k.observation as OriginalInstallFenceWire.Observation.Held).known==known)
                check(same(record,exactClaim())&&rootWitness()==dir)
                exactKnown();noLaterSlots()
                worker.retained()
                dir
            }
            val dir=done.result.getOrThrow()
            check(done.report.completion==OriginalUpdateProcessSession.Completion.Completed&&done.report.retained)
            marker("EXACT_CLAIM_THEN_SYNTHETIC_ID_KNOWN_DURABLY_READ_BACK")
            finishFixture(before,sentinel,dir)
        } finally { h.closeHeld() }
    }

    @Test fun genericKnownCannotBypassLiveAllocationAdmission() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->null}
        val initial=AtomicReference<TestRecord?>()
        val dir=AtomicReference<Pair<Long,Long>?>()
        try {
            val refused=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                worker.beforePossibleResource()
                val lease=checkNotNull(store.acquire(worker))
                val c=lease.writeClaim(worker,lease.observe(worker),claim)
                initial.set(exactClaim());dir.set(rootWitness())
                lease.beginSessionAllocation(worker,c,claim)
                lease.writeKnown(worker,c,known) // must never write Known via generic bypass
            }
            check(refused.result.exceptionOrNull() is IOException)
            check(refused.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed)
            check(same(checkNotNull(initial.get()),exactClaim())&&slots.drop(1).all { absent(File(root,it)) })
            check(main { h.process.acquire()==null })
            marker("GENERIC_KNOWN_BYPASS_REFUSED_CLAIM_UNCHANGED")
            finishFixture(before,sentinel,checkNotNull(dir.get()))
        } finally { h.closeHeld() }
    }

    @Test fun syntheticPositiveIdKnownPersistsAfterExactWorkerCancellation() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process){_,_->null}
        val ready=CountDownLatch(1);val release=CountDownLatch(1);val done=CountDownLatch(1)
        val observed=AtomicReference<AndroidOriginalInstallFenceStore.Receipt?>()
        val initial=AtomicReference<TestRecord?>()
        val dir=AtomicReference<Pair<Long,Long>?>()
        val drained=AtomicReference<OriginalUpdateProcessSession.Drained?>()
        val failed=AtomicReference<Throwable?>()
        val handle=main {
            checkNotNull(h.process.launch(h.ticket,OriginalUpdateProcessSession.Kind.Operation,h.scope,{worker->
                try {
                    worker.beforePossibleResource()
                    val lease=checkNotNull(store.acquire(worker))
                    val c=lease.writeClaim(worker,lease.observe(worker),claim)
                    initial.set(exactClaim());dir.set(rootWitness())
                    val allocation=lease.beginSessionAllocation(worker,c,claim)
                    check(allocation.beforeCreate(claim.size))
                    ready.countDown()
                    check(release.await(10,TimeUnit.SECONDS))
                    // Actual Job cancellation already happened. The concrete
                    // exact physically attached marker write must record the
                    // synthetic returned ID despite logical revocation.
                    observed.set(allocation.recordKnown(known.sessionId))
                    worker.retained()
                } catch(t:Throwable) {failed.set(t);throw t}
            },{report->drained.set(report);done.countDown()}))
        }
        try {
            check(ready.await(10,TimeUnit.SECONDS))
            try {
                check(main { h.process.retire(h.ticket)===handle.worker })
                handle.cancel()
                check(!handle.job.isActive&&!handle.job.isCompleted)
                check(main { h.process.acquire()==null })
            } finally { release.countDown() }
            check(done.await(25,TimeUnit.SECONDS))
            check(failed.get()==null)
            val k=checkNotNull(observed.get())
            check((k.observation as? OriginalInstallFenceWire.Observation.Held)?.known==known)
            val report=checkNotNull(drained.get())
            check(report.completion==OriginalUpdateProcessSession.Completion.Cancelled&&report.retained&&!report.publish)
            check(same(checkNotNull(initial.get()),exactClaim()));exactKnown();noLaterSlots()
            check(main { h.process.acquire()==null })
            marker("CANCELLED_ATTACHED_WORKER_SYNTHETIC_KNOWN_PERSISTS_HELD")
            finishFixture(before,sentinel,checkNotNull(dir.get()))
        } finally { release.countDown();h.closeHeld() }
    }
}
