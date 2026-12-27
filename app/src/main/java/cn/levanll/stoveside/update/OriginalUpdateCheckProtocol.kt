package cn.levanll.stoveside.update

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Original updater Stage B2 fake-only redirect policy. Internal pure protocol and bounded fakeable response seam.
 * No production HTTPS adapter, user UI, persistence, APK download or install wiring.
 */
internal object OriginalUpdateCheckProtocol {
    private const val BASE = "https://api.github.com/repos/Levanll/StoveSide/releases"
    private const val BUDGET_NANOS = 30_000_000_000L
    private const val MAX_IO_MILLIS = 10_000
    private val number = Regex("(?:0|[1-9][0-9]{0,18})")
    private val localVersion = Regex("(?:0|[1-9][0-9]{0,9})\\.(?:0|[1-9][0-9]{0,9})\\.(?:0|[1-9][0-9]{0,9})")
    private val headerName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private const val CHECKSUM_CDN = "release-assets.githubusercontent.com"
    // Deliberately narrow local path grammar; actual GitHub path compatibility is not evidenced.
    private val checksumCdnPath = Regex("/github-production-release-asset/1454296509/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    sealed class Request(val url: String, val accept: String, val version: String) {
        class Latest internal constructor(version: String) : Request("$BASE/latest", "application/vnd.github+json", version)
        class Checksum internal constructor(id: Long, version: String) :
            Request("$BASE/assets/$id", "application/octet-stream", version)

        val acceptEncoding = "identity"
        val userAgent: String get() = "StoveSide/$version"
    }

    // Never exposed as a caller-constructible request; only exact current checksum 302 can create it.
    private class RedirectedChecksum(url: String, version: String) : Request(url, "application/octet-stream", version)

    /** The future real adapter must disable redirects/cache, keep default TLS and honor timeout budget. */
    fun interface Transport {
        @Throws(IOException::class)
        fun open(request: Request, timeoutMillis: Int): Response
    }

    interface Response {
        val status: Int
        /** Ordered duplicate-preserving occurrence list, not a map with lossy values. */
        val headers: List<Pair<String, String>>
        @Throws(IOException::class)
        fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int
        @Throws(IOException::class)
        fun close()
    }

    enum class Failure {
        InvalidLocalVersion, InvalidMetadata, InvalidChecksum, HttpStatus,
        UnsupportedRedirect, InvalidHeaders, BodyLimit, Transport, Deadline,
    }

    sealed interface Result {
        data class Failed(val reason: Failure) : Result
        data object UpToDate : Result
        data object NoNewerRelease : Result
        /** Metadata + checksum consistency only; no archive or installation authority. */
        class Verified internal constructor(val descriptor: OriginalReleaseMetadata.Descriptor) : Result
    }

    private class Refusal(val reason: Failure) : RuntimeException()

    private class Budget(private val clock: () -> Long, private val checkpoint: () -> Unit) {
        private val start = clock()
        fun check(): Int {
            checkpoint()
            val elapsed = clock() - start
            if (elapsed < 0 || elapsed >= BUDGET_NANOS) throw Refusal(Failure.Deadline)
            // Positive remaining whole milliseconds, rounded down except the last fraction.
            return min(MAX_IO_MILLIS.toLong(), (BUDGET_NANOS - elapsed) / 1_000_000L).coerceAtLeast(1).toInt()
        }
    }

