package cn.levanll.stoveside.backup

import java.security.MessageDigest
import java.util.Collections
import cn.levanll.stoveside.backup.BackupPreferenceTransition.Captured
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import java.util.concurrent.CancellationException
import cn.levanll.stoveside.backup.BackupStateWitness.Result.Ready

/**
 * Pure Stage B import protocol. The caller owns bounded document IO, coherent
 * typed observations, archive durability/readback and one atomic transaction.
 * These types are not proof that those operations happened.
 *
 * The protocol never invokes a database, a snapshot, a timer, a preference,
 * a restoration or a fallback. One owner may reserve one commit only.
 */
internal class BackupImportAdmission {
    enum class Choice { REPLACE_WITH_V1, CLEAR_EXPLICIT_EMPTY }
    enum class LiveState { QUIESCENT, ACTIVE, UNKNOWN }
    enum class CancelResult { CANCELLED, DRAINING, COMMIT_ALREADY_RESERVED, STALE }
    enum class TransactionObservation { COMMITTED, ROLLED_BACK, UNKNOWN }
    enum class FinishResult { CHECK_COMMITTED_STATE, ROLLBACK_REPORTED_EXACT, UNCONFIRMED, STALE }

    class Owner internal constructor()
    data class Review(val choice: Choice, val recipes: Int, val cooks: Int)
    sealed interface ReviewResult {
        data class Ready(val review: Review) : ReviewResult
        data class Rejected(val reason: BackupV1Decoder.Rejection) : ReviewResult
        data object Stale : ReviewResult
    }

    data class TableSequence(val actualMaxId: Long, val sequence: Long?)
    data class Sequences(
        val recipes: TableSequence,
        val steps: TableSequence,
        val cooks: TableSequence,
        val cookSteps: TableSequence,
    )

    /**
     * Future adapter must supply a coherent, complete typed four-table +
     * schema + sequence + relevant preferences witness, a separately
     * canonicalized v1 projection witness, and current quiescence evidence.
     * Neither a v1 archive digest nor an absent running-steps row alone
     * proves the full state or timer quiescence.
     */
    data class Baseline(
        val typedStateSha256: String,
        val v1ProjectionSha256: String,
        val cookState: LiveState,
        val timerState: LiveState,
        val sequences: Sequences,
    )

    class SnapshotPermit internal constructor(val baseline: Baseline)
    class ArchiveAttempt internal constructor()
    class RoomAttempt internal constructor()

    /** Exact operation-minted terminal receipt, not a caller-provided digest. */
    class TrustedRoomReceipt internal constructor(
        val observation: TransactionObservation,
        val terminal: Ready,
        val requestedLang: String,
    )

    enum class LanguageFinish { VERIFIED_TARGET, UNCONFIRMED, STALE }

    /** Separate fixed-key reservation; not an ordinary preference ticket or receipt. */
    class LanguagePermit internal constructor(
        val requestedLang: String,
        val before: Prefs,
        val after: Prefs,
        internal val expectedTypedSha: String,
        internal val expectedProjectionSha: String,
    )
    class LanguageAttempt internal constructor()
    class TrustedLanguageReceipt internal constructor(val after: Prefs)

    /**
     * Values are assertions from a future independently verified archive
     * adapter: not permissions to write or delete files on their own.
     */
    data class SnapshotReceipt(
        val newArchiveId: String,
        val createdWithoutClobber: Boolean,
        val closedSuccessfully: Boolean,
        val writtenSha256: String,
        val readbackSha256: String,
        val verifiedV1ProjectionSha256: String,
        val observedTypedBaselineSha256: String,
    )

    sealed interface Replacement {
        data class NonEmpty(val payload: BackupFile) : Replacement
        data class ExplicitEmpty(val exportedAt: Long, val settings: BackupSettings) : Replacement
    }

    /**
     * This is a one-time reservation, not a transaction result. Future DAO
     * adapter must recheck the exact baseline and quiescence within its
     * serialized transaction boundary before any clear or write.
     */
    class CommitPermit internal constructor(
        val sourceSha256: String,
        val baseline: Baseline,
        val archive: SnapshotReceipt,
        val replacement: Replacement,
    )

