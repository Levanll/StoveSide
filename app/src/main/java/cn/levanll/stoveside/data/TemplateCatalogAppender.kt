package cn.levanll.stoveside.data

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import cn.levanll.stoveside.domain.templates.TemplateAppendPlan
import cn.levanll.stoveside.domain.templates.TemplateAppendPlanner
import cn.levanll.stoveside.domain.templates.TemplateBundle
import cn.levanll.stoveside.domain.templates.TemplateError
import cn.levanll.stoveside.domain.templates.TemplatePlanEntry
import cn.levanll.stoveside.domain.templates.TemplatePlanResult
import cn.levanll.stoveside.domain.templates.TemplateRecheckResult
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal sealed interface TemplateImportPreviewResult {
    data class Ready(val receipt: TemplateAppendReceipt) : TemplateImportPreviewResult
    data class CatalogRejected(val reason: CatalogCaptureFailure) : TemplateImportPreviewResult
    data class InputRejected(val reason: TemplateError) : TemplateImportPreviewResult
    data object StorageUnconfirmed : TemplateImportPreviewResult
}

/**
 * Trusted one-use preview receipt bound to the issuing appender. A receipt is not itself
 * user consent: a future UI must present its immutable entries and bind explicit confirm
 * to the exact current request. The private issuer token is never exposed.
 */
internal class TemplateAppendReceipt internal constructor(
    private val issuer: Any,
    private val plan: TemplateAppendPlan,
) {
    private val consumed = AtomicBoolean(false)
    val entries: List<TemplatePlanEntry> get() = plan.entries
    val addCount: Int get() = plan.addCount
    val skipCount: Int get() = plan.skipCount

    internal fun claim(token: Any): TemplateAppendPlan? =
        if (token === issuer && consumed.compareAndSet(false, true)) plan else null
}

internal sealed interface TemplateAppendResult {
    data class Committed(val added: Int, val skipped: Int) : TemplateAppendResult
    data class NothingToAdd(val skipped: Int) : TemplateAppendResult
    data object CatalogChanged : TemplateAppendResult
    data class CatalogRejected(val reason: CatalogCaptureFailure) : TemplateAppendResult
    data class InputRejected(val reason: TemplateError) : TemplateAppendResult
    data object CapacityExceeded : TemplateAppendResult
    data object InvalidClock : TemplateAppendResult
    data object InvalidReceipt : TemplateAppendResult
    data object OwnershipLost : TemplateAppendResult
    data object WriteInvariantFailed : TemplateAppendResult
    data object StorageUnconfirmed : TemplateAppendResult
}

/**
 * Internal template-only append seam, not connected to UI or full restore.
 * No history/timer/settings writes. A committed catalog change may cause normal Room
 * invalidation. Cancellation after commit may hide the outcome; inspect the catalog
 * rather than retrying. Owner observation must be thread-safe and tied to a unique,
 * never-revived request; future UI must check it again at publication.
 */
internal class TemplateCatalogAppender(
    private val db: StoveDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val issuer = Any()
    private val capture = TemplateCatalogCapture(db)
    private class Abort(val result: TemplateAppendResult) : RuntimeException()

    suspend fun preview(bundle: TemplateBundle): TemplateImportPreviewResult = withContext(Dispatchers.Default) {
        when (val current = capture.capture()) {
            is CatalogCaptureResult.Captured -> when (val result = TemplateAppendPlanner.preview(bundle, current.snapshot.rows)) {
                is TemplatePlanResult.Preview -> TemplateImportPreviewResult.Ready(TemplateAppendReceipt(issuer, result.plan))
                is TemplatePlanResult.Rejected -> TemplateImportPreviewResult.InputRejected(result.reason)
            }
            is CatalogCaptureResult.Rejected -> TemplateImportPreviewResult.CatalogRejected(current.reason)
            CatalogCaptureResult.StorageUnconfirmed -> TemplateImportPreviewResult.StorageUnconfirmed
        }
    }

    /** Only the future explicit confirm action may call this; no automatic retry. */
    suspend fun confirm(receipt: TemplateAppendReceipt, isCurrent: () -> Boolean): TemplateAppendResult =
        withContext(Dispatchers.Default) {
            suspend fun checkpoint() {
                currentCoroutineContext().ensureActive()
                if (!isCurrent()) throw Abort(TemplateAppendResult.OwnershipLost)
            }
            try {
                currentCoroutineContext().ensureActive()
                val plan = receipt.claim(issuer) ?: return@withContext TemplateAppendResult.InvalidReceipt
                checkpoint()
                db.withTransaction {
                    checkpoint()
                    val captured = capture.readInsideTransaction()
                    checkpoint()
                    val current = when (captured) {
                        is CatalogCaptureResult.Captured -> captured.snapshot
                        is CatalogCaptureResult.Rejected -> return@withTransaction TemplateAppendResult.CatalogRejected(captured.reason)
                        CatalogCaptureResult.StorageUnconfirmed -> return@withTransaction TemplateAppendResult.StorageUnconfirmed
                    }
                    val result = TemplateAppendPlanner.recheck(plan, current.rows)
                    checkpoint()
                    val additions = when (result) {
                        is TemplateRecheckResult.Ready -> result.templates
                        TemplateRecheckResult.Changed -> return@withTransaction TemplateAppendResult.CatalogChanged
                        is TemplateRecheckResult.Rejected -> return@withTransaction TemplateAppendResult.InputRejected(result.reason)
                    }
                    checkpoint()
                    val skipped = plan.source.recipes.size - additions.size
                    if (additions.isEmpty()) return@withTransaction TemplateAppendResult.NothingToAdd(skipped)
                    if (!TemplateAppendGuards.fits(current, additions)) return@withTransaction TemplateAppendResult.CapacityExceeded
                    val now = clock()
                    if (now <= 0L) return@withTransaction TemplateAppendResult.InvalidClock
                    val ids = TemplateGeneratedIds(current)
                    val dao = db.dao()
                    for (template in additions) {
                        checkpoint()
                        val recipeId = dao.insertRecipe(Recipe(id = 0, name = template.name, note = template.note,
                            isBuiltin = false, createdAt = now, updatedAt = now))
                        if (!ids.acceptRecipe(recipeId)) throw Abort(TemplateAppendResult.WriteInvariantFailed)
                        checkpoint()
                        val steps = template.steps.mapIndexed { order, step ->
                            Step(id = 0, recipeId = recipeId, orderNo = order, title = step.title,
                                durationSec = step.durationSec, note = step.note)
                        }
                        val stepIds = dao.insertSteps(steps)
                        if (!ids.acceptSteps(stepIds, steps.size)) throw Abort(TemplateAppendResult.WriteInvariantFailed)
                    }
                    // Abort must escape this transaction before it is caught below.
                    checkpoint()
                    TemplateAppendResult.Committed(additions.size, skipped)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Abort) {
                currentCoroutineContext().ensureActive()
                e.result
            } catch (_: SQLiteException) {
                currentCoroutineContext().ensureActive()
                TemplateAppendResult.StorageUnconfirmed
            } catch (_: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                TemplateAppendResult.StorageUnconfirmed
            }
        }
}
