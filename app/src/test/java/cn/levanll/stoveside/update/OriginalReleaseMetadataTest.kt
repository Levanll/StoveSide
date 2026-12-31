package cn.levanll.stoveside.update

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class OriginalReleaseMetadataTest {
    private val api = "https://api.github.com/repos/Levanll/StoveSide/releases"
    private val web = "https://github.com/Levanll/StoveSide/releases"
    private val apkDigest = "d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d"
    private val oldSumDigest = "e19221baa02fe5663b14b51cd4e5a832304d4b611c5a81467649d2d4a1b6f623"
    private val name = "StoveSide-1.0.7.apk"
    private val line = "$apkDigest  $name"
    private val oldBytes = "$line\r\n".toByteArray(StandardCharsets.US_ASCII)
    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun asset(id: Long, name: String, size: Long, digest: String) =
        """{"id":$id,"name":"$name","state":"uploaded","size":$size,"digest":"sha256:$digest","url":"$api/assets/$id","browser_download_url":"$web/download/v1.0.7/$name"}"""

    private fun json(sum: ByteArray = oldBytes): String {
        val apk = asset(779303248, name, 10086416, apkDigest)
        val checksum = asset(779303418, "SHA256SUMS", sum.size.toLong(), digest(sum))
        // Public metadata anchors with synthetic notes/unknown schema field; not a fetched response.
        return """{"id":454499384,"tag_name":"v1.0.7","draft":false,"prerelease":false,"url":"$api/454499384","html_url":"$web/tag/v1.0.7","assets_url":"$api/454499384/assets","body":"Synthetic \u4e2d \ud83d\ude00","assets":[$checksum,$apk],"unknown":{"array":[null,true,3.5e-4]}}"""
    }
    private fun parse(raw: String = json()) = OriginalReleaseMetadata.parse(raw.toByteArray(StandardCharsets.UTF_8))
    private fun denied(vararg documents: String) {
        for ((index, document) in documents.withIndex()) assertNull("invalid document index $index", parse(document))
    }

    @Test fun publicMetadataAnchorsAndLegacyChecksumBytes() {
        assertEquals(87, oldBytes.size)
        assertEquals(oldSumDigest, digest(oldBytes))
        val descriptor = checkNotNull(parse())
        assertEquals(454499384L, descriptor.id)
        assertEquals("v1.0.7", descriptor.tag)
        assertEquals("1.0.7", descriptor.versionName)
        assertEquals("Synthetic 中 😀", descriptor.notes)
        assertEquals(779303248L, descriptor.apk.id)
        assertEquals(10086416L, descriptor.apk.size)
        assertEquals(apkDigest, descriptor.apk.sha256)
        assertEquals("$web/download/v1.0.7/$name", descriptor.apk.browserUrl)
        assertEquals("$api/assets/779303248", descriptor.apk.apiUrl)
        assertEquals(779303418L, descriptor.checksum.id)
        assertEquals(87L, descriptor.checksum.size)
        assertEquals(oldSumDigest, descriptor.checksum.sha256)
        assertTrue(OriginalReleaseMetadata.checksumMatches(descriptor,oldBytes))
        val lf = "$line\n".toByteArray()
        assertTrue(OriginalReleaseMetadata.checksumMatches(checkNotNull(parse(json(lf))),lf))
    }

    @Test fun strictStableTagAndRequiredReleaseFields() {
        val j = json()
        denied(
            j.replace("v1.0.7","1.0.7"),
            j.replace("v1.0.7","v01.0.7"),
            j.replace("v1.0.7","v1.0.7-beta"),
            j.replace("v1.0.7","v1.0.2147483648"),
            j.replace("\"draft\":false","\"draft\":true"),
            j.replace("\"prerelease\":false","\"prerelease\":true"),
            j.replace("\"draft\":false","\"draft\":\"false\""),
            j.replace("\"draft\":false,",""),
            j.replace("\"body\":\"Synthetic \\u4e2d \\ud83d\\ude00\",",""),
            j.replace("\"body\":\"Synthetic \\u4e2d \\ud83d\\ude00\"","\"body\":7"),
            j.replace("\"id\":454499384","\"id\":-454499384"),
            j.replace("\"id\":454499384","\"id\":\"454499384\""),
            j.replace("\"id\":454499384","\"id\":454499384.0"),
            j.replace("\"id\":454499384","\"id\":9223372036854775808"),
            j.replace("\"url\":\"$api/454499384\"","\"url\":\"https://example.invalid/454499384\""),
            j.replace("$web/tag/v1.0.7","$web/tag/v1.0.7?x=1"),
            j.replace("$api/454499384/assets","$api/454499384/assets/")
        )
        assertNotNull(parse(j.replace("\"body\":\"Synthetic \\u4e2d \\ud83d\\ude00\"","\"body\":null")))
    }

    @Test fun exactTwoCanonicalAssetsAndUniqueTypedFields() {
        val j = json()
        denied(
            j.replace("SHA256SUMS","SHA256SUMS.txt"),
            j.replace(name,"StoveSide-1.0.7-other.apk"),
            j.replace("779303418","779303248"),
            j.replace("\"id\":779303248","\"id\":\"779303248\""),
            j.replace("\"id\":779303248","\"id\":0"),
            j.replace("\"id\":779303248","\"id\":779303248e0"),
            j.replace("\"size\":10086416","\"size\":\"10086416\""),
            j.replace("\"size\":10086416","\"size\":10086416.0"),
            j.replace("\"size\":10086416","\"size\":268435457"),
            j.replace("\"size\":87","\"size\":513"),
            j.replace("\"size\":87","\"size\":0"),
            j.replace("\"state\":\"uploaded\"","\"state\":\"new\""),
            j.replace("\"state\":\"uploaded\"","\"state\":true"),
            j.replace("sha256:$apkDigest","SHA256:$apkDigest"),
            j.replace("sha256:$apkDigest","sha256:${apkDigest.uppercase()}"),
            j.replace("\"sha256:$apkDigest\"","null"),
            j.replace("$api/assets/779303248","$api/assets/779303247"),
            j.replace("$web/download/v1.0.7/$name","$web/download/v1.0.7/$name?redirect=1"),
            j.replace("$web/download/v1.0.7/$name","https://github.com.example.invalid/Levanll/StoveSide/releases/download/v1.0.7/$name"),
            j.replace("$web/download/v1.0.7/$name","$web/download/v1.0.7/StoveSide%2D1.0.7.apk"),
            j.replace("\"assets\":[","\"assets\":[${asset(88,"other.txt",2,apkDigest)},")
        )
        val apk = asset(779303248,name,10086416,apkDigest)
        val sum = asset(779303418,"SHA256SUMS",87,oldSumDigest)
        denied(j.replace("[$sum,$apk]","[$apk]"), j.replace("[$sum,$apk]","[$apk,$apk]"))
        assertNotNull(parse(j.replace("[$sum,$apk]","[$apk,$sum]")))
    }

    @Test fun rejectsWrongChecksumBytesEvenWhenMetadataDigestMatchesThoseBytes() {
        val wrong = listOf(
            "$line", "$line\n\n", "$line\r", "$line\nsecond\n", "$line\n$line\n",
            "$apkDigest $name\n", "$apkDigest *$name\n", "$apkDigest  ./$name\n",
            "$apkDigest  other.apk\n", "${apkDigest.uppercase()}  $name\n",
            "${"a".repeat(64)}  $name\n", "\ufeff$line\n", "$line \n", "$line\u0000\n",
        )
        for ((index, bad) in wrong.withIndex()) {
            val bytes = bad.toByteArray(StandardCharsets.UTF_8)
            val descriptor = checkNotNull(parse(json(bytes)))
            assertFalse("invalid checksum format $index",OriginalReleaseMetadata.checksumMatches(descriptor,bytes))
        }
        val original = checkNotNull(parse())
        val mutated = oldBytes.copyOf().apply { this[0] = 'a'.code.toByte() }
        assertFalse(OriginalReleaseMetadata.checksumMatches(original,mutated))
        assertFalse(OriginalReleaseMetadata.checksumMatches(original,ByteArray(513)))
        assertFalse(OriginalReleaseMetadata.checksumMatches(original,ByteArray(0)))
    }

    @Test fun rejectsDuplicateFieldsInvalidJsonAndUnicode() {
        val j = json()
        denied(
            j.replace("\"id\":454499384","\"id\":454499384,\"id\":454499384"),
            j.replace("\"id\":779303248","\"id\":779303248,\"\\u0069d\":779303248"),
            j.replace("\"array\":[null,true,3.5e-4]","\"key\":null,\"key\":true"),
            j.replace("3.5e-4","03"),
            j.replace("3.5e-4","NaN"),
            j.replace("3.5e-4","+3"),
            j.replace("3.5e-4","3."),
            j.replace("3.5e-4","3e"),
            j.replace("3.5e-4","3,"),
            j.replace("\"unknown\"","/* comment */\"unknown\""),
            j.replace("true,3.5e-4","true,3.5e-4,"),
            j + "null",
            "\ufeff$j",
            j.replace("\\ud83d\\ude00","\\ud83d"),
            j.replace("\\ud83d\\ude00","\\ude00"),
            j.replace("\\ud83d\\ude00","\\uZZZZ"),
            j.replace("Synthetic","Synthetic\n"),
            j.replace("Synthetic","Synthetic\u0000")
        )
        val prefix = j.toByteArray(StandardCharsets.UTF_8)
        for (bad in listOf(byteArrayOf(0xc0.toByte(),0x80.toByte()), byteArrayOf(0xed.toByte(),0xa0.toByte(),0x80.toByte()),
            byteArrayOf(0xf0.toByte(),0x9f.toByte()), byteArrayOf(0xff.toByte()))) {
            assertNull(OriginalReleaseMetadata.parse(prefix + bad))
        }
    }

    @Test fun boundedDocumentUnknownDepthTokensAndNotes() {
        val j = json()
        val good = j.toByteArray()
        val exact = good + ByteArray(OriginalReleaseMetadata.MAX_REST_BYTES-good.size) { 0x20 }
        assertNotNull(OriginalReleaseMetadata.parse(exact))
        assertNull(OriginalReleaseMetadata.parse(exact + byteArrayOf(0x20)))
        assertNull(OriginalReleaseMetadata.parse(ByteArray(0)))
        denied(
            j.replace("3.5e-4","[".repeat(25)+"0"+"]".repeat(25)),
            j.replace("3.5e-4",(1..33000).joinToString(",") { "0" }),
            j.replace("3.5e-4","1".repeat(129)),
            j.replace("Synthetic","a".repeat(65537))
        )
    }
}
