package cn.levanll.stoveside.domain.templates

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Collections

/** Recipe templates only. No storage, cooking record, or timer occurrence fields. */
internal data class TemplateStep(val title: String, val durationSec: Int, val note: String)
internal data class RecipeTemplate(val name: String, val note: String, val steps: List<TemplateStep>)
internal data class TemplateBundle(val recipes: List<RecipeTemplate>)

/** Defensive read-only snapshots for the pure plan; caller lists are not retained. */
internal fun <T> frozenTemplateList(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))

internal object TemplateLimits {
    const val MAX_BYTES = 1024 * 1024
    const val MAX_RECIPES = 100
    const val MAX_STEPS_PER_RECIPE = 100
    const val MAX_TOTAL_STEPS = 1000
    const val MAX_TITLE = 200
    const val MAX_NOTE = 4096
    const val MAX_DURATION_SEC = 43200
}

internal enum class TemplateError {
    EMPTY_OR_TOO_LARGE, INVALID_UTF8, INVALID_JSON, UNKNOWN_FIELD, DUPLICATE_FIELD,
    MISSING_FIELD, UNSUPPORTED_FORMAT, UNSUPPORTED_SCHEMA, COUNT_LIMIT, TEXT_LIMIT,
    INVALID_TEXT, INVALID_DURATION, NO_MEANINGFUL_STEP, CATALOG_LIMIT, CATALOG_IDENTITY,
}

internal sealed interface TemplateDecode {
    data class Valid(val bundle: TemplateBundle) : TemplateDecode
    data class Rejected(val reason: TemplateError) : TemplateDecode
}

internal sealed interface TemplateEncode {
    data class Valid(val bytes: ByteArray) : TemplateEncode
    data class Rejected(val reason: TemplateError) : TemplateEncode
}

/** Pure strict grammar; fields are never coerced and unknown values are not traversed. */
internal object TemplateWire {
    const val FORMAT = "stoveside.recipe-templates"
    const val SCHEMA = 1

    private class Rejected(val reason: TemplateError) : RuntimeException()

    private fun reject(reason: TemplateError): Nothing = throw Rejected(reason)
    private fun whitespace(c: Char) = c == ' ' || c == '\t' || c == '\r' || c == '\n'

