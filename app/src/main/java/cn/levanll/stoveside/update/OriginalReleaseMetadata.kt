package cn.levanll.stoveside.update

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** Stage A only: pure source/byte validation. No network, download, UI or install authority. */
internal object OriginalReleaseMetadata {
    const val MAX_REST_BYTES = 1024 * 1024
    const val MAX_CHECKSUM_BYTES = 512
    const val MAX_APK_BYTES = 256L * 1024 * 1024
    private const val API = "https://api.github.com/repos/Levanll/StoveSide/releases"
    private const val WEB = "https://github.com/Levanll/StoveSide/releases"
    private const val SUM_NAME = "SHA256SUMS"
    private val positiveInteger = Regex("[1-9][0-9]{0,18}")
    private val digestToken = Regex("sha256:[0-9a-f]{64}")
    private val hex = "0123456789abcdef"

    data class Asset internal constructor(
        val id: Long,
        val name: String,
        val size: Long,
        val sha256: String,
        val apiUrl: String,
        val browserUrl: String,
    )

    data class Descriptor internal constructor(
        val id: Long,
        val tag: String,
        val versionName: String,
        val notes: String,
        val apk: Asset,
        val checksum: Asset,
    )

    /** Exact stable original release; intentionally no inferred Android versionCode. */
    fun parse(bytes: ByteArray): Descriptor? {
        if (bytes.isEmpty() || bytes.size > MAX_REST_BYTES) return null
        return try {
            val body = decode(bytes.copyOf())
            val objectValue = StrictReleaseJson(body).parse() as? Map<*, *> ?: reject()
            val id = positive(objectValue["id"])
            val tag = objectValue["tag_name"] as? String ?: reject()
            val version = parseCanonicalUpdateVersion(tag) ?: reject()
            if (objectValue["draft"] != false || objectValue["prerelease"] != false) reject()
            if (objectValue["url"] != "$API/$id" ||
                objectValue["html_url"] != "$WEB/tag/$tag" ||
                objectValue["assets_url"] != "$API/$id/assets"
            ) reject()
            if (!objectValue.containsKey("body")) reject()
            val notes = when (val v = objectValue["body"]) {
                null -> ""
                is String -> v
                else -> reject()
            }
            if (notes.length > 65536) reject()
            val assets = objectValue["assets"] as? List<*> ?: reject()
            // The original public contract contains exactly the APK and SHA256SUMS.
            // Additional assets are deliberately unsupported, not silently selected.
            if (assets.size != 2) reject()
            val expectedApk = "StoveSide-$version.apk"
            val parsed = assets.map { raw ->
                val asset = raw as? Map<*, *> ?: reject()
                val name = asset["name"] as? String ?: reject()
                if (name != expectedApk && name != SUM_NAME) reject()
                val assetId = positive(asset["id"])
                val bytesCount = positive(asset["size"])
                val maximum = if (name == SUM_NAME) MAX_CHECKSUM_BYTES.toLong() else MAX_APK_BYTES
                if (bytesCount > maximum) reject()
                if (asset["state"] != "uploaded") reject()
                val digest = asset["digest"] as? String ?: reject()
                if (!digestToken.matches(digest)) reject()
                val apiUrl = "$API/assets/$assetId"
                val browserUrl = "$WEB/download/$tag/$name"
                if (asset["url"] != apiUrl || asset["browser_download_url"] != browserUrl) reject()
                Asset(assetId, name, bytesCount, digest.substringAfter(':'), apiUrl, browserUrl)
            }
            if (parsed[0].id == parsed[1].id) reject()
            val apk = parsed.singleOrNull { it.name == expectedApk } ?: reject()
            val checksum = parsed.singleOrNull { it.name == SUM_NAME } ?: reject()
            Descriptor(id, tag, version, notes, apk, checksum)
        } catch (_: InvalidRelease) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /**
     * Confirms a bounded checksum asset against REST size and sha256, then exact single target line.
     * Accepts only legacy two-space sha256sum spelling with final LF or CRLF, no other lines.
     * The descriptor must be from current exact parsed metadata; callers cannot treat it alone as
     * a receipt or installer authorization. Future transport/owner and archive checks are separate.
     */
    fun checksumMatches(descriptor: Descriptor, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_CHECKSUM_BYTES || bytes.size.toLong() != descriptor.checksum.size) return false
        if (descriptor.checksum.name != SUM_NAME ||
            descriptor.apk.name != "StoveSide-${descriptor.versionName}.apk" ||
            !digestToken.matches("sha256:${descriptor.apk.sha256}") ||
            !digestToken.matches("sha256:${descriptor.checksum.sha256}")
        ) return false
        val snapshot = bytes.copyOf()
        val digest = MessageDigest.getInstance("SHA-256").digest(snapshot)
        val actual = buildString(64) {
            for (b in digest) {
                val u = b.toInt() and 255
                append(hex[u ushr 4]); append(hex[u and 15])
            }
        }
        if (actual != descriptor.checksum.sha256) return false
        val line = "${descriptor.apk.sha256}  ${descriptor.apk.name}"
        return snapshot.contentEquals("$line\n".toByteArray(StandardCharsets.US_ASCII)) ||
            snapshot.contentEquals("$line\r\n".toByteArray(StandardCharsets.US_ASCII))
    }

