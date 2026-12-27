package cn.levanll.stoveside.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.backup.AndroidBackupPreferenceWriter.Outcome
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OriginalBackupPreferenceRoomlessTest {
    private val inst get()=InstrumentationRegistry.getInstrumentation()

    private fun guarded(): Context {
        val args=InstrumentationRegistry.getArguments()
        check(args.getString("original_pref_disposable")=="true")
        check(args.getString("original_pref_synthetic")=="true")
        check(Build.VERSION.SDK_INT==34 && Build.HARDWARE=="ranchu" &&
            Build.FINGERPRINT=="google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys")
        val ctx=inst.targetContext
        check(ctx.packageName=="cn.levanll.stoveside.debug" &&
            inst.context.packageName=="cn.levanll.stoveside.debug.test" &&
            ctx.applicationInfo.uid==Process.myUid() &&
            (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)!=0)
        return ctx
    }

    private fun absent(path: File):Boolean = try { Os.lstat(path.path); false }
        catch(e:ErrnoException) { if(e.errno==OsConstants.ENOENT) true else throw e }

    private fun confirmProductionUntouched(ctx: Context) {
        // Fresh debug process with no Activity. Never open production DB.
        assertTrue(absent(ctx.getDatabasePath("stoveside.db")))
        assertTrue(ctx.getSharedPreferences("stoveside_prefs",Context.MODE_PRIVATE).all.isEmpty())
    }

    private fun direct(ctx: Context): Map<String,*> =
        ctx.getSharedPreferences(AndroidBackupPreferenceWriter.SYNTHETIC_NAME,Context.MODE_PRIVATE).all

    private fun report(phase:String) {
        val pid=Process.myPid()
        check(pid>0)
        inst.addResults(Bundle().apply {
            putString("stove_pref_phase",phase)
            putString("stove_pref_pid",pid.toString())
        })
    }

    @Test fun actualPreferenceFifoCommitAndReadback() {
        val ctx=guarded()
        confirmProductionUntouched(ctx)
        assertTrue(direct(ctx).isEmpty())
        val bridge=BackupRuntimeBridge()
        val adapter=AndroidBackupPreferenceWriter.syntheticFixture(ctx,bridge)
        val duplicateAdapter=AndroidBackupPreferenceWriter.syntheticFixture(ctx,bridge)
        val reservationEntered=CompletableDeferred<Unit>()
        val releaseReservation=CompletableDeferred<Unit>()
        val firstAdapter=AndroidBackupPreferenceWriter.syntheticFixture(ctx,bridge) {
            reservationEntered.complete(Unit)
            releaseReservation.await()
        }
        runBlocking {
            val initial=checkNotNull(adapter.observeSynthetic()).prefs
            assertTrue(initial.raw.isEmpty())
            assertEquals("zh",initial.effectiveLang)
            assertEquals("sound_vibrate",initial.effectiveAlarmMode)
            withContext(Dispatchers.Main.immediate) {
                val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
                try {
                    val events=mutableListOf<String>()
                    val statuses=mutableListOf<Boolean>()
                    val allowFirst=CompletableDeferred<Unit>()
                    val choices=listOf(
                        Triple(Key.LANG,"zh",mapOf("lang" to "zh")),
                        Triple(Key.LANG,"en",mapOf("lang" to "en")),
                        Triple(Key.ALARM,"vibrate",mapOf("lang" to "en","alarm_mode" to "vibrate"))
                    )
                    val jobs=choices.mapIndexed { idx, (key,value,expected) ->
                        checkNotNull(bridge.launchPreferenceWriter(scope,{fail("unexpected busy")},{
                            events += "publish-$idx"
                        },{ ticket ->
                            bridge.requirePreferenceWriter(ticket)
                            if (idx==0) allowFirst.await()
                            val outcome=if(idx==0) coroutineScope {
                                val first=async(start=CoroutineStart.UNDISPATCHED) {
                                    firstAdapter.persist(ticket,key,value)
                                }
                                try {
                                    reservationEntered.await()
                                    try {
                                        duplicateAdapter.persist(ticket,Key.ALARM,"notification")
                                        fail("concurrent duplicate write admitted")
                                    } catch (_:IllegalStateException) { }
                                    assertTrue(direct(ctx).isEmpty()) // first held before actual IO, duplicate no effects
                                    releaseReservation.complete(Unit)
                                    first.await()
                                } finally { if(!first.isCompleted) first.cancel() }
                            } else adapter.persist(ticket,key,value)
                            assertEquals(Outcome.VERIFIED,outcome)
                            try {
                                duplicateAdapter.persist(ticket,Key.ALARM,"notification")
                                fail("repeated write admitted")
                            } catch (_:IllegalStateException) { }
                            assertEquals(expected,direct(ctx))
                            val observed=checkNotNull(adapter.observeSynthetic()).prefs
                            assertEquals(expected.mapValues { Cell.Text(it.value) },observed.raw)
                            bridge.requirePreferenceWriter(ticket)
                            events += "persist-$idx"
                            outcome==Outcome.VERIFIED
                        },{ known ->
                            statuses += known
                            events += "result-$idx"
                        }))
                    }
                    assertEquals(listOf("publish-0","publish-1","publish-2"),events)
                    assertEquals(3,bridge.accounting().ledger.work)
                    allowFirst.complete(Unit)
                    jobs.forEach { it.join() }
                    assertEquals(listOf("publish-0","publish-1","publish-2","persist-0","result-0",
                        "persist-1","result-1","persist-2","result-2"),events)
                    assertEquals(listOf(true,true,true),statuses)
                    assertEquals(0,bridge.accounting().ledger.work)
                    assertFalse(bridge.accounting().ledger.untrackedSafety)
                } finally { scope.cancel() }
            }
            val final=checkNotNull(adapter.observeSynthetic()).prefs
            assertEquals(mapOf("lang" to Cell.Text("en"),"alarm_mode" to Cell.Text("vibrate")),final.raw)
            assertEquals("en",final.effectiveLang)
            assertEquals("vibrate",final.effectiveAlarmMode)
        }
        assertEquals(mapOf("lang" to "en","alarm_mode" to "vibrate"),direct(ctx))
        confirmProductionUntouched(ctx)
        report("WROTE")
    }

    /** Host must establish this is a distinct fresh process, not cached readback. */
    @Test fun actualPreferenceFreshProcessReadback() {
        val ctx=guarded()
        confirmProductionUntouched(ctx)
        assertEquals(mapOf("lang" to "en","alarm_mode" to "vibrate"),direct(ctx))
        val bridge=BackupRuntimeBridge()
        val adapter=AndroidBackupPreferenceWriter.syntheticFixture(ctx,bridge)
        runBlocking {
            val exact=checkNotNull(adapter.observeSynthetic()).prefs
            assertEquals(mapOf("lang" to Cell.Text("en"),"alarm_mode" to Cell.Text("vibrate")),exact.raw)
            assertEquals("en",exact.effectiveLang)
            assertEquals("vibrate",exact.effectiveAlarmMode)
        }
        assertEquals(0,bridge.accounting().ledger.work)
        assertFalse(bridge.accounting().ledger.untrackedSafety)
        confirmProductionUntouched(ctx)
        report("REOPENED")
        // No deletion; only whole owned disposable AVD cleanup.
    }
}
