package cn.levanll.stoveside.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import cn.levanll.stoveside.data.RECIPE_COPY_MAX_STEPS
import cn.levanll.stoveside.data.RECIPE_COPY_MAX_TEXT_BYTES
import cn.levanll.stoveside.data.RecipeCopyRead
import cn.levanll.stoveside.data.RecipeCopyRecipeRow
import cn.levanll.stoveside.data.RecipeCopyRequest
import cn.levanll.stoveside.data.RecipeCopyStepRow
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.CookWithRecipe
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import kotlinx.coroutines.flow.Flow

enum class RecipeDeleteResult { Deleted, ProtectedByCook, Missing, Changed }

sealed interface RecipeStartResult {
    data class Started(val id: Long) : RecipeStartResult
    data object Missing : RecipeStartResult
    data object Changed : RecipeStartResult
}

enum class CompleteStepWriteResult { Committed, ChangedOrMissing, Unsupported }

/** Escapes the Room transaction so a later failed write cannot commit earlier updates. */
internal class CompleteStepTransactionAbort : RuntimeException()

internal data class CompletionNextActivation(val dueAt: Long?)

internal fun planCompletionNext(durationSec: Int, now: Long): CompletionNextActivation? {
    if (durationSec < 0 || now <= 0L) return null
    if (durationSec == 0) return CompletionNextActivation(null)
    val millis = durationSec * 1000L
    if (now > Long.MAX_VALUE - millis) return null
    return CompletionNextActivation(now + millis)
}

@Dao
interface StoveDao {

    // ---- 模板 ----

    @Query("SELECT * FROM recipes ORDER BY updated_at DESC")
    fun observeRecipes(): Flow<List<Recipe>>

    @Query("SELECT * FROM recipes ORDER BY updated_at DESC")
    suspend fun recipes(): List<Recipe>

    @Query("SELECT * FROM recipes WHERE id = :id")
    suspend fun recipe(id: Long): Recipe?

    @Insert
    suspend fun insertRecipe(recipe: Recipe): Long

    @Transaction
    suspend fun insertNewRecipeWithSteps(recipe: Recipe, steps: List<Step>): Long {
        require(recipe.id == 0L)
        val id = insertRecipe(recipe)
        insertSteps(steps.mapIndexed { index, step ->
            step.copy(id = 0, recipeId = id, orderNo = index)
        })
        return id
    }

    @Update
    suspend fun updateRecipe(recipe: Recipe)

    @Query("DELETE FROM recipes WHERE id = :id AND NOT EXISTS (SELECT 1 FROM cooks WHERE recipe_id = :id)")
    suspend fun deleteRecipeWithoutCooks(id: Long): Int

    @Transaction
    suspend fun deleteRecipeFromCatalog(expected: Recipe): RecipeDeleteResult {
        val current = recipe(expected.id) ?: return RecipeDeleteResult.Missing
        if (current != expected) return RecipeDeleteResult.Changed
        return if (deleteRecipeWithoutCooks(expected.id) == 1) {
            RecipeDeleteResult.Deleted
        } else {
            RecipeDeleteResult.ProtectedByCook
        }
    }

    @Query("SELECT * FROM steps WHERE recipe_id = :recipeId ORDER BY order_no")
    fun observeSteps(recipeId: Long): Flow<List<Step>>

    @Query("SELECT * FROM steps WHERE recipe_id = :recipeId ORDER BY order_no")
    suspend fun steps(recipeId: Long): List<Step>

    @Query("SELECT * FROM steps ORDER BY recipe_id, order_no")
    suspend fun allSteps(): List<Step>

    @Insert
    suspend fun insertSteps(steps: List<Step>): List<Long>

    @Query("DELETE FROM steps WHERE recipe_id = :recipeId")
    suspend fun deleteStepsOf(recipeId: Long)

    // Read-only copy capture. Never return a partial/truncated recipe.
    @Query("SELECT EXISTS(SELECT 1 FROM recipes WHERE id = :recipeId)")
    suspend fun recipeCopyExists(recipeId: Long): Boolean

