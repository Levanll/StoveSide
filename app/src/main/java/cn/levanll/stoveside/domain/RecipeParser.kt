package cn.levanll.stoveside.domain

import java.math.BigDecimal

/**
 * 把用户粘贴的自然语言食谱拆成带时长、带备注的步骤。
 *
 * 设计取向：宁可少解析一次时间，也不要解析错。
 *  - 时间单位认「秒/分钟/小时/min/sec/h」，中文数字与阿拉伯数字都支持；
 *  - 「一个半小时」「1个半小时」「半小时」这类口语写法单独处理；
 *  - 一行里有多个时间时取第一个作为该步时长，其余并入备注；
 *  - 完全解析不出的文本不会被丢弃，整行作为标题或备注保留。
 */
object RecipeParser {

    data class ParsedStep(val title: String, val durationSec: Int, val note: String)

    data class ParsedRecipe(val name: String, val steps: List<ParsedStep>)

    // A decimal point or signed number is not a list marker. A dash followed
    // only by horizontal spacing then an amount is ambiguous; preserve it.
    private val bulletPrefix = Regex("^\\s*(?:[0-9]{1,2}(?:\\.(?![\\p{N}.．])|[、)])|-(?![ \\t\\p{Zs}]*[\\p{N}零一二两三四五六七八九十百千万亿半.．])|[*•·]|第[一二三四五六七八九十]+步)\\s*")

    // Match the entire adjacent numeric-looking token before validating it. This
    // deliberately recognizes malformed/unsupported tokens (ranges, separators,
    // mixed digits, exponent forms) so their suffix cannot become a timer.
    private const val baseNumeral = "\\p{N}零一二两三四五六七八九十百千万亿"
    private const val numeral = "${baseNumeral}半"
    private const val connector = ".,．，eE+＋\\-−－–—~～≈≃/:／：至到to×*＊x"
    // Flat possessive runs avoid recursive backtracking on very long malformed amounts.
    // Trailing horizontal spacing is trimmed only when validating the token.
    // A sentence-ending full stop followed by whitespace is not a leading decimal.
    private const val leading = "(?:[+＋\\-−－–—~～≈≃][ \\t\\p{Zs}]*+|[.．])?"
    private const val amount = "$leading[$numeral][$numeral$connector \\t\\p{Zs}]*+"
    private const val wholeCounterAmount = "$leading[$baseNumeral][$baseNumeral$connector \\t\\p{Zs}]*+"
    private const val boundary = "(?<![$numeral.．+＋\\-−－–—~～≈≃])"
    private const val hourUnit = "(?:小时|(?:hours?|hrs?|h)(?![a-z]))"
    private val asciiDecimal = Regex("[0-9]+(?:\\.[0-9]+)?")
    private val chineseSingle = Regex("[零一二两三四五六七八九]")
    private val chineseTens = Regex("[一二两三四五六七八九]?十[一二三四五六七八九]?")
    private const val maxScanChars = 4096
    private val maxSeconds = BigDecimal("43200")
    private val half = BigDecimal("0.5")

    /** 「X 个半小时」/「半小时」；在同一位置优先于通用规则。 */
    private val halfHourPattern = Regex(
        "$boundary(?:($wholeCounterAmount)\\s*个?\\s*)?半\\s*个?\\s*$hourUnit(半*)",
        RegexOption.IGNORE_CASE,
    )

    private val timePattern = Regex(
        "$boundary($amount)\\s*个?\\s*" +
            "(小时半+|个小时|小时|分钟|分|秒钟|秒|(?:hours?|hrs?|minutes?|mins?|seconds?|secs?|h)(?![a-z]))",
        RegexOption.IGNORE_CASE,
    )

    private val noiseLine = Regex("^\\s*(?:小贴士|提示|注意|tips?:?|note:?)\\s*$", RegexOption.IGNORE_CASE)