    private fun positive(v: Any?): Long {
        val raw = (v as? ReleaseNumber)?.raw ?: reject()
        if (!positiveInteger.matches(raw)) reject()
        return raw.toLongOrNull() ?: reject()
    }

    private fun decode(bytes: ByteArray): String = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
}

private class InvalidRelease : RuntimeException()
private fun reject(): Nothing = throw InvalidRelease()
private data class ReleaseNumber(val raw: String)

/**
 * Bounded strict JSON reader: no coercion, duplicate member names, permissive comments,
 * trailing separators or unpaired escaped surrogates. Unknown GitHub fields are read
 * under the same depth/token/byte budget then ignored by the schema. No regex recursion.
 */
private class StrictReleaseJson(private val source: String) {
    private var at = 0
    private var nodes = 0

    fun parse(): Any? {
        val result = value(0)
        spaces()
        if (at != source.length) reject()
        return result
    }

    private fun spaces() {
        while (at < source.length && source[at] in " \t\r\n") at++
    }

    private fun take(c: Char): Boolean {
        if (at < source.length && source[at] == c) { at++; return true }
        return false
    }

    private fun requireChar(c: Char) { if (!take(c)) reject() }

    private fun value(depth: Int): Any? {
        if (depth > 20 || ++nodes > 32768) reject()
        spaces()
        if (at >= source.length) reject()
        return when (source[at]) {
            '{' -> objectValue(depth)
            '[' -> arrayValue(depth)
            '"' -> stringValue()
            't' -> literal("true", true)
            'f' -> literal("false", false)
            'n' -> literal("null", null)
            '-', in '0'..'9' -> numberValue()
            else -> reject()
        }
    }

    private fun objectValue(depth: Int): Map<String, Any?> {
        requireChar('{')
        val result = LinkedHashMap<String, Any?>()
        spaces()
        if (take('}')) return result
        while (true) {
            spaces()
            val key = stringValue()
            if (result.containsKey(key)) reject()
            spaces(); requireChar(':')
            result[key] = value(depth + 1)
            spaces()
            if (take('}')) return result
            requireChar(',')
        }
    }

    private fun arrayValue(depth: Int): List<Any?> {
        requireChar('[')
        val result = ArrayList<Any?>()
        spaces()
        if (take(']')) return result
        while (true) {
            result.add(value(depth + 1))
            spaces()
            if (take(']')) return result
            requireChar(',')
        }
    }

    private fun literal(text: String, result: Any?): Any? {
        if (!source.startsWith(text, at)) reject()
        at += text.length
        return result
    }

    private fun digit(): Boolean = at < source.length && source[at] in '0'..'9'
    private fun digits() {
        if (!digit()) reject()
        while (digit()) at++
    }

    private fun numberValue(): ReleaseNumber {
        val start = at
        take('-')
        if (take('0')) {
            if (digit()) reject()
        } else {
            if (at >= source.length || source[at] !in '1'..'9') reject()
            digits()
        }
        if (take('.')) digits()
        if (take('e') || take('E')) {
            if (!take('+')) take('-')
            digits()
        }
        if (at - start > 128) reject()
        return ReleaseNumber(source.substring(start, at))
    }

    private fun stringValue(): String {
        requireChar('"')
        val result = StringBuilder()
        while (at < source.length) {
            val c = source[at++]
            when {
                c == '"' -> {
                    val text = result.toString()
                    var i = 0
                    while (i < text.length) {
                        val unit = text[i++]
                        if (Character.isHighSurrogate(unit)) {
                            if (i >= text.length || !Character.isLowSurrogate(text[i++])) reject()
                        } else if (Character.isLowSurrogate(unit)) reject()
                    }
                    return text
                }
                c == '\\' -> {
                    if (at >= source.length) reject()
                    when (val escaped = source[at++]) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            if (source.length - at < 4) reject()
                            var code = 0
                            repeat(4) {
                                val digit = when (val x = source[at++]) {
                                    in '0'..'9' -> x - '0'
                                    in 'a'..'f' -> x - 'a' + 10
                                    in 'A'..'F' -> x - 'A' + 10
                                    else -> reject()
                                }
                                code = code * 16 + digit
                            }
                            result.append(code.toChar())
                        }
                        else -> reject()
                    }
                }
                c.code < 0x20 -> reject()
                else -> result.append(c)
            }
        }
        reject()
    }
}
