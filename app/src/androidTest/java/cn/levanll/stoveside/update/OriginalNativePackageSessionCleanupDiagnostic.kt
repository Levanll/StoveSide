package cn.levanll.stoveside.update

import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * One fresh API34 original .debug diagnostic: exact close/abandon/absence observations only.
 * No prior functional test rerun; NO commit, prompt, permission grant,
 * network, Activity, production signer override, user data or install.
 */
class OriginalNativePackageSessionCleanupDiagnostic {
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
        val api=arg("expectedApi").also { require(it=="34") }.toInt()
        assertEquals(api,Build.VERSION.SDK_INT)
        assertEquals("ranchu",Build.HARDWARE)
        assertEquals(arg("expectedHardware"),Build.HARDWARE)
        val model="sdk_gphone64_x86_64"
        val fingerprint="google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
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
        instrumentation.sendStatus(2,android.os.Bundle().apply { putString("original_native_package_session_diagnostic",value) })
    }

    private enum class Call { NOT_RUN, OK, ORDINARY_THROW, CANCELLED, FATAL }
    private enum class FirstAbsence { NOT_RUN, ABSENT, PRESENT, ORDINARY_THROW, CANCELLED, FATAL }
    private enum class Presence { ABSENT, PRESENT_EXACT, FOREIGN_OR_CHANGED, OBSERVATION_THROW }
    private enum class Discard { CLEARED, UNCONFIRMED, CANCELLED, FATAL, OTHER }

    private fun callFailure(t:Throwable):Call=when {
        t is CancellationException -> Call.CANCELLED
        t !is Exception -> Call.FATAL
        else -> Call.ORDINARY_THROW
    }
    private fun absenceFailure(t:Throwable):FirstAbsence=when {
        t is CancellationException -> FirstAbsence.CANCELLED
        t !is Exception -> FirstAbsence.FATAL
        else -> FirstAbsence.ORDINARY_THROW
    }

    /** Actual platform port, no second mutation. Exact result enums only. */
    private inner class Trace:OriginalPackageSessionStage.Port {
        private val native=AndroidOriginalPackageSessionPort(context)
        var ownedId:Int?=null
            private set
        var close=Call.NOT_RUN
            private set
        var abandon=Call.NOT_RUN
            private set
        var first=FirstAbsence.NOT_RUN
            private set
        var closeCalls=0
            private set
        var abandonCalls=0
            private set
        var absenceCalls=0
            private set
        override fun create(bytes:Long):Int {
            check(ownedId==null)
            val id=native.create(bytes)
            check(id>0)
            ownedId=id
            return id
        }
        override fun open(id:Int):OriginalPackageSessionStage.Session {
            check(ownedId==id)
            val actual=native.open(id)
            val exact=actual.id
            check(exact==id)
            return object:OriginalPackageSessionStage.Session {
                override val id=exact
                override fun openWriter(bytes:Long):OutputStream=actual.openWriter(bytes)
                override fun fsync(output:OutputStream)=actual.fsync(output)
                override fun names(): Array<String> = actual.names()
                override fun openReader():InputStream=actual.openReader()
                override fun close() {
                    check(++closeCalls==1)
                    try { actual.close();this@Trace.close=Call.OK }
                    catch(t:Throwable) { this@Trace.close=callFailure(t);throw t }
                }
            }
        }
        override fun abandon(id:Int) {
            check(ownedId==id && ++abandonCalls==1)
            try { native.abandon(id);abandon=Call.OK }
            catch(t:Throwable) { abandon=callFailure(t);throw t }
        }
        override fun absent(id:Int):Boolean {
            check(ownedId==id && ++absenceCalls==1)
            return try {
                native.absent(id).also { first=if(it) FirstAbsence.ABSENT else FirstAbsence.PRESENT }
            } catch(t:Throwable) { first=absenceFailure(t);throw t }
        }
    }

    private data class ReadyWitness(val id:Int,val created:Long,val size:Long,
        val mode:Int,val userAction:Int)

    private fun sameOwner(info:PackageInstaller.SessionInfo,id:Int):Boolean =
        info.sessionId==id && info.appPackageName==context.packageName &&
            info.installerPackageName==context.packageName &&
            info.installerUid==Process.myUid() && !info.isCommitted &&
            !info.isMultiPackage && !info.isStaged

    private fun witness(id:Int):ReadyWitness {
        // This diagnostic hard-gates API34 before any session effect.
        val info=checkNotNull(installer.getSessionInfo(id))
        check(sameOwner(info,id) && info.createdMillis>0L &&
            info.size==expectedBytes() && info.mode==PackageInstaller.SessionParams.MODE_FULL_INSTALL &&
            info.requireUserAction==PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        return ReadyWitness(id,info.createdMillis,info.size,info.mode,info.requireUserAction)
    }

    private fun observe(witness:ReadyWitness):Presence {
        // One read-only exact known session ID AND original creation witness.
        // Never enumerate, reopen, close, abandon, commit, retry, or mutate.
        return try {
            val info=installer.getSessionInfo(witness.id) ?: return Presence.ABSENT
            if(sameOwner(info,witness.id) && info.createdMillis==witness.created &&
                info.size==witness.size && info.mode==witness.mode &&
                info.requireUserAction==witness.userAction) Presence.PRESENT_EXACT
            else Presence.FOREIGN_OR_CHANGED
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { Presence.OBSERVATION_THROW }
    }

    @Test fun observeSingleNativeCloseAbandonAndExactSessionAbsence() {
        val before=preflight()
        val trace=Trace()
        var live=true
        var quarantine=0
        val stage=OriginalPackageSessionStage(expectedBytes(),shaArg("appSha256"),
            checkpoint={if(!live) throw CancellationException("fixture revoked")},
            source={FileInputStream(source)},onUnconfirmed={quarantine++},port=trace)
        // Same native staging path, without previous test's forged-receipt or
        // product success assertions. Only obtain a known exact uncommitted ID.
        val ready=(stage.prepare() as OriginalPackageSessionStage.Result.Ready).prepared
        val id=checkNotNull(trace.ownedId)
        check(ready.sessionId==id)
        val original=witness(id)
        check(observe(original)==Presence.PRESENT_EXACT)
        marker("STAGE_READY_UNCOMMITTED")

        live=false
        var terminal:Throwable?=null
        val discard=try {
            when(val result=stage.discard(ready)) {
                is OriginalPackageSessionStage.Result.Discarded ->
                    if(result.cleanupVerified) Discard.CLEARED else Discard.UNCONFIRMED
                else -> Discard.OTHER
            }
        } catch(t:Throwable) {
            terminal=t
            when {
                t is CancellationException -> Discard.CANCELLED
                t !is Exception -> Discard.FATAL
                else -> Discard.OTHER
            }
        }
        marker("CLOSE_"+trace.close.name)
        marker("ABANDON_"+trace.abandon.name)
        marker("FIRST_ABSENCE_"+trace.first.name)
        marker("DISCARD_"+discard.name)
        marker("QUARANTINE_"+when(quarantine){0->"ZERO";1->"ONE";else->"OTHER"})
        // Show terminal errors without treating them as observed clean result.
        terminal?.let { throw it }
        check(trace.closeCalls==1 && trace.abandonCalls==1 && trace.absenceCalls in 0..1)
        // Observe exact known ID after the one abandon; no extra cleanup call.
        val immediate=observe(original)
        marker("AFTER_"+immediate.name)
        // Once exact absence was observed, any later presence is inconsistent
        // and is not a continuation of this owned session. Stop before polling.
        if(trace.first==FirstAbsence.ABSENT) check(immediate==Presence.ABSENT)
        var final=immediate
        val deadline=SystemClock.elapsedRealtime()+5000L
        var samples=1
        while(final==Presence.PRESENT_EXACT && samples<26 && SystemClock.elapsedRealtime()<deadline) {
            val left=deadline-SystemClock.elapsedRealtime()
            if(left<=0) break
            SystemClock.sleep(minOf(200L,left))
            if(SystemClock.elapsedRealtime()>=deadline) break
            final=observe(original);samples++
        }
        marker("FINAL_"+final.name)
        marker("READBACK_"+if(samples==1)"IMMEDIATE_ONLY" else "BOUNDED_POLL")
        // Diagnostic success means observations completed, not product discard
        // success. Unexpected foreign/error state stops this diagnostic.
        check(immediate==Presence.PRESENT_EXACT || immediate==Presence.ABSENT)
        check(final==Presence.PRESENT_EXACT || final==Presence.ABSENT)
        if(discard==Discard.CLEARED) {
            check(trace.close==Call.OK && trace.abandon==Call.OK &&
                trace.first==FirstAbsence.ABSENT && quarantine==0 &&
                immediate==Presence.ABSENT && final==Presence.ABSENT)
        } else if(discard==Discard.UNCONFIRMED) check(quarantine==1)
        else error("Unexpected diagnostic discard result")
        terminal(before)
    }
}
