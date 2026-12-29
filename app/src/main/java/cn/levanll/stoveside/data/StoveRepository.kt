package cn.levanll.stoveside.data

import cn.levanll.stoveside.data.dao.StoveDao
import cn.levanll.stoveside.backup.BackupRuntimeBridge
import cn.levanll.stoveside.backup.BackupRuntimeBridge.WriterTicket
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.service.AlarmDismissAuthority
import kotlinx.coroutines.flow.Flow

class StoveRepository internal constructor(private val dao: StoveDao, private val runtime: BackupRuntimeBridge) {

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

    private suspend fun <T> writing(ticket: WriterTicket, action: suspend () -> T): T {
        runtime.requireCookWriter(ticket)
        val occurrenceWrite=AlarmDismissAuthority.beginWriter()
        return try { action() } catch (t: Throwable) {
            runtime.writerUnconfirmed(ticket)
            throw t
        } finally {
            AlarmDismissAuthority.finishWriter(occurrenceWrite)
        }
    }

    internal suspend fun saveRecipe(recipe: Recipe, steps: List<Step>, ticket: WriterTicket): Long = writing(ticket) {
        val now = System.currentTimeMillis()
        if (recipe.id == 0L) {
            dao.insertNewRecipeWithSteps(recipe.copy(createdAt = now, updatedAt = now), steps)
        } else {
            dao.updateRecipe(recipe.copy(updatedAt = now))
            dao.deleteStepsOf(recipe.id)
            val id = recipe.id
            dao.insertSteps(steps.mapIndexed { i, s -> s.copy(id = 0, recipeId = id, orderNo = i) })
            id
        }
    }

    internal suspend fun deleteRecipe(recipe: Recipe, ticket: WriterTicket) = writing(ticket) { dao.deleteRecipeFromCatalog(recipe) }

    internal suspend fun startCook(recipe: Recipe, ticket: WriterTicket) = writing(ticket) { dao.startCookFromCatalog(recipe) }

    internal suspend fun deleteCookIfCurrent(cook: Cook, ticket: WriterTicket) = writing(ticket) {
        dao.deleteCookIfCurrent(cook.id, cook.recipeId, cook.label, cook.status, cook.createdAt, cook.finishedAt)
    }
    internal suspend fun updateCook(cook: Cook, ticket: WriterTicket) = writing(ticket) { dao.updateCook(cook) }
    internal suspend fun updateCookStep(step: CookStep, ticket: WriterTicket) = writing(ticket) { dao.updateCookStep(step) }
    internal suspend fun completeStepIfCurrent(cook: Cook, step: CookStep, now: Long, ticket: WriterTicket) =
        writing(ticket) { dao.completeStepIfCurrent(cook, step, now) }
    internal suspend fun extendCookStepIfCurrent(step: CookStep, newDuration: Int, newDue: Long?, ticket: WriterTicket) =
        writing(ticket) { dao.extendCookStepIfCurrent(
            step.id, step.cookId, step.stepId, step.dueAt, step.startedAt,
            step.durationSec, step.finishedAt, newDuration, newDue,
        ) }
    internal suspend fun pauseCookStepIfCurrent(step: CookStep, pausedDuration: Int, ticket: WriterTicket) =
        writing(ticket) { dao.pauseCookStepIfCurrent(
            step.id, step.cookId, step.stepId, step.dueAt, step.startedAt,
            step.durationSec, step.finishedAt, pausedDuration,
        ) }
    internal suspend fun startCookStepIfCurrent(step: CookStep, now: Long, newDue: Long?, ticket: WriterTicket) =
        writing(ticket) { dao.startCookStepIfCurrent(
            step.id, step.cookId, step.stepId, step.dueAt, step.startedAt,
            step.durationSec, step.finishedAt, now, newDue,
        ) }
    internal suspend fun updateCookStepNote(step: CookStep, note: String, ticket: WriterTicket) =
        writing(ticket) { dao.updateCookStepNote(step.id, step.cookId, step.stepId, step.note, note) }
    internal suspend fun updateCookSteps(steps: List<CookStep>, ticket: WriterTicket) =
        writing(ticket) { dao.updateCookSteps(steps) }
}
