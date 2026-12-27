package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupRuntimeBridge.WriterTicket
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.data.dao.StoveDao
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Fake DAO only: no Room, Android device, timer or real data. */
class BackupRepositoryGateTest {
    private fun dao(calls:MutableList<String>):StoveDao = Proxy.newProxyInstance(
        StoveDao::class.java.classLoader,arrayOf(StoveDao::class.java)
    ) { _, method, _ ->
        calls.add(method.name)
        when(method.name) {
            "insertNewRecipeWithSteps" -> 7L
            "updateRecipe","deleteStepsOf","updateCook","updateCookStep","updateCookSteps" -> Unit
            "insertSteps" -> listOf(8L)
            else -> error("unexpected fake DAO mutation")
        }
    } as StoveDao

    @Test fun everyRepositoryWriterRejectsForgedOrWrongBridgeTicketBeforeDao() = runBlocking {
        val calls=mutableListOf<String>()
        val bridge=BackupRuntimeBridge()
        val repo=StoveRepository(dao(calls),bridge)
        val recipe=Recipe(id=3,name="Synthetic")
        val step=Step(id=5,recipeId=3,orderNo=0,title="Synthetic step")
        val cook=Cook(id=7,recipeId=3,label="Synthetic cook")
        val cs=CookStep(id=9,cookId=7,stepId=5,orderNo=0,title="Synthetic history",durationSec=0)
        suspend fun rejectAll(ticket:WriterTicket) {
            val actions=listOf<suspend ()->Any?>(
                { repo.saveRecipe(recipe,listOf(step),ticket) },
                { repo.deleteRecipe(recipe,ticket) },
                { repo.startCook(recipe,ticket) },
                { repo.deleteCookIfCurrent(cook,ticket) },
                { repo.updateCook(cook,ticket) },
                { repo.updateCookStep(cs,ticket) },
                { repo.completeStepIfCurrent(cook,cs,100,ticket) },
                { repo.extendCookStepIfCurrent(cs,1,100,ticket) },
                { repo.pauseCookStepIfCurrent(cs,1,ticket) },
                { repo.startCookStepIfCurrent(cs,100,null,ticket) },
                { repo.updateCookStepNote(cs,"fixture changed",ticket) },
                { repo.updateCookSteps(listOf(cs),ticket) },
            )
            for (action in actions) {
                try { action(); fail("unauthorized fake DAO writer") }
                catch (_:IllegalStateException) { }
            }
            assertTrue(calls.isEmpty())
        }
        rejectAll(WriterTicket(Any(),null))
        val other=BackupRuntimeBridge()
        checkNotNull(other.launchCookWriter(this,{fail("busy")}) { rejectAll(it) }).join()
        assertTrue(calls.isEmpty())
    }

    @Test fun oneOwnedTicketSpansLegacySaveAndRetiresAfterWork() = runBlocking {
        val calls=mutableListOf<String>()
        val bridge=BackupRuntimeBridge()
        val repo=StoveRepository(dao(calls),bridge)
        var retired:WriterTicket?=null
        val step=Step(recipeId=0,orderNo=0,title="Synthetic")
        val job=checkNotNull(bridge.launchCookWriter(this,{fail("busy")}) { ticket ->
            retired=ticket
            assertEquals(7L,repo.saveRecipe(Recipe(name="New fixture"),listOf(step),ticket))
            assertEquals(3L,repo.saveRecipe(Recipe(id=3,name="Edit fixture"),listOf(step),ticket))
        })
        job.join()
        assertEquals(listOf("insertNewRecipeWithSteps","updateRecipe","deleteStepsOf","insertSteps"),calls)
        try { repo.updateCook(Cook(id=7,recipeId=3,label="Synthetic"),checkNotNull(retired)); fail("stale") }
        catch (_:IllegalStateException) { }
        assertEquals(4,calls.size)
        assertEquals(0,bridge.accounting().ledger.work)
    }
}
