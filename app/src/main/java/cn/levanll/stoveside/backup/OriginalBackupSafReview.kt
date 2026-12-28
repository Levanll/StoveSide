package cn.levanll.stoveside.backup

import android.net.Uri
import cn.levanll.stoveside.StoveApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.CancellationException

/**
 * Inactive app-process SAF review lane. Future actual Settings registration
 * must capture its original Picker in a never-reused registry callback,
 * cancel that ticket on route disposal, and not dynamically look up latest.
 * No URI persistence, write, archive, Room or preferences.
 */
internal object OriginalBackupSafReview {
    private val gate = BackupDocumentReviewGate()

    internal fun begin(route: OriginalImportActor.Route): BackupDocumentReviewGate.Picker? =
        gate.beginForRoute(route)
    internal fun cancelRoute(route: OriginalImportActor.Route) = gate.cancelRoute(route)
    internal fun cancel(route: OriginalImportActor.Route,picker: BackupDocumentReviewGate.Picker) {
        if(gate.routeOwns(route,picker)) gate.cancel(picker)
    }

    internal suspend fun result(route: OriginalImportActor.Route,picker: BackupDocumentReviewGate.Picker,
        uri: Uri?): BackupDocumentReviewGate.Result {
        if(!gate.routeOwns(route,picker)) return BackupDocumentReviewGate.Result.Stale
        if (uri == null) return gate.declined(picker,false)
        if (uri.scheme != "content" || uri.authority.isNullOrBlank())
            return gate.declined(picker,true)
        val reader = gate.selected(picker,true) ?: return BackupDocumentReviewGate.Result.Stale
        return try {
            val reviewed = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                gate.read(reader,{ context.ensureActive() }) {
                    val app = StoveApp.instance
                    check(app.applicationContext === app)
                    app.contentResolver.openInputStream(uri)
                }
            }
            // Same dispatcher does not promise prompt cancellation on return.
            requireActiveSafReviewDelivery(gate,picker,reviewed)
        } catch (e: CancellationException) {
            // withContext can reject delivery after a successful close/decode.
            // Revoke exactly this route's review, never a newer picker.
            gate.cancel(picker)
            throw e
        } finally {
            // Cancellation before the IO body entered cannot strand a queued
            // reservation; an actually started worker drains on its own.
            gate.abandonUnstarted(reader)
        }
    }

    // Selecting a document alone is never replacement / empty-clear consent.
    internal fun confirm(route: OriginalImportActor.Route,picker: BackupDocumentReviewGate.Picker,
        choice: BackupImportAdmission.Choice): Boolean =
        gate.routeOwns(route,picker) && gate.confirm(picker,choice)

    internal fun claimConfirmed(route: OriginalImportActor.Route,picker: BackupDocumentReviewGate.Picker): BackupDocumentReviewGate.Handoff? =
        gate.claimConfirmedForRoute(route,picker)
    internal fun isHandedOff(handoff: BackupDocumentReviewGate.Handoff): Boolean = gate.isHandedOff(handoff)
    internal fun exactCommitFor(handoff:BackupDocumentReviewGate.Handoff,permit:BackupImportAdmission.CommitPermit):Boolean =
        gate.exactCommitFor(handoff,permit)
    internal fun exactStageFor(handoff:BackupDocumentReviewGate.Handoff,admission:BackupImportAdmission,
        owner:BackupImportAdmission.Owner,permit:BackupImportAdmission.CommitPermit):Boolean =
        gate.exactStageFor(handoff,admission,owner,permit)
    internal fun abortBeforeProcess(handoff:BackupDocumentReviewGate.Handoff,claim:OriginalImportActor.Claim):Boolean =
        gate.abortBeforeProcess(handoff,claim)
    internal fun abortAfterProcessBeforePhysical(handoff:BackupDocumentReviewGate.Handoff,
        lease:BackupRuntimeBridge.OriginalProcessOwner)=gate.abortAfterProcessBeforePhysical(handoff,lease)
    internal fun exactLanguageFor(handoff:BackupDocumentReviewGate.Handoff,permit:BackupImportAdmission.LanguagePermit,
        attempt:BackupImportAdmission.LanguageAttempt)=gate.exactLanguageFor(handoff,permit,attempt)
    internal fun exactLanguageReceipt(handoff:BackupDocumentReviewGate.Handoff,receipt:BackupImportAdmission.TrustedLanguageReceipt)=
        gate.exactLanguageReceipt(handoff,receipt)
    internal fun exactTerminal(handoff:BackupDocumentReviewGate.Handoff,seal:BackupDocumentReviewGate.TerminalSeal)=
        gate.exactTerminal(handoff,seal)
    internal fun clearTerminal(handoff:BackupDocumentReviewGate.Handoff,seal:BackupDocumentReviewGate.TerminalSeal,
        release:BackupRuntimeBridge.OriginalProcessRelease)=gate.clearTerminal(handoff,seal,release)
    internal suspend fun runPhysical(handoff:BackupDocumentReviewGate.Handoff,lease:BackupRuntimeBridge.OriginalProcessOwner,
        adapter:BackupRoomReplacement)=gate.runPhysical(handoff,lease,adapter)
}
