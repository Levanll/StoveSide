package cn.levanll.stoveside.backup

import android.content.Context
import android.net.Uri
import cn.levanll.stoveside.data.StoveRepository
import cn.levanll.stoveside.i18n.I18n
import com.google.gson.GsonBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

sealed class ImportResult {
    data class Success(val recipes: Int, val cooks: Int) : ImportResult()
    data class Failure(val reason: String) : ImportResult()
    data object Unavailable : ImportResult()
}

/** Next has no verified safe restore path. This policy never reads inputs or invokes effects. */
internal object NextRestorePolicy {
    fun reject(): ImportResult = ImportResult.Unavailable
}

/** Export remains a user-selected data copy; restore is unavailable in Next. */
class BackupService(
    private val context: Context,
    private val repo: StoveRepository,
) {
    private val gson = GsonBuilder().setPrettyPrinting().create()

    suspend fun exportTo(uri: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = buildPayload()
            val json = gson.toJson(payload)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            } ?: error("cannot open output stream")
            payload.recipes.size
        }
    }

    // Reject before URI opening, file reading, parsing, snapshots, or database writes.
    @Suppress("UNUSED_PARAMETER")
    suspend fun importFrom(uri: Uri): ImportResult = NextRestorePolicy.reject()

    @Suppress("UNUSED_PARAMETER")
    suspend fun restoreFromSnapshot(file: File): ImportResult = NextRestorePolicy.reject()

    private suspend fun buildPayload(): BackupFile {
        val recipes = repo.recipes()
        val steps = repo.allSteps()
        val cooks = repo.cooks()
        val cookSteps = repo.allCookSteps()
        return BackupFile(
            recipes = recipes.map { r ->
                BackupRecipe(
                    id = r.id, name = r.name, note = r.note, createdAt = r.createdAt,
                    steps = steps.filter { it.recipeId == r.id }.map {
                        BackupStep(it.id, it.orderNo, it.title, it.durationSec, it.note)
                    },
                )
            },
            cooks = cooks.map { c ->
                BackupCook(
                    id = c.id, recipeId = c.recipeId, label = c.label, status = c.status,
                    createdAt = c.createdAt, finishedAt = c.finishedAt,
                    steps = cookSteps.filter { it.cookId == c.id }.map {
                        BackupCookStep(
                            it.stepId, it.orderNo, it.title, it.durationSec, it.note,
                            it.status, it.startedAt, it.dueAt, it.finishedAt,
                        )
                    },
                )
            },
            settings = BackupSettings(lang = if (I18n.lang == I18n.Lang.EN) "en" else "zh"),
        )
    }
}
