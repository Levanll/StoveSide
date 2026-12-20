package cn.levanll.stoveside

import android.database.sqlite.SQLiteConstraintException
import android.os.Build
import android.os.Bundle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NewRecipeAtomicRoomTest {
    @Test fun secondStepFailureRollsBackTheEntireNewRecipe() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        check(InstrumentationRegistry.getArguments().getString("stoveNewRecipeAtomicQaDisposable") == "true" &&
            ctx.packageName == "cn.levanll.stoveside.debug" && BuildConfig.DEBUG &&
            Build.VERSION.SDK_INT == 34 && Build.HARDWARE == "ranchu" &&
            Build.FINGERPRINT.contains("sdk_gphone") && Build.SUPPORTED_ABIS.firstOrNull() == "x86_64")
        val dbFile = ctx.getDatabasePath("stoveside.db")
        fun diskArtifacts() = listOf("", "-wal", "-shm").any { dbFile.resolveSibling(dbFile.name + it).exists() }
        assertFalse(diskArtifacts())
        fun evidence(value: String) = inst.sendStatus(2, Bundle().apply { putString("stoveQaEvidence", value) })
        val db = Room.inMemoryDatabaseBuilder(ctx, StoveDatabase::class.java).build()
        try {
            runBlocking {
                val dao = db.dao()
                val repo = StoveRepository(dao)
                assertTrue(dao.recipes().isEmpty())
                assertTrue(dao.allSteps().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                val fixture = Recipe(name = "QA known-good recipe", note = "QA original note", isBuiltin = true)
                val source = listOf(
                    Step(id = 940002, recipeId = 897, orderNo = 14, title = "QA first", durationSec = 17, note = "QA first note"),
                    Step(id = 940003, recipeId = 876, orderNo = 37, title = "QA second", durationSec = 0, note = "QA second note"),
                )
                val started = System.currentTimeMillis()
                val id = repo.saveRecipe(fixture, source)
                val finished = System.currentTimeMillis()
                assertTrue(id > 0)
                val saved = requireNotNull(dao.recipe(id))
                assertEquals(fixture.copy(id = id, createdAt = saved.createdAt, updatedAt = saved.createdAt), saved)
                assertTrue(saved.createdAt in started..finished)
                val written = dao.steps(id)
                assertEquals(2, written.map { it.id }.distinct().size)
                assertTrue(written.all { it.id > 0 && it.id !in source.map { it.id } })
                assertEquals(source.mapIndexed { i, st -> st.copy(id = written[i].id, recipeId = id, orderNo = i) }, written)
                evidence("NEW_RECIPE_ATOMIC_SUCCESS_FIELDS_AND_ORDER")

                val snapshots = dao.recipes() to dao.allSteps()
                val sql = db.openHelper.writableDatabase
                sql.execSQL("""
                    CREATE TRIGGER qa_abort_new_recipe_step BEFORE INSERT ON steps
                    WHEN NEW.title = 'QA rollback fail'
                     AND EXISTS (SELECT 1 FROM recipes WHERE id = NEW.recipe_id AND name = 'QA rollback recipe')
                     AND EXISTS (SELECT 1 FROM steps WHERE recipe_id = NEW.recipe_id AND order_no = 0 AND title = 'QA rollback first')
                    BEGIN SELECT RAISE(ABORT, 'QA_NEW_RECIPE_ROLLBACK'); END
                """.trimIndent())
                try {
                    val failure = runCatching {
                        repo.saveRecipe(Recipe(name = "QA rollback recipe"), listOf(
                            Step(recipeId = 0, orderNo = 3, title = "QA rollback first", durationSec = 0),
                            Step(recipeId = 0, orderNo = 7, title = "QA rollback fail", durationSec = 0),
                        ))
                    }.exceptionOrNull()
                    assertTrue(failure is SQLiteConstraintException)
                    assertTrue(failure?.message.orEmpty().contains("QA_NEW_RECIPE_ROLLBACK"))
                    evidence("NEW_RECIPE_ATOMIC_SECOND_INSERT_ACTUALLY_FAILED")
                    assertEquals(snapshots, dao.recipes() to dao.allSteps())
                    assertTrue(dao.recipes().none { it.name == "QA rollback recipe" })
                } finally {
                    sql.execSQL("DROP TRIGGER qa_abort_new_recipe_step")
                }
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                assertFalse(diskArtifacts())
                evidence("NEW_RECIPE_ATOMIC_NO_PARTIAL_RECIPE_OR_STEP")
            }
        } finally {
            db.close()
        }
    }
}