    private enum class Phase { READING, DECODING, REVIEW, CONFIRMED, SNAPSHOT, PREPARED, COMMIT, COMMIT_HOLD, DRAIN_READ, DRAIN_DECODE, DRAIN_SNAPSHOT }
    private class Operation(val owner: Owner, val trusted: Boolean) {
        var phase = Phase.READING
        var replacement: Replacement? = null
        var sourceSha256: String? = null
        var review: Review? = null
        var snapshot: SnapshotPermit? = null
        // Private operation-owned capability and completion witness. A
        // constructible typed receipt alone is never an archival result.
        var archiveAttempt: ArchiveAttempt? = null
        var archiveDrained = false
        var mintedArchive: SnapshotReceipt? = null
        var archive: SnapshotReceipt? = null
        var commit: CommitPermit? = null
        var roomAttempt: RoomAttempt? = null
        var roomObservation: TransactionObservation? = null
        var roomDigest: String? = null
        var trustedPrior: Ready? = null
        var trustedFresh: Ready? = null
        var trustedTerminalAttempted = false
        var mintedTrustedRoom: TrustedRoomReceipt? = null
        var acceptedTrustedTarget: TrustedRoomReceipt? = null
        var languagePermit: LanguagePermit? = null
        var languageAttempt: LanguageAttempt? = null
        var languageTerminalAttempted = false
        var mintedLanguage: TrustedLanguageReceipt? = null
        var languageFinalAttempted = false
    }
    private var current: Operation? = null

    /** Existing synthetic protocol lane, never a production transaction owner. */
    @Synchronized fun beginSelection(): Owner? = begin(false)

    /** Inactive exact trusted lane for a future app-owned physical coordinator. */
    @Synchronized internal fun beginTrustedSelection(): Owner? = begin(true)

    private fun begin(trusted: Boolean): Owner? {
        if (current != null) return null
        val owner = Owner()
        current = Operation(owner,trusted)
        return owner
    }

    /** The expensive pure decoder is outside the lock; the owner must still be current on completion. */
    fun reviewBytes(owner: Owner, bytes: ByteArray): ReviewResult {
        synchronized(this) {
            val op = current ?: return ReviewResult.Stale
            if (op.owner !== owner) return ReviewResult.Stale
            if (op.phase == Phase.DRAIN_READ) {
                // Reader reports terminal bytes after cancellation: discard.
                current = null
                return ReviewResult.Stale
            }
            if (op.phase != Phase.READING) return ReviewResult.Stale
            op.phase = Phase.DECODING
        }
        val (decoded, sourceDigest) = if (bytes.size > BackupV1Decoder.MAX_BYTES) {
            BackupV1Decoder.Result.Rejected(BackupV1Decoder.Rejection.SIZE_LIMIT) to null
        } else {
            try {
                val copy = bytes.copyOf()
                BackupV1Decoder.decode(copy) to sha256(copy)
            } catch (_: Exception) {
                // Do not expose provider/decoder exception detail. No side
                // effects have occurred, and the owner terminates below.
                BackupV1Decoder.Result.Rejected(BackupV1Decoder.Rejection.MALFORMED) to null
            }
        }
        return synchronized(this) {
            val op = current
            if (op == null || op.owner !== owner) return@synchronized ReviewResult.Stale
            if (op.phase == Phase.DRAIN_DECODE) {
                current = null
                return@synchronized ReviewResult.Stale
            }
            if (op.phase != Phase.DECODING) return@synchronized ReviewResult.Stale
            when (decoded) {
                is BackupV1Decoder.Result.Rejected -> {
                    current = null
                    ReviewResult.Rejected(decoded.reason)
                }
                is BackupV1Decoder.Result.Admitted -> {
                    val review = Review(Choice.REPLACE_WITH_V1, decoded.payload.recipes.size, decoded.payload.cooks.size)
                    op.replacement = Replacement.NonEmpty(decoded.payload)
                    op.sourceSha256 = sourceDigest
                    op.review = review
                    op.phase = Phase.REVIEW
                    ReviewResult.Ready(review)
                }
                is BackupV1Decoder.Result.Empty -> {
                    val review = Review(Choice.CLEAR_EXPLICIT_EMPTY, 0, 0)
                    op.replacement = Replacement.ExplicitEmpty(decoded.exportedAt, decoded.settings)
                    op.sourceSha256 = sourceDigest
                    op.review = review
                    op.phase = Phase.REVIEW
                    ReviewResult.Ready(review)
                }
            }
        }
    }

    /** Picker cancelled, provider failed, or cancelled reader has fully drained without bytes. */
    @Synchronized fun readFinishedWithoutBytes(owner: Owner): Boolean {
        val op = current ?: return false
        if (op.owner !== owner || (op.phase != Phase.READING && op.phase != Phase.DRAIN_READ)) return false
        current = null
        return true
    }

