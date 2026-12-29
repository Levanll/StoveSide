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
class OriginalInstallFenceStoreDeviceTest {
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
    private fun grant(receipt:AndroidOriginalInstallFenceStore.Receipt,worker:OriginalUpdateProcessSession.Worker)=
        AndroidOriginalInstallFenceStore.TerminalGrant(receipt,worker)

    private data class Filled(val lease:AndroidOriginalInstallFenceStore.Lease,
        val receipt:AndroidOriginalInstallFenceStore.Receipt,val empty:AndroidOriginalInstallFenceStore.Receipt,
        val dir:Pair<Long,Long>,val records:List<TestRecord>)
    private fun fill(h:Harness,store:AndroidOriginalInstallFenceStore):Filled {
        val loaded=h.run(OriginalUpdateProcessSession.Kind.Operation){ worker->
            worker.beforePossibleResource()
            val lease=checkNotNull(store.acquire(worker))
            check(store.acquire(worker)==null) // global exact reentry denied
            val empty=lease.observe(worker)
            check(empty.observation===OriginalInstallFenceWire.Observation.NoSlotsObserved)
            val c=lease.writeClaim(worker,empty,claim)
            val dir=rootWitness()
            val prior=ArrayList<TestRecord>()
            fun checkNext(index:Int) {
                check(prior.all { same(it,exactRead(it.file)) })
                val record=exactRead(File(root,slots[index]))
                check(record.bytes.contentEquals(expectedSlots[index]));prior.add(record)
            }
            checkNext(0)
            val k=lease.writeKnown(worker,c,known);checkNext(1)
            val r=lease.writeReady(worker,k,ready);checkNext(2)
            val m=lease.writeCommitAttempted(worker,r,attempted);checkNext(3)
            check((m.observation as? OriginalInstallFenceWire.Observation.Held)?.stage==
                OriginalInstallFenceWire.Stage.CommitAttempted)
            val records=slots.mapIndexed { i, name->exactRead(File(root,name)).also {
                check(it.bytes.contentEquals(expectedSlots[i]))
            } }
            check(prior.indices.all { same(prior[it],records[it]) }&&rootWitness()==dir)
            worker.retained()
            Filled(lease,m,empty,dir,records)
        }
        check(loaded.report.completion==OriginalUpdateProcessSession.Completion.Completed&&loaded.report.retained)
        val filled=loaded.result.getOrThrow()
        check(!main { filled.lease.releaseAfterDrain(loaded.report) })
        return filled
    }

    @Test fun fourSlotsExactAndCleanOnlyAfterActualDrain() {
        val (before,sentinel)=beginFixture()
        val h=Harness()
        val store=AndroidOriginalInstallFenceStore(context,h.process,::grant)
        try {
            val filled=fill(h,store)
            marker("FOUR_EXACT_DURABLE_SLOTS_RETAINED")
            val done=h.run(OriginalUpdateProcessSession.Kind.Cleanup,onDrain={ report->
                check(!filled.lease.releaseAfterDrain(report.copy()))
                check(filled.lease.releaseAfterDrain(report))
                check(!filled.lease.releaseAfterDrain(report))
            }){ worker->
                check(filled.lease.clearExactTerminal(worker,filled.receipt))
                check(slots.all { absent(File(root,it)) })
                worker.cleared()
                true
            }
            check(done.result.getOrThrow())
            check(done.report.completion==OriginalUpdateProcessSession.Completion.Completed&&!done.report.retained)
            check(!main { filled.lease.releaseAfterDrain(done.report) })
            marker("EXACT_TERMINAL_CLEAR_RELEASE_AFTER_DRAIN")
            finishFixture(before,sentinel,filled.dir)
        } finally { h.closeClean() }
    }

