package cn.levanll.stoveside.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.Sequences
import cn.levanll.stoveside.backup.BackupImportAdmission.TableSequence
import cn.levanll.stoveside.backup.BackupSnapshotArchive.CreatedArchive
import cn.levanll.stoveside.backup.BackupSnapshotArchive.Failure
import cn.levanll.stoveside.backup.BackupSnapshotArchive.Result
import cn.levanll.stoveside.backup.BackupStateWitness.Result.Ready
import com.google.gson.GsonBuilder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Actual disposable debug-only file lane; controlled literal C1-ready
 * projection and fake runtime ownership. C2 Room evidence is separate.
 * No production DB, restore, external document, timer or Activity.
 */
@RunWith(AndroidJUnit4::class)
class OriginalBackupArchiveFileTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val firstId = "12345678-1234-abcd-ef01-1234567890ab"
    private val secondId = "aaaaaaaa-1234-abcd-ef01-1234567890ab"
    private val sample = BackupFile(
        exportedAt=0,
        recipes=listOf(BackupRecipe(3,"青菜 🍳"," note\r\n",11,listOf(BackupStep(17,0,"Cut",0,"")))),
        cooks=listOf(BackupCook(31,3,"#1","done",21,29,listOf(
            BackupCookStep(77,0,"Historical",59," changed ","done",23,25,28),
        ))),
        settings=BackupSettings("en"),
    )
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private fun bytes(p: BackupFile) = gson.toJson(p).toByteArray(Charsets.UTF_8)
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun guard() {
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("original_archive_disposable") == "true")
        check(args.getString("original_archive_synthetic") == "true")
        check(Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.MODEL == "sdk_gphone64_x86_64" &&
            Build.FINGERPRINT == "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        check(inst.targetContext.packageName == "cn.levanll.stoveside.debug")
        check(inst.context.packageName == "cn.levanll.stoveside.debug.test")
        check((inst.targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    }

    private fun witness(): Ready {
        val projection = checkNotNull(BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.decode(bytes(sample))))
        return Ready(BackupImportAdmission.Baseline(
            "a".repeat(64),projection,LiveState.QUIESCENT,LiveState.QUIESCENT,
            Sequences(TableSequence(3,3),TableSequence(17,17),TableSequence(31,31),TableSequence(41,41)),
        ),sample)
    }
    private data class Operation(
        val a: BackupImportAdmission,
        val owner: BackupImportAdmission.Owner,
        val permit: BackupImportAdmission.SnapshotPermit,
        val current: Ready,
    ) {
        fun writer() = BackupSnapshotArchive(a,owner,permit)
    }
    private fun operation(): Operation {
        val current = witness()
        val a = BackupImportAdmission()
        val owner = a.beginSelection()!!
        val review = a.reviewBytes(owner,bytes(sample.copy(exportedAt=100))) as BackupImportAdmission.ReviewResult.Ready
        assertTrue(a.confirm(owner,review.review.choice))
        return Operation(a,owner,a.reserveSnapshot(owner,current.baseline)!!,current)
    }

    private data class Key(val dev: Long,val ino: Long,val uid: Int,val mode: Int)
    private fun key(s: StructStat) = Key(s.st_dev,s.st_ino,s.st_uid,s.st_mode)

    private fun absent(file: File): Boolean = try {
        Os.lstat(file.path); false
    } catch(e: ErrnoException) {
        if (e.errno == OsConstants.ENOENT) true else throw e
    }

    private fun rootKey(root: File): Key {
        val s = Os.lstat(root.path)
        check(OsConstants.S_ISDIR(s.st_mode) && s.st_uid==Process.myUid() && (s.st_mode and 4095)==448)
        check(key(Os.stat(root.path))==key(s))
        check(root.canonicalFile.parentFile==root.parentFile.canonicalFile)
        return key(s)
    }

    private fun fileKey(file: File,size: Int): Key {
        val s = Os.lstat(file.path)
        val k = key(s)
        check(OsConstants.S_ISREG(s.st_mode) && s.st_uid==Process.myUid() &&
            (s.st_mode and 4095)==384 && s.st_nlink==1L && s.st_size==size.toLong())
        check(key(Os.stat(file.path))==k && file.canonicalFile.parentFile==file.parentFile.canonicalFile)
        return k
    }

    private fun rank(t: Throwable): Int = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun choose(first: Throwable?,second: Throwable?): Throwable? = when {
        first==null -> second
        second==null || rank(first)>=rank(second) -> first
        else -> second
    }
    private fun <T> fdOnce(fd: FileDescriptor,block: (FileDescriptor)->T): T {
        val body = runCatching { block(fd) }
        val close = runCatching { Os.close(fd) }
        choose(body.exceptionOrNull(),close.exceptionOrNull())?.let { throw it }
        return body.getOrThrow()
    }

    /** Independent bounded exact read of one identified fixture-created path. */
    private fun independentRead(file: File,expected: Key,size: Int): ByteArray {
        assertEquals(expected,fileKey(file,size))
        val fd = Os.open(file.path,OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,0)
        return fdOnce(fd) {
            assertEquals(expected,key(Os.fstat(it)))
            val output = ByteArray(size)
            var at=0
            while(at<size) {
                val n=Os.read(it,output,at,size-at)
                check(n in 1..(size-at)); at+=n
            }
            check(Os.read(it,ByteArray(1),0,1)==0)
            assertEquals(expected,key(Os.fstat(it)))
            assertEquals(expected,fileKey(file,size))
            output
        }
    }

    /** Fixture-only exclusive creation, never an existing path. */
    private fun createEqualReplacement(file: File,expectedBytes: ByteArray): Key {
        check(absent(file))
        val fd=Os.open(file.path,OsConstants.O_WRONLY or OsConstants.O_CREAT or
            OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,384)
        val expected=fdOnce(fd) {
            val k=key(Os.fstat(it))
            var at=0
            while(at<expectedBytes.size) {
                val count=Os.write(it,expectedBytes,at,expectedBytes.size-at)
                check(count in 1..(expectedBytes.size-at)); at+=count
            }
            Os.fsync(it)
            assertEquals(k,key(Os.fstat(it)))
            k
        }
        assertEquals(expected,fileKey(file,expectedBytes.size))
        return expected
    }

    /** A joined foreign caller must fail before altering the owner's lease. */
    private fun rejectForeignClose(stream: Closeable) {
        val result = AtomicReference<Throwable?>()
        val foreign = Thread {
            try {
                stream.close()
                result.set(AssertionError("foreign close unexpectedly returned"))
            } catch (t: Throwable) { result.set(t) }
        }
        foreign.isDaemon = true
        foreign.start()
        foreign.join(5000)
        assertFalse("foreign close did not terminate",foreign.isAlive)
        assertTrue("foreign close did not reject ownership",result.get() is IOException)
    }

    @Test fun actualExclusiveArchiveLeaseReadbackCollisionAndReplacementHold() {
        guard()
        val context=inst.targetContext
        val preferences=context.getSharedPreferences("stoveside_prefs",Context.MODE_PRIVATE)
        assertTrue(preferences.all.isEmpty())
        val root=File(context.noBackupFilesDir,PrivateSnapshotArchiveStore.DIRECTORY)
        // Entire scope is freshly installed original debug and root absent.
        check(absent(root))
        var ownedRoot: Key?=null
        val ownedFiles=linkedMapOf<File,Pair<Key,Int>>()
        val expected=bytes(sample.copy(exportedAt=200))
        val first=File(root,"$firstId.json")
        val second=File(root,"$secondId.json")
        val moved=File(root,"fixture-held-original")
        fun verifyRoot() { assertEquals(checkNotNull(ownedRoot),rootKey(root)) }
        fun remember(file: File,k: Key,size: Int) {
            verifyRoot(); check(!ownedFiles.containsKey(file))
            assertEquals(k,fileKey(file,size))
            ownedFiles[file]=k to size
        }

        val body=runCatching {
            val op=operation()
            val actual=PrivateSnapshotArchiveStore(context)
            assertTrue(absent(root)) // constructor inert
            val forged=BackupImportAdmission.SnapshotReceipt(
                firstId,true,true,"c".repeat(64),"c".repeat(64),
                op.current.baseline.v1ProjectionSha256,op.current.baseline.typedStateSha256,
            )
            var callbacks=0
            var output: Closeable?=null
            var input: Closeable?=null
            var rejected=0
            fun early() {
                callbacks++
                assertFalse(op.a.snapshotCompleted(op.owner,op.permit,forged))
                assertFalse(op.a.snapshotCompleted(op.owner,op.permit,null))
                assertNull(op.a.reserveCommit(op.owner,op.permit,op.current.baseline))
                assertNull(op.a.claimArchiveAttempt(op.owner,op.permit))
            }
            val archived=actual.scoped { store ->
                op.writer().write(op.current,200,firstId,object : BackupSnapshotArchive.Store {
                    override fun createNew(archiveId: String): CreatedArchive? {
                        early()
                        val lease=store.createNew(archiveId) ?: return null
                        output=lease.output
                        rejectForeignClose(lease.output)
                        rejected++
                        return CreatedArchive(lease.output) {
                            early()
                            val reader=checkNotNull(lease.openRead())
                            input=reader
                            rejectForeignClose(reader)
                            rejected++
                            reader
                        }
                    }
                })
            } as Result.Archived
            assertTrue(actual.drainConfirmed)
            assertEquals(2,callbacks)
            assertEquals(2,rejected)
            // Exact owner repeated close after the successful physical drain.
            checkNotNull(output).close()
            checkNotNull(input).close()
            assertTrue(actual.drainConfirmed)
            ownedRoot=rootKey(root)
            val original=fileKey(first,expected.size)
            remember(first,original,expected.size)
            assertTrue(expected.contentEquals(independentRead(first,original,expected.size)))
            assertEquals(sha(expected),archived.receipt.writtenSha256)
            assertEquals(sha(expected),archived.receipt.readbackSha256)
            assertEquals(op.current.baseline.v1ProjectionSha256,archived.receipt.verifiedV1ProjectionSha256)
            val decoded=BackupV1Decoder.decode(independentRead(first,original,expected.size))
            assertEquals(BackupV1Decoder.Result.Admitted(sample.copy(exportedAt=200)),decoded)
            assertEquals(op.current.baseline.v1ProjectionSha256,BackupStateWitness.readbackProjectionSha256(decoded))
            assertFalse(op.a.snapshotCompleted(op.owner,op.permit,archived.receipt.copy()))
            assertTrue(op.a.snapshotCompleted(op.owner,op.permit,archived.receipt))
            // Deliberately cancel prepared admission. Never reserve a real commit.
            assertEquals(BackupImportAdmission.CancelResult.CANCELLED,op.a.cancel(op.owner))

            val collision=operation()
            val collisionStore=PrivateSnapshotArchiveStore(context)
            val refused=collisionStore.scoped { collision.writer().write(collision.current,200,firstId,it) }
            assertEquals(Result.Hold(Failure.CREATE_UNCONFIRMED,true),refused)
            assertTrue(collisionStore.drainConfirmed)
            verifyRoot()
            assertEquals(original,fileKey(first,expected.size))
            assertTrue(expected.contentEquals(independentRead(first,original,expected.size)))
            assertFalse(collision.a.snapshotCompleted(collision.owner,collision.permit,null))
            assertNull(collision.a.reserveCommit(collision.owner,collision.permit,collision.current.baseline))

            // Test-only adversarial replacement of an exact fixture-created
            // file after its write close, while the actual O_RDONLY anchor
            // remains alive. Same bytes/name is not same inode.
            val drift=operation()
            val driftStore=PrivateSnapshotArchiveStore(context)
            val held=driftStore.scoped { store ->
                drift.writer().write(drift.current,200,secondId,object : BackupSnapshotArchive.Store {
                    override fun createNew(archiveId: String): CreatedArchive? {
                        val lease=store.createNew(archiveId) ?: return null
                        return CreatedArchive(lease.output) {
                            verifyRoot()
                            val before=fileKey(second,expected.size)
                            remember(second,before,expected.size)
                            assertTrue(expected.contentEquals(independentRead(second,before,expected.size)))
                            check(absent(moved))
                            Os.rename(second.path,moved.path)
                            check(absent(second))
                            assertEquals(before,fileKey(moved,expected.size))
                            ownedFiles.remove(second)
                            remember(moved,before,expected.size)
                            val replacement=createEqualReplacement(second,expected)
                            assertNotEquals(before,replacement)
                            remember(second,replacement,expected.size)
                            // Real lease must reject new entry despite equal bytes.
                            lease.openRead()
                        }
                    }
                })
            }
            assertEquals(Result.Hold(Failure.READBACK_UNCONFIRMED,true),held)
            assertTrue(driftStore.drainConfirmed)
            assertFalse(drift.a.snapshotCompleted(drift.owner,drift.permit,null))
            assertNull(drift.a.reserveCommit(drift.owner,drift.permit,drift.current.baseline))
            verifyRoot()
            for ((file,pair) in ownedFiles) {
                assertEquals(pair.first,fileKey(file,pair.second))
                assertTrue(expected.contentEquals(independentRead(file,pair.first,pair.second)))
            }
            assertTrue(preferences.all.isEmpty())
        }
        val cleanup=runCatching {
            if (ownedRoot==null) {
                // Do not delete an unverified root/partial file on early failure.
                check(absent(root))
            } else {
                verifyRoot()
                check(root.list()?.toSet()==ownedFiles.keys.map { it.name }.toSet())
                for ((file,pair) in ownedFiles) {
                    verifyRoot()
                    check(fileKey(file,pair.second)==pair.first)
                    Os.remove(file.path) // only fixture-created exact object
                    check(absent(file))
                }
                verifyRoot()
                check(root.list()?.isEmpty()==true)
                Os.remove(root.path)
                check(absent(root))
            }
        }
        choose(body.exceptionOrNull(),cleanup.exceptionOrNull())?.let { throw it }
        assertTrue(preferences.all.isEmpty())
    }
}