    /** Selecting a document is not consent. Wrong choice does not advance the owner. */
    @Synchronized fun confirm(owner: Owner, explicitChoice: Choice): Boolean {
        val op = owned(owner, Phase.REVIEW) ?: return false
        if (op.review?.choice != explicitChoice) return false
        op.phase = Phase.CONFIRMED
        return true
    }

    /**
     * Fail closed on missing/active/unknown or inconsistent current evidence.
     * A rejected reservation ends the owner; no silent retry.
     */
    @Synchronized fun reserveSnapshot(owner: Owner, baseline: Baseline): SnapshotPermit? {
        val op = owned(owner, Phase.CONFIRMED) ?: return null
        if (op.trusted) return null
        return reserveSnapshotFor(op,baseline)
    }

    /** Trusted initial witness must be complete, not only a typed hash. */
    @Synchronized internal fun reserveTrustedSnapshot(owner: Owner, prior: Ready): SnapshotPermit? {
        val op=owned(owner,Phase.CONFIRMED) ?: return null
        if (!op.trusted) return null
        if (!trustedReady(prior)) { current=null; return null }
        val permit=reserveSnapshotFor(op,prior.baseline) ?: return null
        op.trustedPrior=prior
        return permit
    }

    private fun reserveSnapshotFor(op: Operation,baseline: Baseline): SnapshotPermit? {
        val replacement = op.replacement
        if (replacement == null || !validBaseline(baseline, replacement)) {
            current = null
            return null
        }
        val permit = SnapshotPermit(baseline)
        op.snapshot = permit
        op.phase = Phase.SNAPSHOT
        return permit
    }

    /** Claim one archive capability only while the exact snapshot owner is active. */
    @Synchronized internal fun claimArchiveAttempt(owner: Owner, permit: SnapshotPermit): ArchiveAttempt? {
        val op = owned(owner, Phase.SNAPSHOT) ?: return null
        if (op.snapshot !== permit || op.archiveAttempt != null) return null
        return ArchiveAttempt().also { op.archiveAttempt = it }
    }

    /** The private writer capability is checked before each new external boundary. */
    @Synchronized internal fun archiveAttemptStillOwned(
        owner: Owner,
        permit: SnapshotPermit,
        attempt: ArchiveAttempt,
    ): Boolean {
        val op = owned(owner, Phase.SNAPSHOT) ?: return false
        return op.snapshot === permit && op.archiveAttempt === attempt && !op.archiveDrained
    }

    /**
     * Only the holder of the exact one-use capability may report writer
     * drain, after all acquired resources have actually closed. A successful
     * typed receipt is minted by referential registration; a canceled/failed
     * attempt drains without minting. The external adapter must additionally
     * prove its physical IO has drained; this is not filesystem evidence.
     */
    @Synchronized internal fun finishArchiveAttempt(
        owner: Owner,
        permit: SnapshotPermit,
        attempt: ArchiveAttempt,
        receipt: SnapshotReceipt?,
    ): Boolean {
        val op = current ?: return false
        if (op.owner !== owner || op.snapshot !== permit || op.archiveAttempt !== attempt ||
            op.archiveDrained || (op.phase != Phase.SNAPSHOT && op.phase != Phase.DRAIN_SNAPSHOT)
        ) return false
        op.archiveDrained = true
        val minted = receipt?.takeIf { op.phase == Phase.SNAPSHOT && validReceipt(permit.baseline, it) }
        op.mintedArchive = minted
        return minted != null
    }

    /**
     * Only the exact drained writer-minted object may prepare a commit.
     * A constructible equal/copy receipt, unclaimed or still-active attempt
     * cannot advance or release the owner. A canceled drained result is
     * discarded; null is a terminal failure only when no worker is active.
     */
    @Synchronized fun snapshotCompleted(owner: Owner, permit: SnapshotPermit, receipt: SnapshotReceipt?): Boolean {
        val op = current ?: return false
        if (op.owner !== owner || op.snapshot !== permit) return false
        val inFlight = op.archiveAttempt != null && !op.archiveDrained
        if (inFlight) return false
        if (op.phase == Phase.DRAIN_SNAPSHOT) {
            if (receipt != null && op.mintedArchive !== receipt) return false
            current = null
            return false
        }
        if (op.phase != Phase.SNAPSHOT) return false
        if (receipt == null) {
            current = null
            return false
        }
        if (op.archiveAttempt == null || !op.archiveDrained || op.mintedArchive !== receipt ||
            !validReceipt(permit.baseline, receipt)
        ) return false
        op.mintedArchive = null // consume exact minted receipt once
        op.archive = receipt
        op.phase = Phase.PREPARED
        return true
    }

