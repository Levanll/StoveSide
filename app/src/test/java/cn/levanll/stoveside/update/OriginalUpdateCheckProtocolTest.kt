package cn.levanll.stoveside.update

import cn.levanll.stoveside.update.OriginalUpdateCheckProtocol.Failure
import cn.levanll.stoveside.update.OriginalUpdateCheckProtocol.Request
import cn.levanll.stoveside.update.OriginalUpdateCheckProtocol.Response
import cn.levanll.stoveside.update.OriginalUpdateCheckProtocol.Result
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class OriginalUpdateCheckProtocolTest {
    private val api = "https://api.github.com/repos/Levanll/StoveSide/releases"
    private val web = "https://github.com/Levanll/StoveSide/releases"
    private val apkDigest = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"
    private val name = "StoveSide-1.0.7.apk"
    private val checkBytes = "$apkDigest  $name\r\n".toByteArray()
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun metadata(sum: ByteArray = checkBytes): ByteArray {
        fun asset(id: Long, name: String, size: Long, sha: String) =
            """{"id":$id,"name":"$name","state":"uploaded","size":$size,"digest":"sha256:$sha","url":"$api/assets/$id","browser_download_url":"$web/download/v1.0.7/$name"}"""
        val apk = asset(22,name,10086416,apkDigest)
        val checksum = asset(33,"SHA256SUMS",sum.size.toLong(),digest(sum))
        return """{"id":11,"tag_name":"v1.0.7","draft":false,"prerelease":false,"url":"$api/11","html_url":"$web/tag/v1.0.7","assets_url":"$api/11/assets","body":"Synthetic notes","assets":[$apk,$checksum]}""".toByteArray()
    }

    private class FakeResponse(
        private val data: ByteArray,
        override val status: Int = 200,
        override val headers: List<Pair<String,String>> = emptyList(),
        private val chunk: Int = 8192,
        private val beforeRead: (() -> Unit)? = null,
        private val onClose: (() -> Unit)? = null,
        private val zero: Boolean = false,
        private val readFailure: Boolean = false,
        private val closeFailure: Boolean = false,
    ) : Response {
        var at = 0
        var reads = 0
        var closes = 0
        var requested = 0
        override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Int): Int {
            assertTrue(timeoutMillis in 1..10000)
            assertTrue(length in 1..8192)
            reads++
            requested += length
            beforeRead?.invoke()
            if (readFailure) throw IOException("synthetic")
            if (zero) return 0
            if (at == data.size) return -1
            val n = minOf(length,chunk,data.size-at)
            data.copyInto(buffer,offset,at,at+n)
            at += n
            return n
        }
        override fun close() {
            closes++
            onClose?.invoke()
            if (closeFailure) throw IOException("synthetic close")
        }
    }

    private class Harness(vararg responses: FakeResponse) {
        val queue = ArrayDeque(responses.toList())
        val requests = ArrayList<Request>()
        val timeouts = ArrayList<Int>()
        var now = 0L
        val transport = OriginalUpdateCheckProtocol.Transport { req,timeout ->
            assertTrue(timeout in 1..10000)
            requests.add(req)
            timeouts.add(timeout)
            check(queue.isNotEmpty()) { "Unexpected extra request" }
            queue.removeFirst()
        }
        fun run(version: String = "1.0.6", checkpoint: () -> Unit = {}) =
            OriginalUpdateCheckProtocol.check(version, transport, { now }, checkpoint)
    }

    @Test fun exactNewerRequestsAndVerifiedChecksumAfterClose() {
        val latest = FakeResponse(metadata(), chunk=7)
        val checksum = FakeResponse(checkBytes, headers=listOf("content-length" to checkBytes.size.toString(),
            "CONTENT-ENCODING" to "identity"),chunk=3)
        val h = Harness(latest,checksum)
        val result = h.run() as Result.Verified
        assertEquals("v1.0.7",result.descriptor.tag)
        assertEquals(33L,result.descriptor.checksum.id)
        assertEquals(listOf("$api/latest","$api/assets/33"),h.requests.map{it.url})
        assertEquals(listOf("application/vnd.github+json","application/octet-stream"),h.requests.map{it.accept})
        assertEquals(listOf("StoveSide/1.0.6","StoveSide/1.0.6"),h.requests.map{it.userAgent})
        assertEquals(listOf("identity","identity"),h.requests.map{it.acceptEncoding})
        assertEquals(1,latest.closes); assertEquals(1,checksum.closes)
        assertEquals(checkBytes.size,checksum.at)
        assertTrue(h.queue.isEmpty())
    }

    @Test fun equalOlderInvalidLocalAndBadMetadataNoChecksum() {
        for ((version, expected) in listOf("1.0.7" to Result.UpToDate,"1.0.10" to Result.NoNewerRelease)) {
            val r = FakeResponse(metadata())
            val h = Harness(r)
            assertEquals(expected,h.run(version))
            assertEquals(1,h.requests.size); assertEquals(1,r.closes)
        }
        for (version in listOf("v1.0.6","01.0.6","1.0","1.0.6-beta","2147483648.0.0"," 1.0.6")) {
            val h = Harness()
            assertEquals(Result.Failed(Failure.InvalidLocalVersion),h.run(version))
            assertTrue(h.requests.isEmpty())
        }
        val malformed = FakeResponse("{}".toByteArray())
        val h = Harness(malformed)
        assertEquals(Result.Failed(Failure.InvalidMetadata), h.run())
        assertEquals(1,h.requests.size); assertEquals(1,malformed.closes)
    }

    @Test fun statusRedirectAndHeadersFailBeforeRead() {
        val bad = listOf(
            FakeResponse(metadata(),status=302,headers=listOf("Location" to "https://example.invalid/a")) to Failure.UnsupportedRedirect,
            FakeResponse(metadata(),status=404) to Failure.HttpStatus,
            FakeResponse(metadata(),headers=listOf("Content-Length" to "1","content-length" to "1")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Length" to "001")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Length" to "-1")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Length" to "1048577")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Encoding" to "gzip")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Encoding" to "identity","content-encoding" to "identity")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Length" to "1, 1")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Transfer-Encoding" to "chunked")) to Failure.InvalidHeaders,
            FakeResponse(metadata(),headers=listOf("Content-Type" to "text/plain\r\nX: injected")) to Failure.InvalidHeaders
        )
        for ((r, reason) in bad) {
            val h = Harness(r)
            assertEquals(Result.Failed(reason),h.run())
            assertEquals(0,r.reads); assertEquals(1,r.closes); assertEquals(1,h.requests.size)
        }
        val latest=FakeResponse(metadata())
        val redirect=FakeResponse(checkBytes,status=302,headers=listOf("Location" to "https://example.invalid/asset"))
        val h=Harness(latest,redirect)
        assertEquals(Result.Failed(Failure.UnsupportedRedirect),h.run())
        assertEquals(2,h.requests.size); assertEquals(0,redirect.reads); assertEquals(1,redirect.closes)
    }

    @Test fun exactBodyBudgetSentinelAndTruncation() {
        val huge=FakeResponse(ByteArray(OriginalReleaseMetadata.MAX_REST_BYTES+50),chunk=4096)
        val h=Harness(huge)
        assertEquals(Result.Failed(Failure.BodyLimit),h.run())
        assertEquals(OriginalReleaseMetadata.MAX_REST_BYTES+1,huge.at)
        assertEquals(1,huge.closes); assertEquals(1,h.requests.size)
        val good=metadata()
        val exact=good + ByteArray(OriginalReleaseMetadata.MAX_REST_BYTES-good.size){0x20}
        val bounded=FakeResponse(exact)
        val same=Harness(bounded)
        assertEquals(Result.UpToDate,same.run("1.0.7"))
        assertEquals(OriginalReleaseMetadata.MAX_REST_BYTES,bounded.at)
        val truncated=FakeResponse(good,headers=listOf("Content-Length" to (good.size+1).toString()))
        val tr=Harness(truncated)
        assertEquals(Result.Failed(Failure.InvalidHeaders),tr.run())
        assertEquals(1,truncated.closes)
        val trailing=FakeResponse(checkBytes+byteArrayOf(10))
        val extra=Harness(FakeResponse(metadata()),trailing)
        assertEquals(Result.Failed(Failure.BodyLimit),extra.run())
        assertEquals(checkBytes.size+1,trailing.at)
        assertEquals(1,trailing.closes)
        val short=FakeResponse(checkBytes.copyOf(checkBytes.size-1))
        assertEquals(Result.Failed(Failure.InvalidHeaders),Harness(FakeResponse(metadata()),short).run())
        val wrongLength=FakeResponse(checkBytes,headers=listOf("Content-Length" to (checkBytes.size+1).toString()))
        assertEquals(Result.Failed(Failure.InvalidHeaders),Harness(FakeResponse(metadata()),wrongLength).run())
        assertEquals(0,wrongLength.reads)
    }

    @Test fun digestAndExactLineFailures() {
        val mutated=checkBytes.copyOf().apply { this[0]='a'.code.toByte() }
        val invalid=FakeResponse(mutated)
        assertEquals(Result.Failed(Failure.InvalidChecksum),Harness(FakeResponse(metadata()),invalid).run())
        assertEquals(1,invalid.closes)
        val invalidLine="$apkDigest *$name\n".toByteArray()
        // Even with REST matching this alternate checksum format, it is not accepted.
        assertEquals(Result.Failed(Failure.InvalidChecksum),
            Harness(FakeResponse(metadata(invalidLine)),FakeResponse(invalidLine)).run())
    }

    @Test fun closeIoZeroAndDeadlineNeverPublish() {
        for (r in listOf(FakeResponse(metadata(),zero=true),FakeResponse(metadata(),readFailure=true),FakeResponse(metadata(),closeFailure=true))) {
            val h=Harness(r)
            assertEquals(Result.Failed(Failure.Transport),h.run())
            assertEquals(1,r.closes); assertEquals(1,h.requests.size)
        }
        lateinit var h: Harness
        val slow=FakeResponse(metadata(),beforeRead={h.now=30_000_000_000L})
        h=Harness(slow)
        assertEquals(Result.Failed(Failure.Deadline),h.run())
        assertEquals(1,slow.closes); assertEquals(1,h.requests.size)
        lateinit var ch: Harness
        val slowClose=FakeResponse(metadata(),onClose={ch.now=30_000_000_000L})
        ch=Harness(slowClose)
        assertEquals(Result.Failed(Failure.Deadline),ch.run())
        assertEquals(1,slowClose.closes); assertEquals(1,ch.requests.size)
    }

    @Test fun exactOwnerInvalidatedDuringReadAndCloseRetainsUntilActualCompletion() {
        val owner=OriginalUpdateCheckOwner {}
        val a=checkNotNull(owner.begin())
        assertNull(owner.begin())
        val r=FakeResponse(metadata(),beforeRead={
            owner.invalidate()
            assertNull(owner.visible)
            assertNull(owner.begin())
        })
        val h=Harness(r)
        try {
            h.run(checkpoint=a::checkpoint)
            fail("Expected cancellation")
        } catch (_: CancellationException) { }
        assertEquals(1,r.closes)
        assertNull(owner.begin()) // cancel request is not actual completion
        assertFalse(owner.complete(a,Result.UpToDate))
        val b=checkNotNull(owner.begin())
        assertFalse(owner.complete(a,Result.UpToDate))
        assertNull(owner.begin())
        val closing=FakeResponse(metadata(),onClose={
            owner.invalidate()
            assertNull(owner.begin())
        })
        val closeHarness=Harness(closing)
        try {
            closeHarness.run(checkpoint=b::checkpoint)
            fail("Expected close-boundary cancellation")
        } catch (_: CancellationException) { }
        assertEquals(1,closing.closes)
        assertFalse(owner.complete(b,Result.UpToDate))
        val c=checkNotNull(owner.begin())
        val success=Harness(FakeResponse(metadata()),FakeResponse(checkBytes)).run(checkpoint=c::checkpoint)
        assertTrue(success is Result.Verified)
        assertTrue(owner.complete(c,success))
        assertSame(success,owner.visible)
        assertFalse(owner.complete(c,Result.UpToDate))
        assertSame(success,owner.visible)
        val d=checkNotNull(owner.begin())
        assertNull(owner.visible)
        val foreign=checkNotNull(OriginalUpdateCheckOwner {}.begin())
        assertFalse(owner.complete(foreign,Result.UpToDate))
        assertNull(owner.begin())
        assertTrue(owner.complete(d,Result.UpToDate))
        assertSame(Result.UpToDate,owner.visible)
    }

    @Test fun openIoAndCancellationDoNotCreateFurtherRequests() {
        var opens=0
        val failing=OriginalUpdateCheckProtocol.Transport { _,_ -> opens++; throw IOException("synthetic open") }
        assertEquals(Result.Failed(Failure.Transport),OriginalUpdateCheckProtocol.check("1.0.6",failing,{0L},{}))
        assertEquals(1,opens)
        try {
            OriginalUpdateCheckProtocol.check("1.0.6",failing,{0L},{throw CancellationException("stale")})
            fail("Expected before-open cancellation")
        } catch (_: CancellationException) { }
        assertEquals(1,opens)

        val r=FakeResponse(metadata(),readFailure=true,onClose={throw CancellationException("close canceled")})
        val h=Harness(r)
        try { h.run(); fail("Expected close cancellation") } catch (_: CancellationException) { }
        assertEquals(1,r.closes)
        assertEquals(1,h.requests.size)
    }

    @Test fun headerIteratorBoundsGrowthLiesThrowsAndExactClose() {
        val entry = "X-Synthetic" to "ok"
        val actual = List(129) { entry }
        var nextCalls = 0
        val growing = object : List<Pair<String,String>> by actual {
            override val size: Int get() = 128
            override fun iterator(): Iterator<Pair<String,String>> {
                val i = actual.iterator()
                return object : Iterator<Pair<String,String>> {
                    override fun hasNext() = i.hasNext()
                    override fun next(): Pair<String,String> { nextCalls++; return i.next() }
                }
            }
        }
        val earlyEnd = object : List<Pair<String,String>> by listOf(entry) {
            override val size = 2
        }
        val throwIterator = object : List<Pair<String,String>> by listOf(entry) {
            override fun iterator(): Iterator<Pair<String,String>> = throw IllegalStateException("synthetic iterator")
        }
        val throwNext = object : List<Pair<String,String>> by listOf(entry) {
            override fun iterator() = object : Iterator<Pair<String,String>> {
                override fun hasNext() = true
                override fun next(): Pair<String,String> = throw IllegalStateException("synthetic next")
            }
        }
        val throwHasNext = object : List<Pair<String,String>> by listOf(entry) {
            override fun iterator() = object : Iterator<Pair<String,String>> {
                override fun hasNext(): Boolean = throw IllegalStateException("synthetic hasNext")
                override fun next() = entry
            }
        }
        var sizeCalls=0
        val changedCount = object : List<Pair<String,String>> by listOf(entry) {
            override val size: Int get() = if (++sizeCalls == 1) 1 else 2
            override fun iterator() = listOf(entry).iterator()
        }
        for (headers in listOf(growing,earlyEnd,throwIterator,throwNext,throwHasNext,changedCount)) {
            val r=FakeResponse(metadata(),headers=headers)
            val h=Harness(r)
            assertEquals(Result.Failed(Failure.InvalidHeaders),h.run())
            assertEquals(0,r.reads); assertEquals(1,r.closes); assertEquals(1,h.requests.size)
        }
        assertEquals(128,nextCalls)
        val good=FakeResponse(metadata(),headers=List(128){entry})
        assertEquals(Result.UpToDate,Harness(good).run("1.0.7"))
        assertEquals(1,good.closes)
        val owner=OriginalUpdateCheckOwner {}
        val token=checkNotNull(owner.begin())
        val staleHeader=object : List<Pair<String,String>> by listOf(entry) {
            override fun iterator() = object : Iterator<Pair<String,String>> {
                var consumed=false
                override fun hasNext() = !consumed
                override fun next(): Pair<String,String> { consumed=true; owner.invalidate(); return entry }
            }
        }
        val stale=FakeResponse(metadata(),headers=staleHeader)
        try { Harness(stale).run(checkpoint=token::checkpoint); fail("Expected header cancellation") }
        catch (_: CancellationException) { }
        assertEquals(0,stale.reads); assertEquals(1,stale.closes)
        assertFalse(owner.complete(token,Result.UpToDate))
    }

    @Test fun fatalCloseIsTerminalEvenWithOrdinaryFailureOrCancellation() {
        for (status in listOf(200,404)) {
            val fatal=AssertionError("synthetic fatal close")
            val r=FakeResponse(metadata(),status=status,readFailure=true,onClose={throw fatal})
            val h=Harness(r)
            try { h.run(); fail("Expected fatal close") } catch (e: AssertionError) { assertSame(fatal,e) }
            assertEquals(1,r.closes); assertEquals(1,h.requests.size)
            assertEquals(1,fatal.suppressed.size)
        }
        val readFatal=AssertionError("synthetic fatal read")
        val cancel=CancellationException("synthetic cancellation close")
        val r=FakeResponse(metadata(),beforeRead={throw readFatal},onClose={throw cancel})
        val h=Harness(r)
        try { h.run(); fail("Expected primary fatal") } catch (e: AssertionError) { assertSame(readFatal,e) }
        assertEquals(listOf(cancel),readFatal.suppressed.toList())
        assertEquals(1,r.closes)
        val primaryCancel=CancellationException("synthetic cancelled read")
        val closeFatal=AssertionError("synthetic fatal close after cancellation")
        val canceled=FakeResponse(metadata(),beforeRead={throw primaryCancel},onClose={throw closeFatal})
        try { Harness(canceled).run(); fail("Expected close fatal") } catch (e: AssertionError) { assertSame(closeFatal,e) }
        assertEquals(listOf(primaryCancel),closeFatal.suppressed.toList())
        assertEquals(1,canceled.closes)
    }

    private val cdn = "https://release-assets.githubusercontent.com"
    private val cdnPath = "/github-production-release-asset/1454296509/01234567-89ab-cdef-0123-456789abcdef"
    // Entirely synthetic opaque query, not a fetched signed Location.
    private val redirectUrl = "$cdn$cdnPath?synthetic=a%2Fb%3D&x=1+2"

    @Test fun onlyExactChecksum302FollowsAfterCloseWithSameBudget() {
        lateinit var h: Harness
        val latest=FakeResponse(metadata(),onClose={h.now=13_000_000_000L})
        val redirect=FakeResponse(byteArrayOf(1,2,3),status=302,headers=listOf("lOcAtIoN" to redirectUrl),
            onClose={
                assertEquals(2,h.requests.size)
                h.now=25_000_000_000L
            })
        val final=FakeResponse(checkBytes,beforeRead={
            assertEquals(1,latest.closes)
            assertEquals(1,redirect.closes)
            assertEquals(3,h.requests.size)
        })
        h=Harness(latest,redirect,final)
        val result=h.run()
        assertTrue(result is Result.Verified)
        assertEquals(listOf("$api/latest","$api/assets/33",redirectUrl),h.requests.map{it.url})
        assertEquals(listOf("application/vnd.github+json","application/octet-stream","application/octet-stream"),h.requests.map{it.accept})
        assertEquals(listOf("identity","identity","identity"),h.requests.map{it.acceptEncoding})
        assertEquals(listOf("StoveSide/1.0.6","StoveSide/1.0.6","StoveSide/1.0.6"),h.requests.map{it.userAgent})
        assertEquals(listOf(10000,10000,5000),h.timeouts)
        assertEquals(0,redirect.reads)
        assertEquals(1,latest.closes); assertEquals(1,redirect.closes); assertEquals(1,final.closes)
        assertTrue(h.queue.isEmpty())
    }

    @Test fun strictRedirectEligibilityAndOpaqueQuerySyntax() {
        val invalid=listOf(
            "http://release-assets.githubusercontent.com$cdnPath?x=1",
            "HTTPS://release-assets.githubusercontent.com$cdnPath?x=1",
            "https://Release-assets.githubusercontent.com$cdnPath?x=1",
            "https://release-assets.githubusercontent.com.$cdnPath?x=1",
            "https://release-assets.githubusercontent.com:443$cdnPath?x=1",
            "https://user@release-assets.githubusercontent.com$cdnPath?x=1",
            "https://release-assets.githubusercontent.com@example.invalid$cdnPath?x=1",
            "https://release-assets.githubusercontent.com.example.invalid$cdnPath?x=1",
            "https://objects.githubusercontent.com$cdnPath?x=1",
            "https://127.0.0.1$cdnPath?x=1",
            "//$cdnPath?x=1",
            "$cdn$cdnPath",
            "$cdn$cdnPath?",
            "$cdn$cdnPath?x=1#fragment",
            "$cdn$cdnPath?x=%",
            "$cdn$cdnPath?x=%0d",
            "$cdn$cdnPath?x=%00",
            "$cdn$cdnPath?x=%7F",
            "$cdn$cdnPath?x=%5c",
            "$cdn$cdnPath?x=\\",
            "$cdn$cdnPath?x=中",
            "$cdn$cdnPath?x=a b",
            "$cdn$cdnPath?x=\t",
            redirectUrl.replace("1454296509","1454296510"),
            redirectUrl.replace("/github-production-release-asset/","/github-production-release-asset-extra/"),
            redirectUrl.replace("/1454296509/","/1454296509/../1454296509/"),
            redirectUrl.replace("01234567","%30%31%32%33%34%35%36%37"),
            redirectUrl.replace("89ab","89AB"),
        )
        for ((index,url) in invalid.withIndex()) {
            val r=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to url))
            val h=Harness(FakeResponse(metadata()),r)
            assertEquals("invalid redirect index $index",Result.Failed(Failure.UnsupportedRedirect),h.run())
            assertEquals(2,h.requests.size); assertEquals(0,r.reads); assertEquals(1,r.closes)
        }
        val missing=FakeResponse(byteArrayOf(0),status=302)
        assertEquals(Result.Failed(Failure.UnsupportedRedirect),Harness(FakeResponse(metadata()),missing).run())
        assertEquals(0,missing.reads); assertEquals(1,missing.closes)
        val atCap=redirectUrl+"a".repeat(8192-redirectUrl.length)
        val capped=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to atCap))
        val capHarness=Harness(FakeResponse(metadata()),capped,FakeResponse(checkBytes))
        assertTrue(capHarness.run() is Result.Verified)
        assertEquals(atCap,capHarness.requests.last().url)
        assertEquals(0,capped.reads); assertEquals(1,capped.closes)
        val oversized=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to (atCap+"a")))
        assertEquals(Result.Failed(Failure.InvalidHeaders),Harness(FakeResponse(metadata()),oversized).run())
        assertEquals(0,oversized.reads); assertEquals(1,oversized.closes)
        val duplicate=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl,"location" to redirectUrl))
        assertEquals(Result.Failed(Failure.InvalidHeaders),Harness(FakeResponse(metadata()),duplicate).run())
        assertEquals(0,duplicate.reads); assertEquals(1,duplicate.closes)
        val control=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to (redirectUrl+"\r\nX:evil")))
        assertEquals(Result.Failed(Failure.InvalidHeaders),Harness(FakeResponse(metadata()),control).run())
        assertEquals(0,control.reads); assertEquals(1,control.closes)
    }

    @Test fun redirectHeaderCollectionIsBoundedAndNoBodyOrFollowOnMalformed() {
        val entry="X-Synthetic" to "ok"
        val actual=listOf("Location" to redirectUrl)+List(128){entry}
        var count=0
        val growing=object : List<Pair<String,String>> by actual {
            override val size=128
            override fun iterator(): Iterator<Pair<String,String>> {
                val i=actual.iterator()
                return object : Iterator<Pair<String,String>> {
                    override fun hasNext()=i.hasNext()
                    override fun next(): Pair<String,String> { count++; return i.next() }
                }
            }
        }
        val lying=FakeResponse(byteArrayOf(0),status=302,headers=growing)
        val h=Harness(FakeResponse(metadata()),lying)
        assertEquals(Result.Failed(Failure.InvalidHeaders),h.run())
        assertEquals(128,count); assertEquals(2,h.requests.size)
        assertEquals(0,lying.reads); assertEquals(1,lying.closes)
        val throws=object : List<Pair<String,String>> by listOf("Location" to redirectUrl) {
            override fun iterator(): Iterator<Pair<String,String>> = throw IllegalStateException("synthetic iterator")
        }
        val broken=FakeResponse(byteArrayOf(0),status=302,headers=throws)
        assertEquals(Result.Failed(Failure.InvalidHeaders),Harness(FakeResponse(metadata()),broken).run())
        assertEquals(0,broken.reads); assertEquals(1,broken.closes)
    }

    @Test fun latestRedirectOtherStatusSecondRedirectAndBadChecksumRemainClosed() {
        val first=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl))
        val latest=Harness(first)
        assertEquals(Result.Failed(Failure.UnsupportedRedirect),latest.run())
        assertEquals(1,latest.requests.size); assertEquals(0,first.reads); assertEquals(1,first.closes)
        for (status in listOf(301,303,307,308)) {
            val r=FakeResponse(byteArrayOf(0),status=status,headers=listOf("Location" to redirectUrl))
            val h=Harness(FakeResponse(metadata()),r)
            assertEquals(Result.Failed(Failure.UnsupportedRedirect),h.run())
            assertEquals(2,h.requests.size); assertEquals(0,r.reads); assertEquals(1,r.closes)
        }
        fun redirect()=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl))
        val second=redirect()
        val loop=Harness(FakeResponse(metadata()),redirect(),second)
        assertEquals(Result.Failed(Failure.UnsupportedRedirect),loop.run())
        assertEquals(3,loop.requests.size); assertEquals(0,second.reads); assertEquals(1,second.closes)
        val error=FakeResponse(byteArrayOf(0),status=404)
        assertEquals(Result.Failed(Failure.HttpStatus),Harness(FakeResponse(metadata()),redirect(),error).run())
        assertEquals(0,error.reads); assertEquals(1,error.closes)
        val bad=FakeResponse(checkBytes.copyOf().apply { this[0]='a'.code.toByte() })
        assertEquals(Result.Failed(Failure.InvalidChecksum),Harness(FakeResponse(metadata()),redirect(),bad).run())
        assertEquals(1,bad.closes)
        val extra=FakeResponse(checkBytes+byteArrayOf(10))
        assertEquals(Result.Failed(Failure.BodyLimit),Harness(FakeResponse(metadata()),redirect(),extra).run())
        assertEquals(checkBytes.size+1,extra.at); assertEquals(1,extra.closes)
    }

    @Test fun redirectCloseFailureDeadlineAndStaleOwnerNeverOpenCdn() {
        val closeFail=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl),closeFailure=true)
        val failed=Harness(FakeResponse(metadata()),closeFail)
        assertEquals(Result.Failed(Failure.Transport),failed.run())
        assertEquals(2,failed.requests.size); assertEquals(0,closeFail.reads); assertEquals(1,closeFail.closes)
        lateinit var expired: Harness
        val late=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl),
            onClose={expired.now=30_000_000_000L})
        expired=Harness(FakeResponse(metadata()),late)
        assertEquals(Result.Failed(Failure.Deadline),expired.run())
        assertEquals(2,expired.requests.size); assertEquals(1,late.closes)
        val owner=OriginalUpdateCheckOwner {}
        val ticket=checkNotNull(owner.begin())
        val stale=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl),
            onClose={owner.invalidate(); assertNull(owner.begin())})
        val h=Harness(FakeResponse(metadata()),stale)
        try { h.run(checkpoint=ticket::checkpoint); fail("Expected redirect close cancellation") }
        catch (_: CancellationException) { }
        assertEquals(2,h.requests.size); assertEquals(1,stale.closes)
        assertNull(owner.begin())
        assertFalse(owner.complete(ticket,Result.UpToDate))
        assertNull(owner.visible)
        val fatal=AssertionError("synthetic fatal close")
        val fatalR=FakeResponse(byteArrayOf(0),status=302,headers=listOf("Location" to redirectUrl),onClose={throw fatal})
        val fatalH=Harness(FakeResponse(metadata()),fatalR)
        try { fatalH.run(); fail("Expected fatal") } catch (e: AssertionError) { assertSame(fatal,e) }
        assertEquals(2,fatalH.requests.size); assertEquals(1,fatalR.closes)
    }

    @Test fun ownerTransitionsEnforceProvidedSerializedContext() {
        var allowed=true
        val owner=OriginalUpdateCheckOwner { check(allowed) }
        val ticket=checkNotNull(owner.begin())
        allowed=false
        try { owner.invalidate(); fail("expected confinement rejection") } catch (_: IllegalStateException) { }
        ticket.checkpoint()
        try { owner.complete(ticket,Result.UpToDate); fail("expected confinement rejection") } catch (_: IllegalStateException) { }
        allowed=true
        assertTrue(owner.complete(ticket,Result.UpToDate))
        assertSame(Result.UpToDate,owner.visible)
    }
}
