package cn.levanll.stoveside.data

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Preview-side local template catalog observation only. The transaction may queue writers;
 * these limits bound Java projections, not native SQLite allocations or execution time.
 * No history, cooking rows, migration, file/provider or mutation capability is used.
 */
internal class TemplateCatalogCapture(private val db: StoveDatabase) {
    suspend fun capture(): CatalogCaptureResult = withContext(Dispatchers.Default) {
        try {
            db.withTransaction { readInsideTransaction() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SQLiteException) {
            CatalogCaptureResult.StorageUnconfirmed
        } catch (_: IllegalStateException) {
            CatalogCaptureResult.StorageUnconfirmed
        }
    }

    /** Trusted callers must enter this database's own Room transaction first. */
    internal suspend fun readInsideTransaction(): CatalogCaptureResult {
        check(db.inTransaction())
        val dao = db.dao()
        val recipeBound = TemplateAppendPlanner.MAX_CATALOG_RECIPES + 1
        val stepBound = TemplateAppendPlanner.MAX_CATALOG_STEPS + 1
        val budget = TemplateCatalogMapping.STORAGE_LIMIT
        fun rejected(reason: CatalogCaptureFailure) = CatalogCaptureResult.Rejected(reason)
        val recipeCount = dao.countTemplateRecipesBounded(recipeBound)
        val stepCount = dao.countTemplateStepsBounded(stepBound)
        if (recipeCount < 0L || stepCount < 0L) return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
        if (recipeCount >= recipeBound || stepCount >= stepBound) return rejected(CatalogCaptureFailure.COUNT_LIMIT)
        if (recipeCount == 0L && stepCount != 0L) return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)

        if (dao.hasInvalidTemplateRecipeStorage() || dao.hasInvalidCatalogRecipeMetadata() ||
            dao.hasInvalidCatalogStepStorage()
        ) return rejected(CatalogCaptureFailure.INVALID_STORED_VALUE)
        if (dao.hasTemplateOrphan() || dao.hasDuplicateTemplateOrder()) {
            return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
        }

        // A field cap plus row caps makes SUM bounded before any Java String projection.
        // The aggregate budget is independent of the wire export's smaller limits.
        if (dao.hasOversizedTemplateRecipeField(budget, budget) ||
            dao.hasOversizedTemplateStepField(budget, budget)
        ) return rejected(CatalogCaptureFailure.TEXT_LIMIT)
        val recipeBytes = dao.templateRecipeStorageBytes()
        val stepBytes = dao.templateStepStorageBytes()
        if (recipeBytes < 0L || stepBytes < 0L) return rejected(CatalogCaptureFailure.INVALID_STRUCTURE)
        if (recipeBytes > budget || stepBytes > budget || recipeBytes > budget - stepBytes) {
            return rejected(CatalogCaptureFailure.TEXT_LIMIT)
        }

        val recipes = dao.readCatalogRecipeRowsBounded(recipeBound)
        val steps = dao.readTemplateStepsBounded(stepBound)
        return TemplateCatalogMapping.map(recipes, steps, recipeCount, stepCount, recipeBytes + stepBytes)
    }
}
