package cn.levanll.stoveside.backup

import android.content.Context
import android.net.Uri
import cn.levanll.stoveside.data.StoveRepository
import java.io.File

sealed class ImportResult {
    data class Success(val recipes: Int, val cooks: Int) : ImportResult()
    data class Failure(val reason: String) : ImportResult()
    data object Unavailable : ImportResult()
}

/** Next has no verified safe restore path. This policy never reads inputs or invokes effects. */
internal object NextRestorePolicy {
    fun reject(): ImportResult = ImportResult.Unavailable
}

/** Restore remains unavailable in Next. Export is owned by the coordinated root. */
class BackupService(
    @Suppress("UNUSED_PARAMETER") context: Context,
    @Suppress("UNUSED_PARAMETER") repo: StoveRepository,
) {
    // Reject before URI opening, file reading, parsing, snapshots, or database writes.
    @Suppress("UNUSED_PARAMETER")
    suspend fun importFrom(uri: Uri): ImportResult = NextRestorePolicy.reject()

    @Suppress("UNUSED_PARAMETER")
    suspend fun restoreFromSnapshot(file: File): ImportResult = NextRestorePolicy.reject()

}
