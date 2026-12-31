package cn.levanll.stoveside.backup

import cn.levanll.stoveside.backup.BackupImportAdmission.Baseline
import cn.levanll.stoveside.backup.BackupImportAdmission.CancelResult
import cn.levanll.stoveside.backup.BackupImportAdmission.Choice
import cn.levanll.stoveside.backup.BackupImportAdmission.CommitPermit
import cn.levanll.stoveside.backup.BackupImportAdmission.FinishResult
import cn.levanll.stoveside.backup.BackupImportAdmission.LiveState
import cn.levanll.stoveside.backup.BackupImportAdmission.Owner
import cn.levanll.stoveside.backup.BackupImportAdmission.ReviewResult
import cn.levanll.stoveside.backup.BackupImportAdmission.Sequences
import cn.levanll.stoveside.backup.BackupImportAdmission.SnapshotReceipt
import cn.levanll.stoveside.backup.BackupImportAdmission.TableSequence
import cn.levanll.stoveside.backup.BackupImportAdmission.TransactionObservation
import cn.levanll.stoveside.backup.BackupImportAdmission.TrustedRoomReceipt
import cn.levanll.stoveside.backup.BackupStateWitness.Cell
import cn.levanll.stoveside.backup.BackupStateWitness.Detail
import cn.levanll.stoveside.backup.BackupStateWitness.Prefs
import cn.levanll.stoveside.backup.BackupStateWitness.Result.Ready
import cn.levanll.stoveside.backup.BackupStateWitness.Row
import com.google.gson.GsonBuilder
import org.junit.Assert.*
import org.junit.Test

/** Synthetic protocol assertions only, not actual DB/prefs/physical provenance. */
class BackupTrustedImportAdmissionTest {
    private val sample=BackupFile(exportedAt=100,recipes=listOf(
        BackupRecipe(10,"R","",1,listOf(BackupStep(11,0,"S",0,"")))),
        cooks=listOf(BackupCook(12,10,"#1","done",2,3,
            listOf(BackupCookStep(11,0,"S",0,"","done",2,null,3)))),
        settings=BackupSettings("en"))
    private val prefs=Prefs(emptyMap(),"zh","sound_vibrate")
    private val empty=TableSequence(0,null)
    private val beforeSeq=Sequences(empty,empty,empty,empty)
    private val targetSeq=Sequences(TableSequence(10,10),TableSequence(11,11),TableSequence(12,12),TableSequence(1,1))
    private fun ready(payload:BackupFile,digest:Char,rows:String,seq:Sequences,p:Prefs=prefs):Ready {
        val projection=checkNotNull(BackupStateWitness.readbackProjectionSha256(BackupV1Decoder.Result.Admitted(payload)))
        return Ready(Baseline(digest.toString().repeat(64),projection,LiveState.QUIESCENT,LiveState.QUIESCENT,seq),
            payload,Detail(mapOf("synthetic-marker" to listOf(Row(listOf(Cell.Text(rows))))),p))
    }
    private fun prior()=ready(BackupFile(exportedAt=0,settings=BackupSettings("zh")),'a',"prior",beforeSeq)
    private fun target()=ready(sample.copy(exportedAt=0,settings=BackupSettings("zh")),'d',"target",targetSeq)
    private data class Prepared(val protocol:BackupImportAdmission,val owner:Owner,val permit:CommitPermit,
                                val prior:Ready,val fresh:Ready)
    private fun prepared():Prepared {
        val a=BackupImportAdmission()
        val owner=checkNotNull(a.beginTrustedSelection())
        assertNull(a.beginSelection())
        val review=a.reviewBytes(owner,GsonBuilder().create().toJson(sample).toByteArray(Charsets.UTF_8))
        assertTrue(review is ReviewResult.Ready)
        assertTrue(a.confirm(owner,Choice.REPLACE_WITH_V1))
        val p=prior()
        assertNull(a.reserveSnapshot(owner,p.baseline)) // digest-only legacy route cannot advance
        val ticket=checkNotNull(a.reserveTrustedSnapshot(owner,p))
        val archive=checkNotNull(a.claimArchiveAttempt(owner,ticket))
        val receipt=SnapshotReceipt("12345678-1234-abcd-ef01-1234567890ab",true,true,
            "c".repeat(64),"c".repeat(64),p.baseline.v1ProjectionSha256,p.baseline.typedStateSha256)
        assertTrue(a.finishArchiveAttempt(owner,ticket,archive,receipt))
        assertTrue(a.snapshotCompleted(owner,ticket,receipt))
        assertNull(a.reserveCommit(owner,ticket,p.baseline))
        val fresh=p.copy() // distinct synthetic model of independently acquired read
        val permit=checkNotNull(a.reserveTrustedCommit(owner,ticket,fresh))
        return Prepared(a,owner,permit,p,fresh)
    }