    fun decode(bytes: ByteArray): TemplateDecode {
        if (bytes.isEmpty() || bytes.size > TemplateLimits.MAX_BYTES) {
            return TemplateDecode.Rejected(TemplateError.EMPTY_OR_TOO_LARGE)
        }
        val source = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            return TemplateDecode.Rejected(TemplateError.INVALID_UTF8)
        }
        return try {
            val bundle = Parser(source).parse()
            validate(bundle)
            TemplateDecode.Valid(bundle)
        } catch (failure: Rejected) {
            TemplateDecode.Rejected(failure.reason)
        }
    }

    fun encode(bundle: TemplateBundle): TemplateEncode = try {
        validate(bundle)
        val snapshot = TemplateBundle(frozenTemplateList(bundle.recipes.map { it.copy(steps = frozenTemplateList(it.steps)) }))
        validate(snapshot)
        val out = Writer()
        out.ascii("{\"format\":\"$FORMAT\",\"schemaVersion\":$SCHEMA,\"recipes\":[")
        snapshot.recipes.forEachIndexed { index, recipe ->
            if (index != 0) out.ascii(",")
            out.ascii("{\"name\":")
            out.string(recipe.name)
            out.ascii(",\"note\":")
            out.string(recipe.note)
            out.ascii(",\"steps\":[")
            recipe.steps.forEachIndexed { stepIndex, step ->
                if (stepIndex != 0) out.ascii(",")
                out.ascii("{\"title\":")
                out.string(step.title)
                out.ascii(",\"durationSec\":${step.durationSec},\"note\":")
                out.string(step.note)
                out.ascii("}")
            }
            out.ascii("]}")
        }
        out.ascii("]}")
        TemplateEncode.Valid(out.bytes())
    } catch (failure: Rejected) {
        TemplateEncode.Rejected(failure.reason)
    }

    /** The same policy validates caller-created typed bundles before export or planning. */
    fun validationError(bundle: TemplateBundle): TemplateError? = try {
        validate(bundle)
        null
    } catch (failure: Rejected) {
        failure.reason
    }

    private fun validate(bundle: TemplateBundle) {
        if (bundle.recipes.size !in 1..TemplateLimits.MAX_RECIPES) reject(TemplateError.COUNT_LIMIT)
        var total = 0
        for (recipe in bundle.recipes) {
            validateText(recipe.name, TemplateLimits.MAX_TITLE)
            validateText(recipe.note, TemplateLimits.MAX_NOTE)
            if (recipe.name.isBlank()) reject(TemplateError.INVALID_TEXT)
            if (recipe.steps.size !in 1..TemplateLimits.MAX_STEPS_PER_RECIPE) reject(TemplateError.COUNT_LIMIT)
            total += recipe.steps.size
            if (total > TemplateLimits.MAX_TOTAL_STEPS) reject(TemplateError.COUNT_LIMIT)
            for (step in recipe.steps) {
                validateText(step.title, TemplateLimits.MAX_TITLE)
                validateText(step.note, TemplateLimits.MAX_NOTE)
                if (step.durationSec !in 0..TemplateLimits.MAX_DURATION_SEC) reject(TemplateError.INVALID_DURATION)
            }
            if (recipe.steps.none { it.title.isNotBlank() || it.note.isNotBlank() || it.durationSec > 0 }) {
                reject(TemplateError.NO_MEANINGFUL_STEP)
            }
        }
    }

    // Format characters (including bidi/zero-width) and confusables remain exact text.
    // They are not identifiers or normalized; a future preview must disambiguate them.
    private fun validateText(text: String, maximum: Int) {
        var count = 0
        var i = 0
        while (i < text.length) {
            val first = text[i]
            val code = when {
                Character.isHighSurrogate(first) -> {
                    if (i + 1 >= text.length || !Character.isLowSurrogate(text[i + 1])) reject(TemplateError.INVALID_TEXT)
                    Character.toCodePoint(first, text[++i])
                }
                Character.isLowSurrogate(first) -> reject(TemplateError.INVALID_TEXT)
                else -> first.code
            }
            if (Character.isISOControl(code) && code != 9 && code != 10 && code != 13) reject(TemplateError.INVALID_TEXT)
            count++
            if (count > maximum) reject(TemplateError.TEXT_LIMIT)
            i++
        }
    }

    private class Parser(private val source: String) {
        private var pos = 0
        private var totalSteps = 0

        fun parse(): TemplateBundle {
            var format: String? = null
            var schema: Int? = null
            var recipes: List<RecipeTemplate>? = null
            fields { key ->
                when (key) {
                    "format" -> format = string(64)
                    "schemaVersion" -> schema = unsigned(Int.MAX_VALUE, TemplateError.UNSUPPORTED_SCHEMA)
                    "recipes" -> recipes = array(TemplateLimits.MAX_RECIPES) { recipe() }
                    else -> reject(TemplateError.UNKNOWN_FIELD)
                }
            }
            skipWhitespace()
            if (pos != source.length) reject(TemplateError.INVALID_JSON)
            if (format == null || schema == null || recipes == null) reject(TemplateError.MISSING_FIELD)
            if (format != FORMAT) reject(TemplateError.UNSUPPORTED_FORMAT)
            if (schema != SCHEMA) reject(TemplateError.UNSUPPORTED_SCHEMA)
            return TemplateBundle(recipes!!)
        }

        private fun recipe(): RecipeTemplate {
            var name: String? = null
            var note: String? = null
            var steps: List<TemplateStep>? = null
            fields { key ->
                when (key) {
                    "name" -> name = string(TemplateLimits.MAX_TITLE)
                    "note" -> note = string(TemplateLimits.MAX_NOTE)
                    "steps" -> steps = array(TemplateLimits.MAX_STEPS_PER_RECIPE) {
                        totalSteps++
                        if (totalSteps > TemplateLimits.MAX_TOTAL_STEPS) reject(TemplateError.COUNT_LIMIT)
                        step()
                    }
                    else -> reject(TemplateError.UNKNOWN_FIELD)
                }
            }
            return RecipeTemplate(
                name ?: reject(TemplateError.MISSING_FIELD),
                note ?: reject(TemplateError.MISSING_FIELD),
                steps ?: reject(TemplateError.MISSING_FIELD),
            )
        }

        private fun step(): TemplateStep {
            var title: String? = null
            var duration: Int? = null
            var note: String? = null
            fields { key ->
                when (key) {
                    "title" -> title = string(TemplateLimits.MAX_TITLE)
                    "durationSec" -> duration = unsigned(TemplateLimits.MAX_DURATION_SEC, TemplateError.INVALID_DURATION)
                    "note" -> note = string(TemplateLimits.MAX_NOTE)
                    else -> reject(TemplateError.UNKNOWN_FIELD)
                }
            }
            return TemplateStep(
                title ?: reject(TemplateError.MISSING_FIELD),
                duration ?: reject(TemplateError.MISSING_FIELD),
                note ?: reject(TemplateError.MISSING_FIELD),
            )
        }

        private fun fields(readValue: (String) -> Unit) {
            expect('{')
            val seen = HashSet<String>()
            if (take('}')) return
            while (true) {
                val key = string(32)
                if (!seen.add(key)) reject(TemplateError.DUPLICATE_FIELD)
                expect(':')
                readValue(key)
                if (take('}')) return
                expect(',')
            }
        }

        private fun <T> array(maximum: Int, readItem: () -> T): List<T> {
            expect('[')
            val items = ArrayList<T>()
            if (take(']')) return emptyList()
            while (true) {
                if (items.size >= maximum) reject(TemplateError.COUNT_LIMIT)
                items.add(readItem())
                if (take(']')) return frozenTemplateList(items)
                expect(',')
            }
        }

        private fun unsigned(maximum: Int, reason: TemplateError): Int {
            skipWhitespace()
            val first = source.getOrNull(pos) ?: reject(reason)
            if (first !in '0'..'9') reject(reason)
            var value = 0
            if (first == '0') {
                pos++
                if (source.getOrNull(pos)?.let { it in '0'..'9' } == true) reject(reason)
            } else {
                while (pos < source.length && source[pos] in '0'..'9') {
                    val digit = source[pos++].code - '0'.code
                    if (value > maximum / 10 || (value == maximum / 10 && digit > maximum % 10)) reject(reason)
                    value = value * 10 + digit
                }
            }
            val next = source.getOrNull(pos)
            if (next != null && !whitespace(next) && next != ',' && next != '}') reject(reason)
            return value
        }

        private fun string(maximum: Int): String {
            expect('"')
            val out = StringBuilder()
            while (pos < source.length) {
                val ch = source[pos++]
                if (ch == '"') {
                    val value = out.toString()
                    validateText(value, maximum)
                    return value
                }
                if (ch.code < 0x20) reject(TemplateError.INVALID_JSON)
                if (ch == '\\') {
                    val escaped = source.getOrNull(pos++) ?: reject(TemplateError.INVALID_JSON)
                    out.append(when (escaped) {
                        '"', '\\', '/' -> escaped
                        'b' -> '\b'
                        'f' -> '\u000c'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'u' -> hexUnit()
                        else -> reject(TemplateError.INVALID_JSON)
                    })
                } else {
                    out.append(ch)
                }
                // At most two UTF-16 units per allowed Unicode point.
                if (out.length > maximum * 2) reject(TemplateError.TEXT_LIMIT)
            }
            reject(TemplateError.INVALID_JSON)
        }

        private fun hexUnit(): Char {
            var value = 0
            repeat(4) {
                val digit = source.getOrNull(pos++) ?: reject(TemplateError.INVALID_JSON)
                val n = when (digit) {
                    in '0'..'9' -> digit.code - '0'.code
                    in 'a'..'f' -> digit.code - 'a'.code + 10
                    in 'A'..'F' -> digit.code - 'A'.code + 10
                    else -> reject(TemplateError.INVALID_JSON)
                }
                value = value * 16 + n
            }
            return value.toChar()
        }

        private fun skipWhitespace() {
            while (pos < source.length && whitespace(source[pos])) pos++
        }

        private fun take(expected: Char): Boolean {
            skipWhitespace()
            if (source.getOrNull(pos) != expected) return false
            pos++
            return true
        }

        private fun expect(expected: Char) {
            if (!take(expected)) reject(TemplateError.INVALID_JSON)
        }
    }

    private class Writer {
        private val out = StringBuilder()
        private var used = 0

        private fun budget(bytes: Int) {
            if (bytes > TemplateLimits.MAX_BYTES - used) reject(TemplateError.EMPTY_OR_TOO_LARGE)
            used += bytes
        }

        fun ascii(text: String) {
            budget(text.length)
            out.append(text)
        }

        fun string(text: String) {
            ascii("\"")
            var i = 0
            while (i < text.length) {
                when (val c = text[i]) {
                    '"' -> ascii("\\\"")
                    '\\' -> ascii("\\\\")
                    '\n' -> ascii("\\n")
                    '\r' -> ascii("\\r")
                    '\t' -> ascii("\\t")
                    else -> {
                        if (Character.isHighSurrogate(c)) {
                            budget(4)
                            out.append(c).append(text[++i])
                        } else {
                            budget(if (c.code < 0x80) 1 else if (c.code < 0x800) 2 else 3)
                            out.append(c)
                        }
                    }
                }
                i++
            }
            ascii("\"")
        }

        fun bytes(): ByteArray = out.toString().toByteArray(Charsets.UTF_8).also {
            check(it.size == used)
        }
    }
}
