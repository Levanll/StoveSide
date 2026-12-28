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

    fun begin(): BackupDocumentReviewGate.Picker? = gate.begin()
    fun cancel(picker: BackupDocumentReviewGate.Picker) = gate.cancel(picker)

    suspend fun result(picker: BackupDocumentReviewGate.Picker, uri: Uri?): BackupDocumentReviewGate.Result {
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
    fun confirm(picker: BackupDocumentReviewGate.Picker,choice: BackupImportAdmission.Choice): Boolean =
        gate.confirm(picker,choice)
}
