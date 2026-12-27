package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

/** No real network or platform-global mutations; only trusted fake connection factory. */
class OriginalHttpsTransportTest {
    private val api = "https://api.github.com/repos/Levanll/StoveSide/releases"
    private val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/1454296509/12345678-1234-1234-1234-123456789abc?sig=opaque%2Fvalue"
    private val bytes = byteArrayOf(7,8,9,10)
    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private class FakeConnection(
        url: String,
        private val code: Int = 200,
        private val observed: List<Pair<String?,String?>> = emptyList(),
        private val body: ByteArray = byteArrayOf(7,8,9,10),
        private val events: MutableList<String>,
    ) : HttpsURLConnection(URL(url)) {
        var statusReads = 0
        var inputOpens = 0
        var inputCloses = 0
        var disconnects = 0
        var statusHook: (() -> Unit)? = null
        var inputHook: (() -> Unit)? = null
        var readHook: (() -> Unit)? = null
        var closeFailure: Throwable? = null
        var disconnectFailure: Throwable? = null
        var disconnectHook: (() -> Unit)? = null
        var statusFailure: Throwable? = null
        var onHeader: ((Int) -> Unit)? = null
        override fun connect() = error("Only responseCode may connect in this fixture")
        override fun usingProxy() = false
        override fun getCipherSuite() = error("No real TLS")
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = error("No real TLS")
        override fun getResponseCode(): Int {
            statusReads++
            events.add("status")
            statusHook?.invoke()
            statusFailure?.let { throw it }
            return code
        }
        override fun getHeaderFieldKey(n: Int): String? {
            onHeader?.invoke(n)
            return if (n==0) null else observed.getOrNull(n-1)?.first
        }
        override fun getHeaderField(n: Int): String? =
            if (n==0) "HTTP/1.1 $code fixture" else observed.getOrNull(n-1)?.second
        override fun getInputStream(): InputStream {
            events.add("input-open")
            inputOpens++
            inputHook?.invoke()
            return object : ByteArrayInputStream(body) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    events.add("read"); readHook?.invoke()
                    return super.read(b,off,len)
                }
                override fun close() {
                    events.add("input-close"); inputCloses++
                    closeFailure?.let { throw it }
                    super.close()
                }
            }
        }
        override fun getErrorStream(): InputStream = error("Error body must never open")
        override fun disconnect() {
            events.add("disconnect"); disconnects++
            disconnectHook?.invoke()
            disconnectFailure?.let { throw it }
        }
    }

    private inner class Harness {
        val events = ArrayList<String>()
        val urls = ArrayList<String>()
        val queue = ArrayDeque<FakeConnection>()
        var live = true
        var now = 0L
        var uncertain = 0
        var onOpen: (() -> Unit)? = null
        val adapter = OriginalHttpsTransport(
            checkpoint = { if (!live) throw CancellationException("fixture revoked") },
            clock = { now },
            onUnconfirmedClose = { uncertain++; events.add("quarantine") },
            factory = OriginalHttpsTransport.ConnectionFactory { url ->
                events.add("factory"); urls.add(url)
                check(queue.isNotEmpty())
                queue.removeFirst().also { onOpen?.invoke() }
            },
        )
        fun response(url: String, status: Int=200, headers: List<Pair<String?,String?>> = emptyList(),
            body: ByteArray = bytes) =
            FakeConnection(url,status,headers,body,events).also { queue.addLast(it) }
    }

    private fun <T> allow(result: OriginalEligibility<T>): T =
        (result as OriginalEligibility.Allowed<T>).value
    private fun selection(): Pair<OriginalArchiveEligibilityOwner.Download,OriginalPrivateApkStage.SelectedApk> {
        val web = "https://github.com/Levanll/StoveSide/releases"
        fun asset(id: Long, name: String, size: Long, digest: String) =
            OriginalReleaseMetadata.Asset(id,name,size,digest,"$api/assets/$id","$web/download/v1.0.10/$name")
        val descriptor = OriginalReleaseMetadata.Descriptor(11L,"v1.0.10","1.0.10","synthetic",
            asset(22L,"StoveSide-1.0.10.apk",bytes.size.toLong(),sha(bytes)),
            asset(33L,"SHA256SUMS",88L,"e".repeat(64)))
        val owner = OriginalArchiveEligibilityOwner {}
        val offer = allow(owner.publishOffer(allow(owner.beginCheck("1.0.7")),
            OriginalUpdateCheckProtocol.Result.Verified(descriptor)))
        val pin = checkNotNull(OriginalSignerPin.fromTrustedEvidence(listOf("a".repeat(64))))
        val ticket = allow(owner.beginDownload(offer,pin,OriginalInstalledEvidence(
            "cn.levanll.stoveside","1.0.7",8L,pin.fullCurrent)))
        return ticket to OriginalPrivateApkStage.SelectedApk(11L,22L,descriptor.apk.apiUrl,
            descriptor.versionName,descriptor.apk.size,descriptor.apk.sha256)
    }

    private fun refuses(block: () -> Unit) {
        try { block(); fail("expected ordinary refusal") } catch (_: IOException) { }
    }

    @Test fun exactLatestConfigurationAndImmutableDuplicateHeaders() {
        val h=Harness()
        val conn=h.response("$api/latest",headers=listOf("X-Repeat" to "A","X-Repeat" to "B"))
        val response=h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),3000)
        assertEquals(listOf("$api/latest"),h.urls)
        assertFalse(conn.instanceFollowRedirects)
        assertFalse(conn.useCaches)
        assertTrue(conn.doInput)
        assertFalse(conn.doOutput)
        assertEquals("GET",conn.requestMethod)
        assertEquals(3000,conn.connectTimeout)
        assertEquals("application/vnd.github+json",conn.getRequestProperty("Accept"))
        assertEquals("identity",conn.getRequestProperty("Accept-Encoding"))
        assertEquals("StoveSide/1.0.7",conn.getRequestProperty("User-Agent"))
        assertNull(conn.getRequestProperty("Authorization"))
        assertNull(conn.getRequestProperty("Cookie"))
        assertEquals(listOf("X-Repeat" to "A","X-Repeat" to "B"),response.headers)
        try {
            (response.headers as MutableList<Pair<String,String>>).clear()
            fail("immutable header snapshot mutated")
        } catch (_: UnsupportedOperationException) { }
        val output=ByteArray(4)
        assertEquals(4,response.read(output,0,4,1500))
        assertEquals(1500,conn.readTimeout)
        assertArrayEquals(bytes,output)
        assertEquals(-1,response.read(output,0,4,1000))
        response.close(); response.close()
        assertEquals(1,conn.inputOpens)
        assertEquals(1,conn.inputCloses)
        assertEquals(1,conn.disconnects)
        assertEquals(0,h.uncertain)
        assertTrue(h.adapter.physicallyIdle())
    }

    @Test fun actualAdapterDrivesB2MetadataChecksumAndSingleRedirect() {
        val h=Harness()
        val name="StoveSide-1.0.10.apk"
        val hash=sha(bytes)
        val sum="$hash  $name\r\n".toByteArray()
        val web="https://github.com/Levanll/StoveSide/releases"
        fun asset(id:Long,name:String,size:Long,digest:String) =
            """{"id":$id,"name":"$name","state":"uploaded","size":$size,"digest":"sha256:$digest","url":"$api/assets/$id","browser_download_url":"$web/download/v1.0.10/$name"}"""
        val apk=asset(22L,name,bytes.size.toLong(),hash)
        val checksum=asset(33L,"SHA256SUMS",sum.size.toLong(),sha(sum))
        val json="""{"id":11,"tag_name":"v1.0.10","draft":false,"prerelease":false,"url":"$api/11","html_url":"$web/tag/v1.0.10","assets_url":"$api/11/assets","body":"Synthetic notes","assets":[$apk,$checksum]}""".toByteArray()
        val latest=h.response("$api/latest",headers=listOf("Content-Length" to json.size.toString()),body=json)
        val first=h.response("$api/assets/33",302,listOf("Location" to cdn))
        val final=h.response(cdn,headers=listOf("Content-Length" to sum.size.toString()),body=sum)
        val checked=OriginalUpdateCheckProtocol.check("1.0.7",h.adapter,{0L},{}) as OriginalUpdateCheckProtocol.Result.Verified
        assertEquals("v1.0.10",checked.descriptor.tag)
        assertEquals(hash,checked.descriptor.apk.sha256)
        assertEquals(listOf("$api/latest","$api/assets/33",cdn),h.urls)
        assertEquals(1,latest.inputCloses);assertEquals(1,latest.disconnects)
        assertEquals(0,first.inputOpens);assertEquals(1,first.disconnects)
        assertEquals(1,final.inputCloses);assertEquals(1,final.disconnects)
        assertTrue(h.queue.isEmpty())
    }

    @Test fun malformedOrOverLimitHeadersDisconnectBeforeAnyBody() {
        val cases=listOf<List<Pair<String?,String?>>>(
            List(129) { "X-Test" to "A" },
            listOf("X-Test" to null),
            listOf(null to "A"),
            listOf("Bad Name" to "A"),
            listOf("X-Test" to "a\nb"),
            listOf("X-Test" to "a".repeat(8193)),
        )
        for(headers in cases) {
            val h=Harness();val conn=h.response("$api/latest",headers=headers)
            refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
            assertEquals(0,conn.inputOpens)
            assertEquals(1,conn.disconnects)
            assertEquals(0,h.uncertain)
        }
        val h=Harness()
        refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Checksum(-1L,"1.0.7"),1000) }
        assertTrue(h.urls.isEmpty())
    }

    @Test fun selectedApkExactRedirectClosesBeforeOneFollowAndNoSecondClaim() {
        val (ticket,req)=selection();val h=Harness()
        val first=h.response(req.canonicalApiUrl,302,listOf("Location" to cdn))
        val second=h.response(cdn,200,listOf("Content-Length" to "4","Content-Encoding" to "identity"))
        val source=h.adapter.artifactSource(ticket)
        val input=source.openSelectedApk(req)
        assertEquals(listOf(req.canonicalApiUrl,cdn),h.urls)
        assertEquals(listOf("factory","status","disconnect","factory","status"),h.events)
        val output=ByteArray(4)
        assertEquals(4,input.read(output,0,4));assertArrayEquals(bytes,output)
        assertEquals(-1,input.read(output,0,4))
        input.close();input.close()
        assertEquals(0,first.inputOpens);assertEquals(1,first.disconnects)
        assertEquals(1,second.inputOpens);assertEquals(1,second.inputCloses);assertEquals(1,second.disconnects)
        refuses { source.openSelectedApk(req) }
        assertEquals(2,h.urls.size)
    }

    @Test fun rejectsForeignAssetAndUnsupportedRedirectAndDuplicateFraming() {
        val (ticket,req)=selection()
        val forged=OriginalPrivateApkStage.SelectedApk(req.releaseId,999L,"$api/assets/999",
            req.versionName,req.bytes,req.sha256)
        val invalid=Harness()
        refuses { invalid.adapter.artifactSource(ticket).openSelectedApk(forged) }
        assertTrue(invalid.urls.isEmpty())
        val rejected=listOf(
            listOf("Location" to "https://evil.invalid/a"),
            listOf("Location" to cdn,"Location" to cdn),
            listOf("Location" to cdn.replace("opaque","bad%00")),
        )
        for(headers in rejected) {
            val h=Harness();val f=h.response(req.canonicalApiUrl,302,headers)
            refuses { h.adapter.artifactSource(ticket).openSelectedApk(req) }
            assertEquals(1,h.urls.size);assertEquals(1,f.disconnects);assertEquals(0,f.inputOpens)
        }
        val h=Harness();val first=h.response(req.canonicalApiUrl,302,listOf("Location" to cdn))
        val second=h.response(cdn,302,listOf("Location" to cdn))
        refuses { h.adapter.artifactSource(ticket).openSelectedApk(req) }
        assertEquals(2,h.urls.size);assertEquals(1,first.disconnects);assertEquals(1,second.disconnects)
        assertEquals(0,first.inputOpens+second.inputOpens)
        for(headers in listOf(listOf("Content-Length" to "4","Content-Length" to "4"),
            listOf("Transfer-Encoding" to "chunked"),listOf("Content-Encoding" to "gzip"),
            listOf("Content-Length" to "5"),listOf("Content-Range" to "bytes 0-3/4"))) {
            val bad=Harness();val f=bad.response(req.canonicalApiUrl,200,headers)
            refuses { bad.adapter.artifactSource(ticket).openSelectedApk(req) }
            assertEquals(0,f.inputOpens);assertEquals(1,f.disconnects)
        }
    }

    @Test fun revokeAfterAcquiredConnectionAndBodyStillClosesExactResources() {
        val h=Harness();val f=h.response("$api/latest");h.onOpen={h.live=false}
        try { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000);fail("revoked") }
        catch (_: CancellationException) { }
        assertEquals(0,f.statusReads);assertEquals(1,f.disconnects);assertEquals(0,h.uncertain)

        val h2=Harness();val f2=h2.response("$api/latest")
        val r=h2.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000)
        f2.inputHook={h2.live=false}
        try { r.read(ByteArray(4),0,4,1000);fail("revoked") } catch (_: CancellationException) { }
        try { r.close();fail("revoked after cleanup") } catch (_: CancellationException) { }
        r.close()
        assertEquals(1,f2.inputOpens);assertEquals(1,f2.inputCloses);assertEquals(1,f2.disconnects)
        assertEquals(0,h2.uncertain)
    }

    @Test fun physicalCloseFailureQuarantinesBeforeAnyNewOpenAndPreservesFatalPriority() {
        val h=Harness();val f=h.response("$api/latest")
        val r=h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000)
        assertEquals(4,r.read(ByteArray(4),0,4,1000))
        f.closeFailure=IOException("synthetic raw close detail")
        f.disconnectFailure=AssertionError("synthetic fatal disconnect")
        try { r.close();fail("fatal disconnect swallowed") }
        catch (e: AssertionError) { assertEquals("synthetic fatal disconnect",e.message) }
        r.close()
        assertEquals(1,f.inputCloses);assertEquals(1,f.disconnects);assertEquals(1,h.uncertain)
        assertFalse(h.adapter.physicallyIdle())
        val next=h.response("$api/latest")
        refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
        assertEquals(0,next.statusReads);assertEquals(1,h.urls.size)
        assertEquals(listOf("input-close","disconnect","quarantine"),h.events.takeLast(3))
    }

    @Test fun concurrentAdmissionCannotCrossPhysicalCloseIntoQuarantine() {
        val h=Harness();val f=h.response("$api/latest")
        val response=h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000)
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        f.disconnectHook={entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS))}
        f.disconnectFailure=IOException("fixture close uncertainty")
        val result=AtomicReference<Throwable?>()
        val closer=Thread {
            try { response.close() } catch (t:Throwable) { result.set(t) }
        }
        closer.start()
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            // Active close still owns the sole admission state.
            refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
            assertEquals(1,h.urls.size)
        } finally { release.countDown();closer.join(5000) }
        assertFalse(closer.isAlive);assertTrue(result.get() is IOException)
        assertEquals(1,h.uncertain)
        // Exact atomic state must be Quarantined, never Idle after failing close.
        refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
        assertEquals(1,h.urls.size);assertEquals(1,f.disconnects)
        assertFalse(h.adapter.physicallyIdle())
    }

    @Test fun duplicateCloseCannotDisconnectTwiceOrReleaseLaterExactLease() {
        for (apk in listOf(false,true)) {
            val h=Harness()
            val close: () -> Unit
            val f: FakeConnection
            if (apk) {
                val (ticket,req)=selection()
                f=h.response(req.canonicalApiUrl)
                val input=h.adapter.artifactSource(ticket).openSelectedApk(req)
                close={input.close()}
            } else {
                f=h.response("$api/latest")
                val response=h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000)
                close={response.close()}
            }
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            f.disconnectHook={entered.countDown();assertTrue(release.await(5,TimeUnit.SECONDS))}
            val failure=AtomicReference<Throwable?>()
            val first=Thread { try { close() } catch(t:Throwable) { failure.set(t) } }
            first.start()
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                close() // racing duplicate does not touch the connection
                assertEquals(1,f.disconnects)
                refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
                assertEquals(1,h.urls.size)
            } finally { release.countDown();first.join(5000) }
            assertFalse(first.isAlive);assertNull(failure.get())
            val next=h.response("$api/latest")
            val current=h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000)
            close() // stale close must not release exact newer lease
            refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
            assertEquals(2,h.urls.size);assertEquals(1,f.disconnects)
            current.close()
            assertEquals(1,next.disconnects);assertEquals(0,h.uncertain)
        }
    }

    @Test fun failedStatusDisconnectsOnceAndFailureCloseIsSticky() {
        val h=Harness();val f=h.response("$api/latest")
        f.statusFailure=IOException("raw URL must not escape")
        f.disconnectFailure=IOException("synthetic disconnect uncertainty")
        try { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000);fail("expected refusal") }
        catch (e: IOException) { assertEquals("Original update transport unavailable",e.message); assertNull(e.cause) }
        assertEquals(1,f.disconnects);assertEquals(1,h.uncertain)
        refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
        assertEquals(1,h.urls.size)
    }

    @Test fun apkDeadlineAndLiveResponseRejectNewConnectionsWithoutRetry() {
        val (ticket,req)=selection();val h=Harness();val f=h.response(req.canonicalApiUrl)
        val input=h.adapter.artifactSource(ticket).openSelectedApk(req)
        refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
        assertEquals(1,h.urls.size)
        h.now=300_000_000_000L
        refuses { input.read(ByteArray(4),0,4) }
        input.close()
        assertEquals(0,f.inputOpens);assertEquals(1,f.disconnects);assertEquals(0,h.uncertain)
    }

    @Test fun reuseOfAlreadyDisconnectedConnectionIsRefusedWithoutSecondClose() {
        val h=Harness();val f=h.response("$api/latest")
        h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000).close()
        h.queue.addLast(f)
        refuses { h.adapter.open(OriginalUpdateCheckProtocol.Request.Latest("1.0.7"),1000) }
        assertEquals(1,f.statusReads);assertEquals(1,f.disconnects);assertEquals(0,f.inputOpens)
    }
}