    /**
     * Called only by an explicit owner-controlled worker. Checkpoint must throw CancellationException
     * for invalidated/cancelled ownership. Does not claim a hard timeout for a blocking close.
     */
    fun check(version: String, transport: Transport, clock: () -> Long, checkpoint: () -> Unit): Result {
        checkpoint()
        val local = versionParts(version) ?: return Result.Failed(Failure.InvalidLocalVersion)
        return try {
            val budget = Budget(clock, checkpoint)
            val latest = body(Request.Latest(version), OriginalReleaseMetadata.MAX_REST_BYTES, null, transport, budget)
            val descriptor = OriginalReleaseMetadata.parse(latest) ?: throw Refusal(Failure.InvalidMetadata)
            val remote = versionParts(descriptor.versionName) ?: throw Refusal(Failure.InvalidMetadata)
            budget.check()
            when (compare(remote, local)) {
                0 -> Result.UpToDate
                -1 -> Result.NoNewerRelease
                else -> {
                    val expected = descriptor.checksum.size.toInt()
                    val checksum = body(Request.Checksum(descriptor.checksum.id, version),
                        OriginalReleaseMetadata.MAX_CHECKSUM_BYTES, expected, transport, budget)
                    if (!OriginalReleaseMetadata.checksumMatches(descriptor, checksum)) throw Refusal(Failure.InvalidChecksum)
                    budget.check()
                    Result.Verified(descriptor)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Refusal) {
            Result.Failed(e.reason)
        } catch (_: IOException) {
            Result.Failed(Failure.Transport)
        } catch (_: SecurityException) {
            Result.Failed(Failure.Transport)
        }
    }

    private fun versionParts(version: String): List<Int>? {
        if (!localVersion.matches(version)) return null
        return version.split('.').map { it.toIntOrNull() ?: return null }
    }

    private fun compare(left: List<Int>, right: List<Int>): Int {
        for (i in 0..2) if (left[i] != right[i]) return if (left[i] > right[i]) 1 else -1
        return 0
    }

    private fun boundedHeaders(response: Response, budget: Budget): List<Pair<String, String>> {
        budget.check()
        val headers = try { response.headers } catch (e: CancellationException) { throw e }
        catch (_: RuntimeException) { throw Refusal(Failure.InvalidHeaders) }
        val declared = try { headers.size } catch (e: CancellationException) { throw e }
        catch (_: RuntimeException) { throw Refusal(Failure.InvalidHeaders) }
        if (declared !in 0..128) throw Refusal(Failure.InvalidHeaders)
        val copy = ArrayList<Pair<String,String>>(declared)
        // Same bounded iteration/exhaustion/checkpoint rule as B1; never re-read live header list.
        try {
            val iterator = headers.iterator()
            repeat(declared) {
                budget.check()
                if (!iterator.hasNext()) throw Refusal(Failure.InvalidHeaders)
                val (name, value) = iterator.next()
                if (name.length > 128 || !headerName.matches(name) || value.length > 8192 ||
                    value.any { it.code < 0x20 && it != '\t' || it.code == 0x7f }
                ) throw Refusal(Failure.InvalidHeaders)
                copy.add(name to value)
            }
            budget.check()
            if (iterator.hasNext() || headers.size != declared) throw Refusal(Failure.InvalidHeaders)
            budget.check()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Refusal) {
            throw e
        } catch (_: RuntimeException) {
            throw Refusal(Failure.InvalidHeaders)
        }
        return copy
    }

    private fun validatedLength(headers: List<Pair<String, String>>, cap: Int, expected: Int?, budget: Budget): Int? {
        var length: Int? = null
        var seenEncoding = false
        for ((name,value) in headers) {
            budget.check()
            when {
                name.equals("Content-Length", ignoreCase = true) -> {
                    if (length != null || !number.matches(value)) throw Refusal(Failure.InvalidHeaders)
                    val count = value.toLongOrNull() ?: throw Refusal(Failure.InvalidHeaders)
                    if (count <= 0 || count > cap || (expected != null && count != expected.toLong())) {
                        throw Refusal(Failure.InvalidHeaders)
                    }
                    length = count.toInt()
                }
                name.equals("Content-Encoding", ignoreCase = true) -> {
                    if (seenEncoding || !value.equals("identity", ignoreCase = true)) throw Refusal(Failure.InvalidHeaders)
                    seenEncoding = true
                }
                name.equals("Transfer-Encoding", ignoreCase = true) -> {
                    // Remains conservative; future actual adapter/framing review is separate.
                    throw Refusal(Failure.InvalidHeaders)
                }
            }
        }
        return length
    }

    /** No raw Location in typed failures, receipt, or logs. Never normalize/rewrite signed query. */
    private fun checksumRedirect(headers: List<Pair<String,String>>, budget: Budget): String {
        var location: String? = null
        for ((name,value) in headers) {
            budget.check()
            if (name.equals("Location", ignoreCase = true)) {
                if (location != null) throw Refusal(Failure.InvalidHeaders)
                location = value
            }
        }
        val raw = location ?: throw Refusal(Failure.UnsupportedRedirect)
        val exact = validatedAssetRedirect(raw) ?: throw Refusal(Failure.UnsupportedRedirect)
        budget.check()
        return exact
    }

    /** Shared exact CDN grammar for the one allowed current asset redirect.
     * Caller still owns request purpose, exact asset selection, hop count and deadline.
     * No normalization or rewriting of the signed opaque query. */
    internal fun validatedAssetRedirect(raw: String): String? {
        if (raw.length !in 1..8192 || raw.any { it.code !in 0x21..0x7e || it == '\\' }) return null
        val uri = try { URI(raw) } catch (_: URISyntaxException) { return null }
        if (!uri.isAbsolute || uri.isOpaque || uri.scheme != "https" ||
            uri.rawAuthority != CHECKSUM_CDN || uri.host != CHECKSUM_CDN ||
            uri.port != -1 || uri.rawUserInfo != null || uri.rawFragment != null ||
            !checksumCdnPath.matches(uri.rawPath ?: "")
        ) return null
        val query = uri.rawQuery?.takeIf { it.isNotEmpty() } ?: return null
        var at = 0
        while (at < query.length) {
            if (query[at] == '%') {
                val byte = query.substring(at + 1, at + 3).toInt(16)
                if (byte < 0x20 || byte == 0x7f || byte == 0x5c) return null
                at += 3
            } else {
                at++
            }
        }
        return raw
    }

    private sealed interface Exchange {
        class Body(val bytes: ByteArray) : Exchange
        class Redirect(val url: String) : Exchange
    }

    private fun body(request: Request, cap: Int, expected: Int?, transport: Transport, budget: Budget): ByteArray {
        val first = exchange(request, cap, expected, transport, budget)
        return when (first) {
            is Exchange.Body -> first.bytes
            is Exchange.Redirect -> {
                // Only exact current checksum can produce Redirect. First response is already closed.
                if (request !is Request.Checksum) throw Refusal(Failure.UnsupportedRedirect)
                budget.check()
                val second = exchange(RedirectedChecksum(first.url, request.version), cap, expected, transport, budget)
                (second as? Exchange.Body)?.bytes ?: throw Refusal(Failure.UnsupportedRedirect)
            }
        }
    }

    private fun exchange(request: Request, cap: Int, expected: Int?, transport: Transport, budget: Budget): Exchange {
        val response = transport.open(request, budget.check())
        var result: Exchange? = null
        var failure: Throwable? = null
        try {
            budget.check()
            val status = response.status
            if (status == 302 && request is Request.Checksum) {
                result = Exchange.Redirect(checksumRedirect(boundedHeaders(response, budget), budget))
            } else {
                if (status in 300..399) throw Refusal(Failure.UnsupportedRedirect)
                if (status != 200) throw Refusal(Failure.HttpStatus)
                val length = validatedLength(boundedHeaders(response, budget), cap, expected, budget)
                // Read at most the tightest known bound + one sentinel byte, once; no growth/retry.
                val limit = min(cap, min(expected ?: cap, length ?: cap))
                val bytes = ByteArray(limit + 1)
                val chunk = ByteArray(min(8192, bytes.size))
                var offset = 0
                while (offset < bytes.size) {
                    val available = min(8192, bytes.size - offset)
                    // The response receives only a scratch chunk, never accumulated payload.
                    // Trusted adapter must write exactly the returned range of length <= available.
                    val count = response.read(chunk, 0, available, budget.check())
                    budget.check()
                    if (count == -1) break
                    if (count <= 0 || count > available) throw Refusal(Failure.Transport)
                    chunk.copyInto(bytes, offset, 0, count)
                    offset += count
                }
                if (offset > limit) throw Refusal(Failure.BodyLimit)
                if (offset == 0 || (expected != null && offset != expected) || (length != null && offset != length)) {
                    throw Refusal(Failure.InvalidHeaders)
                }
                result = Exchange.Body(bytes.copyOf(offset))
            }
            budget.check()
        } catch (e: Throwable) {
            failure = e
        } finally {
            // Always close the exact response, including cancellation/stale owner and budget expiry.
            // Checkpoint after close prohibits any publication on delayed cleanup.
            try {
                response.close()
            } catch (close: Throwable) {
                val original = failure
                // Non-Exception fatal errors are terminal and outrank cancellation/typed failure.
                // Preserve first fatal if both are fatal, otherwise favor cancellation over ordinary errors.
                if (original != null && original !is Exception) {
                    if (original !== close) original.addSuppressed(close)
                } else if (close !is Exception || close is CancellationException) {
                    if (original != null && original !== close) close.addSuppressed(original)
                    failure = close
                } else if (original != null) {
                    if (original !== close) original.addSuppressed(close)
                } else {
                    failure = close
                }
            }
        }
        // Preserve cancellation and fatal errors; recheck owner after *all* cleanup before a typed outcome.
        failure?.let { if (it is CancellationException || it !is Exception) throw it }
        budget.check()
        failure?.let { throw it }
        return checkNotNull(result)
    }
}

/**
 * Main/serialized owner model. Worker reads only ticket's atomic validity. Future real root must
 * attach a structured Job before start and call complete only after actual worker/cleanup ends.
 * No persistence, process recovery, real dispatch, or APK/file authority.
 */
internal class OriginalUpdateCheckOwner(private val requireMain: () -> Unit) {
    class Ticket internal constructor() {
        private val valid = AtomicBoolean(true)
        fun checkpoint() {
            if (!valid.get()) throw CancellationException("Original update check invalidated")
        }
        internal fun invalidate() { valid.set(false) }
        internal fun isValid(): Boolean = valid.get()
    }

    private var active: Ticket? = null
    var visible: OriginalUpdateCheckProtocol.Result? = null
        private set

    fun begin(): Ticket? {
        requireMain()
        if (active != null) return null
        visible = null
        return Ticket().also { active = it }
    }

    /** Invalidates result/active ticket before any caller requests worker cancellation. */
    fun invalidate() {
        requireMain()
        active?.invalidate()
        visible = null
    }

    /** No release before actual completion; stale/foreign/double completion cannot publish. */
    fun complete(ticket: Ticket, result: OriginalUpdateCheckProtocol.Result?): Boolean {
        requireMain()
        if (active !== ticket) return false
        active = null
        if (!ticket.isValid()) return false
        ticket.invalidate()
        visible = result
        return true
    }
}
