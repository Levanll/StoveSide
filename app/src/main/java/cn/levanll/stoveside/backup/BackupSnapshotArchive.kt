package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.ArchiveAttempt
import cn.levanll.stoveside.backup.BackupImportAdmission.Owner
import cn.levanll.stoveside.backup.BackupImportAdmission.SnapshotPermit
import cn.levanll.stoveside.backup.BackupImportAdmission.SnapshotReceipt
import com.google.gson.GsonBuilder
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Stage D1: one attempt for one owned snapshot reservation.
 *
 * The storage port is deliberately not an Android/file/provider adapter.
 * Future adapter must actually prove exclusive creation, object ownership,
 * bounded/cancellable external IO and independent readback of that object.
 * Never bind this to production or interpret a receipt as full recovery.
 */
internal class BackupSnapshotArchive(
    private val admission: BackupImportAdmission,
    private val owner: Owner,
    private val permit: SnapshotPermit,
) {
    /**
     * Immutable lease of the newly created exact object. The future adapter
     * must bind independentRead to that same verified object identity, not
     * merely look up a path/name again. No read-by-id method exists here.
     */
    class CreatedArchive(
        val output: OutputStream,
        private val independentRead: () -> InputStream?,
    ) {
        internal fun openRead(): InputStream? = independentRead()
    }

    interface Store {
        /**
         * Atomically create a new owned archive for this canonical UUID;
         * never truncate, replace or open an existing object for write.
         * Null/exception is unconfirmed; caller never deletes on failure.
         */
        fun createNew(archiveId: String): CreatedArchive?
    }

    enum class Failure {
        STALE_OR_ALREADY_ATTEMPTED, OWNER_LOST, INVALID_BASELINE_OR_ID, INVALID_PROJECTION,
        ENCODE_LIMIT, ENCODE_FAILED, CREATE_UNCONFIRMED, WRITE_UNCONFIRMED,
        READBACK_UNCONFIRMED,
    }

    sealed interface Result {
        data class Archived(val receipt: SnapshotReceipt) : Result
        /** Conservatively true if an object may remain or a previous attempt cannot be excluded. */
        data class Hold(val reason: Failure, val archiveMayExist: Boolean) : Result
    }

    /**
     * The current witness must come from the actual coherent C1 read adapter
     * and equal the exact permit baseline. Stage B still independently checks
     * a fresh baseline before commit; this class never enters a transaction.
     *
     * Even a failed attempt consumes this permit across all writers; no retry, delete or fallback.
     */
    fun write(
        current: BackupStateWitness.Result.Ready,
        exportAt: Long,
        archiveId: String,
        store: Store,
        // Synthetic callers use the Stage B model alone; the actual actor
        // must supply the paired process and current physical coroutine gate.
        pairedAuthority: () -> Boolean = { true },
    ): Result {
        val attempt = admission.claimArchiveAttempt(owner, permit)
            ?: return Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED, true)
        var finalized = false
        try {
            val result = writeClaimed(attempt, current, exportAt, archiveId, store,pairedAuthority)
            if (result is Result.Archived) {
                if (!stillOwned(attempt,pairedAuthority)) return Result.Hold(Failure.OWNER_LOST,true)
                val minted = admission.finishArchiveAttempt(owner, permit, attempt, result.receipt)
                finalized = true
                return if (minted) result else Result.Hold(Failure.OWNER_LOST, true)
            }
            return result
        } finally {
            // Every acquired resource was closed before writeClaimed exits.
            // Fatal/cancel/ordinary Hold drain without minting any receipt.
            if (!finalized) admission.finishArchiveAttempt(owner, permit, attempt, null)
        }
    }

    private fun writeClaimed(
        attempt: ArchiveAttempt,
        current: BackupStateWitness.Result.Ready,
        exportAt: Long,
        archiveId: String,
        store: Store,
        pairedAuthority: () -> Boolean,
    ): Result {
        val baseline = permit.baseline
        if (current.baseline != baseline || baseline.cookState != LiveState.QUIESCENT ||
            baseline.timerState != LiveState.QUIESCENT || !digestPattern.matches(baseline.typedStateSha256) ||
            !digestPattern.matches(baseline.v1ProjectionSha256) || exportAt <= 0L || !idPattern.matches(archiveId)
        ) return Result.Hold(Failure.INVALID_BASELINE_OR_ID, false)
        // C1 returns exportedAt=0 only as its projection witness sentinel.
        if (current.v1Projection.exportedAt != 0L) return Result.Hold(Failure.INVALID_PROJECTION, false)
        val payload = current.v1Projection.copy(exportedAt = exportAt)
        val buffer = LimitedBuffer()
        val expected = try {
            val encoder = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            closeOnce(OutputStreamWriter(buffer, encoder)) { writer ->
                // Same legacy v1 producer formatting as BackupService.
                GsonBuilder().setPrettyPrinting().create().toJson(payload, writer)
            }
            buffer.bytes()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.Hold(if (buffer.exceeded) Failure.ENCODE_LIMIT else Failure.ENCODE_FAILED, false)
        }
        if (!validProjection(expected, payload, baseline.v1ProjectionSha256))
            return Result.Hold(Failure.INVALID_PROJECTION, false)
        val writtenDigest = try { sha256(expected) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return Result.Hold(Failure.ENCODE_FAILED, false) }

        // Once creation is attempted, the caller cannot infer absence,
        // ownership or cleanup permission from null/exception.
        if (!stillOwned(attempt,pairedAuthority)) return Result.Hold(Failure.OWNER_LOST, false)
        val archive = try { store.createNew(archiveId) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return Result.Hold(Failure.CREATE_UNCONFIRMED, true) }
        if (archive == null) return Result.Hold(Failure.CREATE_UNCONFIRMED, true)
        try {
            closeOnce(archive.output) { out ->
                requireOwned(attempt,pairedAuthority)
                // Do not give an external stream the retained expected bytes.
                val detached=expected.copyOf()
                requireOwned(attempt,pairedAuthority)
                out.write(detached)
                requireOwned(attempt,pairedAuthority)
                out.flush()
            }
        } catch (_: OwnershipLost) {
            return Result.Hold(Failure.OWNER_LOST, true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.Hold(Failure.WRITE_UNCONFIRMED, true)
        }

        if (!stillOwned(attempt,pairedAuthority)) return Result.Hold(Failure.OWNER_LOST, true)
        val readback = try {
            val input = archive.openRead() ?: return Result.Hold(Failure.READBACK_UNCONFIRMED, true)
            closeOnce(input) { readExactly(attempt, it, expected.size,pairedAuthority) }
        } catch (_: OwnershipLost) {
            return Result.Hold(Failure.OWNER_LOST, true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result.Hold(Failure.READBACK_UNCONFIRMED, true)
        }
        if (readback == null || !readback.contentEquals(expected))
            return Result.Hold(Failure.READBACK_UNCONFIRMED, true)
        val readbackDigest = try { sha256(readback) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return Result.Hold(Failure.READBACK_UNCONFIRMED, true) }
        if (readbackDigest != writtenDigest || !validProjection(readback, payload, baseline.v1ProjectionSha256))
            return Result.Hold(Failure.READBACK_UNCONFIRMED, true)
        if (!stillOwned(attempt,pairedAuthority)) return Result.Hold(Failure.OWNER_LOST, true)
        return Result.Archived(SnapshotReceipt(
            newArchiveId = archiveId,
            createdWithoutClobber = true,
            closedSuccessfully = true,
            writtenSha256 = writtenDigest,
            readbackSha256 = readbackDigest,
            verifiedV1ProjectionSha256 = baseline.v1ProjectionSha256,
            observedTypedBaselineSha256 = baseline.typedStateSha256,
        ))
    }

    /**
     * Close exactly once even after body failure. Unlike use(), an ordinary
     * body error must not suppress a terminal close cancellation/fatal error.
     * First failure in the highest rank wins: fatal/non-Exception, then
     * cancellation, then ordinary Exception. No terminal failure is converted
     * to a Hold receipt; no ordinary failure is attached as raw suppressed data.
     */
    private fun <C : Closeable, T> closeOnce(resource: C, body: (C) -> T): T {
        val bodyResult = runCatching { body(resource) }
        val closeResult = runCatching { resource.close() }
        val first = bodyResult.exceptionOrNull()
        val second = closeResult.exceptionOrNull()
        val terminal = when {
            first == null -> second
            second == null || failureRank(first) >= failureRank(second) -> first
            else -> second
        }
        if (terminal != null) throw terminal
        return bodyResult.getOrThrow()
    }

    private fun failureRank(error: Throwable): Int = when {
        error !is Exception -> 3
        error is CancellationException -> 2
        else -> 1
    }

    private class OwnershipLost : RuntimeException()
    private fun stillOwned(attempt: ArchiveAttempt,pairedAuthority:()->Boolean) =
        admission.archiveAttemptStillOwned(owner, permit, attempt) && pairedAuthority()
    private fun requireOwned(attempt: ArchiveAttempt,pairedAuthority:()->Boolean) {
        if (!stillOwned(attempt,pairedAuthority)) throw OwnershipLost()
    }

    private fun validProjection(bytes: ByteArray, expected: BackupFile, digest: String): Boolean {
        return try {
            val decoded = BackupV1Decoder.decode(bytes)
            val projection = when (decoded) {
                is BackupV1Decoder.Result.Admitted -> decoded.payload
                is BackupV1Decoder.Result.Empty -> BackupFile(exportedAt = decoded.exportedAt, settings = decoded.settings)
                is BackupV1Decoder.Result.Rejected -> return false
            }
            projection == expected && BackupStateWitness.readbackProjectionSha256(decoded) == digest
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Exact bounded read and one-byte overrun sentinel. The external input
     * sees only scratch memory, never the retained owned readback bytes.
     * Zero progress, premature EOF or nonconforming counts fail closed.
     */
    private fun readExactly(attempt: ArchiveAttempt, input: InputStream, expectedSize: Int,pairedAuthority:()->Boolean): ByteArray? {
        if (expectedSize !in 1..BackupV1Decoder.MAX_BYTES) return null
        val result = ByteArray(expectedSize)
        val scratch = ByteArray(minOf(expectedSize, 8192))
        var at = 0
        while (at < expectedSize) {
            val limit = minOf(expectedSize - at, scratch.size)
            requireOwned(attempt,pairedAuthority)
            val count = input.read(scratch, 0, limit)
            if (count !in 1..limit) return null
            scratch.copyInto(result, at, 0, count)
            at += count
        }
        requireOwned(attempt,pairedAuthority)
        if (input.read() != -1) return null
        requireOwned(attempt,pairedAuthority)
        return result
    }

    private class LimitedBuffer : OutputStream() {
        private val value = ByteArrayOutputStream()
        var exceeded: Boolean = false
            private set
        private fun reserve(count: Int) {
            if (count < 0 || count > BackupV1Decoder.MAX_BYTES - value.size()) {
                exceeded = true
                throw IOException("archive output limit")
            }
        }
        override fun write(b: Int) {
            reserve(1)
            value.write(b)
        }
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            reserve(len)
            value.write(b, off, len)
        }
        fun bytes(): ByteArray = value.toByteArray()
    }

    companion object {
        private val idPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val digestPattern = Regex("[0-9a-f]{64}")
        private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