    @Query("SELECT COUNT(*) FROM (SELECT id FROM steps WHERE recipe_id = :recipeId LIMIT :bound)")
    suspend fun recipeCopyStepCount(recipeId: Long, bound: Int): Long

    @Query("""
        SELECT EXISTS(SELECT 1 FROM recipes WHERE id = :recipeId AND (
            typeof(id) != 'integer' OR id <= 0 OR
            typeof(name) != 'text' OR typeof(note) != 'text' OR
            typeof(is_builtin) != 'integer' OR is_builtin NOT IN (0, 1) OR
            typeof(created_at) != 'integer' OR typeof(updated_at) != 'integer'
        ))
    """)
    suspend fun recipeCopyInvalidRecipeStorage(recipeId: Long): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps WHERE recipe_id = :recipeId AND (
            typeof(id) != 'integer' OR id <= 0 OR
            typeof(recipe_id) != 'integer' OR recipe_id <= 0 OR
            typeof(order_no) != 'integer' OR order_no < 0 OR order_no > 2147483647 OR
            typeof(title) != 'text' OR typeof(note) != 'text' OR
            typeof(duration_sec) != 'integer' OR duration_sec < 0 OR duration_sec > 2147483647
        ))
    """)
    suspend fun recipeCopyInvalidStepStorage(recipeId: Long): Boolean

    @Query("""
        SELECT COALESCE(SUM(length(CAST(name AS BLOB)) + length(CAST(note AS BLOB))), 0)
        FROM recipes WHERE id = :recipeId
    """)
    suspend fun recipeCopyRecipeTextBytes(recipeId: Long): Long

    @Query("""
        SELECT COALESCE(SUM(length(CAST(title AS BLOB)) + length(CAST(note AS BLOB))), 0)
        FROM steps WHERE recipe_id = :recipeId
    """)
    suspend fun recipeCopyStepTextBytes(recipeId: Long): Long

    @Query("""
        SELECT id, CAST(name AS BLOB) AS nameBytes, CAST(note AS BLOB) AS noteBytes,
               is_builtin AS builtin, created_at AS createdAt, updated_at AS updatedAt
        FROM recipes WHERE id = :recipeId
    """)
    suspend fun recipeCopyRecipeRow(recipeId: Long): RecipeCopyRecipeRow?

    @Query("""
        SELECT id, recipe_id AS recipeId, order_no AS orderNo, CAST(title AS BLOB) AS titleBytes,
               duration_sec AS durationSec, CAST(note AS BLOB) AS noteBytes
        FROM steps WHERE recipe_id = :recipeId ORDER BY order_no, id LIMIT :bound
    """)
    suspend fun recipeCopyStepRows(recipeId: Long, bound: Int): List<RecipeCopyStepRow>

    @Transaction
    suspend fun readRecipeCopyDraft(request: RecipeCopyRequest): RecipeCopyRead {
        val id = request.recipeId
        if (!recipeCopyExists(id)) return RecipeCopyRead.Missing
        val bound = RECIPE_COPY_MAX_STEPS + 1
        val count = recipeCopyStepCount(id, bound)
        if (count < 0L) return RecipeCopyRead.Malformed
        if (count > RECIPE_COPY_MAX_STEPS) return RecipeCopyRead.TooLarge
        if (recipeCopyInvalidRecipeStorage(id) || recipeCopyInvalidStepStorage(id)) {
            return RecipeCopyRead.Malformed
        }
        val recipeBytes = recipeCopyRecipeTextBytes(id)
        val stepBytes = recipeCopyStepTextBytes(id)
        if (recipeBytes < 0L || stepBytes < 0L) return RecipeCopyRead.Malformed
        if (recipeBytes > RECIPE_COPY_MAX_TEXT_BYTES ||
            stepBytes > RECIPE_COPY_MAX_TEXT_BYTES - recipeBytes
        ) return RecipeCopyRead.TooLarge
        val recipe = recipeCopyRecipeRow(id) ?: return RecipeCopyRead.Malformed
        val steps = recipeCopyStepRows(id, bound)
        if (steps.size.toLong() != count) return RecipeCopyRead.Malformed
        return request.complete(recipe, steps)
    }

    // ---- 实例 ----

    @Query(
        """
        SELECT c.*, r.name AS recipeName FROM cooks c
        JOIN recipes r ON r.id = c.recipe_id
        WHERE c.status != 'archived'
        ORDER BY c.created_at DESC
        """
    )
    fun observeCooks(): Flow<List<Cook>>

    @Query("SELECT * FROM cooks WHERE id = :id")
    suspend fun cook(id: Long): Cook?

    @Query("SELECT * FROM cooks WHERE status != 'archived' ORDER BY created_at")
    suspend fun activeCooks(): List<Cook>

    @Query("SELECT * FROM cooks ORDER BY created_at")
    suspend fun allCooks(): List<Cook>

    @Query("SELECT COUNT(*) FROM cooks WHERE recipe_id = :recipeId AND status != 'archived'")
    suspend fun activeCookCount(recipeId: Long): Int

    /**
     * 开一份新的烹饪实例：把模板步骤整体拷贝一份。
     * 拷贝而非引用，是为了让"这次烹饪"独立于模板之后的任何修改。
     */
    @Transaction
    suspend fun startCookFromCatalog(expected: Recipe): RecipeStartResult {
        val current = recipe(expected.id) ?: return RecipeStartResult.Missing
        if (current != expected) return RecipeStartResult.Changed
        val steps = steps(current.id)
        val seq = activeCookCount(current.id) + 1
        val cookId = insertCook(Cook(recipeId = current.id, label = "#$seq"))
        insertCookSteps(
            steps.map { s ->
                CookStep(
                    cookId = cookId,
                    stepId = s.id,
                    orderNo = s.orderNo,
                    title = s.title,
                    durationSec = s.durationSec,
                    note = s.note,
                )
            }
        )
        return RecipeStartResult.Started(cookId)
    }

    @Insert
    suspend fun insertCook(cook: Cook): Long

    @Update
    suspend fun updateCook(cook: Cook)

    @Query(
        """
        DELETE FROM cooks
        WHERE id = :id AND recipe_id = :recipeId AND label = :label AND status = :status
          AND created_at = :createdAt AND finished_at IS :expectedFinishedAt
        """
    )
    suspend fun deleteCookIfCurrent(
        id: Long, recipeId: Long, label: String, status: String, createdAt: Long, expectedFinishedAt: Long?,
    ): Int

    @Query("SELECT * FROM cook_steps WHERE cook_id = :cookId ORDER BY order_no")
    fun observeCookSteps(cookId: Long): Flow<List<CookStep>>

    @Query("SELECT * FROM cook_steps WHERE cook_id = :cookId ORDER BY order_no")
    suspend fun cookSteps(cookId: Long): List<CookStep>

    @Query("SELECT * FROM cook_steps ORDER BY cook_id, order_no")
    suspend fun allCookSteps(): List<CookStep>

    @Query("SELECT * FROM cook_steps WHERE status = 'running'")
    suspend fun runningSteps(): List<CookStep>

    @Insert
    suspend fun insertCookSteps(steps: List<CookStep>): List<Long>

    @Update
    suspend fun updateCookStep(step: CookStep)

    @Query(
        """
        UPDATE cook_steps SET status = 'done', finished_at = :now
        WHERE id = :id AND cook_id = :cookId AND step_id = :stepId AND order_no = :orderNo
          AND status = :expectedStatus AND status IN ('pending', 'running')
          AND duration_sec = :expectedDurationSec AND due_at IS :expectedDueAt
          AND started_at IS :expectedStartedAt AND finished_at IS :expectedFinishedAt
        """
    )
    suspend fun completeSelectedStepIfCurrent(
        id: Long, cookId: Long, stepId: Long, orderNo: Int, expectedStatus: String,
        expectedDurationSec: Int, expectedDueAt: Long?, expectedStartedAt: Long?,
        expectedFinishedAt: Long?, now: Long,
    ): Int

    @Query(
        """
        UPDATE cook_steps SET status = 'running', started_at = :now, due_at = :newDue
        WHERE id = :id AND cook_id = :cookId AND step_id = :stepId AND order_no = :orderNo
          AND status = 'pending' AND duration_sec = :expectedDurationSec AND due_at IS :expectedDueAt
          AND started_at IS :expectedStartedAt AND finished_at IS :expectedFinishedAt
        """
    )
    suspend fun activateCompletionNextIfCurrent(
        id: Long, cookId: Long, stepId: Long, orderNo: Int, expectedDurationSec: Int,
        expectedDueAt: Long?, expectedStartedAt: Long?, expectedFinishedAt: Long?,
        now: Long, newDue: Long?,
    ): Int

    @Query("SELECT EXISTS(SELECT 1 FROM cook_steps WHERE cook_id = :cookId AND status NOT IN ('done', 'skipped'))")
    suspend fun hasUnfinishedCookSteps(cookId: Long): Boolean

    @Query(
        """
        UPDATE cooks SET status = 'done', finished_at = :now
        WHERE id = :id AND recipe_id = :recipeId AND created_at = :createdAt
          AND status = 'running' AND finished_at IS :expectedFinishedAt
          AND NOT EXISTS(SELECT 1 FROM cook_steps WHERE cook_id = :id AND status NOT IN ('done', 'skipped'))
        """
    )
    suspend fun finishCookAfterCompletionIfCurrent(
        id: Long, recipeId: Long, createdAt: Long, expectedFinishedAt: Long?, now: Long,
    ): Int

    @Transaction
    suspend fun completeStepIfCurrent(expectedCook: Cook, expected: CookStep, now: Long): CompleteStepWriteResult {
        if (expected.cookId != expectedCook.id || expectedCook.status != "running" ||
            (expected.status != "pending" && expected.status != "running")
        ) return CompleteStepWriteResult.ChangedOrMissing
        val currentCook = cook(expectedCook.id) ?: return CompleteStepWriteResult.ChangedOrMissing
        if (currentCook.recipeId != expectedCook.recipeId || currentCook.createdAt != expectedCook.createdAt ||
            currentCook.status != expectedCook.status || currentCook.finishedAt != expectedCook.finishedAt
        ) return CompleteStepWriteResult.ChangedOrMissing
        val rows = cookSteps(expectedCook.id)
        val index = rows.indexOfFirst { it.id == expected.id }
        if (index < 0) return CompleteStepWriteResult.ChangedOrMissing
        val selected = rows[index]
        if (selected.cookId != expected.cookId || selected.stepId != expected.stepId ||
            selected.orderNo != expected.orderNo || selected.status != expected.status ||
            selected.durationSec != expected.durationSec || selected.dueAt != expected.dueAt ||
            selected.startedAt != expected.startedAt || selected.finishedAt != expected.finishedAt
        ) return CompleteStepWriteResult.ChangedOrMissing

        // The immediate successor is read in this transaction. Do not skip over any row.
        val next = rows.getOrNull(index + 1)?.takeIf { it.status == "pending" }
        if (now <= 0L) return CompleteStepWriteResult.Unsupported
        val activation = if (next != null) {
            planCompletionNext(next.durationSec, now) ?: return CompleteStepWriteResult.Unsupported
        } else null
        if (completeSelectedStepIfCurrent(
                expected.id, expected.cookId, expected.stepId, expected.orderNo, expected.status,
                expected.durationSec, expected.dueAt, expected.startedAt, expected.finishedAt, now,
            ) != 1
        ) throw CompleteStepTransactionAbort()
        if (next != null && activation != null) {
            if (activateCompletionNextIfCurrent(
                    next.id, next.cookId, next.stepId, next.orderNo, next.durationSec,
                    next.dueAt, next.startedAt, next.finishedAt, now, activation.dueAt,
                ) != 1
            ) throw CompleteStepTransactionAbort()
        }
        if (!hasUnfinishedCookSteps(expectedCook.id)) {
            if (finishCookAfterCompletionIfCurrent(
                    currentCook.id, currentCook.recipeId, currentCook.createdAt, currentCook.finishedAt, now,
                ) != 1
            ) throw CompleteStepTransactionAbort()
        }
        return CompleteStepWriteResult.Committed
    }

    @Query(
        """
        UPDATE cook_steps SET duration_sec = :newDuration, due_at = :newDue
        WHERE id = :id AND cook_id = :cookId AND step_id = :stepId AND status = 'running'
          AND due_at IS :expectedDueAt AND started_at IS :expectedStartedAt
          AND duration_sec = :expectedDurationSec AND finished_at IS :expectedFinishedAt
        """
    )
    suspend fun extendCookStepIfCurrent(
        id: Long, cookId: Long, stepId: Long, expectedDueAt: Long?, expectedStartedAt: Long?,
        expectedDurationSec: Int, expectedFinishedAt: Long?, newDuration: Int, newDue: Long?,
    ): Int

    @Query(
        """
        UPDATE cook_steps SET status = 'pending', due_at = NULL, started_at = NULL, duration_sec = :pausedDuration
        WHERE id = :id AND cook_id = :cookId AND step_id = :stepId AND status = 'running'
          AND due_at IS :expectedDueAt AND started_at IS :expectedStartedAt
          AND duration_sec = :expectedDurationSec AND finished_at IS :expectedFinishedAt
        """
    )
    suspend fun pauseCookStepIfCurrent(
        id: Long, cookId: Long, stepId: Long, expectedDueAt: Long?, expectedStartedAt: Long?,
        expectedDurationSec: Int, expectedFinishedAt: Long?, pausedDuration: Int,
    ): Int

    @Query(
        """
        UPDATE cook_steps SET status = 'running', started_at = :now, due_at = :newDue
        WHERE id = :id AND cook_id = :cookId AND step_id = :stepId AND status = 'pending'
          AND due_at IS :expectedDueAt AND started_at IS :expectedStartedAt
          AND duration_sec = :expectedDurationSec AND finished_at IS :expectedFinishedAt
        """
    )
    suspend fun startCookStepIfCurrent(
        id: Long, cookId: Long, stepId: Long, expectedDueAt: Long?, expectedStartedAt: Long?,
        expectedDurationSec: Int, expectedFinishedAt: Long?, now: Long, newDue: Long?,
    ): Int

    @Query("UPDATE cook_steps SET note = :note WHERE id = :id AND cook_id = :cookId AND step_id = :stepId AND note = :expectedNote")
    suspend fun updateCookStepNote(id: Long, cookId: Long, stepId: Long, expectedNote: String, note: String): Int

    @Update
    suspend fun updateCookSteps(steps: List<CookStep>)

    // ---- Bounded recipe-template copy, read-only (no cooking records) ----

    @Query("SELECT COUNT(*) FROM (SELECT 1 FROM recipes LIMIT :bound) AS bounded_recipes")
    suspend fun countTemplateRecipesBounded(bound: Int): Long

    @Query("SELECT COUNT(*) FROM (SELECT 1 FROM steps LIMIT :bound) AS bounded_steps")
    suspend fun countTemplateStepsBounded(bound: Int): Long

    @Query("""
        SELECT EXISTS(SELECT 1 FROM recipes
            WHERE typeof(id) != 'integer' OR id <= 0
               OR typeof(name) != 'text' OR typeof(note) != 'text'
               OR instr(name, char(0)) > 0 OR instr(note, char(0)) > 0)
    """)
    suspend fun hasInvalidTemplateRecipeStorage(): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps
            WHERE typeof(id) != 'integer' OR id <= 0
               OR typeof(recipe_id) != 'integer' OR recipe_id <= 0
               OR typeof(order_no) != 'integer' OR order_no < 0 OR order_no > 2147483647
               OR typeof(duration_sec) != 'integer' OR duration_sec < 0 OR duration_sec > :maxDuration
               OR typeof(title) != 'text' OR typeof(note) != 'text'
               OR instr(title, char(0)) > 0 OR instr(note, char(0)) > 0)
    """)
    suspend fun hasInvalidTemplateStepStorage(maxDuration: Int): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps s LEFT JOIN recipes r ON r.id = s.recipe_id
            WHERE r.id IS NULL)
    """)
    suspend fun hasTemplateOrphan(): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps
            GROUP BY recipe_id, order_no HAVING COUNT(*) > 1)
    """)
    suspend fun hasDuplicateTemplateOrder(): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps
            GROUP BY recipe_id HAVING COUNT(*) > :maximum)
    """)
    suspend fun hasTooManyTemplateSteps(maximum: Int): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM recipes
            WHERE length(CAST(name AS BLOB)) > :titleBytes
               OR length(CAST(note AS BLOB)) > :noteBytes)
    """)
    suspend fun hasOversizedTemplateRecipeField(titleBytes: Int, noteBytes: Int): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps
            WHERE length(CAST(title AS BLOB)) > :titleBytes
               OR length(CAST(note AS BLOB)) > :noteBytes)
    """)
    suspend fun hasOversizedTemplateStepField(titleBytes: Int, noteBytes: Int): Boolean

    @Query("""
        SELECT COALESCE(SUM(length(CAST(name AS BLOB)) + length(CAST(note AS BLOB))), 0)
            FROM recipes
    """)
    suspend fun templateRecipeStorageBytes(): Long

    @Query("""
        SELECT COALESCE(SUM(length(CAST(title AS BLOB)) + length(CAST(note AS BLOB))), 0)
            FROM steps
    """)
    suspend fun templateStepStorageBytes(): Long

    @Query("SELECT id, name, note FROM recipes ORDER BY id LIMIT :bound")
    suspend fun readTemplateRecipesBounded(bound: Int): List<TemplateExportRecipeRow>

    @Query("""
        SELECT id, recipe_id AS recipeId, order_no AS orderNo, title,
            duration_sec AS durationSec, note
        FROM steps ORDER BY recipe_id, order_no, id LIMIT :bound
    """)
    suspend fun readTemplateStepsBounded(bound: Int): List<TemplateExportStepRow>

    // ---- Local catalog observation for template import preview (read only) ----

    @Query("""
        SELECT EXISTS(SELECT 1 FROM recipes
            WHERE typeof(created_at) != 'integer' OR typeof(updated_at) != 'integer'
               OR typeof(is_builtin) != 'integer' OR is_builtin NOT IN (0, 1))
    """)
    suspend fun hasInvalidCatalogRecipeMetadata(): Boolean

    @Query("""
        SELECT EXISTS(SELECT 1 FROM steps
            WHERE typeof(id) != 'integer' OR id <= 0
               OR typeof(recipe_id) != 'integer' OR recipe_id <= 0
               OR typeof(order_no) != 'integer' OR order_no < -2147483648 OR order_no > 2147483647
               OR typeof(duration_sec) != 'integer' OR duration_sec < -2147483648 OR duration_sec > 2147483647
               OR typeof(title) != 'text' OR typeof(note) != 'text'
               OR instr(title, char(0)) > 0 OR instr(note, char(0)) > 0)
    """)
    suspend fun hasInvalidCatalogStepStorage(): Boolean

    @Query("""
        SELECT id, created_at AS createdAt, updated_at AS updatedAt,
            is_builtin AS builtin, name, note
        FROM recipes ORDER BY id LIMIT :bound
    """)
    suspend fun readCatalogRecipeRowsBounded(bound: Int): List<TemplateCatalogRecipeRow>

    // ---- 导入导出 ----

    @Query("DELETE FROM cooks")
    suspend fun clearCooks()

    @Query("DELETE FROM cook_steps")
    suspend fun clearCookSteps()

    @Query("DELETE FROM steps")
    suspend fun clearSteps()

    @Query("DELETE FROM recipes")
    suspend fun clearRecipes()

    @Insert
    suspend fun insertRecipes(recipes: List<Recipe>): List<Long>

    @Insert
    suspend fun insertCooks(cooks: List<Cook>): List<Long>

    @Transaction
    suspend fun replaceAll(
        recipes: List<Recipe>,
        steps: List<Step>,
        cooks: List<Cook>,
        cookSteps: List<CookStep>,
    ) {
        clearCookSteps()
        clearCooks()
        clearSteps()
        clearRecipes()
        insertRecipes(recipes)
        insertSteps(steps)
        insertCooks(cooks)
        insertCookSteps(cookSteps)
    }
}