    /** Fresh complete baseline must match; this admission is still not the actual transaction. */
    @Synchronized fun reserveCommit(owner: Owner, permit: SnapshotPermit, fresh: Baseline): CommitPermit? {
        val op = owned(owner, Phase.PREPARED) ?: return null
        if (op.trusted) return null
        return reserveCommitFor(op,permit,fresh)
    }

    /** Trusted fresh read is independently captured and matches full prior. */
    @Synchronized internal fun reserveTrustedCommit(owner: Owner,permit: SnapshotPermit,
                                                    fresh: Ready): CommitPermit? {
        val op=owned(owner,Phase.PREPARED) ?: return null
        if (!op.trusted || op.snapshot !== permit) return null
        val prior=op.trustedPrior
        if (prior == null || fresh === prior || !trustedReady(fresh) || !sameTyped(prior,fresh)) {
            current=null
            return null
        }
        val commit=reserveCommitFor(op,permit,fresh.baseline) ?: return null
        op.trustedFresh=fresh
        return commit
    }

    private fun reserveCommitFor(op: Operation,permit: SnapshotPermit,fresh: Baseline): CommitPermit? {
        if (op.snapshot !== permit) return null
        val replacement = op.replacement
        val source = op.sourceSha256
        val archive = op.archive
        if (replacement == null || source == null || archive == null ||
            fresh != permit.baseline || !validBaseline(fresh, replacement) || !validReceipt(fresh, archive)
        ) {
            current = null
            return null
        }
        val commit = CommitPermit(source, fresh, archive, replacement)
        op.commit = commit
        op.phase = Phase.COMMIT
        return commit
    }

    /** Exact trusted mode and preimage identity for the inactive Room adapter. */
    @Synchronized internal fun isTrustedRoomCommit(owner: Owner,permit: CommitPermit): Boolean {
        val op=owned(owner,Phase.COMMIT) ?: return false
        return op.trusted && op.commit === permit
    }

    @Synchronized internal fun trustedRoomInputs(owner: Owner,permit: CommitPermit,prior: Ready): Boolean {
        val op=owned(owner,Phase.COMMIT) ?: return false
        return op.trusted && op.commit === permit && op.trustedPrior === prior &&
            op.trustedFresh != null && op.roomAttempt == null
    }

    /** One exact inactive Room attempt; no new attempt after failure or rollback. */
    @Synchronized internal fun claimRoomAttempt(owner: Owner, permit: CommitPermit): RoomAttempt? {
        val op = owned(owner, Phase.COMMIT) ?: return null
        if (op.commit !== permit || op.roomAttempt != null) return null
        return RoomAttempt().also { op.roomAttempt = it }
    }

    @Synchronized internal fun roomAttemptStillOwned(owner: Owner, permit: CommitPermit,
                                                    attempt: RoomAttempt): Boolean {
        val op = owned(owner, Phase.COMMIT) ?: return false
        return op.commit === permit && op.roomAttempt === attempt && op.roomObservation == null &&
            (!op.trusted || !op.trustedTerminalAttempted)
    }

    /** Only the exact drained worker registers a verified terminal observation. */
    @Synchronized internal fun finishRoomAttempt(owner: Owner, permit: CommitPermit, attempt: RoomAttempt,
                                                 observation: TransactionObservation, digest: String): Boolean {
        val op = owned(owner, Phase.COMMIT) ?: return false
        if (op.trusted || !roomAttemptStillOwned(owner,permit,attempt) || !isDigest(digest) ||
            observation == TransactionObservation.UNKNOWN ||
            (observation == TransactionObservation.ROLLED_BACK && digest != permit.baseline.typedStateSha256)
        ) return false
        op.roomObservation = observation
        op.roomDigest = digest
        return true
    }

    /**
     * Paired process reservation may fail after trusted protocol reservation.
     * Only this exact unclaimed permit can be abandoned. The trusted caller
     * must additionally prove that no physical Room worker was launched and
     * reader/archive IO drained; no claimed/unknown attempt can be released.
     */
    @Synchronized internal fun abortUnstartedTrustedCommit(owner: Owner,permit: CommitPermit): Boolean {
        val op=owned(owner,Phase.COMMIT) ?: return false
        if (!op.trusted || op.commit !== permit || op.roomAttempt != null ||
            op.roomObservation != null || op.trustedTerminalAttempted || op.mintedTrustedRoom != null ||
            op.acceptedTrustedTarget != null) return false
        current=null
        return true
    }

