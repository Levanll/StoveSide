package cn.levanll.stoveside.data

import android.database.sqlite.SQLiteException
import cn.levanll.stoveside.data.dao.StoveDao
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow

class StoveRepository(private val dao: StoveDao) {

    fun recipesFlow(): Flow<List<Recipe>> = dao.observeRecipes()
    fun cookStepsFlow(cookId: Long): Flow<List<CookStep>> = dao.observeCookSteps(cookId)

    suspend fun recipes(): List<Recipe> = dao.recipes()
    suspend fun allSteps(): List<Step> = dao.allSteps()
    suspend fun stepsOf(recipeId: Long): List<Step> = dao.steps(recipeId)
    suspend fun cooks(): List<Cook> = dao.allCooks()
    suspend fun cook(id: Long): Cook? = dao.cook(id)
    suspend fun allCookSteps(): List<CookStep> = dao.allCookSteps()
    suspend fun cookStepsOf(cookId: Long): List<CookStep> = dao.cookSteps(cookId)
    suspend fun runningSteps(): List<CookStep> = dao.runningSteps()

    /** Read-only new-draft capture. A cancelled caller never receives a result. */
    suspend fun readRecipeCopyDraft(request: RecipeCopyRequest): RecipeCopyRead {
        currentCoroutineContext().ensureActive()
        val result = try {
            dao.readRecipeCopyDraft(request)
        } catch (_: SQLiteException) {
            RecipeCopyRead.Unavailable
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    suspend fun saveRecipe(recipe: Recipe, steps: List<Step>): Long {
        val now = System.currentTimeMillis()
        if (recipe.id == 0L) {
            return dao.insertNewRecipeWithSteps(recipe.copy(createdAt = now, updatedAt = now), steps)
        }
        dao.updateRecipe(recipe.copy(updatedAt = now))
        dao.deleteStepsOf(recipe.id)
        val id = recipe.id
        dao.insertSteps(steps.mapIndexed { i, s -> s.copy(id = 0, recipeId = id, orderNo = i) })
        return id
    }

    suspend fun deleteRecipe(recipe: Recipe) = dao.deleteRecipeFromCatalog(recipe)

    suspend fun startCook(recipe: Recipe) = dao.startCookFromCatalog(recipe)

    suspend fun deleteCookIfCurrent(cook: Cook) = dao.deleteCookIfCurrent(
        cook.id, cook.recipeId, cook.label, cook.status, cook.createdAt, cook.finishedAt,
    )
    suspend fun updateCook(cook: Cook) = dao.updateCook(cook)
    suspend fun updateCookStep(step: CookStep) = dao.updateCookStep(step)
    suspend fun completeStepIfCurrent(cook: Cook, step: CookStep, now: Long) =
        dao.completeStepIfCurrent(cook, step, now)
    suspend fun extendCookStepIfCurrent(step: CookStep, newDuration: Int, newDue: Long?) =
        dao.extendCookStepIfCurrent(
            step.id, step.cookId, step.stepId, step.dueAt, step.startedAt,
            step.durationSec, step.finishedAt, newDuration, newDue,
        )
    suspend fun pauseCookStepIfCurrent(step: CookStep, pausedDuration: Int) =
        dao.pauseCookStepIfCurrent(
            step.id, step.cookId, step.stepId, step.dueAt, step.startedAt,
            step.durationSec, step.finishedAt, pausedDuration,
        )
    suspend fun startCookStepIfCurrent(step: CookStep, now: Long, newDue: Long?) =
        dao.startCookStepIfCurrent(
            step.id, step.cookId, step.stepId, step.dueAt, step.startedAt,
            step.durationSec, step.finishedAt, now, newDue,
        )
    suspend fun updateCookStepNote(step: CookStep, note: String) =
        dao.updateCookStepNote(step.id, step.cookId, step.stepId, step.note, note)
    suspend fun updateCookSteps(steps: List<CookStep>) = dao.updateCookSteps(steps)
}