    private val cnDigits = mapOf(
        '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    )

    fun parse(raw: String, fallbackName: String): ParsedRecipe {
        val lines = raw.replace("\r\n", "\n").split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        if (lines.isEmpty()) {
            return ParsedRecipe(fallbackName, listOf(ParsedStep(fallbackName, 0, raw.trim())))
        }

        // 第一行若没有时间也没有分步编号，视为食谱名
        var startIndex = 0
        var name = fallbackName
        val head = lines.first()
        if (head.length <= 24 && !hasTime(head) && !bulletPrefix.containsMatchIn(head)) {
            name = head
            startIndex = 1
        }

        val steps = mutableListOf<ParsedStep>()
        for (i in startIndex until lines.size) {
            val line = lines[i]
            if (noiseLine.matches(line)) continue
            val body = line.replace(bulletPrefix, "").trim()
            if (body.isEmpty()) continue
            steps += parseLine(body)
        }

        if (steps.isEmpty()) steps += ParsedStep(fallbackName, 0, raw.trim())
        return ParsedRecipe(name, steps)
    }

    private fun hasTime(text: String): Boolean =
        halfHourPattern.containsMatchIn(text) || timePattern.containsMatchIn(text)

    private fun parseLine(body: String): ParsedStep {
        // Extremely long lines remain readable, without scanning them for timers.
        if (body.length > maxScanChars) return untimedStep(body)
        val special = halfHourPattern.find(body)
        val ordinary = timePattern.find(body)
        // The first complete time expression wins; a half-hour expression wins
        // only at the same position. Never skip an invalid first candidate.
        // Expressions with their own units remain separate timers/text; do not
        // infer full natural-language ranges or combined-duration semantics.
        val useSpecial = special != null &&
            (ordinary == null || special.range.first <= ordinary.range.first)
        val match = if (useSpecial) special else ordinary
        if (match == null) return untimedStep(body)
        // Bare 分 can introduce a fraction (分之) or doneness (分熟), not minutes.
        // Keep the chosen invalid first candidate untimed; do not search for another.
        if (!useSpecial && match.groupValues[2] == "分") {
            val continuation = body.getOrNull(match.range.last + 1)
            if (continuation == '之' || continuation == '熟') return untimedStep(body)
        }
        val seconds = if (useSpecial) {
            val token = match.groupValues[1].trimEnd()
            val base = if (token.isBlank()) BigDecimal.ZERO else exactAmount(token)
            // Counter forms require a whole nonnegative base (e.g. 一个半小时).
            if (match.groupValues[2].isNotEmpty() || base == null || base.signum() < 0 || base.stripTrailingZeros().scale() > 0) 0
            else boundedWholeSeconds(base.multiply(BigDecimal("3600")).add(BigDecimal("1800")))
        } else {
            toSeconds(match.groupValues[1].trimEnd(), match.groupValues[2])
        }
        if (seconds == 0) return untimedStep(body)
        return build(body, match.range.first, match.range.last + 1, seconds)
    }

    private fun untimedStep(body: String): ParsedStep {
        val titleEnd = body.offsetByCodePoints(0, minOf(60, body.codePointCount(0, body.length)))
        return ParsedStep(body.substring(0, titleEnd), 0, body.substring(titleEnd))
    }

    private fun build(body: String, start: Int, end: Int, seconds: Int): ParsedStep {
        val before = body.substring(0, start).trim().trimEnd('，', ',', '、', '。', '：', ':')
        val after = body.substring(end).trim().trimStart('，', ',', '、', '。', '：', ':')
        return ParsedStep(before.ifBlank { body.take(60) }, seconds, after)
    }

    /** 只接受完整可解释的数字；过长、分组、范围、混合数字及不明确写法均保留原文。 */
    private fun exactAmount(token: String): BigDecimal? {
        if (token.isEmpty() || token.length > 32) return null
        if (asciiDecimal.matches(token)) return token.toBigDecimalOrNull()
        if (token == "半") return half
        if (chineseSingle.matches(token)) {
            return BigDecimal.valueOf(cnDigits.getValue(token[0]).toLong())
        }
        if (chineseTens.matches(token)) {
            val index = token.indexOf('十')
            val tens = if (index == 0) 1 else cnDigits.getValue(token[0])
            val units = if (index == token.lastIndex) 0 else cnDigits.getValue(token[index + 1])
            return BigDecimal.valueOf((tens * 10 + units).toLong())
        }
        return null
    }

    private fun boundedWholeSeconds(value: BigDecimal): Int {
        if (value.signum() <= 0 || value > maxSeconds) return 0
        // Never round a fractional second or clip an overflow into a shorter timer.
        return try {
            value.intValueExact()
        } catch (_: ArithmeticException) {
            0
        }
    }

    /** 「1.5 小时」「十五分钟」「半小时」都要能算对；无法精确解析返回 0（= 不计时）。 */
    fun toSeconds(amount: String, unit: String): Int {
        val value = exactAmount(amount) ?: return 0
        val seconds = when (unit.lowercase()) {
            "小时", "个小时", "hour", "hours", "hr", "hrs", "h" -> value.multiply(BigDecimal("3600"))
            "小时半" -> {
                if (value.stripTrailingZeros().scale() > 0) return 0
                value.multiply(BigDecimal("3600")).add(BigDecimal("1800"))
            }
            "分钟", "分", "minute", "minutes", "min", "mins" -> value.multiply(BigDecimal("60"))
            "秒钟", "秒", "second", "seconds", "sec", "secs" -> value
            else -> return 0
        }
        return boundedWholeSeconds(seconds)
    }

    fun parseNumber(text: String): Double? {
        text.toDoubleOrNull()?.let { return it }
        if (text == "半") return 0.5
        if (text.isEmpty()) return null
        if (text.any { it !in cnDigits && it != '十' && it != '半' }) return null

        var total = 0.0
        var section = 0.0
        var hasValue = false
        for (c in text) {
            when {
                c == '十' -> {
                    section = if (section == 0.0) 10.0 else section * 10
                    hasValue = true
                }
                c == '半' -> {
                    section += 0.5
                    hasValue = true
                }
                else -> {
                    section += (cnDigits[c] ?: 0).toDouble()
                    hasValue = true
                }
            }
        }
        total += section
        return if (hasValue) total else null
    }
}