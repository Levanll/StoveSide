package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.Baseline
import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.Sequences
import cn.levanll.stoveside.backup.BackupImportAdmission.TableSequence
import cn.levanll.stoveside.backup.BackupSnapshotArchive.Failure
import cn.levanll.stoveside.backup.BackupSnapshotArchive.CreatedArchive
import cn.levanll.stoveside.backup.BackupSnapshotArchive.Result
import cn.levanll.stoveside.backup.BackupStateWitness.Result.Ready
import com.google.gson.GsonBuilder
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class BackupSnapshotArchiveTest {
    private val id = "12345678-1234-abcd-ef01-1234567890ab"
    private val sample = BackupFile(
        exportedAt = 0,
        recipes = listOf(BackupRecipe(3,"青菜 🍳"," note\r\n",11,listOf(BackupStep(17,0,"Cut",0,"")))),
        cooks = listOf(BackupCook(31,3,"#1","done",21,29,listOf(
            BackupCookStep(77,0,"Historical",59," changed ","done",23,25,28),
        ))),
        settings = BackupSettings("en"),
    )
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private fun bytes(p: BackupFile) = gson.toJson(p).toByteArray(Charsets.UTF_8)
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun ready(p: BackupFile = sample): Ready {
        val digest = checkNotNull(BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.decode(bytes(p))))
        val absent = TableSequence(0,null)
        val seq = if (p.recipes.isEmpty()) Sequences(absent,absent,absent,absent) else Sequences(
            TableSequence(3,3),TableSequence(17,17),TableSequence(31,31),TableSequence(41,41),
        )
        return Ready(Baseline("a".repeat(64),digest,LiveState.QUIESCENT,LiveState.QUIESCENT,seq),p)
    }
    private data class Operation(
        val admission: BackupImportAdmission,
        val owner: BackupImportAdmission.Owner,
        val permit: BackupImportAdmission.SnapshotPermit,
        val witness: Ready,
    ) {
        fun writer() = BackupSnapshotArchive(admission, owner, permit)
    }
    private fun operation(current: Ready = ready()): Operation {
        val a = BackupImportAdmission()
        val owner = a.beginSelection()!!
        val review = a.reviewBytes(owner, bytes(sample.copy(exportedAt=100))) as BackupImportAdmission.ReviewResult.Ready
        assertTrue(a.confirm(owner, review.review.choice))
        val permit = a.reserveSnapshot(owner,current.baseline)!!
        return Operation(a,owner,permit,current)
    }

    private enum class WriteMode { NORMAL, PARTIAL, THROW, MUTATE_INPUT, FLUSH_THROW, CLOSE_THROW }
    private enum class ReadMode { NORMAL, MISSING, TRUNCATED, EXTRA, TAMPER, ZERO_PROGRESS, INVALID_COUNT, THROW, CLOSE_THROW }

    private class MemoryStore(
        private val writeMode: WriteMode = WriteMode.NORMAL,
        private val readMode: ReadMode = ReadMode.NORMAL,
        private val createThrows: Boolean = false,
        private val onCreate: () -> Unit = {},
        private val onWrite: () -> Unit = {},
        private val onOpen: () -> Unit = {},
    ) : BackupSnapshotArchive.Store {
        val files = linkedMapOf<String,ByteArray>()
        var creates = 0
        var reads = 0
        var writes = 0
        var writeCloses = 0
        var readCloses = 0
        var inputReads = 0

        override fun createNew(archiveId: String): CreatedArchive? {
            creates++
            onCreate()
            if (files.containsKey(archiveId)) return null
            // Synthetic exclusive reservation. Even a later failure leaves
            // bytes (possibly partial) in the store; no cleanup interface.
            var ownedData = byteArrayOf()
            files[archiveId] = ownedData
            if (createThrows) throw IOException("synthetic create may have succeeded")
            val buf = ByteArrayOutputStream()
            val output = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()),0,1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writes++
                    onWrite()
                    when (writeMode) {
                        WriteMode.THROW -> { buf.write(b,off,minOf(1,len)); throw IOException("synthetic write") }
                        WriteMode.PARTIAL -> buf.write(b,off,len/2)
                        WriteMode.MUTATE_INPUT -> {
                            b[off] = (b[off].toInt() xor 1).toByte()
                            buf.write(b,off,len)
                        }
                        else -> buf.write(b,off,len)
                    }
                }
                override fun flush() {
                    if (writeMode == WriteMode.FLUSH_THROW) throw IOException("synthetic flush")
                }
                override fun close() {
                    writeCloses++
                    ownedData = buf.toByteArray()
                    files[archiveId] = ownedData
                    if (writeMode == WriteMode.CLOSE_THROW) throw IOException("synthetic close")
                }
            }
            return CreatedArchive(output) { openOwnedRead(archiveId,ownedData) }
        }

        private fun openOwnedRead(archiveId: String, data: ByteArray): InputStream? {
            reads++
            onOpen()
            // Controlled object-identity witness; never read replacement bytes
            // from the name map, even if a replacement happens to be equal.
            if (files[archiveId] !== data) return null
            if (readMode == ReadMode.MISSING) return null
            if (readMode == ReadMode.THROW) throw IOException("synthetic open")
            val input = when (readMode) {
                ReadMode.TRUNCATED -> data.copyOf(data.size-1)
                ReadMode.EXTRA -> data + byteArrayOf(0)
                ReadMode.TAMPER -> data.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
                else -> data.copyOf()
            }
            val delegate = ByteArrayInputStream(input)
            return object : InputStream() {
                override fun read(): Int { inputReads++; return delegate.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    inputReads++
                    return when (readMode) {
                        ReadMode.ZERO_PROGRESS -> 0
                        ReadMode.INVALID_COUNT -> len+1
                        else -> delegate.read(b,off,len)
                    }
                }
                override fun close() {
                    readCloses++
                    if (readMode == ReadMode.CLOSE_THROW) throw IOException("synthetic read close")
                }
            }
        }
    }

    @Test fun exactLegacySnapshotWriteAndIndependentReadbackReceipt() {
        val op = operation()
        val store = MemoryStore()
        val done = op.writer().write(op.witness,200,id,store) as Result.Archived
        val expected = bytes(sample.copy(exportedAt=200))
        assertTrue(expected.contentEquals(store.files.getValue(id)))
        assertEquals(sha(expected),done.receipt.writtenSha256)
        assertEquals(sha(expected),done.receipt.readbackSha256)
        assertEquals(op.witness.baseline.v1ProjectionSha256,done.receipt.verifiedV1ProjectionSha256)
        assertEquals(op.witness.baseline.typedStateSha256,done.receipt.observedTypedBaselineSha256)
        assertTrue(done.receipt.createdWithoutClobber && done.receipt.closedSuccessfully)
        assertEquals(id,done.receipt.newArchiveId)
        assertEquals(1,store.creates); assertEquals(1,store.writes); assertEquals(1,store.writeCloses)
        assertEquals(1,store.reads); assertEquals(1,store.readCloses)
        assertEquals(BackupV1Decoder.Result.Admitted(sample.copy(exportedAt=200)),
            BackupV1Decoder.decode(store.files.getValue(id)))
        // Only a synthetic Stage B reservation, not an actual transaction.
        assertTrue(op.admission.snapshotCompleted(op.owner,op.permit,done.receipt))
        assertNotNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
    }

    @Test fun explicitEmptyCurrentArchiveIsValidWithoutAuthorizingEmptyReplacement() {
        val op = operation(ready(BackupFile(exportedAt=0,settings=BackupSettings("zh"))))
        val store = MemoryStore()
        val done = op.writer().write(op.witness,321,id,store) as Result.Archived
        assertEquals(BackupV1Decoder.Result.Empty(321,BackupSettings("zh")),
            BackupV1Decoder.decode(store.files.getValue(id)))
        assertEquals(op.witness.baseline.v1ProjectionSha256,done.receipt.verifiedV1ProjectionSha256)
        // The selected replacement is still nonempty; archive of an empty
        // current library is not consent to clear anything.
        assertTrue(op.admission.snapshotCompleted(op.owner,op.permit,done.receipt))
        val commit = op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline)!!
        assertTrue(commit.replacement is BackupImportAdmission.Replacement.NonEmpty)
    }

    @Test fun invalidCurrentBaselineProjectionIdOrTimeNeverOpensStore() {
        val cases: List<(Operation) -> Triple<Ready,Long,String>> = listOf(
            { op -> Triple(op.witness.copy(baseline=op.witness.baseline.copy(typedStateSha256="b".repeat(64))),200L,id) },
            { op -> Triple(op.witness.copy(baseline=op.witness.baseline.copy(timerState=LiveState.UNKNOWN)),200L,id) },
            { op -> Triple(op.witness.copy(v1Projection=sample.copy(exportedAt=1)),200L,id) },
            { op -> Triple(op.witness.copy(v1Projection=sample.copy(settings=BackupSettings("zh"))),200L,id) },
            { op -> Triple(op.witness,0L,id) },
            { op -> Triple(op.witness,200L,"../existing.json") },
            { op -> Triple(op.witness,200L,id.uppercase()) },
        )
        for (case in cases) {
            val op = operation()
            val (current,time,name) = case(op)
            val store = MemoryStore()
            val result = op.writer().write(current,time,name,store)
            assertTrue(result is Result.Hold && !result.archiveMayExist)
            assertEquals(0,store.creates); assertEquals(0,store.reads)
            // A preflight failure consumed this permit, too.
            assertEquals(Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED,true),
                op.writer().write(op.witness,200,id,store))
            assertEquals(0,store.creates)
        }
    }

    @Test fun actualEncodedByteLimitFailsBeforeStoreCreation() {
        val op = operation()
        // Gson escapes each U+0001 into six ASCII bytes; exceeds the
        // independent byte cap during encoding, before Stage A decode.
        val oversized = op.witness.copy(v1Projection=sample.copy(
            recipes=sample.recipes.map { it.copy(note="\u0001".repeat(BackupV1Decoder.MAX_BYTES/6+2)) },
        ))
        val store = MemoryStore()
        assertEquals(Result.Hold(Failure.ENCODE_LIMIT,false),op.writer().write(oversized,200,id,store))
        assertEquals(0,store.creates); assertTrue(store.files.isEmpty())
    }

    @Test fun existingArchiveCollisionNeverOverwritesOrReadsAndCreateFailureRemains() {
        val op = operation()
        val existing = "synthetic preexisting".toByteArray()
        val store = MemoryStore().apply { files[id]=existing.copyOf() }
        assertEquals(Result.Hold(Failure.CREATE_UNCONFIRMED,true),op.writer().write(op.witness,200,id,store))
        assertTrue(existing.contentEquals(store.files.getValue(id)))
        assertEquals(1,store.creates); assertEquals(0,store.writes); assertEquals(0,store.reads)
        val another = operation()
        val uncertain = MemoryStore(createThrows=true)
        assertEquals(Result.Hold(Failure.CREATE_UNCONFIRMED,true),another.writer().write(another.witness,200,id,uncertain))
        assertTrue(uncertain.files.containsKey(id))
        assertEquals(0,uncertain.reads)
    }

    @Test fun partialMutatedOrUnclosedOutputNeverProducesReceipt() {
        for (mode in listOf(WriteMode.PARTIAL,WriteMode.MUTATE_INPUT,WriteMode.THROW,WriteMode.FLUSH_THROW,WriteMode.CLOSE_THROW)) {
            val op = operation()
            val store = MemoryStore(writeMode=mode)
            val result = op.writer().write(op.witness,200,id,store)
            assertTrue(result is Result.Hold && result.archiveMayExist)
            assertEquals(1,store.creates); assertEquals(1,store.writeCloses)
            assertTrue(store.files.containsKey(id))
            if (mode==WriteMode.PARTIAL || mode==WriteMode.MUTATE_INPUT) {
                assertEquals(Failure.READBACK_UNCONFIRMED,(result as Result.Hold).reason)
                assertEquals(1,store.reads)
            } else {
                assertEquals(Failure.WRITE_UNCONFIRMED,(result as Result.Hold).reason)
                assertEquals(0,store.reads)
            }
        }
    }

    @Test fun independentReadbackRejectsTruncationOverrunWrongBytesAndMalformedStream() {
        for (mode in ReadMode.values().filter { it != ReadMode.NORMAL }) {
            val op = operation()
            val store = MemoryStore(readMode=mode)
            assertEquals(Result.Hold(Failure.READBACK_UNCONFIRMED,true),op.writer().write(op.witness,200,id,store))
            assertEquals(1,store.creates); assertEquals(1,store.writeCloses); assertEquals(1,store.reads)
            assertTrue(bytes(sample.copy(exportedAt=200)).contentEquals(store.files.getValue(id)))
            if (mode!=ReadMode.MISSING && mode!=ReadMode.THROW) assertEquals(1,store.readCloses)
        }
    }

    @Test fun staleForgedAndRepeatedPermitsCannotStartArchiveAcrossWriters() {
        val op = operation()
        val store = MemoryStore()
        val wrongOwner = BackupImportAdmission.Owner()
        assertEquals(Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED,true),
            BackupSnapshotArchive(op.admission,wrongOwner,op.permit).write(op.witness,200,id,store))
        assertEquals(0,store.creates)
        val forged = BackupImportAdmission.SnapshotPermit(op.witness.baseline)
        assertEquals(Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED,true),
            BackupSnapshotArchive(op.admission,op.owner,forged).write(op.witness,200,id,store))
        assertEquals(0,store.creates)
        assertTrue(op.writer().write(op.witness,200,id,store) is Result.Archived)
        assertEquals(Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED,true),
            op.writer().write(op.witness,200,"aaaaaaaa-1234-abcd-ef01-1234567890ab",store))
        assertEquals(1,store.creates)
        val stale = operation()
        assertEquals(BackupImportAdmission.CancelResult.DRAINING,stale.admission.cancel(stale.owner))
        val untouched = MemoryStore()
        assertEquals(Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED,true),stale.writer().write(stale.witness,200,id,untouched))
        assertEquals(0,untouched.creates)
    }

    @Test fun cancellationAtCreateWriteOrReadStopsLaterBoundariesAndLeavesArchive() {
        for (stage in listOf("create","write","read")) {
            val op = operation()
            val cancel = { assertEquals(BackupImportAdmission.CancelResult.DRAINING,op.admission.cancel(op.owner)) }
            val store = MemoryStore(
                onCreate=if(stage=="create") cancel else ({}),
                onWrite=if(stage=="write") cancel else ({}),
                onOpen=if(stage=="read") cancel else ({}),
            )
            assertEquals(Result.Hold(Failure.OWNER_LOST,true),op.writer().write(op.witness,200,id,store))
            assertTrue(store.files.containsKey(id))
            assertEquals(1,store.writeCloses)
            if(stage=="create") assertEquals(0,store.writes) else assertEquals(1,store.writes)
            if(stage=="read") { assertEquals(1,store.reads); assertEquals(1,store.readCloses) }
            else assertEquals(0,store.reads)
            assertNull(op.admission.beginSelection())
            assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,null))
            assertNotNull(op.admission.beginSelection())
        }
    }

    private class TerminalStore(
        val createFailure: Throwable? = null,
        val writeFailure: Throwable? = null,
        val flushFailure: Throwable? = null,
        val writeCloseFailure: Throwable? = null,
        val openFailure: Throwable? = null,
        val readFailure: Throwable? = null,
        val readCloseFailure: Throwable? = null,
    ) : BackupSnapshotArchive.Store {
        var creates = 0
        var writes = 0
        var flushes = 0
        var writeCloses = 0
        var reads = 0
        var readCalls = 0
        var readCloses = 0
        var possibleArchive = false
        override fun createNew(archiveId: String): CreatedArchive {
            creates++
            possibleArchive = true
            createFailure?.let { throw it }
            val buffer = ByteArrayOutputStream()
            var ownedData = byteArrayOf()
            val output = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()),0,1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writes++
                    writeFailure?.let { throw it }
                    buffer.write(b,off,len)
                }
                override fun flush() {
                    flushes++
                    flushFailure?.let { throw it }
                }
                override fun close() {
                    writeCloses++
                    ownedData = buffer.toByteArray()
                    writeCloseFailure?.let { throw it }
                }
            }
            return CreatedArchive(output) { openOwnedRead(ownedData) }
        }

        private fun openOwnedRead(data: ByteArray): InputStream {
            reads++
            openFailure?.let { throw it }
            val input = ByteArrayInputStream(data.copyOf())
            return object : InputStream() {
                override fun read(): Int {
                    readCalls++
                    readFailure?.let { throw it }
                    return input.read()
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    readCalls++
                    readFailure?.let { throw it }
                    return input.read(b,off,len)
                }
                override fun close() {
                    readCloses++
                    readCloseFailure?.let { throw it }
                }
            }
        }
    }

    private fun expectTerminal(
        expected: Throwable,
        op: Operation,
        store: BackupSnapshotArchive.Store,
        current: Ready = op.witness,
    ) {
        var observed: Throwable? = null
        try { op.writer().write(current,200,id,store) }
        catch (failure: Throwable) { observed = failure }
        assertSame(expected, observed)
        // No ordinary body/close exception is attached as suppressed raw
        // data to the terminal throwable selected by this protocol.
        assertTrue(expected.suppressed.isEmpty())
        // Claim consumed; no new writer may retry the same permit.
        val unused = MemoryStore()
        assertEquals(Result.Hold(Failure.STALE_OR_ALREADY_ATTEMPTED,true),
            op.writer().write(op.witness,200,id,unused))
        assertEquals(0,unused.creates)
    }

    @Test fun cancellationAtEveryArchiveBoundaryPropagatesAndClosesAcquiredStreamsOnce() {
        for (stage in listOf("create","write","flush","writeClose","openRead","read","readClose")) {
            val op = operation()
            val cancellation = CancellationException("synthetic terminal")
            val store = TerminalStore(
                createFailure=cancellation.takeIf { stage=="create" },
                writeFailure=cancellation.takeIf { stage=="write" },
                flushFailure=cancellation.takeIf { stage=="flush" },
                writeCloseFailure=cancellation.takeIf { stage=="writeClose" },
                openFailure=cancellation.takeIf { stage=="openRead" },
                readFailure=cancellation.takeIf { stage=="read" },
                readCloseFailure=cancellation.takeIf { stage=="readClose" },
            )
            expectTerminal(cancellation,op,store)
            assertTrue(store.possibleArchive)
            assertEquals(1,store.creates)
            assertEquals(if(stage=="create") 0 else 1,store.writeCloses)
            assertEquals(if(stage in listOf("openRead","read","readClose")) 1 else 0,store.reads)
            assertEquals(if(stage in listOf("read","readClose")) 1 else 0,store.readCloses)
            // Only the real adapter may declare drained completion. Here all
            // acquired controlled fake streams have been closed exactly once.
            assertNull(op.admission.beginSelection())
            assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,null))
            assertNotNull(op.admission.beginSelection())
        }
    }

    @Test fun encodingCancellationIsNotMisreportedAsOrdinaryProjectionFailure() {
        val op = operation()
        val cancellation = CancellationException("synthetic encoding terminal")
        val recipes = object : AbstractList<BackupRecipe>() {
            override val size: Int get() = 1
            override fun get(index: Int): BackupRecipe = throw cancellation
        }
        val current = op.witness.copy(v1Projection=sample.copy(recipes=recipes))
        val store = MemoryStore()
        expectTerminal(cancellation,op,store,current)
        assertEquals(0,store.creates); assertEquals(0,store.reads)
    }

    @Test fun outputBodyAndCloseTerminalPrecedenceNeverLetsOrdinarySuppressFatalOrCancellation() {
        fun one(body: Throwable, close: Throwable, selected: Throwable) {
            val op = operation()
            val store = TerminalStore(writeFailure=body,writeCloseFailure=close)
            expectTerminal(selected,op,store)
            assertTrue(store.possibleArchive)
            assertEquals(1,store.writeCloses); assertEquals(0,store.reads)
        }
        run {
            val terminal = CancellationException("close")
            one(IOException("ordinary body"),terminal,terminal)
        }
        run {
            val terminal = AssertionError("close fatal")
            one(IOException("ordinary body"),terminal,terminal)
        }
        run {
            val terminal = Throwable("non-Exception close fatal")
            one(CancellationException("body"),terminal,terminal)
        }
        run {
            val terminal = AssertionError("body fatal")
            one(terminal,CancellationException("close"),terminal)
        }
        run {
            val terminal = AssertionError("first fatal")
            one(terminal,AssertionError("second fatal"),terminal)
        }
        run {
            val terminal = CancellationException("first cancellation")
            one(terminal,CancellationException("second cancellation"),terminal)
        }
        run {
            val terminal = CancellationException("body")
            one(terminal,IOException("ordinary close"),terminal)
        }
    }

    @Test fun inputBodyAndCloseTerminalPrecedenceAlsoClosesExactlyOnce() {
        fun one(body: Throwable, close: Throwable, selected: Throwable) {
            val op = operation()
            val store = TerminalStore(readFailure=body,readCloseFailure=close)
            expectTerminal(selected,op,store)
            assertTrue(store.possibleArchive)
            assertEquals(1,store.writeCloses); assertEquals(1,store.reads); assertEquals(1,store.readCloses)
        }
        run {
            val terminal = CancellationException("close")
            one(IOException("ordinary body"),terminal,terminal)
        }
        run {
            val terminal = AssertionError("close fatal")
            one(IOException("ordinary body"),terminal,terminal)
        }
        run {
            val terminal = AssertionError("close fatal")
            one(CancellationException("body"),terminal,terminal)
        }
        run {
            val terminal = Throwable("non-Exception body fatal")
            one(terminal,CancellationException("close"),terminal)
        }
        run {
            val terminal = AssertionError("first fatal")
            one(terminal,AssertionError("second fatal"),terminal)
        }
        run {
            val terminal = CancellationException("first cancellation")
            one(terminal,CancellationException("second cancellation"),terminal)
        }
    }

    @Test fun reentrantStoreCannotPrepareOrDrainWithForgedReceiptOrCapability() {
        val op = operation()
        val forged = BackupImportAdmission.SnapshotReceipt(
            id,true,true,"c".repeat(64),"c".repeat(64),
            op.witness.baseline.v1ProjectionSha256,op.witness.baseline.typedStateSha256,
        )
        // Even an unclaimed perfectly shaped receipt is not provenance.
        assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,forged))
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
        var callbacks = 0
        val reenter = {
            callbacks++
            assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,forged))
            assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,null))
            assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
            assertNull(op.admission.claimArchiveAttempt(op.owner,op.permit))
            assertFalse(op.admission.finishArchiveAttempt(
                op.owner,op.permit,BackupImportAdmission.ArchiveAttempt(),forged,
            ))
            assertNull(op.admission.beginSelection())
        }
        val store = MemoryStore(onCreate=reenter,onWrite=reenter,onOpen=reenter)
        val result = op.writer().write(op.witness,200,id,store) as Result.Archived
        assertEquals(3,callbacks)
        assertEquals(1,store.writeCloses); assertEquals(1,store.readCloses)
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
        val equalButUnminted = result.receipt.copy()
        assertEquals(result.receipt,equalButUnminted)
        assertTrue(result.receipt !== equalButUnminted)
        assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,equalButUnminted))
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
        assertTrue(op.admission.snapshotCompleted(op.owner,op.permit,result.receipt))
        assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,result.receipt))
        assertNotNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
    }

    @Test fun canceledAfterMintDiscardsDrainedExactReceiptWithoutPreparingCommit() {
        val op = operation()
        val result = op.writer().write(op.witness,200,id,MemoryStore()) as Result.Archived
        assertEquals(BackupImportAdmission.CancelResult.DRAINING,op.admission.cancel(op.owner))
        assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,result.receipt.copy()))
        assertNull(op.admission.beginSelection())
        assertFalse(op.admission.snapshotCompleted(op.owner,op.permit,result.receipt))
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
        assertNotNull(op.admission.beginSelection())
    }

    @Test fun immutableObjectLeaseRejectsSameNameEqualBytesReplacement() {
        val op = operation()
        lateinit var store: MemoryStore
        store = MemoryStore(onOpen={
            val original = store.files.getValue(id)
            // Same id and bytes, different controlled object identity.
            store.files[id] = original.copyOf()
        })
        assertEquals(Result.Hold(Failure.READBACK_UNCONFIRMED,true),op.writer().write(op.witness,200,id,store))
        assertEquals(1,store.creates); assertEquals(1,store.writeCloses); assertEquals(1,store.reads)
        assertEquals(0,store.readCloses)
        assertTrue(bytes(sample.copy(exportedAt=200)).contentEquals(store.files.getValue(id)))
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
    }

    @Test fun concurrentWriterInstancesForSamePermitHaveOnlyOneCreation() {
        val op = operation()
        val store = MemoryStore()
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val accepted = AtomicInteger()
        val held = AtomicInteger()
        repeat(2) {
            Thread {
                try {
                    if (start.await(10,TimeUnit.SECONDS)) {
                        when (op.writer().write(op.witness,200,id,store)) {
                            is Result.Archived -> accepted.incrementAndGet()
                            is Result.Hold -> held.incrementAndGet()
                        }
                    }
                } finally { done.countDown() }
            }.start()
        }
        start.countDown()
        assertTrue(done.await(15,TimeUnit.SECONDS))
        assertEquals(1,accepted.get()); assertEquals(1,held.get())
        assertEquals(1,store.creates); assertEquals(1,store.writes); assertEquals(1,store.reads)
    }
    @Test fun pairedProcessRevocationBeforeCreateNeverStartsArchive() {
        val op=operation()
        val store=MemoryStore()
        var checks=0
        val held=op.writer().write(op.witness,200,id,store,pairedAuthority={ checks++; false })
        assertEquals(Result.Hold(Failure.OWNER_LOST,false),held)
        assertTrue(checks>0)
        assertEquals(0,store.creates)
        assertEquals(0,store.writes)
        assertEquals(0,store.reads)
        assertTrue(store.files.isEmpty())
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
    }

    @Test fun pairedRootRevocationAfterOpenStopsNewReadButClosesAcquiredResource() {
        val op=operation()
        var alive=true
        val store=MemoryStore(onOpen={ alive=false })
        val held=op.writer().write(op.witness,200,id,store,pairedAuthority={ alive })
        assertEquals(Result.Hold(Failure.OWNER_LOST,true),held)
        assertEquals(1,store.creates); assertEquals(1,store.writes)
        assertEquals(1,store.writeCloses); assertEquals(1,store.reads)
        assertEquals(0,store.inputReads); assertEquals(1,store.readCloses)
        assertNull(op.admission.reserveCommit(op.owner,op.permit,op.witness.baseline))
        assertNotNull(store.files[id])
    }
}
