package cn.levanll.stoveside.update

import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.CookieHandler
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/**
 * Inactive platform TLS adapter for the already-reviewed B2/C2 protocols.
 * Default platform TLS/hostname verifier and system network policy; no custom
 * trust, proxy override, app credentials/cookies, app retries or global setters here.
 * A registered process CookieHandler refuses access; trusted-process audit of
 * Authenticator/SSL global defaults remains required (no hidden API inspection).
 * Headers are bounded observations of the public connection API, not raw wire.
 * Production callers serialize read/close on the exact structured worker.
 * Cancellation revokes its token/Job and waits for drain; never concurrently
 * close a response to interrupt a read. Only first close's actual completion
 * is a cleanup witness; duplicate close is a no-op, not another witness.
 * Production callers must hold the exact process worker lease until cleanup.
 */
internal class OriginalHttpsTransport(
    private val checkpoint: () -> Unit,
    private val clock: () -> Long = System::nanoTime,
    /** Must quarantine the exact process owner on physically unconfirmed close. */
    private val onUnconfirmedClose: () -> Unit,
    /** Trusted fixture seam: default opens an unconnected platform connection only. */
    private val factory: ConnectionFactory = ConnectionFactory { url ->
        URL(url).openConnection() as? HttpsURLConnection ?: throw IOException("HTTPS unavailable")
    },
) : OriginalUpdateCheckProtocol.Transport {
    fun interface ConnectionFactory {
        /** If opening throws before returning an object, the factory owns partial cleanup. */
        fun open(url: String): HttpsURLConnection
    }

    // One atomic admission state: no read-then-CAS race across quarantine.
    private sealed interface Admission {
        data object Idle : Admission
        class Active : Admission
        data object Quarantined : Admission
    }
    private val admission = AtomicReference<Admission>(Admission.Idle)
    // B2 <=3, C2 <=2 connection objects; reject an already closed/reused fixture handle.
    private val seen = Collections.newSetFromMap(IdentityHashMap<HttpsURLConnection,Boolean>())

    private companion object {
        const val BASE = "https://api.github.com/repos/Levanll/StoveSide/releases"
        const val MAX_IO_MILLIS = 10_000
        const val APK_BUDGET_NANOS = 300_000_000_000L
        val API_ASSET = Regex("https://api\\.github\\.com/repos/Levanll/StoveSide/releases/assets/([1-9][0-9]{0,18})")
        val HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        val STATUS_LINE = Regex("HTTP/(?:1\\.[01]|2(?:\\.0)?) [1-5][0-9]{2}(?: [^\\r\\n]*)?")
        val DECIMAL = Regex("0|[1-9][0-9]{0,18}")
    }

    private fun requireSafe(ok: Boolean) {
        if (!ok) throw IOException("Original update transport refused")
    }

    private fun validVersion(version: String): Boolean =
        version.length in 5..32 && parseCanonicalUpdateVersion("v$version") == version

    private fun assetUrl(url: String): Boolean =
        API_ASSET.matchEntire(url)?.groupValues?.get(1)?.toLongOrNull()?.let { it > 0L } == true

    /** Exact adapter-local admission disposition after the structured effect.
     * Idle means no owned response remains, not a proof about native sockets. */
    internal fun physicallyIdle(): Boolean = admission.get() === Admission.Idle

    /** No additional request purpose beyond the sealed B2 request family. */
    override fun open(request: OriginalUpdateCheckProtocol.Request, timeoutMillis: Int):
        OriginalUpdateCheckProtocol.Response {
        checkpoint()
        requireSafe(validVersion(request.version) && request.acceptEncoding == "identity")
        val valid = when (request) {
            is OriginalUpdateCheckProtocol.Request.Latest ->
                request.url == "$BASE/latest" && request.accept == "application/vnd.github+json"
            is OriginalUpdateCheckProtocol.Request.Checksum ->
                assetUrl(request.url) && request.accept == "application/octet-stream"
            else -> OriginalUpdateCheckProtocol.validatedAssetRedirect(request.url) == request.url &&
                request.accept == "application/octet-stream"
        }
        requireSafe(valid)
        return connect(request.url, request.accept, request.version, timeoutMillis)
    }

    /** Exact current C1 download token supplies the only selected APK URL.
     * C2 still enforces size+1, digest, close, independent sealed readback. */
    internal fun artifactSource(ticket: OriginalArchiveEligibilityOwner.Download):
        OriginalPrivateApkStage.ArtifactSource {
        val once = AtomicBoolean(false)
        return OriginalPrivateApkStage.ArtifactSource { request ->
            checkpoint()
            val descriptor = ticket.offer.check.descriptor
            val apk = descriptor.apk
            requireSafe(once.compareAndSet(false,true) &&
                request.releaseId == descriptor.id && request.assetId == apk.id &&
                request.canonicalApiUrl == apk.apiUrl && assetUrl(request.canonicalApiUrl) &&
                request.canonicalApiUrl == "$BASE/assets/${apk.id}" &&
                request.versionName == descriptor.versionName && request.bytes == apk.size &&
                request.sha256 == apk.sha256 && apk.size in 1L..OriginalReleaseMetadata.MAX_APK_BYTES &&
                validVersion(ticket.offer.localVersion))
            openApk(request, ticket.offer.localVersion)
        }
    }

    private inner class ApkBudget {
        private val start = clock()
        fun check(): Int {
            checkpoint()
            val elapsed = clock() - start
            requireSafe(elapsed >= 0L && elapsed < APK_BUDGET_NANOS)
            checkpoint()
            return minOf(MAX_IO_MILLIS.toLong(),
                (APK_BUDGET_NANOS-elapsed)/1_000_000L).coerceAtLeast(1L).toInt()
        }
    }

    private fun openApk(request: OriginalPrivateApkStage.SelectedApk, local: String): InputStream {
        val budget = ApkBudget()
        val first = connect(request.canonicalApiUrl,"application/octet-stream",local,budget.check())
        var body: InputStream? = null
        var location: String? = null
        var failure: Throwable? = null
        try {
            budget.check()
            if (first.status == 302) {
                val redirects = first.headers.filter { it.first.equals("Location",ignoreCase=true) }
                requireSafe(redirects.size == 1)
                location = OriginalUpdateCheckProtocol.validatedAssetRedirect(redirects.single().second)
                requireSafe(location != null)
            } else {
                requireSafe(first.status == 200)
                validateApkHeaders(first.headers,request.bytes)
                budget.check()
                body = asInput(first,budget)
            }
        } catch (t: Throwable) { failure = t }
        if (body != null && failure == null) return body
        // A redirect's response is closed BEFORE opening the one allowed next hop.
        try { first.close() } catch (t: Throwable) { failure = failure?.let { merge(it,t) } ?: t }
        failure?.let { throw it }
        val url = location ?: throw IOException("Original asset redirect refused")
        budget.check()
        val second = connect(url,"application/octet-stream",local,budget.check())
        try {
            requireSafe(second.status == 200) // no second redirect
            validateApkHeaders(second.headers,request.bytes)
            budget.check()
            return asInput(second,budget)
        } catch (t: Throwable) {
            try { second.close() } catch (close: Throwable) { throw merge(t,close) }
            throw t
        }
    }

    private fun validateApkHeaders(headers: List<Pair<String,String>>, bytes: Long) {
        var length = false
        var encoding = false
        for ((name,value) in headers) {
            checkpoint()
            when {
                name.equals("Content-Length",ignoreCase=true) -> {
                    requireSafe(!length && DECIMAL.matches(value) && value.toLongOrNull() == bytes)
                    length = true
                }
                name.equals("Content-Encoding",ignoreCase=true) -> {
                    requireSafe(!encoding && value.equals("identity",ignoreCase=true))
                    encoding = true
                }
                name.equals("Transfer-Encoding",ignoreCase=true) ||
                    name.equals("Content-Range",ignoreCase=true) -> requireSafe(false)
            }
        }
    }

    private fun asInput(response: OriginalUpdateCheckProtocol.Response, budget: ApkBudget): InputStream =
        object : InputStream() {
            private val closed = AtomicBoolean(false)
            override fun read(): Int {
                val b = ByteArray(1)
                return if (read(b,0,1) == -1) -1 else b[0].toInt() and 255
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                requireSafe(!closed.get() && off >= 0 && len >= 0 && off <= b.size && len <= b.size-off)
                if (len == 0) return 0
                val count = response.read(b,off,len,budget.check())
                budget.check()
                return count
            }
            override fun close() {
                if (!closed.compareAndSet(false,true)) return
                response.close()
            }
        }

    private fun connect(url: String, accept: String, version: String, timeout: Int): PlatformResponse {
        checkpoint()
        val lease = Admission.Active()
        requireSafe(timeout in 1..MAX_IO_MILLIS && admission.compareAndSet(Admission.Idle,lease))
        var connection: HttpsURLConnection? = null
        try {
            // Preserve the exact returned object before any later owner callback.
            checkpoint()
            requireSafe(CookieHandler.getDefault() == null && seen.size < 5)
            val c = factory.open(url)
            // A returned already-closed handle is not a new resource to disconnect.
            if (!seen.add(c)) throw IOException("Original update connection reused")
            connection = c
            checkpoint()
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.doInput = true
            c.doOutput = false
            c.requestMethod = "GET"
            c.connectTimeout = timeout
            c.readTimeout = timeout
            c.setRequestProperty("Accept",accept)
            c.setRequestProperty("Accept-Encoding","identity")
            c.setRequestProperty("User-Agent","StoveSide/$version")
            checkpoint()
            requireSafe(CookieHandler.getDefault() == null)
            val status = c.responseCode
            checkpoint()
            requireSafe(status in 100..599)
            // Actual platform may expose normalized headers. Never use a lossy map
            // or require raw wire framing from this public API.
            val headers = captureHeaders(c,status)
            checkpoint()
            return PlatformResponse(c,status,headers,lease)
        } catch (t: Throwable) {
            var failure = t
            if (connection != null) {
                try { connection.disconnect() }
                catch (close: Throwable) { failure = markUncertain(merge(failure,close)) }
            }
            admission.compareAndSet(lease,Admission.Idle)
            try { checkpoint() } catch (stale: Throwable) { failure = merge(failure,stale) }
            throw ordinary(failure)
        }
    }

    private fun captureHeaders(connection: HttpsURLConnection, status: Int): List<Pair<String,String>> {
        checkpoint()
        val key0 = connection.getHeaderFieldKey(0)
        checkpoint()
        val line = connection.getHeaderField(0)
        checkpoint()
        requireSafe(key0 == null && line != null && line.length <= 1024 &&
            STATUS_LINE.matches(line) && line.substringAfter(' ').take(3).toIntOrNull() == status)
        val result = ArrayList<Pair<String,String>>()
        for (index in 1..129) {
            checkpoint()
            val name = connection.getHeaderFieldKey(index)
            checkpoint()
            val value = connection.getHeaderField(index)
            checkpoint()
            if (name == null && value == null) return Collections.unmodifiableList(result)
            requireSafe(index <= 128 && name != null && value != null &&
                name.length <= 128 && HEADER_NAME.matches(name) && value.length <= 8192 &&
                value.none { it.code < 0x20 && it != '\t' || it.code == 0x7f })
            result.add(checkNotNull(name) to checkNotNull(value))
        }
        throw IOException("Original update headers unavailable")
    }

    private inner class PlatformResponse(
        private val connection: HttpsURLConnection,
        override val status: Int,
        override val headers: List<Pair<String,String>>,
        private val lease: Admission.Active,
    ) : OriginalUpdateCheckProtocol.Response {
        private val closed = AtomicBoolean(false)
        private var input: InputStream? = null
        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
            checkpoint()
            requireSafe(!closed.get() && status == 200 && admission.get() === lease && timeoutMillis in 1..MAX_IO_MILLIS &&
                offset >= 0 && length in 1..8192 && offset <= buffer.size && length <= buffer.size-offset)
            try {
                // The initial read timeout is set before connect. Changing it after
                // connect is best effort; no hard native deadline assertion.
                connection.readTimeout = timeoutMillis
                checkpoint()
                var stream = input
                if (stream == null) {
                    stream = connection.inputStream
                    input = stream // retain exact stream before owner callback
                    checkpoint()
                }
                val count = checkNotNull(stream).read(buffer,offset,length)
                checkpoint()
                requireSafe(count == -1 || count in 1..length)
                return count
            } catch (t: Throwable) {
                var failure = t
                try { checkpoint() } catch (stale: Throwable) { failure = merge(failure,stale) }
                throw ordinary(failure)
            }
        }

        override fun close() {
            // Exact first closing caller owns the cleanup. Duplicate closes
            // neither touch the connection nor release a newer admission.
            if (!closed.compareAndSet(false,true)) return
            val stream = input
            input = null
            var failure: Throwable? = null
            // Cleanup is permitted after revocation. Do not skip disconnect on
            // close failure; neither physical close is retried.
            if (stream != null) try { stream.close() } catch (t: Throwable) { failure = t }
            try { connection.disconnect() } catch (t: Throwable) {
                failure = failure?.let { merge(it,t) } ?: t
            }
            failure?.let { failure = markUncertain(it) }
            admission.compareAndSet(lease,Admission.Idle)
            try { checkpoint() } catch (stale: Throwable) {
                failure = failure?.let { merge(it,stale) } ?: stale
            }
            failure?.let { throw ordinary(it) }
        }
    }

    // Local sticky latch BEFORE external quarantine publication.
    private fun markUncertain(failure: Throwable): Throwable {
        admission.set(Admission.Quarantined)
        return try { onUnconfirmedClose(); failure }
        catch (t: Throwable) { merge(failure,t) }
    }

    private fun ordinary(t: Throwable): Throwable =
        if (t is CancellationException || t !is Exception) t
        else IOException("Original update transport unavailable") // do not retain raw URL/error text

    private fun priority(t: Throwable) = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun merge(first: Throwable, later: Throwable): Throwable {
        if (first === later) return first
        return if (priority(later) > priority(first)) {
            later.addSuppressed(first); later
        } else {
            first.addSuppressed(later); first
        }
    }
}