    /** Exact claimed native attempt ended without verified physical terminal evidence. */
    @Synchronized internal fun markTrustedRoomUnconfirmed(owner: Owner,permit: CommitPermit,
                                                          attempt: RoomAttempt): Boolean {
        val op=owned(owner,Phase.COMMIT) ?: return false
        if (!op.trusted || !roomAttemptStillOwned(owner,permit,attempt)) return false
        op.trustedTerminalAttempted=true
        op.phase=Phase.COMMIT_HOLD
        return true
    }

    /**
     * Future trusted Room adapter calls only after the actual write body
     * and independent terminal read both returned/drained, on the exact
     * same owner and private attempt. This is referential admission, not
     * independent database provenance. Synthetic claims never mint it.
     */
    @Synchronized internal fun mintTrustedRoomTerminal(owner: Owner,permit: CommitPermit,
        attempt: RoomAttempt,observation: TransactionObservation,terminal: Ready): TrustedRoomReceipt? {
        val op=owned(owner,Phase.COMMIT) ?: return null
        if (!op.trusted || !roomAttemptStillOwned(owner,permit,attempt) ||
            op.trustedTerminalAttempted || op.mintedTrustedRoom != null) return null
        // Exact terminal report is one-shot, including unknown or malformed
        // evidence. Do not let an old failed attempt mint a later receipt.
        op.trustedTerminalAttempted=true
        fun hold(): TrustedRoomReceipt? { op.phase=Phase.COMMIT_HOLD; return null }
        try {
            val prior=op.trustedPrior ?: return hold()
            val precommit=op.trustedFresh ?: return hold()
            if (terminal === prior || terminal === precommit || !trustedReady(terminal)) return hold()
            val requestedLang=when(val replacement=permit.replacement) {
                is Replacement.NonEmpty -> replacement.payload.settings.lang
                is Replacement.ExplicitEmpty -> replacement.settings.lang
            }
            val priorDetail=prior.detail ?: return hold()
            val terminalDetail=terminal.detail ?: return hold()
            when(observation) {
                TransactionObservation.ROLLED_BACK -> if (!sameTyped(prior,terminal)) return hold()
                TransactionObservation.COMMITTED -> {
                    // An independently verified E1 target still needs exact
                    // immutable terminal detail and old prefs before language.
                    if (sameTyped(prior,terminal) || terminal.baseline.typedStateSha256 == prior.baseline.typedStateSha256 ||
                        terminalDetail.prefs != priorDetail.prefs ||
                        terminal.baseline.v1ProjectionSha256 != targetProjection(permit.replacement,priorDetail.prefs.effectiveLang)
                    ) return hold()
                }
                TransactionObservation.UNKNOWN -> return hold()
            }
            val receipt=TrustedRoomReceipt(observation,terminal,requestedLang)
            op.roomObservation=observation
            op.roomDigest=terminal.baseline.typedStateSha256
            op.mintedTrustedRoom=receipt
            return receipt
        } catch (t: Throwable) {
            op.phase=Phase.COMMIT_HOLD
            throw t
        }
    }

    /**
     * Exact committed terminal receipt consumed once. Preserve the owner
     * and full target detail for later distinct import-language/final-state
     * proof; no production target release or physical preference API in this slice.
     */
    @Synchronized internal fun acceptTrustedTarget(owner: Owner,permit: CommitPermit,
                                                    receipt: TrustedRoomReceipt): FinishResult {
        val op=owned(owner,Phase.COMMIT) ?: return FinishResult.STALE
        if (!op.trusted || op.commit !== permit || op.mintedTrustedRoom !== receipt ||
            receipt.observation != TransactionObservation.COMMITTED ||
            op.roomObservation != receipt.observation || op.roomDigest != receipt.terminal.baseline.typedStateSha256)
            return FinishResult.STALE
        op.mintedTrustedRoom=null
        op.acceptedTrustedTarget=receipt
        op.phase=Phase.COMMIT_HOLD
        return FinishResult.CHECK_COMMITTED_STATE
    }

    private fun exactPrefs(value: Prefs): Captured? {
        val expected = value.raw.size
        if (expected !in 0..2) return null
        val raw = LinkedHashMap<String,String>()
        val entries = value.raw.entries.iterator()
        var count = 0
        while (entries.hasNext()) {
            if (count >= 2) return null
            val entry = entries.next()
            val text = (entry.value as? Cell.Text)?.value ?: return null
            if (raw.put(entry.key,text) != null) return null
            count++
        }
        if (count != expected || value.raw.size != expected || raw.size != expected) return null
        return BackupPreferenceTransition.capture(raw)?.takeIf { it.prefs == value }
    }