    @Test fun trustedPairMayAbortOnlyExactUnstartedReservation() {
        val x=prepared()
        val other=prepared()
        assertFalse(x.protocol.abortUnstartedTrustedCommit(other.owner,x.permit))
        assertFalse(x.protocol.abortUnstartedTrustedCommit(x.owner,other.permit))
        assertTrue(x.protocol.abortUnstartedTrustedCommit(x.owner,x.permit))
        assertFalse(x.protocol.abortUnstartedTrustedCommit(x.owner,x.permit))
        assertNotNull(x.protocol.beginTrustedSelection())

        val launched=prepared()
        val attempt=checkNotNull(launched.protocol.claimRoomAttempt(launched.owner,launched.permit))
        assertFalse(launched.protocol.abortUnstartedTrustedCommit(launched.owner,launched.permit))
        assertTrue(launched.protocol.roomAttemptStillOwned(launched.owner,launched.permit,attempt))
        assertNull(launched.protocol.beginTrustedSelection())
        assertEquals(CancelResult.COMMIT_ALREADY_RESERVED,launched.protocol.cancel(launched.owner))
    }

    @Test fun targetOnlyExactTrustedReceiptAdvancesToHeldLanguageBoundary() {
        val x=prepared()
        val a=x.protocol
        val attempt=checkNotNull(a.claimRoomAttempt(x.owner,x.permit))
        val terminal=target()
        assertFalse(a.finishRoomAttempt(x.owner,x.permit,attempt,TransactionObservation.COMMITTED,terminal.baseline.typedStateSha256))
        assertEquals(FinishResult.STALE,a.finishCommit(x.owner,x.permit,TransactionObservation.COMMITTED,terminal.baseline.typedStateSha256))
        val receipt=checkNotNull(a.mintTrustedRoomTerminal(x.owner,x.permit,attempt,TransactionObservation.COMMITTED,terminal))
        assertSame(terminal,receipt.terminal)
        assertEquals("en",receipt.requestedLang)
        assertFalse(a.roomAttemptStillOwned(x.owner,x.permit,attempt))
        assertNull(a.mintTrustedRoomTerminal(x.owner,x.permit,attempt,TransactionObservation.COMMITTED,target()))
        val fabricated=TrustedRoomReceipt(receipt.observation,receipt.terminal,receipt.requestedLang)
        assertEquals(FinishResult.STALE,a.acceptTrustedTarget(x.owner,x.permit,fabricated))
        assertEquals(FinishResult.CHECK_COMMITTED_STATE,a.acceptTrustedTarget(x.owner,x.permit,receipt))
        assertEquals(FinishResult.STALE,a.acceptTrustedTarget(x.owner,x.permit,receipt))
        assertEquals(CancelResult.COMMIT_ALREADY_RESERVED,a.cancel(x.owner))
        assertNull(a.beginTrustedSelection()) // target not released before future actual language proof
    }

