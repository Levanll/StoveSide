package cn.levanll.stoveside.data

import android.annotation.SuppressLint
import android.database.Cursor
import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.levanll.stoveside.data.entity.Cook
import cn.levanll.stoveside.data.entity.CookStep
import cn.levanll.stoveside.data.entity.Recipe
import cn.levanll.stoveside.data.entity.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext

/**
 * Stage A: four-table logical capture from an already-open v1 database.
 * No production caller, file/provider, singleton, restore, or timer integration.
 * One Room transaction, synchronous SQL on its owned thread; no writes or suspension
 * in the direct SQL body. Bounds Java materialization, not native allocation or
 * latency. Room transactions can queue writers.
 */
internal class FullCopyCapture(private val db: StoveDatabase) {
    suspend fun capture(): FullCopyResult {
        currentCoroutineContext().ensureActive()
        val result = try {
            fullCopyRequire(db.isOpen, FullCopyFailure.STORAGE_UNCONFIRMED)
            rejectNestedTransaction()
            db.withTransaction {
                fullCopyRequire(db.isOpen, FullCopyFailure.STORAGE_UNCONFIRMED)
                val sql = db.openHelper.readableDatabase
                fullCopyRequire(sql.inTransaction(), FullCopyFailure.STORAGE_UNCONFIRMED)
                val context = currentCoroutineContext()
                context.ensureActive()
                verifySchema(sql, context)
                val preflight = preflight(sql, context)
                val counts = preflight.counts
                val projection = FullCopyBudget()
                val recipes = rows(sql, RECIPE, counts[0], projection, context, ::recipe)
                val steps = rows(sql, STEP, counts[1], projection, context, ::step)
                val cooks = rows(sql, COOK, counts[2], projection, context, ::cook)
                val cookSteps = rows(sql, COOK_STEP, counts[3], projection, context, ::cookStep)
                context.ensureActive()
                fullCopyRequire(projection.rows == counts.sum() && projection.textBytes == preflight.textBytes)
                val snapshot = FullCopySnapshot.checked(recipes, steps, cooks, cookSteps, { context.ensureActive() })
                context.ensureActive()
                FullCopyResult.Ready(snapshot)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FullCopyRejected) {
            FullCopyResult.Rejected(e.reason)
        } catch (_: SQLiteException) {
            FullCopyResult.Rejected(FullCopyFailure.STORAGE_UNCONFIRMED)
        } catch (_: IllegalStateException) {
            FullCopyResult.Rejected(FullCopyFailure.STORAGE_UNCONFIRMED)
        }
        currentCoroutineContext().ensureActive()
        return result
    }

    // Room 2.6.1 restricted assertion also detects inherited suspending transactions
    // on another dispatcher. Re-review on dependency upgrade.
    @SuppressLint("RestrictedApi")
    private fun rejectNestedTransaction() {
        fullCopyRequire(!db.inTransaction(), FullCopyFailure.NESTED_TRANSACTION)
        try {
            db.assertNotSuspendingTransaction()
        } catch (_: IllegalStateException) {
            throw FullCopyRejected(FullCopyFailure.NESTED_TRANSACTION)
        }
    }

    private enum class Kind { LONG, NULLABLE_LONG, INT, POSITIVE, BOOL, TEXT }
    private data class Column(val name: String, val kind: Kind)
    private data class Spec(val table: String, val columns: List<Column>)
    private fun col(name: String, kind: Kind = Kind.LONG) = Column(name, kind)
    private val RECIPE = Spec("recipes", listOf(
        col("id", Kind.POSITIVE), col("name", Kind.TEXT), col("note", Kind.TEXT),
        col("is_builtin", Kind.BOOL), col("created_at"), col("updated_at"),
    ))
    private val STEP = Spec("steps", listOf(
        col("id", Kind.POSITIVE), col("recipe_id", Kind.POSITIVE), col("order_no", Kind.INT),
        col("title", Kind.TEXT), col("duration_sec", Kind.INT), col("note", Kind.TEXT),
    ))
    private val COOK = Spec("cooks", listOf(
        col("id", Kind.POSITIVE), col("recipe_id", Kind.POSITIVE), col("label", Kind.TEXT),
        col("status", Kind.TEXT), col("created_at"), col("finished_at", Kind.NULLABLE_LONG),
    ))
    private val COOK_STEP = Spec("cook_steps", listOf(
        col("id", Kind.POSITIVE), col("cook_id", Kind.POSITIVE), col("step_id"),
        col("order_no", Kind.INT), col("title", Kind.TEXT), col("duration_sec", Kind.INT),
        col("note", Kind.TEXT), col("status", Kind.TEXT), col("started_at", Kind.NULLABLE_LONG),
        col("due_at", Kind.NULLABLE_LONG), col("finished_at", Kind.NULLABLE_LONG),
    ))
    private val specs = listOf(RECIPE, STEP, COOK, COOK_STEP)

    // SQL identifiers originate exclusively from the private fixed specs.
    private fun q(name: String) = "\"$name\""

    private fun verifySchema(sql: SupportSQLiteDatabase, context: CoroutineContext) {
        context.ensureActive()
        sql.query("PRAGMA main.user_version").use {
            fullCopyRequire(it.moveToFirst() && it.getType(0) == Cursor.FIELD_TYPE_INTEGER &&
                it.getLong(0) == 1L && !it.moveToNext(), FullCopyFailure.SCHEMA)
        }
        context.ensureActive()
        sql.query("PRAGMA main.encoding").use {
            fullCopyRequire(it.moveToFirst() && it.getString(0) == "UTF-8" &&
                !it.moveToNext(), FullCopyFailure.SCHEMA)
        }
        context.ensureActive()
        for (spec in specs) {
            context.ensureActive()
            // Identity is an ordinary persistent SQLite table, not a view or virtual table.
            // The column declaration checks are not a full Room schema/restore validator.
            sql.query(
                "SELECT type,tbl_name,rootpage FROM main.sqlite_master WHERE name = ? COLLATE BINARY",
                arrayOf(spec.table),
            ).use { cursor ->
                fullCopyRequire(cursor.moveToFirst() && cursor.getString(0) == "table" &&
                    cursor.getString(1) == spec.table &&
                    cursor.getType(2) == Cursor.FIELD_TYPE_INTEGER && cursor.getLong(2) > 0 &&
                    !cursor.moveToNext(), FullCopyFailure.SCHEMA)
            }
            context.ensureActive()
            val columns = HashSet<String>()
            sql.query("PRAGMA main.table_info(${q(spec.table)})").use { cursor ->
                val nameAt = cursor.getColumnIndexOrThrow("name")
                val typeAt = cursor.getColumnIndexOrThrow("type")
                val notNullAt = cursor.getColumnIndexOrThrow("notnull")
                val pkAt = cursor.getColumnIndexOrThrow("pk")
                val defaultAt = cursor.getColumnIndexOrThrow("dflt_value")
                while (cursor.moveToNext()) {
                    context.ensureActive()
                    val name = cursor.getString(nameAt)
                    val column = spec.columns.singleOrNull { it.name == name }
                        ?: throw FullCopyRejected(FullCopyFailure.SCHEMA)
                    val type = if (column.kind == Kind.TEXT) "TEXT" else "INTEGER"
                    val notNull = if (column.kind == Kind.NULLABLE_LONG) 0L else 1L
                    val pk = if (name == "id") 1L else 0L
                    fullCopyRequire(columns.add(name) && cursor.getString(typeAt) == type &&
                        cursor.getType(notNullAt) == Cursor.FIELD_TYPE_INTEGER &&
                        cursor.getLong(notNullAt) == notNull &&
                        cursor.getType(pkAt) == Cursor.FIELD_TYPE_INTEGER && cursor.getLong(pkAt) == pk &&
                        cursor.isNull(defaultAt), FullCopyFailure.SCHEMA)
                }
            }
            context.ensureActive()
            fullCopyRequire(columns == spec.columns.map { it.name }.toSet(), FullCopyFailure.SCHEMA)
        }
    }

    private fun scalar(sql: SupportSQLiteDatabase, query: String, context: CoroutineContext): Long {
        context.ensureActive()
        val value = sql.query(query).use {
            fullCopyRequire(it.moveToFirst())
            val result = it.long(0)
            fullCopyRequire(!it.moveToNext())
            result
        }
        context.ensureActive()
        return value
    }

    private fun invalid(column: Column): String {
        val n = q(column.name)
        val nonInt = "typeof($n) <> 'integer'"
        return when (column.kind) {
            Kind.LONG -> nonInt
            Kind.NULLABLE_LONG -> "typeof($n) NOT IN ('null','integer')"
            Kind.INT -> "$nonInt OR $n < -2147483648 OR $n > 2147483647"
            Kind.POSITIVE -> "$nonInt OR $n <= 0"
            Kind.BOOL -> "$nonInt OR $n NOT IN (0,1)"
            Kind.TEXT -> "typeof($n) <> 'text'"
        }
    }

    private data class Preflight(val counts: IntArray, val textBytes: Long)

    private fun preflight(sql: SupportSQLiteDatabase, context: CoroutineContext): Preflight {
        val budget = FullCopyBudget()
        val counts = IntArray(specs.size)
        // Check aggregate row limit first, using a bounded count per table.
        for ((index, spec) in specs.withIndex()) {
            val remaining = FULL_COPY_MAX_ROWS - budget.rows
            val count = scalar(sql, "SELECT COUNT(*) FROM (SELECT 1 FROM main.${q(spec.table)} LIMIT ${remaining + 1})", context)
            budget.addRows(count)
            counts[index] = count.toInt()
        }
        for (spec in specs) {
            val table = "main.${q(spec.table)}"
            val bad = spec.columns.joinToString(" OR ", transform = ::invalid)
            fullCopyRequire(scalar(sql, "SELECT EXISTS(SELECT 1 FROM $table WHERE $bad)", context) == 0L)
            val lengths = spec.columns.filter { it.kind == Kind.TEXT }
                .map { "length(CAST(${q(it.name)} AS BLOB))" }
            val oversized = lengths.joinToString(" OR ") { "$it > $FULL_COPY_MAX_FIELD_BYTES" }
            fullCopyRequire(scalar(sql, "SELECT EXISTS(SELECT 1 FROM $table WHERE $oversized)", context) == 0L,
                FullCopyFailure.TEXT_LIMIT)
            // Safe sum after row count, exact storage class and individual lengths.
            val sum = lengths.joinToString(" + ")
            budget.addText(scalar(sql, "SELECT COALESCE(SUM($sum),0) FROM $table", context))
        }
        context.ensureActive()
        return Preflight(counts, budget.textBytes)
    }

    private fun <T> rows(
        sql: SupportSQLiteDatabase, spec: Spec, expected: Int, projectionBudget: FullCopyBudget,
        context: CoroutineContext, read: (Cursor, FullCopyBudget) -> T,
    ): List<T> {
        context.ensureActive()
        val projection = spec.columns.joinToString(",") {
            val n = q(it.name)
            if (it.kind == Kind.TEXT) "CAST($n AS BLOB)" else n
        }
        val result = ArrayList<T>(expected)
        sql.query("SELECT $projection FROM main.${q(spec.table)} ORDER BY id LIMIT ${expected + 1}").use { cursor ->
            while (cursor.moveToNext()) {
                context.ensureActive()
                fullCopyRequire(result.size < expected)
                projectionBudget.addRows(1)
                result.add(read(cursor, projectionBudget))
            }
        }
        context.ensureActive()
        fullCopyRequire(result.size == expected)
        return result
    }

    private fun Cursor.long(index: Int): Long {
        fullCopyRequire(getType(index) == Cursor.FIELD_TYPE_INTEGER)
        return getLong(index)
    }

    private fun Cursor.int(index: Int) = fullCopyInt(long(index))
    private fun Cursor.nullableLong(index: Int) = if (isNull(index)) null else long(index)
    private fun Cursor.text(index: Int, budget: FullCopyBudget): String {
        fullCopyRequire(getType(index) == Cursor.FIELD_TYPE_BLOB)
        return fullCopyText(getBlob(index), budget)
    }

    private fun recipe(row: Cursor, budget: FullCopyBudget) = Recipe(
        id = row.long(0), name = row.text(1, budget), note = row.text(2, budget),
        isBuiltin = fullCopyBoolean(row.long(3)), createdAt = row.long(4), updatedAt = row.long(5),
    )

    private fun step(row: Cursor, budget: FullCopyBudget) = Step(
        id = row.long(0), recipeId = row.long(1), orderNo = row.int(2),
        title = row.text(3, budget), durationSec = row.int(4), note = row.text(5, budget),
    )

    private fun cook(row: Cursor, budget: FullCopyBudget) = Cook(
        id = row.long(0), recipeId = row.long(1), label = row.text(2, budget), status = row.text(3, budget),
        createdAt = row.long(4), finishedAt = row.nullableLong(5),
    )

    private fun cookStep(row: Cursor, budget: FullCopyBudget) = CookStep(
        id = row.long(0), cookId = row.long(1), stepId = row.long(2), orderNo = row.int(3),
        title = row.text(4, budget), durationSec = row.int(5), note = row.text(6, budget), status = row.text(7, budget),
        startedAt = row.nullableLong(8), dueAt = row.nullableLong(9), finishedAt = row.nullableLong(10),
    )
}
