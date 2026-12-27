package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupRuntimeBridge.PreferenceTicket
import cn.levanll.stoveside.backup.BackupProcessFence.Service
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Key
import cn.levanll.stoveside.backup.BackupRuntimeBridge.PreferenceWritePermit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupPreferenceWriterTest {
    @Test fun queueBeforeReentrantPublicationAndStrictSharedFifo() = runBlocking {
        val bridge = BackupRuntimeBridge()
        val events = mutableListOf<String>()
        val entered = CompletableDeferred<PreferenceTicket>()
        val release = CompletableDeferred<Unit>()
        var second: Job? = null
        val outer = checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")}, {
            events += "publish-lang"
            second = checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")}, {
                events += "publish-alarm"
            }, { ticket ->
                bridge.requirePreferenceWriter(ticket)
                events += "persist-alarm"
                true
            }, { known -> assertTrue(known); events += "result-alarm" }))
        }, { ticket ->
            bridge.requirePreferenceWriter(ticket)
            try { BackupRuntimeBridge().requirePreferenceWriter(ticket); fail("foreign ticket") }
            catch (_: IllegalStateException) { }
            events += "persist-lang"
            entered.complete(ticket)
            release.await()
            bridge.requirePreferenceWriter(ticket)
            true
        }, { known -> assertTrue(known); events += "result-lang" }))
        val exact = entered.await()
        assertEquals(listOf("publish-lang","publish-alarm","persist-lang"),events)
        assertEquals(2,bridge.accounting().ledger.work)
        release.complete(Unit)
        outer.join(); checkNotNull(second).join()
        assertEquals(listOf("publish-lang","publish-alarm","persist-lang","result-lang","persist-alarm","result-alarm"),events)
        assertEquals(0,bridge.accounting().ledger.work)
        assertFalse(bridge.accounting().ledger.untrackedSafety)
        try { bridge.requirePreferenceWriter(exact); fail("stale ticket") }
        catch (_: IllegalStateException) { }
        val forged = PreferenceTicket(Any(),null)
        try { bridge.requirePreferenceWriter(forged); fail("forged ticket") }
        catch (_: IllegalStateException) { }
    }

    @Test fun canceledPublishedWaiterAndPhysicalFalseRemainUnknownButOrdinaryContinues() = runBlocking {
        val bridge = BackupRuntimeBridge()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")},{},{
            entered.complete(Unit); release.await(); true
        },{ assertTrue(it) }))
        entered.await()
        var published=false
        var persisted=false
        val canceled = checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")},{
            published=true
        },{ persisted=true; true },{ fail("canceled waiter callback") }))
        assertTrue(published)
        canceled.cancel(); canceled.join()
        assertFalse(persisted)
        assertTrue(bridge.accounting().ledger.untrackedSafety)
        assertEquals(1,bridge.accounting().ledger.work)
        release.complete(Unit); first.join()
        var observed:Boolean?=null
        val failed=checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")},{},
            { false },{ observed=it }))
        failed.join()
        assertEquals(false,observed)
        assertEquals(0,bridge.accounting().ledger.work)
        assertTrue(bridge.accounting().ledger.untrackedSafety)
        val later=checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")},{},
            { true },{ assertTrue(it) }))
        later.join()
        assertTrue(bridge.accounting().ledger.untrackedSafety)
    }

    @Test fun exactOneShotReservationRejectsConcurrentAndRepeatedRequestsAcrossAdapters() = runBlocking {
        val bridge=BackupRuntimeBridge()
        val owner=Any()
        val other=Any()
        var old:PreferenceTicket?=null
        var oldPermit:PreferenceWritePermit?=null
        fun denied(block:()->Unit) {
            try { block(); fail("unexpected additional write authority") }
            catch (_:IllegalStateException) { }
        }
        val job=checkNotNull(bridge.launchPreferenceWriter(this,{fail("busy")},{},{ ticket ->
            old=ticket
            val permit=bridge.reservePreferenceWrite(ticket,owner,Key.LANG,"en")
            oldPermit=permit
            bridge.requirePreferenceWrite(ticket,permit,owner,Key.LANG,"en")
            // First reservation remains live while a distinct worker attempts
            // a different adapter and key; no write is authorized twice.
            coroutineScope {
                async(Dispatchers.Default) {
                    denied { bridge.reservePreferenceWrite(ticket,other,Key.ALARM,"notification") }
                }.await()
            }
            denied { bridge.reservePreferenceWrite(ticket,owner,Key.LANG,"en") }
            denied { bridge.requirePreferenceWrite(ticket,permit,other,Key.LANG,"en") }
            denied { bridge.requirePreferenceWrite(ticket,permit,owner,Key.LANG,"zh") }
            denied { bridge.requirePreferenceWrite(ticket,permit,owner,Key.ALARM,"en") }
            val fabricated=PreferenceWritePermit(owner,Key.LANG,"en")
            denied { bridge.requirePreferenceWrite(ticket,fabricated,owner,Key.LANG,"en") }
            false // physical uncertainty never resets the reservation
        },{ assertFalse(it) }))
        job.join()
        val ticket=checkNotNull(old)
        val permit=checkNotNull(oldPermit)
        denied { bridge.reservePreferenceWrite(ticket,owner,Key.LANG,"en") }
        denied { bridge.requirePreferenceWrite(ticket,permit,owner,Key.LANG,"en") }
        assertTrue(bridge.accounting().ledger.untrackedSafety)
    }

    @Test fun overflowPreservesOrdinaryPreferenceAndSafetyButNoAuthority() = runBlocking {
        val bridge=BackupRuntimeBridge()
        repeat(BackupProcessFence.MAX_TRACKED) { checkNotNull(bridge.prepareService(Service.TIMER)) }
        var accepted=false
        val job=checkNotNull(bridge.launchPreferenceWriter(this,{fail("capacity cannot deny ordinary")},
            { accepted=true },{ ticket -> bridge.requirePreferenceWriter(ticket); true },{ assertTrue(it) }))
        assertTrue(accepted)
        job.join()
        assertTrue(bridge.accounting().ledger.untrackedSafety)
        var safety=false
        bridge.safety { safety=true }
        assertTrue(safety)
    }
}
