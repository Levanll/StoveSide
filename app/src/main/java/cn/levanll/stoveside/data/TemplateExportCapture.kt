package cn.levanll.stoveside.data

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import cn.levanll.stoveside.data.dao.TemplateExportRecipeRow
import cn.levanll.stoveside.data.dao.TemplateExportStepRow
import cn.levanll.stoveside.domain.templates.TemplateLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Template-only read capture. SQL preflight bounds Java projections; it does not bound
 * native SQLite allocation or all engine work. Room's transaction may queue other writers.
 * Encoding is outside that transaction, from its owned point-in-time projection.
 */
internal class TemplateExportCapture(private val db: StoveDatabase) {
    private sealed interface ReadRows {
        data class Rows(
            val recipes: List<TemplateExportRecipeRow>,
            val steps: List<TemplateExportStepRow>,
        ) : ReadRows
        data class Outcome(val result: TemplateCaptureResult) : ReadRows
    }

    suspend fun capture(): TemplateCaptureResult = withContext(Dispatchers.Default) {
        val read = try {
            readRows()
        } catch (e: CancellationException) {
            throw e
        } catch (_: SQLiteException) {
            return@withContext TemplateCaptureResult.StorageUnconfirmed
        } catch (_: IllegalStateException) {
            return@withContext TemplateCaptureResult.StorageUnconfirmed
        }
        when (read) {
            is ReadRows.Outcome -> read.result
            is ReadRows.Rows -> TemplateExportMapping.encode(read.recipes, read.steps)
        }
    }

    private suspend fun readRows(): ReadRows = db.withTransaction {
        val dao = db.dao()
        val recipeBound = TemplateLimits.MAX_RECIPES + 1
        val stepBound = TemplateLimits.MAX_TOTAL_STEPS + 1
        val titleBytes = TemplateLimits.MAX_TITLE * 4
        val noteBytes = TemplateLimits.MAX_NOTE * 4
        val budget = TemplateLimits.MAX_BYTES.toLong()
        fun rejected(reason: TemplateCaptureFailure) = ReadRows.Outcome(TemplateCaptureResult.Rejected(reason))

        val recipeCount = dao.countTemplateRecipesBounded(recipeBound)
        val stepCount = dao.countTemplateStepsBounded(stepBound)
        if (recipeCount < 0L || stepCount < 0L) return@withTransaction rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        if (recipeCount > TemplateLimits.MAX_RECIPES || stepCount > TemplateLimits.MAX_TOTAL_STEPS) {
            return@withTransaction rejected(TemplateCaptureFailure.COUNT_LIMIT)
        }
        if (recipeCount == 0L) {
            return@withTransaction if (stepCount == 0L) ReadRows.Outcome(TemplateCaptureResult.Empty)
            else rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        }

        // Check the persisted SQLite types and Long ranges before projecting any Java String
        // or narrowing number. SQLite affinity may have already coerced a value on insertion.
        if (dao.hasInvalidTemplateRecipeStorage() ||
            dao.hasInvalidTemplateStepStorage(TemplateLimits.MAX_DURATION_SEC)
        ) return@withTransaction rejected(TemplateCaptureFailure.INVALID_STORED_VALUE)
        if (dao.hasTemplateOrphan() || dao.hasDuplicateTemplateOrder()) {
            return@withTransaction rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        }
        if (dao.hasTooManyTemplateSteps(TemplateLimits.MAX_STEPS_PER_RECIPE)) {
            return@withTransaction rejected(TemplateCaptureFailure.COUNT_LIMIT)
        }

        // Check storage BLOB bytes before SUM and before Java text projection. This is
        // a conservative preflight, not an exact UTF-8/JSON output byte measurement.
        if (dao.hasOversizedTemplateRecipeField(titleBytes, noteBytes) ||
            dao.hasOversizedTemplateStepField(titleBytes, noteBytes)
        ) return@withTransaction rejected(TemplateCaptureFailure.TEXT_STORAGE_LIMIT)
        val recipeBytes = dao.templateRecipeStorageBytes()
        val stepBytes = dao.templateStepStorageBytes()
        if (recipeBytes < 0L || stepBytes < 0L) return@withTransaction rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        if (recipeBytes > budget || stepBytes > budget || recipeBytes > budget - stepBytes) {
            return@withTransaction rejected(TemplateCaptureFailure.TEXT_STORAGE_LIMIT)
        }

        val recipes = dao.readTemplateRecipesBounded(recipeBound)
        val steps = dao.readTemplateStepsBounded(stepBound)
        if (recipes.size.toLong() != recipeCount || steps.size.toLong() != stepCount) {
            return@withTransaction rejected(TemplateCaptureFailure.INVALID_STRUCTURE)
        }
        ReadRows.Rows(recipes.toList(), steps.toList())
    }
}
