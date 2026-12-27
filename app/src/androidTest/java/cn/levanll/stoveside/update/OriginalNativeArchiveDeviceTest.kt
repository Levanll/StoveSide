package cn.levanll.stoveside.update

import android.os.Build
import android.os.Process
import java.util.concurrent.CancellationException
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/** Fresh hosted API24/API34 only. No network, installer, real data or release signer. */
class OriginalNativeArchiveDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()
    private val max = 64L * 1024 * 1024
    private val root get() = File(context.cacheDir.canonicalFile, "original-update-owned")
    private val source get() = File(context.applicationInfo.sourceDir)
    private fun arg(key: String): String = args.getString(key) ?: error("Missing fixture argument")
    private fun positiveLong(key: String): Long {
        val text = arg(key)
        require(text.matches(Regex("[1-9][0-9]{0,18}")))
        return text.toLong()
    }
    private fun shaArg(key: String): String = arg(key).also { require(it.matches(Regex("[0-9a-f]{64}"))) }
    private fun sha(input: InputStream, expected: Long): String {
        require(expected in 1L..max)
        val digest = MessageDigest.getInstance("SHA-256")
        input.use {
            var count = 0L
            val buffer = ByteArray(8192)
            while (true) {
                val limit = minOf(buffer.size.toLong(), expected - count + 1L).toInt()
                val n = it.read(buffer, 0, limit)
                if (n == -1) break
                require(n in 1..limit && n.toLong() <= expected - count)
                digest.update(buffer, 0, n)
                count += n
            }
            assertEquals(expected, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun readSmall(input: InputStream, expected: Int): ByteArray {
        require(expected in 1..128)
        return input.use {
            val bytes = ByteArray(expected + 1)
            var count = 0
            while (true) {
                val n = it.read(bytes, count, bytes.size - count)
                if (n == -1) break
                require(n in 1..(bytes.size - count))
                count += n
                require(count <= expected)
            }
            assertEquals(expected, count)
            bytes.copyOf(expected)
        }
    }
    private fun files(): List<File> {
        if (!root.exists()) return emptyList()
        assertTrue(root.isDirectory)
        val actual = root.listFiles() ?: error("Fixture directory unavailable")
        assertTrue(actual.size <= 3)
        return actual.toList()
    }
    private fun preflight() {
        val apiRaw = positiveLong("expectedApi")
        assertTrue(apiRaw == 24L || apiRaw == 34L)
        val api = apiRaw.toInt()
        assertEquals(api, Build.VERSION.SDK_INT)
        assertEquals(arg("expectedModel"), Build.MODEL)
        assertEquals(arg("expectedHardware"), Build.HARDWARE)
        assertEquals(arg("expectedFingerprint"), Build.FINGERPRINT)
        assertEquals(if (api == 34)
            "google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys"
            else "Android/sdk_google_phone_x86_64/generic_x86_64:7.0/NYC/6696031:userdebug/dev-keys",
            Build.FINGERPRINT)
        assertEquals("ranchu", Build.HARDWARE)
        assertEquals(if (api == 34) "sdk_gphone64_x86_64" else "Android SDK built for x86_64", Build.MODEL)
        assertEquals("cn.levanll.stoveside.debug", context.packageName)
        assertEquals("cn.levanll.stoveside.debug.test", instrumentation.context.packageName)
        assertEquals(context.applicationInfo.uid, Process.myUid())
        assertEquals(24,context.applicationInfo.minSdkVersion)
        assertEquals(34,context.applicationInfo.targetSdkVersion)
        assertTrue((context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        assertTrue(context.databaseList().isEmpty())
        assertTrue(files().isEmpty())
        assertEquals(positiveLong("appBytes"), source.length())
        assertEquals(shaArg("appSha256"), sha(FileInputStream(source), source.length()))
        assertNotEquals("c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a", shaArg("debugCert"))
    }
    private fun terminal() {
        assertTrue(files().isEmpty())
        assertTrue(context.databaseList().isEmpty())
        assertEquals(shaArg("appSha256"), sha(FileInputStream(source), positiveLong("appBytes")))
    }
    private fun marker(value: String) {
        instrumentation.sendStatus(2, android.os.Bundle().apply { putString("original_native_archive", value) })
    }
    private fun ready(result: OriginalPrivateApkStage.Result) =
        (result as OriginalPrivateApkStage.Result.Ready).receipt

    private fun <T> allow(result: OriginalEligibility<T>): T =
        (result as OriginalEligibility.Allowed<T>).value

    private inner class Fixture(private val tampered: Boolean = false) {
        val expectedBytes = positiveLong("appBytes")
        val expectedSha = shaArg(if (tampered) "tamperedSha256" else "appSha256")
        private val api = "https://api.github.com/repos/Levanll/StoveSide/releases"
        private val web = "https://github.com/Levanll/StoveSide/releases"
        private fun asset(id: Long, name: String, size: Long, digest: String) =
            OriginalReleaseMetadata.Asset(id,name,size,digest,"$api/assets/$id","$web/download/v1.0.10/$name")
        val descriptor = OriginalReleaseMetadata.Descriptor(11L,"v1.0.10","1.0.10","synthetic only",
            asset(22L,"StoveSide-1.0.10.apk",expectedBytes,expectedSha),
            asset(33L,"SHA256SUMS",88L,"e".repeat(64)))
        private val owner = OriginalArchiveEligibilityOwner {}
        private val check = allow(owner.beginCheck("1.0.7"))
        private val offer = allow(owner.publishOffer(check, OriginalUpdateCheckProtocol.Result.Verified(descriptor)))
        // Explicitly synthetic original installed witness, NOT actual production credentials or admission.
        private val pin = AndroidOriginalArchiveInspector.trustedOriginalPin()
        val ticket = allow(owner.beginDownload(offer,pin,OriginalInstalledEvidence(
            "cn.levanll.stoveside","1.0.7",8L,pin.fullCurrent)))
        var live = true
        var requests = 0
        private val artifact = OriginalPrivateApkStage.ArtifactSource { req ->
            assertEquals(descriptor.id,req.releaseId)
            assertEquals(descriptor.apk.id,req.assetId)
            assertEquals(descriptor.apk.apiUrl,req.canonicalApiUrl)
            assertEquals(descriptor.apk.size,req.bytes)
            assertEquals(descriptor.apk.sha256,req.sha256)
            assertEquals(descriptor.versionName,req.versionName)
            assertEquals(0, requests++)
            val stream = FileInputStream(source)
            if (tampered) changed(stream) else stream
        }
        val inspector = AndroidOriginalArchiveInspector(context,ticket,
            { if (!live) throw CancellationException("fixture stale owner") },
            System::nanoTime,artifact)

        private fun changed(inner: InputStream): InputStream {
            // Host patch contains one payload byte and changed local/central
            // CRC bytes, preserving valid ZIP_STORED layout, size and CRC.
            val rawPatch = arg("tamperPatch")
            require(rawPatch.length in 1..256)
            val patch = rawPatch.split(",").map { entry ->
                val fields = entry.split(":")
                require(fields.size == 3 && fields[0].matches(Regex("[1-9][0-9]{0,8}")) &&
                    fields[1].matches(Regex("0|[1-9][0-9]{0,2}")) &&
                    fields[2].matches(Regex("0|[1-9][0-9]{0,2}")))
                val at = fields[0].toLong()
                val original = fields[1].toInt()
                val modified = fields[2].toInt()
                require(at in 1L until expectedBytes && original in 0..255 &&
                    modified in 0..255 && original != modified)
                Triple(at, original, modified)
            }
            require(patch.size in 2..9 && patch.zipWithNext().all { it.first.first < it.second.first })
            return object : InputStream() {
                private var pos = 0L
                private var changed = 0
                override fun read(): Int = error("Unexpected unbounded read route")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = inner.read(b, off, len)
                    if (n == -1) {
                        assertEquals(patch.size, changed)
                    } else if (n > 0) {
                        while (changed < patch.size && patch[changed].first < pos + n) {
                            val (offset, original, modified) = patch[changed]
                            require(offset >= pos)
                            val index = off + (offset - pos).toInt()
                            assertEquals(original, b[index].toInt() and 255)
                            b[index] = modified.toByte()
                            changed++
                        }
                        pos += n
                    }
                    return n
                }
                override fun close() { inner.close() }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun actualInstalledDebugSigner(): OriginalSignerSet {
        val info = context.packageManager.getPackageInfo(context.packageName,
            AndroidOriginalArchiveInspector.signingFlags())
        val signers = if (Build.VERSION.SDK_INT >= 28) {
            val signing = requireNotNull(info.signingInfo)
            assertFalse(signing.hasMultipleSigners())
            signing.apkContentsSigners
        } else info.signatures
        val current = requireNotNull(signers)
        assertEquals(1,current.size)
        val der = requireNotNull(current[0]).toByteArray()
        require(der.size in 1..32768)
        val cert = MessageDigest.getInstance("SHA-256").digest(der)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(shaArg("debugCert"),cert)
        return checkNotNull(OriginalSignerSet.capture(listOf(cert)))
    }

    @Test fun fullSigningFlagPositiveAndSameLengthTamperedNegative() {
        preflight()
        marker("IDENTITY")
        val valid = Fixture()
        val r = ready(valid.inspector.download())
        assertEquals(1, files().size)
        val actualDebug = actualInstalledDebugSigner()
        assertNotEquals(AndroidOriginalArchiveInspector.trustedOriginalPin().fullCurrent,actualDebug)
        val expected = AndroidOriginalArchiveInspector.MetadataOnly("cn.levanll.stoveside.debug", "1.0.10", 11L)
        val observed = valid.inspector.archiveObservation(r) ?: error("Valid signed fixture rejected")
        assertEquals(expected, observed.metadata)
        assertTrue(observed.debuggable)
        assertEquals(actualDebug, observed.currentSigners)
        assertEquals(expected, valid.inspector.unsignedMetadataOnly(r))
        assertNull(valid.inspector.installedObservation())
        assertNull(valid.inspector.verify(r)) // no production package or pin override.
        assertEquals(shaArg("appSha256"),r.file.sha256)
        marker("VALID_SIGNING_FLAG_DEBUG_PIN_REJECTED")
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true), valid.inspector.discard(r))
        assertTrue(files().isEmpty())

        val changed = Fixture(tampered = true)
        val bad = ready(changed.inspector.download())
        assertEquals(r.file.length,bad.file.length)
        assertNotEquals(r.file.sha256,bad.file.sha256)
        assertEquals(shaArg("tamperedSha256"),bad.file.sha256)
        // Host independently proves content digest mismatch despite valid CRCs.
        assertEquals(expected,changed.inspector.unsignedMetadataOnly(bad))
        marker("TAMPER_METADATA_ONLY_VALID")
        assertNull(changed.inspector.archiveObservation(bad))
        assertNull(changed.inspector.verify(bad))
        marker("TAMPER_SIGNING_FLAG_REJECTED")
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),changed.inspector.discard(bad))
        terminal()
        marker("TERMINAL_NO_INSTALL_NO_DB")
    }

    @Test fun exclusiveSealedFdAndForeignPathReplacementRefused() {
        preflight()
        marker("IDENTITY")
        val store = AndroidPrivateApkStore(context)
        val token = OriginalFileToken()
        val lease = store.createExclusive(token)
        assertSame(token, lease.token)
        val payload = "owned synthetic bytes".toByteArray()
        lease.openWriter().use { it.write(payload) }
        assertTrue(lease.seal())
        assertArrayEquals(payload, readSmall(lease.openSealedRead(), payload.size))
        val file = files().single()
        val held = File(root, UUID.randomUUID().toString() + ".held")
        var heldOwned = false
        var sentinelOwned = false
        try {
            assertTrue(file.renameTo(held))
            heldOwned = true
            assertTrue(file.createNewFile())
            sentinelOwned = true
            val foreign = "unrelated synthetic sentinel".toByteArray()
            file.writeBytes(foreign)
            var opened = false
            try { lease.openSealedRead().also { opened = true }.close() }
            catch (_: Exception) { /* strict refusal */ }
            assertFalse("replacement stream was opened", opened)
            try { assertFalse(lease.discard()) }
            catch (_: Exception) { /* strict refusal */ }
            assertArrayEquals(foreign, readSmall(FileInputStream(file), foreign.size))
            assertArrayEquals(payload, readSmall(FileInputStream(held), payload.size))
            marker("FOREIGN_PATH_NOT_READ_OR_DELETED")
        } finally {
            // These two names are exclusively created by this fresh fixture;
            // no scanning or unrelated production cleanup.
            if (sentinelOwned) assertTrue(file.delete())
            if (heldOwned) assertTrue(held.delete())
        }
        terminal()
        marker("TERMINAL_NO_INSTALL_NO_DB")
    }

    @Test fun nativeCloseFailureNeverRetriesOrDeletesUncertainObject() {
        preflight()
        marker("IDENTITY")
        // The injected trusted test closer actually closes once, then reports
        // failure. Production cannot distinguish that from an uncertain close.
        val phases = listOf("INITIAL", "WRITER", "SEAL", "READ", "PM", "ANCHOR")
        for (phase in phases) {
            val failAt = when (phase) {
                "INITIAL", "WRITER" -> 1
                "SEAL" -> 2
                else -> 3
            }
            var closes = 0
            val seen = java.util.Collections.newSetFromMap(
                java.util.IdentityHashMap<java.io.FileDescriptor, Boolean>())
            val store = AndroidPrivateApkStore(context) { fd ->
                assertTrue("descriptor close repeated", seen.add(fd))
                android.system.Os.close(fd)
                closes++
                if (closes == failAt) throw java.io.IOException("fixture close uncertainty")
            }
            val token = OriginalFileToken()
            val lease = store.createExclusive(token)
            val file = files().single()
            try {
                try {
                    if (phase == "INITIAL") {
                        lease.discard()
                    } else {
                        lease.openWriter().use { out ->
                            if (phase == "PM") {
                                FileInputStream(source).use { input ->
                                    val buf = ByteArray(8192)
                                    var count = 0L
                                    val expected = positiveLong("appBytes")
                                    while (true) {
                                        val n = input.read(buf, 0, minOf(buf.size.toLong(), expected - count + 1L).toInt())
                                        if (n == -1) break
                                        require(n > 0 && n.toLong() <= expected - count)
                                        out.write(buf, 0, n)
                                        count += n
                                    }
                                    assertEquals(expected, count)
                                }
                            } else out.write(byteArrayOf(1, 2, 3))
                        }
                        assertTrue(lease.seal())
                        when (phase) {
                            "READ" -> lease.openSealedRead().use { assertEquals(1, it.read()) }
                            "PM" -> store.archiveInfo(token, AndroidOriginalArchiveInspector.signingFlags()) {}
                            "ANCHOR" -> lease.discard()
                            else -> Unit
                        }
                    }
                    fail("close failure was treated as success")
                } catch (_: java.io.IOException) { /* exact injected uncertainty */ }
                val afterFailure = if (phase == "INITIAL") failAt + 1 else failAt
                assertEquals(afterFailure, closes)
                assertFalse(lease.seal())
                var opened = false
                try { lease.openSealedRead().also { opened = true }.close() }
                catch (_: Exception) { /* sticky refusal */ }
                assertFalse(opened)
                try {
                    store.archiveInfo(token, AndroidOriginalArchiveInspector.signingFlags()) {}
                    fail("PM effect admitted after close uncertainty")
                } catch (_: Exception) { /* sticky refusal */ }
                assertFalse(lease.discard())
                val terminalCloses = if (phase == "ANCHOR") failAt else failAt + 1
                assertEquals("never-attempted anchor closes once; failed FD never retried", terminalCloses, closes)
                assertFalse(lease.discard())
                assertEquals(terminalCloses, closes)
                if (phase == "ANCHOR") assertFalse(file.exists()) else assertTrue(file.exists())
                marker("CLOSE_UNCERTAIN_" + phase)
            } finally {
                // The fixture knows it created this exact private pathname;
                // product intentionally never unlinks on physical uncertainty.
                // The known never-attempted independent anchor is abandoned
                // only after active operations drain; no failed FD retry.
                if (file.exists()) assertTrue(file.delete())
            }
            assertTrue(files().isEmpty())
        }
        // Preserve terminal priority if abandonment itself fails after
        // the initial writer close has already reported ordinary uncertainty.
        var fatalCloses = 0
        val fatalStore = AndroidPrivateApkStore(context) { fd ->
            android.system.Os.close(fd)
            fatalCloses++
            if (fatalCloses == 1) throw java.io.IOException("fixture ordinary")
            throw AssertionError("fixture fatal abandonment")
        }
        val fatalLease = fatalStore.createExclusive(OriginalFileToken())
        val fatalFile = files().single()
        try {
            try { fatalLease.discard(); fail("fatal abandonment swallowed") }
            catch (e: AssertionError) {
                assertEquals("fixture fatal abandonment", e.message)
                assertTrue(e.suppressed.any { it is java.io.IOException })
            }
            assertEquals(2, fatalCloses)
            assertFalse(fatalLease.discard())
            assertEquals(2, fatalCloses)
            assertTrue(fatalFile.exists())
            marker("ABANDONMENT_TERMINAL_PRIORITY")
        } finally { assertTrue(fatalFile.delete()) }
        terminal()
        marker("TERMINAL_NO_INSTALL_NO_DB")
    }

    @Test fun unlinkedObjectAnchorPreventsPathInodeReuseAndForeignCleanup() {
        preflight()
        marker("IDENTITY")
        var closes = 0
        val store = AndroidPrivateApkStore(context) { fd -> android.system.Os.close(fd); closes++ }
        val lease = store.createExclusive(OriginalFileToken())
        lease.openWriter().use { it.write(byteArrayOf(3, 4, 5)) }
        assertTrue(lease.seal())
        val file = files().single()
        val old = android.system.Os.lstat(file.path)
        // Entirely synthetic owned fixture, not user file. The lease retains
        // an independently opened read-only anchor to the unlinked original.
        assertTrue(file.delete())
        assertTrue(file.createNewFile())
        val sentinel = byteArrayOf(6, 7, 8)
        try {
            file.writeBytes(sentinel)
            val replacement = android.system.Os.lstat(file.path)
            assertTrue(old.st_dev != replacement.st_dev || old.st_ino != replacement.st_ino)
            var opened = false
            try { lease.openSealedRead().also { opened = true }.close() }
            catch (_: Exception) { /* exact refusal */ }
            assertFalse(opened)
            assertFalse(lease.discard())
            assertEquals(3, closes) // writer + seal FD + abandoned independent anchor
            assertFalse(lease.discard())
            assertEquals(3, closes)
            assertArrayEquals(sentinel, readSmall(FileInputStream(file), sentinel.size))
            marker("ANCHOR_UNLINK_REPLACEMENT_REFUSED")
        } finally { assertTrue(file.delete()) }
        terminal()
        marker("TERMINAL_NO_INSTALL_NO_DB")
    }

    @Test fun activeOperationsRefuseDiscardAndEarlyIdentityFailureAbandonsBothFds() {
        preflight()
        marker("IDENTITY")
        var closes = 0
        lateinit var active: OriginalPrivateApkStage.Lease
        val store = AndroidPrivateApkStore(context) { fd ->
            // Reentrant discard must not close the anchor during writer,
            // seal, read or terminal anchor close itself.
            assertFalse(active.discard())
            android.system.Os.close(fd)
            closes++
        }
        active = store.createExclusive(OriginalFileToken())
        val writer = active.openWriter()
        assertFalse(active.discard())
        assertEquals(0, closes)
        writer.use { it.write(byteArrayOf(9, 8, 7)) }
        assertEquals(1, closes)
        assertTrue(active.seal())
        assertEquals(2, closes)
        val reader = active.openSealedRead()
        assertFalse(active.discard())
        assertEquals(2, closes)
        reader.use { assertEquals(9, it.read()) }
        assertEquals(3, closes)
        assertTrue(active.discard())
        assertEquals(4, closes)
        assertFalse(active.discard())
        assertEquals(4, closes)
        assertTrue(files().isEmpty())
        marker("ACTIVE_DISCARD_REFUSED")

        var earlyCloses = 0
        val earlyStore = AndroidPrivateApkStore(context) { fd -> android.system.Os.close(fd); earlyCloses++ }
        val early = earlyStore.createExclusive(OriginalFileToken())
        val path = files().single()
        val original = android.system.Os.lstat(path.path)
        assertTrue(path.delete())
        assertTrue(path.createNewFile())
        val sentinel = byteArrayOf(4, 5, 6)
        try {
            path.writeBytes(sentinel)
            val replacement = android.system.Os.lstat(path.path)
            assertTrue(original.st_dev != replacement.st_dev || original.st_ino != replacement.st_ino)
            var opened = false
            try { early.openWriter().also { opened = true }.close() }
            catch (_: Exception) { /* exact identity refusal before returning writer */ }
            assertFalse(opened)
            assertEquals(0, earlyCloses)
            assertFalse(early.discard())
            assertEquals(2, earlyCloses) // never-opened writer + independent anchor
            assertFalse(early.discard())
            assertEquals(2, earlyCloses)
            assertArrayEquals(sentinel, readSmall(FileInputStream(path), sentinel.size))
            marker("EARLY_IDENTITY_BOTH_FDS_ABANDONED_NO_UNLINK")
        } finally { assertTrue(path.delete()) }
        terminal()
        marker("TERMINAL_NO_INSTALL_NO_DB")
    }

    @Test fun staleAndForgedReceiptCannotReadOrDeleteCurrentOwnedObject() {
        preflight()
        marker("IDENTITY")
        val f = Fixture()
        val r = ready(f.inspector.download())
        val forged = OriginalPrivateApkStage.Receipt(r.download,r.file)
        assertNull(f.inspector.archiveObservation(forged))
        assertEquals(OriginalPrivateApkStage.Result.NotAdmitted,f.inspector.discard(forged))
        assertEquals(1,files().size)
        f.live = false
        try { f.inspector.archiveObservation(r); fail("stale owner accepted") }
        catch (e: CancellationException) { assertEquals("fixture stale owner",e.message) }
        assertEquals(1,files().size)
        // Explicit cleanup of exact receipt after owner invalidation is still admitted.
        assertEquals(OriginalPrivateApkStage.Result.Discarded(true),f.inspector.discard(r))
        assertTrue(files().isEmpty())
        marker("STALE_AND_FORGED_REFUSED")

        // Direct native port: revoke on the second checkpoint, after actual PM
        // returns; no signing observation is delivered. Exact owned cleanup remains allowed.
        val store = AndroidPrivateApkStore(context)
        val token = OriginalFileToken()
        val lease = store.createExclusive(token)
        lease.openWriter().use { output ->
            FileInputStream(source).use { input ->
                val buf = ByteArray(8192)
                val expected = positiveLong("appBytes")
                var count = 0L
                while (true) {
                    val n = input.read(buf,0,minOf(buf.size.toLong(),expected-count+1L).toInt())
                    if (n == -1) break
                    require(n > 0 && n.toLong() <= expected-count)
                    output.write(buf,0,n)
                    count += n
                }
                assertEquals(expected,count)
            }
        }
        assertTrue(lease.seal())
        var checkpoints = 0
        try {
            store.archiveInfo(token,AndroidOriginalArchiveInspector.signingFlags()) {
                if (++checkpoints == 2) throw CancellationException("fixture revoked after PM")
            }
            fail("revoked PM observation returned")
        } catch (e: CancellationException) { assertEquals("fixture revoked after PM",e.message) }
        assertEquals(2,checkpoints)
        assertTrue(lease.discard())
        marker("PM_OWNER_REVOKE_REFUSED")
        terminal()
        marker("TERMINAL_NO_INSTALL_NO_DB")
    }
}
