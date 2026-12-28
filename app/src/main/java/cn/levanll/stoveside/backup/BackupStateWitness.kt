package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.Baseline
import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.Sequences
import cn.levanll.stoveside.backup.BackupImportAdmission.TableSequence
import com.google.gson.GsonBuilder
import java.io.Writer
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CancellationException

/**
 * Stage C1: fixed read plan and exact typed witness, tested through a
 * controlled read port. No production adapter and no write/restore operation.
 */
internal object BackupStateWitness {
    sealed interface Cell {
        data class Integer(val value: Long) : Cell
        data class Text(val value: String) : Cell
        data object Null : Cell
        data object Unsupported : Cell // REAL/BLOB/unknown storage class
    }

    data class Row(val cells: List<Cell>)
    data class Query(val label: String, val sql: String, val maxRows: Int, val columns: Int)

    private fun table(name: String, cols: String, count: Int) =
        Query("rows:$name", "SELECT $cols FROM $name ORDER BY id", BackupV1Decoder.MAX_ROWS, count)

    private val recipeRows = table("recipes", "id,name,note,is_builtin,created_at,updated_at", 6)
    private val stepRows = table("steps", "id,recipe_id,order_no,title,duration_sec,note", 6)
    private val cookRows = table("cooks", "id,recipe_id,label,status,created_at,finished_at", 6)
    private val cookStepRows = table("cook_steps",
        "id,cook_id,step_id,order_no,title,duration_sec,note,status,started_at,due_at,finished_at", 11)

    private val version = Query("user_version", "PRAGMA user_version", 1, 1)
    private val fkOn = Query("foreign_keys", "PRAGMA foreign_keys", 1, 1)
    private val integrity = Query("integrity", "PRAGMA integrity_check", 1, 1)
    private val fkCheck = Query("foreign_key_check", "PRAGMA foreign_key_check", 1, 4)
    private val master = Query("master", "SELECT type,name,tbl_name,sql FROM sqlite_master ORDER BY type,name", 64, 4)
    private val roomIdentity = Query("room_identity", "SELECT id,identity_hash FROM room_master_table ORDER BY id", 1, 2)
    private val sequenceRows = Query("sequence", "SELECT name,seq FROM sqlite_sequence ORDER BY name", 4, 2)
    private val names = listOf("recipes", "steps", "cooks", "cook_steps")
    private fun info(name: String) = Query("info:$name", "PRAGMA table_info('$name')", 16, 6)
    private fun foreign(name: String) = Query("fk:$name", "PRAGMA foreign_key_list('$name')", 4, 8)
    private fun indices(name: String) = Query("indices:$name", "PRAGMA index_list('$name')", 4, 5)
    private fun indexInfo(name: String) = Query("index:$name", "PRAGMA index_info('$name')", 4, 3)

    private data class Index(val table: String, val name: String, val unique: Boolean, val columns: List<String>)
    private val expectedIndices = listOf(
        Index("steps", "index_steps_recipe_id", false, listOf("recipe_id")),
        Index("steps", "index_steps_recipe_id_order_no", true, listOf("recipe_id", "order_no")),
        Index("cooks", "index_cooks_recipe_id", false, listOf("recipe_id")),
        Index("cooks", "index_cooks_status", false, listOf("status")),
        Index("cook_steps", "index_cook_steps_cook_id", false, listOf("cook_id")),
        Index("cook_steps", "index_cook_steps_cook_id_order_no", true, listOf("cook_id", "order_no")),
    )
    private val plan = listOf(version, fkOn, integrity, fkCheck, master, roomIdentity) +
        names.flatMap { listOf(info(it), foreign(it), indices(it)) } +
        expectedIndices.map { indexInfo(it.name) } +
        listOf(sequenceRows, recipeRows, stepRows, cookRows, cookStepRows)

    /** Same exact in-process lease, not a string/generation equality token. */
    data class Fence(
        val epoch: Any,
        val cookMutationExcluded: Boolean,
        val timerAlarmMutationExcluded: Boolean,
        val prefsMutationExcluded: Boolean,
        val timerState: LiveState,
    )
    data class Prefs(val raw: Map<String, Cell>, val effectiveLang: String, val effectiveAlarmMode: String)
    interface Session {
        fun fence(): Fence
        fun query(query: Query): List<Row>
        fun prefs(): Prefs
    }
    /**
     * Controlled adapter must hold a coherent read AND ownership fences during
     * the synchronous callback, bound external reads before buffering, and
     * return true only after clean completion. No production adapter exists.
     */
    interface Source { fun withCoherentRead(read: (Session) -> Unit): Boolean }

