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
import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException

/**
 * One fresh owned original-debug API34 hardlink fixture diagnosis only.
 * No product store invocation, PackageInstaller/Activity/permission change,
 * real user data, network, alternate path or repeat. Leave whole disposable AVD.
 */
class OriginalInstallFenceHardlinkDiagnostic {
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
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_install_fence_hardlink_diagnostic",value) })
    }

    private data class TestRecord(val file:File,val dev:Long,val ino:Long,val bytes:ByteArray)
    private val slots=listOf("claim-v1","known-v1","ready-v1","commit-attempted-v1")
    private val root get()=File(context.noBackupFilesDir,"stoveside-original-install-fence-v1")
    private val sibling get()=File(context.noBackupFilesDir,"stove-fence-qa-sibling-v1")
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
    private enum class Link { CREATED,EPERM,EACCES,EXDEV,ENOSYS,EOPNOTSUPP,EEXIST,OTHER_ERRNO,SECURITY_EXCEPTION,OTHER_ORDINARY_THROW }
    private enum class State { EXACT_LINK2,EXACT_ABSENT_LINK1,MISMATCH,QUERY_THROW }
    private enum class Bytes { EXACT_LINK2,EXACT_LINK1,MISMATCH_OR_THROW,NOT_OBSERVED }

    @Test fun observeOneSyntheticHardlinkSyscallAndExactStateOnly() {
        val (before,sentinel)=beginFixture()
        val dir=makeRoot();val alias=File(root,slots[0])
        check(rootWitness()==dir&&absent(alias)&&same(sentinel,exactRead(sibling)))
        marker("SYNTHETIC_ROOT_READY")
        val link=try {
            Os.link(sibling.path,alias.path)
            Link.CREATED
        } catch(e:ErrnoException) {
            when(e.errno) {
                OsConstants.EPERM->Link.EPERM
                OsConstants.EACCES->Link.EACCES
                OsConstants.EXDEV->Link.EXDEV
                OsConstants.ENOSYS->Link.ENOSYS
                OsConstants.EOPNOTSUPP->Link.EOPNOTSUPP
                OsConstants.EEXIST->Link.EEXIST
                else->Link.OTHER_ERRNO
            }
        } catch(e:CancellationException) {throw e}
        catch(_:SecurityException) {Link.SECURITY_EXCEPTION}
        catch(_:Exception) {Link.OTHER_ORDINARY_THROW}
        marker("LINK_"+link.name)
        val state=try {
            val target=Os.lstat(sibling.path)
            val targetExact=OsConstants.S_ISREG(target.st_mode)&&target.st_uid==Process.myUid()&&
                target.st_dev==sentinel.dev&&target.st_ino==sentinel.ino&&target.st_size==sentinel.bytes.size.toLong()
            if(link==Link.CREATED) {
                val at=Os.lstat(alias.path)
                if(targetExact&&target.st_nlink==2L&&OsConstants.S_ISREG(at.st_mode)&&
                    at.st_uid==Process.myUid()&&at.st_dev==sentinel.dev&&at.st_ino==sentinel.ino&&
                    at.st_nlink==2L&&at.st_size==target.st_size)State.EXACT_LINK2 else State.MISMATCH
            } else {
                if(targetExact&&target.st_nlink==1L&&absent(alias))State.EXACT_ABSENT_LINK1 else State.MISMATCH
            }
        } catch(e:CancellationException) {throw e}
        catch(_:Exception) { State.QUERY_THROW }
        marker("STATE_"+state.name)
        val bytes=when(state) {
            State.EXACT_LINK2->try {
                if(same(sentinel,exactRead(sibling,2L)))Bytes.EXACT_LINK2 else Bytes.MISMATCH_OR_THROW
            } catch(e:CancellationException) {throw e}
            catch(_:Exception) { Bytes.MISMATCH_OR_THROW }
            State.EXACT_ABSENT_LINK1->try {
                if(same(sentinel,exactRead(sibling)))Bytes.EXACT_LINK1 else Bytes.MISMATCH_OR_THROW
            } catch(e:CancellationException) {throw e}
            catch(_:Exception) { Bytes.MISMATCH_OR_THROW }
            else->Bytes.NOT_OBSERVED
        }
        marker("BYTES_"+bytes.name)
        // No product store invocation or fixture path deletion. Unknown state
        // is observation-only, never authorizes alternative link/cleanup.
        check(rootWitness()==dir)
        marker("SYNTHETIC_ROOT_EXACT_READ_ONLY")
        terminal(before)
    }
}
