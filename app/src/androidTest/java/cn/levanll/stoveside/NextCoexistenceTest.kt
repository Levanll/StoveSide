package cn.levanll.stoveside

import android.content.pm.ApplicationInfo
import android.os.Bundle
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.i18n.I18n
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable synthetic debug data only; no timer, import, provider reads, or real records. */
@RunWith(AndroidJUnit4::class)
class NextCoexistenceTest {
    @Test
    fun seedOrVerifyOwnUntimedTemplate() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assertEquals("true", args.getString("qa_disposable"))
        val edition = args.getString("edition")
        val operation = args.getString("operation")
        assertTrue(edition == "legacy" || edition == "next")
        assertTrue(operation == "seed" || operation == "verify")
        val next = edition == "next"
        val ctx = instrumentation.targetContext
        val expectedPackage = if (next) "cn.levanll.stoveside.next.debug" else "cn.levanll.stoveside.debug"
        assertEquals(expectedPackage, ctx.packageName)
        assertEquals(expectedPackage + ".test", instrumentation.context.packageName)
        assertTrue((ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        val dataDir = ctx.applicationInfo.dataDir
        assertTrue(dataDir.startsWith("/") && dataDir.endsWith("/" + expectedPackage) && dataDir.length <= 256)
        assertTrue(ctx.applicationInfo.uid > 0)
        val authority = expectedPackage + ".fileprovider"
        val provider = ctx.packageManager.resolveContentProvider(authority, 0)
        assertNotNull(provider)
        assertEquals(expectedPackage, provider!!.packageName)
        assertEquals(authority, provider.authority)
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        val db = StoveDatabase.get(ctx)
        val dao = db.dao()
        val recipe = Recipe(
            id = if (next) 201L else 101L,
            name = if (next) "QA_NEXT_UNTIMED" else "QA_LEGACY_UNTIMED",
            note = "synthetic fixture only",
            isBuiltin = false,
            createdAt = 1700000000000L,
            updatedAt = 1700000000001L,
        )
        val step = Step(
            id = if (next) 202L else 102L,
            recipeId = recipe.id,
            orderNo = 0,
            title = "QA note only",
            durationSec = 0,
            note = "no timer",
        )
        val expectedLanguage = if (next) I18n.Lang.ZH else I18n.Lang.EN
        if (operation == "seed") {
            assertEquals(I18n.Lang.ZH, I18n.lang)
            // Transaction guards synthetic emptiness and atomically inserts one untimed template.
            db.withTransaction {
                assertTrue(dao.recipes().isEmpty())
                assertTrue(dao.allSteps().isEmpty())
                assertTrue(dao.allCooks().isEmpty())
                assertTrue(dao.allCookSteps().isEmpty())
                assertEquals(recipe.id, dao.insertRecipe(recipe))
                assertEquals(listOf(step.id), dao.insertSteps(listOf(step)))
            }
            if (!next) {
                instrumentation.runOnMainSync { I18n.set(I18n.Lang.EN) }
            }
        }
        assertEquals(expectedLanguage, I18n.lang)
        db.withTransaction {
            assertEquals(listOf(recipe), dao.recipes())
            assertEquals(listOf(step), dao.allSteps())
            assertTrue(dao.allCooks().isEmpty())
            assertTrue(dao.allCookSteps().isEmpty())
            assertTrue(dao.runningSteps().isEmpty())
        }
        // Synthetic fixed marker only. A future strict host parser must require exactly one
        // evidence status 2 and the normal AndroidJUnitRunner start/pass protocol.
        val phase = when {
            next && operation == "seed" -> "NEXT_COEXIST_NEXT_SEEDED"
            next -> "NEXT_COEXIST_NEXT_PRESERVED"
            operation == "seed" -> "NEXT_COEXIST_LEGACY_SEEDED"
            else -> "NEXT_COEXIST_LEGACY_PRESERVED"
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("qa_phase", phase)
            putString("qa_package", expectedPackage)
            putString("qa_uid", ctx.applicationInfo.uid.toString())
            putString("qa_data_dir", dataDir)
            putString("qa_provider", authority)
        })
    }
}