    @Test fun priorReceiptAndDistinctFullFreshReadRequiredForExactRollbackResolution() {
        val x=prepared()
        val a=x.protocol
        val attempt=checkNotNull(a.claimRoomAttempt(x.owner,x.permit))
        val terminal=x.prior.copy()
        val receipt=checkNotNull(a.mintTrustedRoomTerminal(x.owner,x.permit,attempt,TransactionObservation.ROLLED_BACK,terminal))
        val fake=TrustedRoomReceipt(receipt.observation,receipt.terminal,receipt.requestedLang)
        assertEquals(FinishResult.STALE,a.finishTrustedPrior(x.owner,x.permit,fake,x.prior.copy()))
        assertEquals(FinishResult.ROLLBACK_REPORTED_EXACT,a.finishTrustedPrior(x.owner,x.permit,receipt,x.prior.copy()))
        assertEquals(FinishResult.STALE,a.finishTrustedPrior(x.owner,x.permit,receipt,x.prior.copy()))
        assertNotNull(a.beginTrustedSelection())

        val y=prepared()
        val yAttempt=checkNotNull(y.protocol.claimRoomAttempt(y.owner,y.permit))
        val observed=y.prior.copy()
        val yReceipt=checkNotNull(y.protocol.mintTrustedRoomTerminal(y.owner,y.permit,yAttempt,TransactionObservation.ROLLED_BACK,observed))
        assertEquals(FinishResult.UNCONFIRMED,y.protocol.finishTrustedPrior(y.owner,y.permit,yReceipt,y.fresh))
        assertEquals(FinishResult.STALE,y.protocol.finishTrustedPrior(y.owner,y.permit,yReceipt,y.prior.copy()))
        assertNull(y.protocol.beginTrustedSelection())
    }

    @Test fun exactTrustedRoomInputAndClaimedUnknownTerminalCannotAdvance() {
        val x=prepared()
        val a=x.protocol
        assertTrue(a.isTrustedRoomCommit(x.owner,x.permit))
        assertFalse(a.trustedRoomInputs(x.owner,x.permit,x.prior.copy()))
        assertTrue(a.trustedRoomInputs(x.owner,x.permit,x.prior))
        val attempt=checkNotNull(a.claimRoomAttempt(x.owner,x.permit))
        assertFalse(a.trustedRoomInputs(x.owner,x.permit,x.prior))
        val other=prepared()
        val foreign=checkNotNull(other.protocol.claimRoomAttempt(other.owner,other.permit))
        assertFalse(a.markTrustedRoomUnconfirmed(x.owner,x.permit,foreign))
        assertTrue(a.roomAttemptStillOwned(x.owner,x.permit,attempt))
        assertTrue(a.markTrustedRoomUnconfirmed(x.owner,x.permit,attempt))
        assertFalse(a.markTrustedRoomUnconfirmed(x.owner,x.permit,attempt))
        assertNull(a.mintTrustedRoomTerminal(x.owner,x.permit,attempt,TransactionObservation.COMMITTED,target()))
        assertNull(a.beginTrustedSelection())
    }

    @Test fun unknownPrecommitReuseOrWrongTargetCannotMintLaterReceipt() {
        val cases=listOf<(Prepared)->Pair<TransactionObservation,Ready>>(
            { x -> TransactionObservation.ROLLED_BACK to x.fresh },
            { _ -> TransactionObservation.UNKNOWN to target() },
            { _ -> TransactionObservation.COMMITTED to ready(sample,'d',"target",targetSeq,
                Prefs(mapOf("lang" to Cell.Text("en")),"en","sound_vibrate")) },
            { _ -> TransactionObservation.COMMITTED to target().copy(baseline=target().baseline.copy(v1ProjectionSha256="f".repeat(64))) },
        )
        for (bad in cases) {
            val x=prepared()
            val a=x.protocol
            val attempt=checkNotNull(a.claimRoomAttempt(x.owner,x.permit))
            val (observation,terminal)=bad(x)
            assertNull(a.mintTrustedRoomTerminal(x.owner,x.permit,attempt,observation,terminal))
            assertFalse(a.roomAttemptStillOwned(x.owner,x.permit,attempt))
            assertNull(a.mintTrustedRoomTerminal(x.owner,x.permit,attempt,TransactionObservation.COMMITTED,target()))
            assertFalse(a.abortUnstartedTrustedCommit(x.owner,x.permit))
            assertNull(a.beginSelection())
        }
    }
}
