package cn.levanll.stoveside.backup

import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.levanll.stoveside.backup.BackupImportAdmission.CommitPermit
import cn.levanll.stoveside.backup.BackupImportAdmission.Owner
import cn.levanll.stoveside.backup.BackupImportAdmission.Replacement
import cn.levanll.stoveside.backup.BackupImportAdmission.TableSequence
import cn.levanll.stoveside.backup.BackupImportAdmission.TransactionObservation
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Detail
import cn.levanll.stoveside.backup.BackupStateWitness.Fence
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import cn.levanll.stoveside.backup.BackupStateWitness.Query
import cn.levanll.stoveside.backup.BackupStateWitness.Result.Ready
import cn.levanll.stoveside.backup.BackupStateWitness.Row
import cn.levanll.stoveside.data.StoveDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import java.util.Collections
import java.util.concurrent.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Inactive Stage E1/E2b2. Only an owned in-memory Room database or the
 * exact debug-only named synthetic fixture lease, or concrete original owned access.
 * No production callsite enabled here, no timer/service, preference write,
 * archive read or retry. Original access requires actual process authority.
 */
internal class BackupRoomReplacement private constructor(
    private val db: StoveDatabase,
    private val fence: () -> Fence,
    private val prefs: () -> Prefs,
    private val checkpoint: (Checkpoint) -> Unit,
    private val syntheticDisk: NamedSyntheticRoomLease?,
    private val original: OriginalRoomBinding.OwnedAccess?,
) {
    /** Existing synthetic-only constructor and checkpoint seam. */
    constructor(db: StoveDatabase, fence: () -> Fence, prefs: () -> Prefs,
        checkpoint: (Checkpoint) -> Unit = {}, syntheticDisk: NamedSyntheticRoomLease? = null):
        this(db,fence,prefs,checkpoint,syntheticDisk,null)

    companion object {
        /** Concrete original owner only; no caller callbacks/fault seam. */
        internal fun original(db: StoveDatabase, access: OriginalRoomBinding.OwnedAccess): BackupRoomReplacement {
            access.verifyDatabase(db)
            return BackupRoomReplacement(db,{ access.fence() },{ access.prefs() },{},null,access)
        }
    }
    internal fun isOriginalFor(owner:BackupRuntimeBridge.OriginalProcessOwner):Boolean = original?.belongsTo(owner)==true

    internal fun updateOriginalLanguage(owner:BackupRuntimeBridge.OriginalProcessOwner,
        receipt:BackupImportAdmission.TrustedLanguageReceipt):Boolean = original?.updateLanguage(owner,receipt)==true

    enum class Checkpoint { CLEARED, RECIPES, STEPS, COOKS, COOK_STEPS, BEFORE_COMMIT }
    enum class Failure { OWNERSHIP, UNSUPPORTED, IDENTICAL, UNCONFIRMED }
    sealed interface Outcome {
        data class TargetVerified(val typedSha256: String, val requestedLang: String) : Outcome
        data class PriorVerified(val typedSha256: String) : Outcome
        data class TrustedTargetVerified(val receipt: BackupImportAdmission.TrustedRoomReceipt) : Outcome
        data class TrustedPriorVerified(val receipt: BackupImportAdmission.TrustedRoomReceipt) : Outcome
        data class Hold(val reason: Failure) : Outcome
    }
    private class Unconfirmed : RuntimeException()
    private fun requireGate(ok: Boolean) { if (!ok) throw Unconfirmed() }

    private fun epoch(): Any {
        val f = fence()
        requireGate(f.cookMutationExcluded && f.timerAlarmMutationExcluded &&
            f.prefsMutationExcluded && f.timerState == BackupImportAdmission.LiveState.QUIESCENT)
        return f.epoch
    }
    private fun own(expected: Any) { requireGate(epoch() === expected) }

    private fun ownedOutside() {
        val actual = original
        if(actual != null) {
            actual.verifyDatabase(db)
            requireGate(!db.inTransaction())
            actual.verifySql(db,db.openHelper.writableDatabase)
            return
        }
        val disk = syntheticDisk
        if (disk == null) requireGate(db.openHelper.databaseName == null && !db.inTransaction())
        else {
            disk.verifyDatabase(db) // refuse a foreign named DB before opening it
            requireGate(!db.inTransaction())
            disk.verify(db,db.openHelper.writableDatabase)
        }
    }

    /** First or fresh terminal read: its own Room transaction has returned. */
    suspend fun capturePrior(): Ready {
        ownedOutside()
        val expected = epoch()
        return readTransaction(expected)
    }

    private suspend fun readTransaction(expected: Any): Ready {
        ownedOutside()
        own(expected)
        val observed = db.withTransaction {
            val session = Session(expected)
            currentCoroutineContext().ensureActive()
            session.capture()
        }
        own(expected)
        ownedOutside()
        return observed
    }

    /** One attempt claimed by exact Stage B owner+permit, not caller-supplied receipt. */
    suspend fun execute(admission: BackupImportAdmission, owner: Owner,
                        permit: CommitPermit, prior: Ready): Outcome {
        original?.requireStage(admission,owner,permit)
        ownedOutside()
        currentCoroutineContext().ensureActive()
        val trusted=admission.isTrustedRoomCommit(owner,permit)
        if (trusted && !admission.trustedRoomInputs(owner,permit,prior)) return Outcome.Hold(Failure.OWNERSHIP)
        val attempt = admission.claimRoomAttempt(owner,permit) ?: return Outcome.Hold(Failure.OWNERSHIP)
        return try {
            executeClaimed(admission,owner,permit,prior,attempt,trusted)
        } finally {
            // Only the exact actual worker may mark a claimed trusted
            // attempt unknown. A minted receipt cannot be overwritten.
            if (trusted) admission.markTrustedRoomUnconfirmed(owner,permit,attempt)
        }
    }

    private suspend fun executeClaimed(admission: BackupImportAdmission,owner: Owner,permit: CommitPermit,
        prior: Ready,attempt: BackupImportAdmission.RoomAttempt,trusted: Boolean): Outcome {
        fun admissionOwned() { requireGate(admission.roomAttemptStillOwned(owner,permit,attempt)) }
        val expectedEpoch = try { epoch() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return Outcome.Hold(Failure.OWNERSHIP) }
        val before = prior.detail ?: return Outcome.Hold(Failure.UNSUPPORTED)
        if (prior.baseline != permit.baseline) return Outcome.Hold(Failure.OWNERSHIP)
        var verifiedBefore: Detail? = null
        var verifiedPlan: Plan? = null
        var identical = false
        var destructiveStarted = false
        var enteredFailure: Throwable? = null
        var bodyReturned = false
        val failure = try {
            db.withTransaction {
                try {
                    val session = Session(expectedEpoch)
                    val dao = db.dao()
                    suspend fun gate() {
                        currentCoroutineContext().ensureActive()
                        admissionOwned()
                        session.owned()
                    }
                    suspend fun step(mark: Checkpoint) {
                        gate()
                        checkpoint(mark)
                        gate()
                    }
                    gate()
                    val fresh = session.capture()
                    requireGate(fresh.baseline == permit.baseline && fresh.detail == before)
                    val actualBefore = checkNotNull(fresh.detail)
                    verifiedBefore = actualBefore
                    val plan = buildPlan(fresh,permit) // immutable actual preimage, not caller detail
                    verifiedPlan = plan
                    if (actualBefore == plan.detail) {
                        identical = true
                        throw Unconfirmed() // no indistinguishable destructive attempt
                    }
                    gate()
                    destructiveStarted = true
                    dao.clearCookSteps(); gate()
                    dao.clearCooks(); gate()
                    dao.clearSteps(); gate()
                    dao.clearRecipes()
                    step(Checkpoint.CLEARED)
                    requireGate(dao.insertRecipes(plan.recipes) == plan.recipes.map { it.id })
                    step(Checkpoint.RECIPES)
                    requireGate(dao.insertSteps(plan.steps) == plan.steps.map { it.id })
                    step(Checkpoint.STEPS)
                    requireGate(dao.insertCooks(plan.cooks) == plan.cooks.map { it.id })
                    step(Checkpoint.COOKS)
                    requireGate(dao.insertCookSteps(plan.cookSteps) == plan.generatedIds)
                    step(Checkpoint.COOK_STEPS)
                    val written = session.capture()
                    requireGate(matchesTarget(written, plan))
                    step(Checkpoint.BEFORE_COMMIT)
                    // The fault seam may change rows; do not trust an older check.
                    requireGate(matchesTarget(session.capture(), plan))
                    gate()
                    bodyReturned = true
                } catch (t: Throwable) {
                    enteredFailure = t
                    throw t // never turn a failed body into Room success
                }
            }
            null
        } catch (t: Throwable) { t }

        // withTransaction must have returned/thrown before this separate
        // transaction; no nested read or observation from a live write body.
        val terminal = try {
            withContext(NonCancellable) { admissionOwned(); readTransaction(expectedEpoch).also { admissionOwned() } }
        } catch (t: Throwable) {
            choose(failure, t)?.let { if (it !is Exception || it is CancellationException) throw it }
            return Outcome.Hold(Failure.UNCONFIRMED)
        }
        choose(failure, null)?.let { if (it !is Exception || it is CancellationException) throw it }
        currentCoroutineContext().ensureActive()
        if (identical) return Outcome.Hold(Failure.IDENTICAL)
        val plan = verifiedPlan ?: return Outcome.Hold(Failure.UNCONFIRMED)
        if (failure == null && bodyReturned && matchesTarget(terminal,plan)) {
            if (trusted) {
                val receipt=admission.mintTrustedRoomTerminal(owner,permit,attempt,TransactionObservation.COMMITTED,terminal)
                    ?: return Outcome.Hold(Failure.UNCONFIRMED)
                return Outcome.TrustedTargetVerified(receipt)
            }
            if (admission.finishRoomAttempt(owner,permit,attempt,TransactionObservation.COMMITTED,terminal.baseline.typedStateSha256))
                return Outcome.TargetVerified(terminal.baseline.typedStateSha256,plan.requestedLang)
        }
        // Exact same in-body error propagated before success, and an
        // independently observed prior state after transaction unwind.
        // Lost response or merely seeing target after a throw is not rollback.
        if (failure != null && failure === enteredFailure && !bodyReturned && destructiveStarted &&
            terminal.baseline == permit.baseline && terminal.detail == verifiedBefore) {
            if (trusted) {
                val receipt=admission.mintTrustedRoomTerminal(owner,permit,attempt,TransactionObservation.ROLLED_BACK,terminal)
                    ?: return Outcome.Hold(Failure.UNCONFIRMED)
                return Outcome.TrustedPriorVerified(receipt)
            }
            if (admission.finishRoomAttempt(owner,permit,attempt,TransactionObservation.ROLLED_BACK,terminal.baseline.typedStateSha256))
                return Outcome.PriorVerified(terminal.baseline.typedStateSha256)
        }
        return Outcome.Hold(Failure.UNCONFIRMED)
    }

    private fun rank(t: Throwable) = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun choose(a: Throwable?, b: Throwable?): Throwable? = when {
        a == null -> b
        b == null || rank(a) >= rank(b) -> a
        else -> b
    }

    private inner class Session(private val expected: Any) {
        private val thread = Thread.currentThread()
        private val sql = db.openHelper.writableDatabase
        init { owned() }
        fun owned() {
            own(expected)
            requireGate(Thread.currentThread() === thread && db.inTransaction() &&
                sql.inTransaction() && db.openHelper.writableDatabase === sql)
            val actual = original
            val disk = syntheticDisk
            if(actual != null) actual.verifySql(db,sql)
            else if (disk == null) requireGate(sql.path == ":memory:") else disk.verify(db,sql)
        }
        fun capture(): Ready {
            owned()
            val observed = BackupStateWitness.capture(object : BackupStateWitness.Source {
                override fun withCoherentRead(read: (BackupStateWitness.Session) -> Unit): Boolean {
                    owned()
                    var textBytes = 0L
                    read(object : BackupStateWitness.Session {
                        override fun fence(): Fence { owned(); return this@BackupRoomReplacement.fence() }
                        override fun prefs(): Prefs { owned(); return this@BackupRoomReplacement.prefs() }
                        override fun query(query: Query): List<Row> {
                            owned()
                            return readRows(sql, query) { count ->
                                textBytes += count.toLong()
                                requireGate(textBytes <= BackupV1Decoder.MAX_BYTES.toLong())
                            }
                        }
                    })
                    owned()
                    return true // callback complete, enclosing Room transaction still owned
                }
            }) as? Ready ?: throw Unconfirmed()
            owned()
            requireGate(observed.detail != null)
            return observed
        }
    }

    private fun readRows(sql: SupportSQLiteDatabase, q: Query, text: (Int) -> Unit): List<Row> {
        val c = sql.query(q.sql)
        val body = runCatching {
            requireGate(c.columnCount == q.columns)
            val rows = ArrayList<Row>()
            while (c.moveToNext()) {
                requireGate(rows.size < q.maxRows)
                val cells = ArrayList<Cell>()
                for (i in 0 until c.columnCount) {
                    cells.add(when (c.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> Cell.Integer(c.getLong(i))
                        Cursor.FIELD_TYPE_STRING -> {
                            val v = c.getString(i)
                            requireGate(v.length <= BackupV1Decoder.MAX_STRING)
                            text(v.toByteArray(Charsets.UTF_8).size)
                            Cell.Text(v)
                        }
                        Cursor.FIELD_TYPE_NULL -> Cell.Null
                        else -> throw Unconfirmed()
                    })
                }
                rows.add(Row(Collections.unmodifiableList(cells)))
            }
            Collections.unmodifiableList(rows)
        }
        val finish = runCatching { c.close() }
        choose(body.exceptionOrNull(),finish.exceptionOrNull())?.let { throw it }
        return body.getOrThrow()
    }

    private data class Plan(
        val recipes: List<Recipe>, val steps: List<Step>, val cooks: List<Cook>,
        val cookSteps: List<CookStep>, val generatedIds: List<Long>,
        val detail: Detail, val projectionSha: String, val requestedLang: String,
    )

    private fun matchesTarget(actual: Ready, plan: Plan) =
        actual.detail == plan.detail && actual.baseline.v1ProjectionSha256 == plan.projectionSha

    private fun row(vararg values: Any?): Row = Row(Collections.unmodifiableList(values.map {
        when (it) {
            null -> Cell.Null
            is Long -> Cell.Integer(it)
            is String -> Cell.Text(it)
            else -> throw Unconfirmed()
        }
    }))
    private fun <T> owned(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
    private fun sequenceAfter(old: TableSequence, ids: List<Long>): Long? {
        if (ids.isEmpty()) return old.sequence
        val max = ids.maxOrNull() ?: throw Unconfirmed()
        return maxOf(old.sequence ?: 0L, max)
    }

    private fun buildPlan(prior: Ready, permit: CommitPermit): Plan {
        val previous = checkNotNull(prior.detail)
        val payload = when (val r = permit.replacement) {
            is Replacement.NonEmpty -> r.payload
            is Replacement.ExplicitEmpty -> BackupFile(exportedAt = r.exportedAt, settings = r.settings)
        }
        // Exact legacy field mapping; missing v1 fields are intentionally
        // not reconstructed or presented as full recovery.
        val recipes = owned(payload.recipes.map { Recipe(it.id,it.name,it.note,false,it.createdAt,it.createdAt) })
        val steps = owned(payload.recipes.flatMap { r ->
            r.steps.map { Step(it.id,r.id,it.orderNo,it.title,it.durationSec,it.note) }
        })
        val cooks = owned(payload.cooks.map { Cook(it.id,it.recipeId,it.label,it.status,it.createdAt,it.finishedAt) })
        val cookSteps = owned(payload.cooks.flatMap { c ->
            c.steps.map { CookStep(0,c.id,it.stepId,it.orderNo,it.title,it.durationSec,it.note,
                it.status,it.startedAt,it.dueAt,it.finishedAt) }
        })
        val seq = permit.baseline.sequences
        val high = seq.cookSteps.sequence ?: 0L
        requireGate(high >= seq.cookSteps.actualMaxId && cookSteps.size <= BackupV1Decoder.MAX_ROWS &&
            high <= Long.MAX_VALUE - BackupImportAdmission.SEQUENCE_HEADROOM - cookSteps.size)
        val generated = owned(cookSteps.indices.map { high + it + 1L })
        val expected = LinkedHashMap(previous.rows)
        expected["rows:recipes"] = owned(recipes.sortedBy { it.id }.map {
            row(it.id,it.name,it.note,0L,it.createdAt,it.updatedAt)
        })
        expected["rows:steps"] = owned(steps.sortedBy { it.id }.map {
            row(it.id,it.recipeId,it.orderNo.toLong(),it.title,it.durationSec.toLong(),it.note)
        })
        expected["rows:cooks"] = owned(cooks.sortedBy { it.id }.map {
            row(it.id,it.recipeId,it.label,it.status,it.createdAt,it.finishedAt)
        })
        expected["rows:cook_steps"] = owned(cookSteps.mapIndexed { i,it ->
            row(generated[i],it.cookId,it.stepId,it.orderNo.toLong(),it.title,it.durationSec.toLong(),
                it.note,it.status,it.startedAt,it.dueAt,it.finishedAt)
        })
        val sequences = listOf(
            "recipes" to sequenceAfter(seq.recipes, recipes.map { it.id }),
            "steps" to sequenceAfter(seq.steps, steps.map { it.id }),
            "cooks" to sequenceAfter(seq.cooks, cooks.map { it.id }),
            "cook_steps" to sequenceAfter(seq.cookSteps, generated),
        ).sortedBy { it.first }.mapNotNull { (name,value) -> value?.let { row(name,it) } }
        expected["sequence"] = owned(sequences)
        // Language is a separate postcommit operation outside this adapter;
        // expected Room projection must still use the old verified language.
        val oldLanguagePayload = payload.copy(settings = prior.v1Projection.settings)
        val projection = BackupStateWitness.readbackProjectionSha256(
            if (oldLanguagePayload.recipes.isEmpty() && oldLanguagePayload.cooks.isEmpty())
                BackupV1Decoder.Result.Empty(oldLanguagePayload.exportedAt,oldLanguagePayload.settings)
            else BackupV1Decoder.Result.Admitted(oldLanguagePayload)
        ) ?: throw Unconfirmed()
        return Plan(recipes,steps,cooks,cookSteps,generated,
            Detail(Collections.unmodifiableMap(expected),previous.prefs),projection,payload.settings.lang)
    }
}
