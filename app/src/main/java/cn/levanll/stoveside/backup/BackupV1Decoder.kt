package cn.levanll.stoveside.backup

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Collections

/**
 * Stage A: pure admission of the exact legacy v1 backup wire format.
 *
 * No Context, URI, database, preference, snapshot, timer or restore integration.
 * Caller must enforce MAX_BYTES while reading, then pass a detached byte array.
 * An admitted file is not consent to replace anything. Empty is deliberately
 * separate; no default-valued absent fields or implicit empty collection.
 */
internal object BackupV1Decoder {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_ROWS = 20_000
    const val MAX_STRING = 65_536
    private const val MAX_DEPTH = 8
    private const val MAX_VALUES = 250_000
    private const val MAX_FIELDS = 16
    private const val MAX_KEY = 64

    enum class Rejection {
        SIZE_LIMIT, MALFORMED, UNSUPPORTED_SCHEMA, WRONG_APP, INVALID_DATA, ACTIVE_OR_INCOMPLETE,
    }

    sealed interface Result {
        data class Rejected(val reason: Rejection) : Result
        data class Empty(val exportedAt: Long, val settings: BackupSettings) : Result
        data class Admitted(val payload: BackupFile) : Result
    }

    fun decode(bytes: ByteArray): Result {
        if (bytes.isEmpty()) return Result.Rejected(Rejection.MALFORMED)
        if (bytes.size > MAX_BYTES) return Result.Rejected(Rejection.SIZE_LIMIT)
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.copyOf())).toString()
        } catch (_: CharacterCodingException) {
            return Result.Rejected(Rejection.MALFORMED)
        }

        return try {
            project(Reader(text).document())
        } catch (e: Invalid) {
            Result.Rejected(e.reason)
        }
    }

    private class Invalid(val reason: Rejection) : RuntimeException()
    private fun malformed(): Nothing = throw Invalid(Rejection.MALFORMED)
    private fun invalid(): Nothing = throw Invalid(Rejection.INVALID_DATA)
    private fun active(): Nothing = throw Invalid(Rejection.ACTIVE_OR_INCOMPLETE)
    private fun limit(): Nothing = throw Invalid(Rejection.SIZE_LIMIT)

    private fun project(value: Value): Result {
        val root = value.obj()
        // Require explicit version and app identity before accepting the v1 shape.
        val version = root.number("schemaVersion")
        if (version != BackupFile.CURRENT_SCHEMA.toLong()) throw Invalid(Rejection.UNSUPPORTED_SCHEMA)
        if (root.string("app") != "stoveside") throw Invalid(Rejection.WRONG_APP)
        root.fields(setOf("schemaVersion", "app", "exportedAt", "recipes", "cooks", "settings"))
        val exportedAt = root.number("exportedAt")
        val settingsObj = root.required("settings").obj()
        settingsObj.fields(setOf("lang"))
        val lang = settingsObj.string("lang")
        if (lang != "zh" && lang != "en") invalid()
        val settings = BackupSettings(lang)

        val recipeIds = HashSet<Long>()
        val templateIds = HashSet<Long>()
        val cookIds = HashSet<Long>()
        var rows = 0
        fun row() {
            if (++rows > MAX_ROWS) limit()
        }

        val recipes = root.array("recipes").map { node ->
            row()
            val r = node.obj()
            r.fields(setOf("id", "name", "note", "createdAt", "steps"))
            val id = r.id("id")
            if (!recipeIds.add(id)) invalid()
            val orders = HashSet<Int>()
            val steps = r.array("steps").map { step ->
                row()
                val s = step.obj()
                s.fields(setOf("id", "orderNo", "title", "durationSec", "note"))
                val stepId = s.id("id")
                val order = s.int("orderNo")
                if (!templateIds.add(stepId) || !orders.add(order)) invalid()
                BackupStep(stepId, order, s.nonBlank("title"), s.int("durationSec"), s.string("note"))
            }
            BackupRecipe(id, r.nonBlank("name"), r.string("note"), r.number("createdAt"), owned(steps))
        }

        val cooks = root.array("cooks").map { node ->
            row()
            val c = node.obj()
            c.fields(setOf("id", "recipeId", "label", "status", "createdAt", "steps"), setOf("finishedAt"))
            val id = c.id("id")
            val recipeId = c.id("recipeId")
            if (!cookIds.add(id) || recipeId !in recipeIds) invalid()
            val status = c.string("status")
            when (status) {
                "running" -> active()
                "done", "archived" -> Unit
                else -> invalid()
            }
            val finishedAt = c.optionalNumber("finishedAt")
            if (status == "done" && (finishedAt == null || finishedAt == 0L)) active()
            val orders = HashSet<Int>()
            val historicalIds = HashSet<Long>()
            val steps = c.array("steps").map { step ->
                row()
                val s = step.obj()
                s.fields(
                    setOf("stepId", "orderNo", "title", "durationSec", "note", "status"),
                    setOf("startedAt", "dueAt", "finishedAt"),
                )
                val stepId = s.id("stepId")
                val order = s.int("orderNo")
                // A historical stepId is not a foreign key: templates may have
                // been rewritten since cooking. Never remap it to current steps.
                if (!historicalIds.add(stepId) || !orders.add(order)) invalid()
                val stepStatus = s.string("status")
                when (stepStatus) {
                    "running", "pending" -> active()
                    "done", "skipped" -> Unit
                    else -> invalid()
                }
                val ended = s.optionalNumber("finishedAt")
                if (stepStatus == "done" && (ended == null || ended == 0L)) active()
                BackupCookStep(
                    stepId, order, s.nonBlank("title"), s.int("durationSec"), s.string("note"),
                    stepStatus, s.optionalNumber("startedAt"), s.optionalNumber("dueAt"), ended,
                )
            }
            BackupCook(
                id, recipeId, c.nonBlank("label"), status, c.number("createdAt"), finishedAt, owned(steps),
            )
        }

        if (recipes.isEmpty() && cooks.isEmpty()) return Result.Empty(exportedAt, settings)
        // Model is the original wire projection, not a Room snapshot: v1
        // contains no isBuiltin, updatedAt, CookStep primary key, sequence
        // metadata or alarm preferences. No defaults are reconstructed here.
        return Result.Admitted(
            BackupFile(1, "stoveside", exportedAt, owned(recipes), owned(cooks), settings),
        )
    }

    private fun <T> owned(list: List<T>): List<T> = Collections.unmodifiableList(ArrayList(list))

    private sealed interface Value
    private data class Obj(val map: Map<String, Value>) : Value {
        fun required(key: String): Value = map[key] ?: invalid()
        fun fields(required: Set<String>, optional: Set<String> = emptySet()) {
            if (!map.keys.containsAll(required) || map.keys.any { it !in required && it !in optional }) invalid()
        }
        fun string(key: String): String = (required(key) as? Str)?.value?.also {
            if ('\u0000' in it) invalid()
        } ?: invalid()
        fun nonBlank(key: String): String = string(key).also { if (it.isBlank()) invalid() }
        fun number(key: String): Long = (required(key) as? Num)?.value ?: invalid()
        fun optionalNumber(key: String): Long? = when (val v = map[key]) {
            null, Null -> null // Gson omits nullable properties; explicit JSON null is equivalent.
            is Num -> v.value
            else -> invalid()
        }
        fun int(key: String): Int = number(key).also { if (it > Int.MAX_VALUE) invalid() }.toInt()
        fun id(key: String): Long = number(key).also { if (it <= 0 || it == Long.MAX_VALUE) invalid() }
        fun array(key: String): List<Value> = (required(key) as? Arr)?.values ?: invalid()
    }
    private data class Arr(val values: List<Value>) : Value
    private data class Str(val value: String) : Value
    private data class Num(val value: Long) : Value
    private data object Null : Value
    private fun Value.obj(): Obj = this as? Obj ?: invalid()

    /** Strict bounded grammar for exactly objects, arrays, strings, null and nonnegative integer numbers. */
    private class Reader(private val src: String) {
        private var at = 0
        private var values = 0
        private fun peek(): Char? = src.getOrNull(at)
        private fun take(): Char = src.getOrNull(at++) ?: malformed()
        private fun ws() {
            while (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n') at++
        }
        private fun expect(c: Char) { if (take() != c) malformed() }
        private fun accept(c: Char): Boolean = if (peek() == c) { at++; true } else false

        fun document(): Value {
            ws()
            val v = value(1)
            ws()
            if (at != src.length) malformed()
            return v
        }

        private fun value(depth: Int): Value {
            if (depth > MAX_DEPTH || ++values > MAX_VALUES) limit()
            ws()
            return when (peek()) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> Str(string(MAX_STRING))
                'n' -> { for (c in "null") expect(c); Null }
                else -> if (peek()?.let { it in '0'..'9' } == true) number() else malformed()
            }
        }
        private fun obj(depth: Int): Obj {
            expect('{'); ws()
            val map = LinkedHashMap<String, Value>()
            if (accept('}')) return Obj(map)
            while (true) {
                if (peek() != '"') malformed()
                val key = string(MAX_KEY)
                if (map.containsKey(key)) malformed()
                if (map.size >= MAX_FIELDS) limit()
                ws(); expect(':')
                map[key] = value(depth + 1)
                ws()
                if (accept('}')) return Obj(map)
                expect(','); ws()
            }
        }
        private fun arr(depth: Int): Arr {
            expect('['); ws()
            val list = ArrayList<Value>()
            if (accept(']')) return Arr(list)
            while (true) {
                if (list.size >= MAX_ROWS) limit()
                list.add(value(depth + 1))
                ws()
                if (accept(']')) return Arr(list)
                expect(','); ws()
            }
        }
        private fun number(): Num {
            val start = at
            if (!accept('0')) {
                if (peek()?.let { it in '1'..'9' } != true) malformed()
                at++
                while (peek()?.let { it in '0'..'9' } == true) {
                    if (at - start >= 19) malformed()
                    at++
                }
            }
            return Num(src.substring(start, at).toLongOrNull() ?: malformed())
        }
        private fun string(max: Int): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                val c = take()
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> when (val esc = take()) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            val first = hex()
                            if (first.isHighSurrogate()) {
                                expect('\\'); expect('u')
                                val second = hex()
                                if (!second.isLowSurrogate()) malformed()
                                out.append(first).append(second)
                            } else {
                                if (first.isLowSurrogate()) malformed()
                                out.append(first)
                            }
                        }
                        else -> malformed()
                    }
                    c.code < 32 -> malformed()
                    c.isHighSurrogate() -> {
                        val second = take()
                        if (!second.isLowSurrogate()) malformed()
                        out.append(c).append(second)
                    }
                    c.isLowSurrogate() -> malformed()
                    else -> out.append(c)
                }
                if (out.length > max) limit()
            }
        }
        private fun hex(): Char {
            var n = 0
            repeat(4) {
                val digit = when (val c = take()) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> malformed()
                }
                n = n * 16 + digit
            }
            return n.toChar()
        }
    }
}
