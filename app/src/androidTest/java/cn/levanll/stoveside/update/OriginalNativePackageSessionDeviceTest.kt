package cn.levanll.stoveside.update

import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Process
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Fresh hosted isolated original .debug package only. Actual PackageInstaller
 * stage, hash/readback and exact abandon; NO commit, prompt, permission grant,
 * network, Activity, production signer override, user data or install.
 */
class OriginalNativePackageSessionDeviceTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val context=instrumentation.targetContext
    private val args=InstrumentationRegistry.getArguments()
    private val installer get()=context.packageManager.packageInstaller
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
        val allowed=if(Build.VERSION.SDK_INT>=26) context.packageManager.canRequestPackageInstalls() else null
        assertEquals("cn.levanll.stoveside.debug",info.packageName)
        assertEquals("1.0.10",info.versionName)
        assertEquals(11L,code)
        assertEquals(Process.myUid(),application.uid)
        assertTrue(application.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
        return Identity(info.packageName,checkNotNull(info.versionName),code,application.uid,digest,allowed)
    }

    private fun preflight():Identity {
        val api=arg("expectedApi").also { require(it=="24" || it=="34") }.toInt()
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
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_native_package_session",value) })
    }

    /** Counts only exact real port operations, no generalized session enumeration. */
    private data class ExactSessionWitness(val id:Int,val created:Long,val pkg:String,val owner:String,
        val uid:Int,val user:android.os.UserHandle,val size:Long,val mode:Int,val userAction:Int)

    private fun exactUnsealedSession(id:Int):ExactSessionWitness {
        require(Build.VERSION.SDK_INT==34)
        val info=checkNotNull(installer.getSessionInfo(id))
        assertEquals(id,info.sessionId)
        assertTrue(info.createdMillis>0L)
        assertEquals(context.packageName,info.appPackageName)
        assertEquals(context.packageName,info.installerPackageName)
        assertEquals(Process.myUid(),info.installerUid)
        assertEquals(Process.myUserHandle(),info.user)
        assertEquals(expectedBytes(),info.size)
        assertEquals(PackageInstaller.SessionParams.MODE_FULL_INSTALL,info.mode)
        assertEquals(PackageInstaller.SessionParams.USER_ACTION_REQUIRED,info.requireUserAction)
        assertFalse(info.isSealed);assertFalse(info.isCommitted)
        assertFalse(info.isMultiPackage);assertFalse(info.isStaged)
        return ExactSessionWitness(info.sessionId,info.createdMillis,checkNotNull(info.appPackageName),
            checkNotNull(info.installerPackageName),info.installerUid,info.user,info.size,info.mode,info.requireUserAction)
    }

    private inner class PortTrace:OriginalPackageSessionStage.Port {
        private val native=AndroidOriginalPackageSessionPort(context)
        val events=ArrayList<String>()
        var id:Int?=null
            private set
        var witness:ExactSessionWitness?=null
            private set
        private var witnessFailure:Throwable?=null
        var afterCreate:(()->Unit)?=null
        var simulatedCloseFailure=false
        override fun create(bytes:Long):Int {
            assertNull(id)
            val created=native.create(bytes)
            assertTrue(created>0)
            id=created
            try { witness=exactUnsealedSession(created) }
            catch(t:Throwable) { witnessFailure=t } // return known allocated ID to stage before failure
            events.add("create")
            afterCreate?.invoke()
            return created
        }
        override fun open(id:Int):OriginalPackageSessionStage.Session {
            assertEquals(this.id,id)
            witnessFailure?.let { throw it }
            assertEquals(checkNotNull(witness),exactUnsealedSession(id))
            val actual=native.open(id)
            val exactId=actual.id
            assertEquals(id,exactId)
            events.add("open")
            return object:OriginalPackageSessionStage.Session {
                override val id=exactId
                override fun openWriter(bytes:Long):OutputStream {
                    val output=actual.openWriter(bytes)
                    events.add("writer")
                    return output // fsync requires exact native OutputStream
                }
                override fun fsync(output:OutputStream) {
                    actual.fsync(output)
                    events.add("fsync")
                }
                override fun names():Array<String> {
                    val names=actual.names()
                    events.add("names")
                    return names
                }
                override fun openReader():InputStream {
                    val reader=actual.openReader()
                    events.add("reader")
                    return reader
                }
                override fun close() {
                    actual.close()
                    events.add("close")
                    if(simulatedCloseFailure) throw IOException("fixture native close then synthetic uncertainty")
                }
            }
        }
        override fun preparedIdentity(id:Int):OriginalPackageSessionStage.PreparedIdentity {
            assertEquals(this.id,id)
            witnessFailure?.let { throw it }
            assertEquals(checkNotNull(witness),exactUnsealedSession(id))
            val actual=native.preparedIdentity(id)
            assertEquals(OriginalPackageSessionStage.PreparedIdentity.Exact,actual)
            assertEquals(checkNotNull(witness),exactUnsealedSession(id))
            events.add("prepared-identity")
            return actual
        }
        override fun abandon(id:Int) {
            assertEquals(this.id,id)
            assertEquals(checkNotNull(witness),exactUnsealedSession(id))
            native.abandon(id)
            events.add("abandon")
        }
        override fun absent(id:Int):Boolean {
            assertEquals(this.id,id)
            val absent=native.absent(id)
            events.add("absence:"+absent)
            return absent
        }
    }

    private inner class Fixture(expectedDigest:String=shaArg("appSha256")) {
        var live=true
        var quarantine=0
        var sourceOpens=0
        var sourceCloses=0
        val trace=PortTrace()
        val stage=OriginalPackageSessionStage(expectedBytes(),expectedDigest,
            checkpoint={if(!live) throw CancellationException("fixture cancelled")},
            source={
                sourceOpens++
                val raw=FileInputStream(source)
                object:FilterInputStream(raw) {
                    override fun close() {
                        sourceCloses++
                        assertEquals(1,sourceCloses)
                        super.close()
                    }
                }
            },
            onUnconfirmed={quarantine++},port=trace)
        fun exactAbsent() {
            val id=checkNotNull(trace.id)
            assertNull(installer.getSessionInfo(id))
            assertNull(installer.getSessionInfo(id))
            assertEquals(1,trace.events.count { it=="abandon" })
            assertEquals(1,trace.events.count { it=="absence:true" })
        }
        fun exactLive(id:Int) {
            assertEquals(checkNotNull(trace.witness),exactUnsealedSession(id))
        }
    }

    @Test fun exactNativeStageReadbackForgedRefusalAndAbandon() {
        val before=preflight()
        val f=Fixture()
        val ready=(f.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        assertEquals(expectedBytes(),ready.bytes)
        assertEquals(shaArg("appSha256"),ready.sha256)
        assertEquals(f.trace.id,ready.sessionId)
        f.exactLive(ready.sessionId)
        assertEquals(listOf("create","open","writer","fsync","names","reader","names"),f.trace.events)
        assertEquals(1,f.sourceOpens);assertEquals(1,f.sourceCloses)
        assertEquals(0,f.quarantine)
        marker("NATIVE_STAGE_READBACK_EXACT")
        marker("NATIVE_SESSION_USER_UNSEALED_EXACT")
        val forged=OriginalPackageSessionStage.Prepared(ready.sessionId,ready.bytes,ready.sha256)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,f.stage.discard(forged))
        f.exactLive(ready.sessionId)
        marker("FORGED_RECEIPT_REFUSED")
        f.live=false // cleanup still allowed for exact receipt after cancellation
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),f.stage.discard(ready))
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,f.stage.discard(ready))
        f.exactAbsent()
        assertEquals(1,f.trace.events.count { it=="close" })
        assertEquals(0,f.quarantine)
        marker("EXACT_SESSION_ABSENT")
        terminal(before)
    }

    @Test fun nativeCancellationAfterKnownCreateAbandonsWithoutOpen() {
        val before=preflight()
        val f=Fixture()
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.NoAttempt,f.stage.physicalDisposition())
        f.trace.afterCreate={f.live=false}
        try { f.stage.prepare();fail("cancelled create published") }
        catch(e:CancellationException) { assertEquals("fixture cancelled",e.message) }
        assertEquals(listOf("create","abandon","absence:true"),f.trace.events)
        assertEquals(0,f.sourceOpens);assertEquals(0,f.sourceCloses)
        assertEquals(0,f.quarantine)
        f.exactAbsent()
        assertEquals(OriginalPackageSessionStage.PhysicalDisposition.Cleared(checkNotNull(f.trace.id)),f.stage.physicalDisposition())
        marker("CANCEL_KNOWN_CREATE_ABSENT_PHYSICAL_CLEARED_NO_OPEN")
        terminal(before)
    }

    @Test fun nativeWrongDigestRejectsBeforeFsyncAndAbandons() {
        val before=preflight()
        val actual=shaArg("appSha256")
        val wrong=(if(actual[0]=='0') "1" else "0")+actual.substring(1)
        val f=Fixture(wrong)
        assertEquals(OriginalPackageSessionStage.Result.Rejected(true),f.stage.prepare())
        assertEquals(listOf("create","open","writer","close","abandon","absence:true"),f.trace.events)
        assertEquals(1,f.sourceOpens);assertEquals(1,f.sourceCloses)
        assertEquals(0,f.quarantine)
        f.exactAbsent()
        marker("WRONG_DIGEST_REJECTED_NO_FSYNC_ABSENT")
        terminal(before)
    }

    @Test fun simulatedCloseUncertaintyAfterActualNativeCloseNoRetry() {
        val before=preflight()
        val f=Fixture()
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.NoAttempt,f.stage.physicalDisposition())
        val ready=(f.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        assertSame(ready,(f.stage.physicalDisposition() as OriginalPackageSessionStage.PhysicalDisposition.Retained).prepared)
        f.exactLive(ready.sessionId)
        f.trace.simulatedCloseFailure=true
        assertEquals(OriginalPackageSessionStage.Result.Discarded(false),f.stage.discard(ready))
        f.exactAbsent()
        assertEquals(1,f.quarantine)
        assertEquals(1,f.trace.events.count { it=="close" })
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,f.stage.discard(ready))
        assertEquals(1,f.trace.events.count { it=="close" })
        assertEquals(1,f.trace.events.count { it=="abandon" })
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,f.stage.prepare())
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.Unconfirmed,f.stage.physicalDisposition())
        marker("ACTUAL_CLOSE_SYNTHETIC_PHYSICAL_UNCONFIRMED_NO_RETRY")
        terminal(before)
    }
    @Test fun nativePreparedFreshReadbackTwiceNoCommit() {
        val before=preflight()
        val f=Fixture()
        assertSame(OriginalPackageSessionStage.PhysicalDisposition.NoAttempt,f.stage.physicalDisposition())
        val ready=(f.stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        val retained=f.stage.physicalDisposition()
        assertSame(ready,(retained as OriginalPackageSessionStage.PhysicalDisposition.Retained).prepared)
        assertEquals(expectedBytes(),ready.bytes);assertEquals(shaArg("appSha256"),ready.sha256)
        f.exactLive(ready.sessionId)
        val beforeRead=f.trace.events.toList()
        val forged=OriginalPackageSessionStage.Prepared(ready.sessionId,ready.bytes,ready.sha256)
        assertNull(f.stage.recheckPrepared(forged))
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,f.stage.discard(forged))
        assertSame(retained,f.stage.physicalDisposition())
        assertEquals(beforeRead,f.trace.events)
        val first=checkNotNull(f.stage.recheckPrepared(ready))
        val second=checkNotNull(f.stage.recheckPrepared(ready))
        assertSame(ready,first.prepared);assertSame(ready,second.prepared)
        assertEquals(1,first.ordinal);assertEquals(2,second.ordinal);assertNotSame(first,second)
        assertEquals(listOf("prepared-identity","names","reader","names","prepared-identity",
            "prepared-identity","names","reader","names","prepared-identity"),f.trace.events.drop(beforeRead.size))
        assertEquals(1,f.sourceOpens);assertEquals(1,f.sourceCloses)
        assertEquals(0,f.trace.events.count { it=="close"||it=="abandon" })
        assertEquals(0,f.quarantine)
        f.exactLive(ready.sessionId)
        val after=f.trace.events.toList()
        assertNull(f.stage.recheckPrepared(ready))
        assertEquals(after,f.trace.events)
        assertSame(retained,f.stage.physicalDisposition())
        marker("PREPARED_PHYSICAL_RETAINED_TWO_FRESH_READBACKS_NO_COMMIT")
        f.live=false
        assertEquals(OriginalPackageSessionStage.Result.Discarded(true),f.stage.discard(ready))
        f.exactAbsent()
        assertEquals(1,f.trace.events.count{it=="close"})
        assertEquals(0,f.quarantine)
        val cleared=f.stage.physicalDisposition()
        assertEquals(OriginalPackageSessionStage.PhysicalDisposition.Cleared(ready.sessionId),cleared)
        assertEquals(OriginalPackageSessionStage.Result.NotAdmitted,f.stage.discard(ready))
        assertSame(cleared,f.stage.physicalDisposition())
        marker("EXACT_SESSION_ABSENT_PHYSICAL_CLEARED")
        terminal(before)
    }

}