    @Test fun preexistingClaimDisappearanceNeverReauthorizes() {
        val (before,sentinel)=beginFixture()
        val dir=makeRoot()
        val existing=createSynthetic(File(root,slots[0]),expectedSlots[0])
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process,::grant)
        try {
            val saw=h.run(OriginalUpdateProcessSession.Kind.Operation){ worker->
                worker.beforePossibleResource()
                val lease=checkNotNull(store.acquire(worker))
                val receipt=lease.observe(worker)
                check((receipt.observation as? OriginalInstallFenceWire.Observation.Held)?.stage==
                    OriginalInstallFenceWire.Stage.ClaimOnly)
                worker.retained()
                lease
            }
            val lease=saw.result.getOrThrow()
            marker("PREEXISTING_CLAIM_HELD")
            removeSynthetic(existing,dir) // fixture-owned exact synthetic external disappearance only
            val refused=h.run(OriginalUpdateProcessSession.Kind.Operation){ worker->
                val empty=lease.observe(worker)
                check(empty.observation===OriginalInstallFenceWire.Observation.NoSlotsObserved)
                lease.writeClaim(worker,empty,claim) // must throw before mutation
            }
            check(refused.result.exceptionOrNull() is IOException)
            check(refused.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed)
            check(slots.all { absent(File(root,it)) })
            check(!main { lease.releaseAfterDrain(refused.report) })
            marker("DISAPPEARED_PREEXISTING_STICKY_NO_NEW_CLAIM")
            finishFixture(before,sentinel,dir)
        } finally { h.closeHeld() }
    }

    @Test fun wrongTerminalGrantNoMarkerRemoved() {
        val (before,sentinel)=beginFixture()
        val h=Harness()
        val old=AtomicReference<AndroidOriginalInstallFenceStore.Receipt?>()
        val store=AndroidOriginalInstallFenceStore(context,h.process){_,worker->grant(checkNotNull(old.get()),worker)}
        try {
            val filled=fill(h,store);old.set(filled.empty)
            marker("FOUR_EXACT_DURABLE_SLOTS_RETAINED")
            val refused=h.run(OriginalUpdateProcessSession.Kind.Cleanup){worker->
                filled.lease.clearExactTerminal(worker,filled.receipt)
            }
            check(refused.result.exceptionOrNull() is IOException)
            check(refused.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed)
            check(filled.records.all { same(it,exactRead(it.file)) })
            check(!main { filled.lease.releaseAfterDrain(refused.report) })
            marker("WRONG_TERMINAL_GRANT_NO_REMOVAL")
            finishFixture(before,sentinel,filled.dir)
        } finally { h.closeHeld() }
    }

    @Test fun caughtAuthorityReentryStillBlocksAllRemoval() {
        val (before,sentinel)=beginFixture()
        val h=Harness()
        lateinit var exact:AndroidOriginalInstallFenceStore.Lease
        val store=AndroidOriginalInstallFenceStore(context,h.process){receipt,worker->
            try { exact.observe(worker);error("Unexpected reentry") }
            catch(e:IOException) { /* caught by trusted synthetic authority */ }
            grant(receipt,worker)
        }
        try {
            val filled=fill(h,store);exact=filled.lease
            marker("FOUR_EXACT_DURABLE_SLOTS_RETAINED")
            val refused=h.run(OriginalUpdateProcessSession.Kind.Cleanup){worker->
                exact.clearExactTerminal(worker,filled.receipt)
            }
            check(refused.result.exceptionOrNull() is IOException)
            check(refused.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed)
            check(filled.records.all { same(it,exactRead(it.file)) })
            check(!main { exact.releaseAfterDrain(refused.report) })
            marker("CAUGHT_REENTRY_STICKY_NO_REMOVAL")
            finishFixture(before,sentinel,filled.dir)
        } finally { h.closeHeld() }
    }

    @Test fun malformedClaimHeldWithoutMutation() {
        val (before,sentinel)=beginFixture()
        val dir=makeRoot()
        val bad=createSynthetic(File(root,slots[0]),byteArrayOf(65,66,67,10))
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process,::grant)
        try {
            val result=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                worker.beforePossibleResource()
                val lease=checkNotNull(store.acquire(worker))
                val receipt=lease.observe(worker)
                check(receipt.observation===OriginalInstallFenceWire.Observation.InvalidOrIncomplete)
                // Even disappearance/invalid alone is not empty release or authority.
                try { lease.writeClaim(worker,receipt,claim);error("Unexpected invalid claim admission") }
                catch(e:IOException) { /* exact refusal */ }
                lease
            }
            val lease=result.result.getOrThrow()
            check(result.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed&&result.report.retained&&
                same(bad,exactRead(bad.file))&&slots.drop(1).all{absent(File(root,it))})
            check(!main { lease.releaseAfterDrain(result.report) })
            marker("MALFORMED_CLAIM_HELD_NO_MUTATION")
            finishFixture(before,sentinel,dir)
        } finally { h.closeHeld() }
    }
    @Test fun symbolicClaimNeverReadsOrRemovesSyntheticTarget() {
        val (before,sentinel)=beginFixture()
        val dir=makeRoot();val alias=File(root,slots[0])
        Os.symlink(sibling.path,alias.path)
        val link=Os.lstat(alias.path)
        check(OsConstants.S_ISLNK(link.st_mode)&&Os.readlink(alias.path)==sibling.path)
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process,::grant)
        try {
            val refused=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                worker.beforePossibleResource()
                checkNotNull(store.acquire(worker)).observe(worker)
            }
            check(refused.result.exceptionOrNull() is IOException)
            check(refused.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed)
            val exact=Os.lstat(alias.path)
            check(OsConstants.S_ISLNK(exact.st_mode)&&exact.st_dev==link.st_dev&&exact.st_ino==link.st_ino&&
                Os.readlink(alias.path)==sibling.path&&same(sentinel,exactRead(sibling)))
            check(slots.drop(1).all { absent(File(root,it)) })
            marker("SYMLINK_CLAIM_HELD_TARGET_UNCHANGED")
            finishFixture(before,sentinel,dir)
        } finally { h.closeHeld() }
    }

    @Test fun hardLinkedClaimHeldWithoutUnlink() {
        val (before,sentinel)=beginFixture()
        val dir=makeRoot();val alias=File(root,slots[0])
        Os.link(sibling.path,alias.path)
        val link=Os.lstat(alias.path)
        check(link.st_dev==sentinel.dev&&link.st_ino==sentinel.ino&&link.st_nlink==2L)
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process,::grant)
        try {
            val refused=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                worker.beforePossibleResource()
                checkNotNull(store.acquire(worker)).observe(worker)
            }
            check(refused.result.exceptionOrNull() is IOException)
            check(refused.report.completion==OriginalUpdateProcessSession.Completion.Unconfirmed)
            val exact=Os.lstat(alias.path);val target=Os.lstat(sibling.path)
            check(exact.st_dev==link.st_dev&&exact.st_ino==link.st_ino&&exact.st_nlink==2L&&
                target.st_dev==link.st_dev&&target.st_ino==link.st_ino&&target.st_nlink==2L)
            check(slots.drop(1).all { absent(File(root,it)) })
            marker("HARDLINK_CLAIM_HELD_NO_UNLINK")
            check(same(sentinel,exactRead(sibling,2L)))
            finishFixture(before,sentinel,dir,2L)
        } finally { h.closeHeld() }
    }

    @Test fun cancelledActualDrainAfterStorageClearRefusesForgedCompletion() {
        val (before,sentinel)=beginFixture()
        val h=Harness();val store=AndroidOriginalInstallFenceStore(context,h.process,::grant)
        try {
            val filled=fill(h,store)
            marker("FOUR_EXACT_DURABLE_SLOTS_RETAINED")
            val cancelled=h.run(OriginalUpdateProcessSession.Kind.Cleanup,onDrain={ report->
                check(report.completion==OriginalUpdateProcessSession.Completion.Cancelled)
                check(!report.retained && !report.worker.isPhysicallyAttached())
                check(!filled.lease.releaseAfterDrain(report.copy(
                    completion=OriginalUpdateProcessSession.Completion.Completed,retained=false)))
                check(!filled.lease.releaseAfterDrain(report))
            }){ worker->
                check(filled.lease.clearExactTerminal(worker,filled.receipt))
                check(slots.all { absent(File(root,it)) })
                worker.cleared()
                throw CancellationException("synthetic cancellation after verified marker storage clear")
            }
            check(cancelled.result.exceptionOrNull() is CancellationException)
            check(cancelled.report.completion==OriginalUpdateProcessSession.Completion.Cancelled)
            val denied=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                check(store.acquire(worker)==null);true
            }
            check(denied.result.getOrThrow())
            check(slots.all { absent(File(root,it)) })
            marker("CANCELLED_DRAIN_FORGED_CLEAN_REFUSED_NEW_LEASE_BLOCKED")
            finishFixture(before,sentinel,filled.dir)
        } finally { h.closeHeld() }
    }


    @Test fun restartEqualByteReplacementAfterFirstAnchoredObservationRefusesBeforeStatusEffect() {
        val (before,sentinel)=beginFixture()
        val dir=makeRoot()
        val original=slots.mapIndexed{i,name->createSynthetic(File(root,name),expectedSlots[i])}
        val h=Harness()
        var grants=0
        var statusEffects=0
        var replacement:TestRecord?=null
        val store=AndroidOriginalInstallFenceStore(context,h.process){receipt,worker->
            grants++;grant(receipt,worker)
        }
        try {
            val loaded=h.run(OriginalUpdateProcessSession.Kind.Operation){worker->
                worker.beforePossibleResource()
                checkNotNull(store.acquire(worker)).also{worker.retained()}
            }
            check(loaded.report.completion==OriginalUpdateProcessSession.Completion.Completed&&loaded.report.retained)
            val lease=loaded.result.getOrThrow()
            val done=h.run(OriginalUpdateProcessSession.Kind.Cleanup){worker->
                lease.clearExactRestartTerminal(worker){receipt,witness->
                    check((receipt.observation as? OriginalInstallFenceWire.Observation.Held)?.stage==
                        OriginalInstallFenceWire.Stage.CommitAttempted)
                    witness()
                    // Synthetic fixture owns this path; product still holds its original fd.
                    removeSynthetic(original[0],dir)
                    val sameBytes=createSynthetic(original[0].file,original[0].bytes)
                    replacement=sameBytes
                    check(sameBytes.ino!=original[0].ino||sameBytes.dev!=original[0].dev)
                    witness() // must reject replacement before any simulated status effect
                    statusEffects++
                    true
                }
            }
            check(done.result.isFailure&&done.report.retained&&h.process.isQuarantined())
            check(grants==0&&statusEffects==0)
            check(same(checkNotNull(replacement),exactRead(original[0].file)))
            check(original.drop(1).all{same(it,exactRead(it.file))})
            marker("RESTART_EQUAL_BYTES_REPLACEMENT_HELD_ZERO_STATUS_OR_GRANT")
            finishFixture(before,sentinel,dir)
        } finally {h.closeHeld()}
    }
}