    enum class Failure { OWNERSHIP, UNSUPPORTED_STATE, LIMIT, READ_FAILED }
    /** Detached, bounded capture of every typed query and relevant preference. */
    data class Detail internal constructor(val rows: Map<String, List<Row>>, val prefs: Prefs)
    sealed interface Result {
        data class Ready(
            val baseline: Baseline,
            val v1Projection: BackupFile,
            val detail: Detail? = null, // synthetic protocol witnesses need not carry raw rows
        ) : Result
        data class Hold(val reason: Failure) : Result
    }
    private class Invalid(val reason: Failure) : RuntimeException()
    private fun bad(): Nothing = throw Invalid(Failure.UNSUPPORTED_STATE)
    private fun own(): Nothing = throw Invalid(Failure.OWNERSHIP)
    private fun limit(): Nothing = throw Invalid(Failure.LIMIT)
    private fun req(ok: Boolean) { if (!ok) bad() }

    fun capture(source: Source): Result {
        val thread = Thread.currentThread()
        val calls = AtomicInteger()
        var result: Result = Result.Hold(Failure.READ_FAILED)
        val closed = try {
            source.withCoherentRead { session ->
                if (calls.incrementAndGet() == 1 && Thread.currentThread() === thread) {
                    result = try { captureSession(session) }
                    catch (e: Invalid) { Result.Hold(e.reason) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { Result.Hold(Failure.READ_FAILED) }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
        return if (closed && calls.get() == 1) result else Result.Hold(Failure.READ_FAILED)
    }

    private fun acceptedFence(f: Fence): Boolean =
        f.cookMutationExcluded && f.timerAlarmMutationExcluded && f.prefsMutationExcluded &&
            f.timerState == LiveState.QUIESCENT

    private fun captureSession(s: Session): Result {
        val first = s.fence()
        if (!acceptedFence(first)) own()
        val raw = LinkedHashMap<String, List<Row>>()
        var textBytes = 0L
        fun checkedText(value: String) {
            if (value.length > BackupV1Decoder.MAX_STRING) limit()
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                if (c == '\u0000') bad()
                if (c.isHighSurrogate()) {
                    if (i >= value.length || !value[i++].isLowSurrogate()) bad()
                } else if (c.isLowSurrogate()) bad()
            }
            textBytes += value.toByteArray(Charsets.UTF_8).size
            if (textBytes > BackupV1Decoder.MAX_BYTES.toLong()) limit()
        }
        fun cell(c: Cell) {
            when (c) {
                is Cell.Text -> checkedText(c.value)
                Cell.Unsupported -> bad()
                else -> Unit
            }
        }
        for (q in plan) {
            val rows = detachedList(s.query(q), q.maxRows)
            raw[q.label] = Collections.unmodifiableList(rows.map { row ->
                val cells = detachedList(row.cells, q.columns, q.columns)
                cells.forEach { cell(it) }
                Row(cells)
            })
        }
        val p0 = s.prefs()
        val prefs = Prefs(detachedPrefs(p0.raw), p0.effectiveLang, p0.effectiveAlarmMode)
        prefs.raw.forEach { (k, v) -> checkedText(k); cell(v) }
        checkedText(prefs.effectiveLang); checkedText(prefs.effectiveAlarmMode)
        val last = s.fence()
        if (!acceptedFence(last) || first.epoch !== last.epoch) own()

        fun rows(q: Query): List<Row> = raw[q.label] ?: bad()
        req(rows(version) == listOf(row(1L)))
        req(rows(fkOn) == listOf(row(1L)))
        req(rows(integrity) == listOf(row("ok")))
        req(rows(fkCheck).isEmpty())
        validateSchema(raw)
        val ri = rows(roomIdentity)
        req(ri.size == 1 && ri[0].number(0) == 42L &&
            Regex("[0-9a-f]{32}").matches(ri[0].string(1)))

        req(prefs.raw.keys.all { it == "lang" || it == "alarm_mode" })
        fun pref(key: String, fallback: String): String = when (val c = prefs.raw[key]) {
            null -> fallback
            is Cell.Text -> c.value
            else -> bad()
        }
        val lang = pref("lang", "zh")
        val alarm = pref("alarm_mode", "sound_vibrate")
        req(lang in listOf("zh", "en") && alarm in listOf("sound_vibrate", "vibrate", "notification"))
        req(lang == prefs.effectiveLang && alarm == prefs.effectiveAlarmMode)

        val rr = rows(recipeRows); val sr = rows(stepRows); val cr = rows(cookRows); val csr = rows(cookStepRows)
        if (rr.size + sr.size + cr.size + csr.size > BackupV1Decoder.MAX_ROWS) limit()
        fun maximum(rs: List<Row>): Long {
            var prev = 0L
            rs.forEach { r -> val id = r.number(0); req(id > prev); prev = id }
            return prev
        }
        val max = listOf(rr, sr, cr, csr).map { maximum(it) }
        val recipeIds = rr.map { it.number(0) }.toSet()
        val cookIds = cr.map { it.number(0) }.toSet()
        req(sr.all { it.number(1) in recipeIds } && cr.all { it.number(1) in recipeIds } &&
            csr.all { it.number(1) in cookIds })
        val stepByRecipe = sr.groupBy { it.number(1) }
        val stepByCook = csr.groupBy { it.number(1) }

        val recipes = rr.map { r ->
            req(r.number(3) in 0L..1L); req(r.number(5) >= 0)
            BackupRecipe(r.number(0), r.string(1), r.string(2), r.number(4),
                stepByRecipe[r.number(0)].orEmpty().map { st ->
                    BackupStep(st.number(0), st.int(2), st.string(3), st.int(4), st.string(5))
                }.sortedBy { it.orderNo })
        }
        val cooks = cr.map { c ->
            val status = c.string(3)
            if (status == "running") own()
            BackupCook(c.number(0), c.number(1), c.string(2), status, c.number(4), c.optional(5),
                stepByCook[c.number(0)].orEmpty().map { st ->
                    val stepStatus = st.string(7)
                    if (stepStatus == "running" || stepStatus == "pending") own()
                    BackupCookStep(st.number(2), st.int(3), st.string(4), st.int(5), st.string(6), stepStatus,
                        st.optional(8), st.optional(9), st.optional(10))
                }.sortedBy { it.orderNo })
        }
        val projection = checkedProjection(BackupFile(exportedAt = 0, recipes = recipes, cooks = cooks, settings = BackupSettings(lang)))

        val seq = LinkedHashMap<String, Long>()
        for (r in rows(sequenceRows)) {
            val name = r.string(0)
            val value = r.number(1)
            req(name in names && value >= 0 && !seq.containsKey(name))
            seq[name] = value
        }
        val seqs = names.mapIndexed { i, n ->
            val v = seq[n]
            req(if (v == null) max[i] == 0L else v >= max[i])
            TableSequence(max[i], v)
        }
        val baseline = Baseline(
            fullTypedSha(raw,prefs), projectionDigest(projection), LiveState.QUIESCENT, LiveState.QUIESCENT,
            Sequences(seqs[0], seqs[1], seqs[2], seqs[3]),
        )
        val end = s.fence()
        if (!acceptedFence(end) || first.epoch !== end.epoch) own()
        return Result.Ready(baseline, projection, Detail(Collections.unmodifiableMap(raw), prefs))
    }

    /** Same ordered typed digest as capture; no external caller digest substitution. */
    private fun fullTypedSha(raw: Map<String,List<Row>>,prefs: Prefs): String {
        val full = Digest("stoveside/full-typed-state/v1")
        for ((name, rs) in raw) {
            full.text(name); full.number(rs.size.toLong())
            for (r in rs) {
                full.number(r.cells.size.toLong())
                r.cells.forEach { full.cell(it) }
            }
        }
        for (key in listOf("lang", "alarm_mode")) {
            full.text(key)
            val value = prefs.raw[key]
            if (value == null) full.number(0) else { full.number(1); full.cell(value) }
        }
        full.text(prefs.effectiveLang); full.text(prefs.effectiveAlarmMode)
        return full.finish()
    }

    /**
     * Plan only from the actual target receipt's complete captured rows and
     * exact expected preference transition; physical/independent provenance
     * remains the paired actor's responsibility.
     */
    internal fun expectedLanguageTypedSha(target: Result.Ready, expected: Prefs): String? {
        return try {
            val detail = target.detail ?: return null
            if (detail.rows.keys.toList() != plan.map { it.label } ||
                fullTypedSha(detail.rows,detail.prefs) != target.baseline.typedStateSha256) return null
            fullTypedSha(detail.rows,expected)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    private data class Column(val name: String, val type: String = "INTEGER", val nullable: Boolean = false)
    private fun col(name: String, type: String = "INTEGER", nullable: Boolean = false) = Column(name, type, nullable)
    private val expectedColumns = mapOf(
        "recipes" to listOf(col("id"), col("name","TEXT"), col("note","TEXT"), col("is_builtin"), col("created_at"), col("updated_at")),
        "steps" to listOf(col("id"), col("recipe_id"), col("order_no"), col("title","TEXT"), col("duration_sec"), col("note","TEXT")),
        "cooks" to listOf(col("id"), col("recipe_id"), col("label","TEXT"), col("status","TEXT"), col("created_at"), col("finished_at",nullable=true)),
        "cook_steps" to listOf(col("id"), col("cook_id"), col("step_id"), col("order_no"), col("title","TEXT"), col("duration_sec"),
            col("note","TEXT"), col("status","TEXT"), col("started_at",nullable=true), col("due_at",nullable=true), col("finished_at",nullable=true)),
    )
    private fun validateSchema(raw: Map<String, List<Row>>) {
        val expected = names.associateWith { "table" to it }.toMutableMap()
        expected["sqlite_sequence"] = "table" to "sqlite_sequence"
        expected["room_master_table"] = "table" to "room_master_table"
        val seen = HashSet<String>()
        expectedIndices.forEach { expected[it.name] = "index" to it.table }
        for (r in raw[master.label] ?: bad()) {
            val name = r.string(1)
            val kind = r.string(0) to r.string(2)
            req(seen.add(name))
            if (name == "android_metadata") req(kind == ("table" to name))
            else req(expected[name] == kind)
            req(r.string(3).isNotBlank()) // exact DDL is included, not normalized
        }
        req(seen.containsAll(expected.keys))
        for (name in names) {
            val cols = expectedColumns.getValue(name).mapIndexed { i, c ->
                row(i.toLong(), c.name, c.type, if (c.nullable) 0L else 1L, null, if (i == 0) 1L else 0L)
            }
            req(raw[info(name).label] == cols)
            val expectedFk = when (name) {
                "steps", "cooks" -> listOf(row(0L, 0L, "recipes", "recipe_id", "id", "NO ACTION", "CASCADE", "NONE"))
                "cook_steps" -> listOf(row(0L, 0L, "cooks", "cook_id", "id", "NO ACTION", "CASCADE", "NONE"))
                else -> emptyList()
            }
            req(raw[foreign(name).label] == expectedFk)
            val relevant = expectedIndices.filter { it.table == name }.associateBy { it.name }
            val ix = raw[indices(name).label] ?: bad()
            req(ix.size == relevant.size)
            val identities = HashSet<String>(); val order = HashSet<Long>()
            for (r in ix) {
                val id = r.string(1)
                val entry = relevant[id] ?: bad()
                req(identities.add(id) && order.add(r.number(0)) && r.number(0) in 0L until ix.size.toLong())
                req(r.number(2) == if (entry.unique) 1L else 0L)
                req(r.string(3) == "c" && r.number(4) == 0L)
                val expectedInfo = entry.columns.mapIndexed { i, column ->
                    row(i.toLong(), expectedColumns.getValue(name).indexOfFirst { it.name == column }.toLong(), column)
                }
                req(raw[indexInfo(id).label] == expectedInfo)
            }
        }
    }

    /**
     * Never use a Collection size-optimized copy: singleton toList/toMap
     * can silently omit entries if the source mutates between size and copy.
     * An unexpected extra returned element is the cap+1 sentinel, not data.
     * The real adapter must still own an immutable capture under the fence.
     */
    private fun <T> detachedList(source: List<T>, cap: Int, exact: Int? = null): List<T> {
        val before = source.size
        req(before >= 0)
        if (before > cap) limit()
        if (exact != null) req(before == exact)
        val owned = ArrayList<T>(before)
        val iterator = source.iterator()
        while (iterator.hasNext()) {
            val next = iterator.next()
            if (owned.size == cap) limit()
            owned.add(next)
        }
        val after = source.size
        req(before == owned.size && after == owned.size)
        if (exact != null) req(owned.size == exact)
        return Collections.unmodifiableList(owned)
    }

    private fun detachedPrefs(source: Map<String, Cell>): Map<String, Cell> {
        val cap = 2
        val before = source.size
        req(before >= 0)
        if (before > cap) limit()
        val entries = source.entries
        req(entries.size == before)
        val out = LinkedHashMap<String, Cell>()
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (out.size == cap) limit()
            val key = entry.key
            req(!out.containsKey(key))
            out[key] = entry.value
        }
        req(before == out.size && source.size == out.size && entries.size == out.size)
        return Collections.unmodifiableMap(out)
    }

    private fun Row.number(i: Int): Long = (cells[i] as? Cell.Integer)?.value ?: bad()
    private fun Row.string(i: Int): String = (cells[i] as? Cell.Text)?.value ?: bad()
    private fun Row.optional(i: Int): Long? = when (val c = cells[i]) {
        Cell.Null -> null
        is Cell.Integer -> c.value
        else -> bad()
    }
    private fun Row.int(i: Int): Int = number(i).also { req(it in 0L..Int.MAX_VALUE.toLong()) }.toInt()
    private fun row(vararg x: Any?): Row = Row(x.map {
        when (it) { is Long -> Cell.Integer(it); is String -> Cell.Text(it); null -> Cell.Null; else -> bad() }
    })

    /** Validate current projection with Stage A and preserve accepted immutable typed output. */
    private fun checkedProjection(value: BackupFile): BackupFile {
        val buffer = StringBuilder()
        val writer = object : Writer() {
            override fun write(cbuf: CharArray, off: Int, len: Int) {
                if (len > BackupV1Decoder.MAX_BYTES - buffer.length) limit()
                buffer.append(cbuf, off, len)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        GsonBuilder().create().toJson(value, writer)
        return when (val decoded = BackupV1Decoder.decode(buffer.toString().toByteArray(Charsets.UTF_8))) {
            is BackupV1Decoder.Result.Admitted -> decoded.payload
            is BackupV1Decoder.Result.Empty -> BackupFile(exportedAt = decoded.exportedAt, settings = decoded.settings)
            is BackupV1Decoder.Result.Rejected -> if (decoded.reason == BackupV1Decoder.Rejection.SIZE_LIMIT) limit() else bad()
        }
    }

    /** Recompute from independently decoded archive, ignoring only export time and presentation order. */
    fun readbackProjectionSha256(decoded: BackupV1Decoder.Result): String? = when (decoded) {
        is BackupV1Decoder.Result.Admitted -> projectionDigest(decoded.payload)
        is BackupV1Decoder.Result.Empty -> projectionDigest(BackupFile(exportedAt = decoded.exportedAt, settings = decoded.settings))
        is BackupV1Decoder.Result.Rejected -> null
    }

    private fun projectionDigest(p: BackupFile): String {
        val d = Digest("stoveside/legacy-v1-projection/v1")
        d.number(p.schemaVersion.toLong()); d.text(p.app); d.text(p.settings.lang)
        d.number(p.recipes.size.toLong())
        for (r in p.recipes.sortedBy { it.id }) {
            d.number(r.id); d.text(r.name); d.text(r.note); d.number(r.createdAt); d.number(r.steps.size.toLong())
            for (s in r.steps.sortedBy { it.orderNo }) {
                d.number(s.id); d.number(s.orderNo.toLong()); d.text(s.title); d.number(s.durationSec.toLong()); d.text(s.note)
            }
        }
        d.number(p.cooks.size.toLong())
        for (c in p.cooks.sortedBy { it.id }) {
            d.number(c.id); d.number(c.recipeId); d.text(c.label); d.text(c.status); d.number(c.createdAt)
            d.optional(c.finishedAt); d.number(c.steps.size.toLong())
            for (s in c.steps.sortedBy { it.orderNo }) {
                d.number(s.stepId); d.number(s.orderNo.toLong()); d.text(s.title); d.number(s.durationSec.toLong())
                d.text(s.note); d.text(s.status); d.optional(s.startedAt); d.optional(s.dueAt); d.optional(s.finishedAt)
            }
        }
        return d.finish()
    }

    private class Digest(domain: String) {
        private val md = MessageDigest.getInstance("SHA-256")
        init { text(domain) }
        fun number(value: Long) {
            for (i in 7 downTo 0) md.update((value ushr (i * 8)).toByte())
        }
        fun text(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            number(bytes.size.toLong()); md.update(bytes)
        }
        fun optional(value: Long?) { if (value == null) number(0) else { number(1); number(value) } }
        fun cell(c: Cell) {
            when (c) {
                is Cell.Integer -> { number(1); number(c.value) }
                is Cell.Text -> { number(2); text(c.value) }
                Cell.Null -> number(0)
                Cell.Unsupported -> bad()
            }
        }
        fun finish() = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