    /**
     * Pure next-stage planning only. Exact paired process ownership and a
     * real physical fixed-lang worker are separate activation requirements.
     */
    @Synchronized internal fun reserveTrustedLanguage(owner: Owner,commit: CommitPermit,
        target: TrustedRoomReceipt): LanguagePermit? {
        val op=owned(owner,Phase.COMMIT_HOLD) ?: return null
        if (!op.trusted || op.commit !== commit || op.acceptedTrustedTarget !== target ||
            op.languagePermit != null || target.requestedLang !in listOf("zh","en")) return null
        val before=exactPrefs(target.terminal.detail?.prefs ?: return null)?.prefs ?: return null
        val raw=LinkedHashMap(before.raw)
        raw[BackupPreferenceTransition.Key.LANG.wire]=Cell.Text(target.requestedLang)
        val after=Prefs(Collections.unmodifiableMap(raw),target.requestedLang,before.effectiveAlarmMode)
        if (exactPrefs(after) == null) return null
        val typed=BackupStateWitness.expectedLanguageTypedSha(target.terminal,after) ?: return null
        val projection=BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.Result.Admitted(
            target.terminal.v1Projection.copy(settings=BackupSettings(target.requestedLang)))) ?: return null
        return LanguagePermit(target.requestedLang,before,after,typed,projection).also { op.languagePermit=it }
    }

    @Synchronized internal fun claimTrustedLanguageAttempt(owner: Owner,commit: CommitPermit,
        permit: LanguagePermit): LanguageAttempt? {
        val op=owned(owner,Phase.COMMIT_HOLD) ?: return null
        if (!op.trusted || op.commit !== commit || op.languagePermit !== permit ||
            op.languageAttempt != null || op.languageTerminalAttempted) return null
        return LanguageAttempt().also { op.languageAttempt=it }
    }

    @Synchronized internal fun languageAttemptStillOwned(owner: Owner,commit: CommitPermit,
        permit: LanguagePermit,attempt: LanguageAttempt): Boolean {
        val op=owned(owner,Phase.COMMIT_HOLD) ?: return false
        return op.trusted && op.commit === commit && op.languagePermit === permit &&
            op.languageAttempt === attempt && !op.languageTerminalAttempted && op.mintedLanguage == null
    }

    @Synchronized internal fun markTrustedLanguageUnconfirmed(owner: Owner,commit: CommitPermit,
        permit: LanguagePermit,attempt: LanguageAttempt): Boolean {
        if (!languageAttemptStillOwned(owner,commit,permit,attempt)) return false
        checkNotNull(current).languageTerminalAttempted=true
        return true
    }

    /**
     * Trusted future physical writer only, after one synchronous commit
     * and actual raw readback/drain under the exact paired process owner.
     * Constructible captures alone do not prove native persistence.
     */
    @Synchronized internal fun mintTrustedLanguageTerminal(owner: Owner,commit: CommitPermit,
        permit: LanguagePermit,attempt: LanguageAttempt,before: Captured?,after: Captured?,
        committed: Boolean): TrustedLanguageReceipt? {
        if (!languageAttemptStillOwned(owner,commit,permit,attempt)) return null
        val op=checkNotNull(current)
        op.languageTerminalAttempted=true
        if (before?.prefs != permit.before || after?.prefs != permit.after ||
            !BackupPreferenceTransition.verified(before,after,BackupPreferenceTransition.Key.LANG,
                permit.requestedLang,committed)) return null
        return TrustedLanguageReceipt(permit.after).also { op.mintedLanguage=it }
    }

    /**
     * Release only after a distinct independent actual final full witness,
     * including verified current logical language and unchanged target rows.
     * Paired process owner still requires its own exact terminal drain.
     */
    @Synchronized internal fun finishTrustedLanguage(owner: Owner,commit: CommitPermit,
        permit: LanguagePermit,receipt: TrustedLanguageReceipt,fresh: Ready): LanguageFinish {
        val op=owned(owner,Phase.COMMIT_HOLD) ?: return LanguageFinish.STALE
        val target=op.acceptedTrustedTarget ?: return LanguageFinish.STALE
        if (!op.trusted || op.commit !== commit || op.languagePermit !== permit ||
            op.mintedLanguage !== receipt || !op.languageTerminalAttempted || op.languageFinalAttempted)
            return LanguageFinish.STALE
        op.languageFinalAttempted=true
        val detail=fresh.detail ?: return LanguageFinish.UNCONFIRMED
        val expected=target.terminal.detail ?: return LanguageFinish.UNCONFIRMED
        if (fresh === op.trustedPrior || fresh === op.trustedFresh || fresh === target.terminal ||
            !trustedReady(fresh) || receipt.after != permit.after || detail.rows != expected.rows ||
            detail.prefs != permit.after || fresh.baseline.sequences != target.terminal.baseline.sequences ||
            fresh.baseline.typedStateSha256 != permit.expectedTypedSha ||
            fresh.baseline.v1ProjectionSha256 != permit.expectedProjectionSha ||
            fresh.v1Projection != target.terminal.v1Projection.copy(settings=BackupSettings(permit.requestedLang)) ||
            BackupStateWitness.expectedLanguageTypedSha(fresh,detail.prefs) != permit.expectedTypedSha)
            return LanguageFinish.UNCONFIRMED
        current=null
        return LanguageFinish.VERIFIED_TARGET
    }

    /**
     * Trusted prior release also requires a separately captured exact
     * full prior witness after actual terminal drain. Future coordinator
     * must still resolve its paired process owner; no preference write.
     */
    @Synchronized internal fun finishTrustedPrior(owner: Owner,permit: CommitPermit,
        receipt: TrustedRoomReceipt,fresh: Ready): FinishResult {
        val op=owned(owner,Phase.COMMIT) ?: return FinishResult.STALE
        if (!op.trusted || op.commit !== permit || op.mintedTrustedRoom !== receipt ||
            receipt.observation != TransactionObservation.ROLLED_BACK ||
            op.roomObservation != receipt.observation || op.roomDigest != receipt.terminal.baseline.typedStateSha256)
            return FinishResult.STALE
        val prior=op.trustedPrior ?: return FinishResult.STALE
        val exact=try {
            fresh !== prior && fresh !== op.trustedFresh && fresh !== receipt.terminal &&
                trustedReady(fresh) && sameTyped(prior,fresh) && sameTyped(receipt.terminal,fresh)
        } catch (t: Throwable) {
            op.phase=Phase.COMMIT_HOLD
            throw t
        }
        if (!exact) {
            op.phase=Phase.COMMIT_HOLD
            return FinishResult.UNCONFIRMED
        }
        op.mintedTrustedRoom=null
        current=null
        return FinishResult.ROLLBACK_REPORTED_EXACT
    }

    @Synchronized internal fun languageReceiptStillOwned(owner:Owner,commit:CommitPermit,
        permit:LanguagePermit,receipt:TrustedLanguageReceipt):Boolean {
        val op=owned(owner,Phase.COMMIT_HOLD) ?: return false
        return op.trusted && op.commit===commit && op.languagePermit===permit &&
            op.mintedLanguage===receipt && !op.languageFinalAttempted
    }

    @Synchronized internal fun ownerFinished(owner:Owner):Boolean = current?.owner !== owner

    private fun sameTyped(a: Ready,b: Ready): Boolean =
        a.baseline == b.baseline && a.detail != null && a.detail == b.detail && a.v1Projection == b.v1Projection

    private fun trustedReady(value: Ready): Boolean {
        val b=value.baseline
        val detail=value.detail ?: return false
        val projection=value.v1Projection
        return try {
            isDigest(b.typedStateSha256) && isDigest(b.v1ProjectionSha256) &&
                b.cookState == LiveState.QUIESCENT && b.timerState == LiveState.QUIESCENT &&
                projection.settings.lang == detail.prefs.effectiveLang &&
                BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.Result.Admitted(projection)) == b.v1ProjectionSha256
        } catch (t: Exception) {
            if (t is CancellationException) throw t
            false
        }
    }

    private fun targetProjection(replacement: Replacement,oldLang: String): String? {
        val value=when(replacement) {
            is Replacement.NonEmpty -> replacement.payload.copy(settings=BackupSettings(oldLang))
            is Replacement.ExplicitEmpty -> BackupFile(exportedAt=replacement.exportedAt,settings=BackupSettings(oldLang))
        }
        return BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.Result.Admitted(value))
    }

    /**
     * A commit reservation cannot be cancelled as if no write started.
     * It owns admission until its adapter reports a terminal observation.
     */
    @Synchronized fun cancel(owner: Owner): CancelResult {
        val op = current ?: return CancelResult.STALE
        if (op.owner !== owner) return CancelResult.STALE
        return when (op.phase) {
            Phase.COMMIT, Phase.COMMIT_HOLD -> CancelResult.COMMIT_ALREADY_RESERVED
            Phase.READING, Phase.DRAIN_READ -> { op.phase = Phase.DRAIN_READ; CancelResult.DRAINING }
            Phase.DECODING, Phase.DRAIN_DECODE -> { op.phase = Phase.DRAIN_DECODE; CancelResult.DRAINING }
            Phase.SNAPSHOT, Phase.DRAIN_SNAPSHOT -> { op.phase = Phase.DRAIN_SNAPSHOT; CancelResult.DRAINING }
            else -> { current = null; CancelResult.CANCELLED }
        }
    }

    /**
     * A reported committed state still needs independent actual verification.
     * Rollback is reportable only with an exact complete typed witness equal
     * to the prior baseline. Unknown or mismatching outcomes remain unconfirmed.
     * Never restore the lossy v1 archive or retry here.
     */
    @Synchronized fun finishCommit(
        owner: Owner,
        permit: CommitPermit,
        observation: TransactionObservation,
        observedTypedStateSha256: String?,
    ): FinishResult {
        val op = owned(owner, Phase.COMMIT) ?: return FinishResult.STALE
        if (op.trusted || op.commit !== permit) return FinishResult.STALE
        if (op.roomAttempt != null && (op.roomObservation != observation || op.roomDigest != observedTypedStateSha256))
            return FinishResult.STALE
        val result = when {
            observedTypedStateSha256 == null || !isDigest(observedTypedStateSha256) -> FinishResult.UNCONFIRMED
            observation == TransactionObservation.ROLLED_BACK &&
                observedTypedStateSha256 == permit.baseline.typedStateSha256 -> FinishResult.ROLLBACK_REPORTED_EXACT
            observation == TransactionObservation.COMMITTED -> FinishResult.CHECK_COMMITTED_STATE
            else -> FinishResult.UNCONFIRMED
        }
        if (result == FinishResult.ROLLBACK_REPORTED_EXACT) {
            current = null
        } else {
            // Do not let a new replacement start while commit or failure
            // still requires independent verification. A later reviewed
            // adapter must supply the resolution; no reset escape hatch.
            op.phase = Phase.COMMIT_HOLD
        }
        return result
    }

    private fun owned(owner: Owner, phase: Phase): Operation? =
        current?.takeIf { it.owner === owner && it.phase == phase }

    companion object {
        // Reserve capacity for one bounded future import-sized batch of
        // generated IDs; does not guarantee arbitrary future inserts.
        const val SEQUENCE_HEADROOM = 20_000L
        private val digest = Regex("[0-9a-f]{64}")
        private val archiveId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private fun isDigest(s: String) = digest.matches(s)
        private fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun validReceipt(b: Baseline, r: SnapshotReceipt): Boolean =
            archiveId.matches(r.newArchiveId) && r.createdWithoutClobber && r.closedSuccessfully &&
                isDigest(r.writtenSha256) && r.readbackSha256 == r.writtenSha256 &&
                r.verifiedV1ProjectionSha256 == b.v1ProjectionSha256 &&
                r.observedTypedBaselineSha256 == b.typedStateSha256

        private fun validBaseline(b: Baseline, replacement: Replacement): Boolean {
            if (!isDigest(b.typedStateSha256) || !isDigest(b.v1ProjectionSha256) ||
                b.cookState != LiveState.QUIESCENT || b.timerState != LiveState.QUIESCENT
            ) return false
            val payload = (replacement as? Replacement.NonEmpty)?.payload
            val recipeMax = payload?.recipes?.maxOfOrNull { it.id } ?: 0L
            val stepMax = payload?.recipes?.maxOfOrNull { recipe -> recipe.steps.maxOfOrNull { it.id } ?: 0L } ?: 0L
            val cookMax = payload?.cooks?.maxOfOrNull { it.id } ?: 0L
            val generated = payload?.cooks?.sumOf { it.steps.size.toLong() } ?: 0L
            val s = b.sequences
            return room(s.recipes, recipeMax, 0) && room(s.steps, stepMax, 0) &&
                room(s.cooks, cookMax, 0) && room(s.cookSteps, 0, generated)
        }

        private fun room(current: TableSequence, explicitMax: Long, generatedCount: Long): Boolean {
            if (current.actualMaxId < 0 || explicitMax < 0 ||
                generatedCount !in 0..BackupV1Decoder.MAX_ROWS.toLong()
            ) return false
            val sequence = current.sequence ?: if (current.actualMaxId == 0L) 0L else return false
            if (sequence < current.actualMaxId) return false
            // DELETE does not reset sqlite_sequence. Unchanged higher
            // sequence values and explicit imported IDs both consume headroom.
            val peak = maxOf(sequence, explicitMax)
            return peak <= Long.MAX_VALUE - SEQUENCE_HEADROOM - generatedCount
        }
    }
}
