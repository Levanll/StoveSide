package cn.levanll.stoveside.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.contract.ActivityResultContract
import java.io.InputStream

internal fun isTemplateImportContentUri(uri: Uri) = uri.scheme == "content" && !uri.authority.isNullOrBlank()

/** Only one explicitly selected, directly openable JSON/plain document. No persistent grant. */
internal class TemplateImportDocumentContract : ActivityResultContract<Unit, TemplateImportPick<Uri>>() {
    override fun createIntent(context: Context, input: Unit): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*") // Android requires this primary type for disjoint exact MIME extras.
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))

    override fun parseResult(resultCode: Int, intent: Intent?): TemplateImportPick<Uri> {
        if (resultCode == Activity.RESULT_CANCELED) return TemplateImportPick.Canceled
        if (resultCode != Activity.RESULT_OK || intent == null) return TemplateImportPick.Rejected
        return try {
            val uri = intent.data ?: return TemplateImportPick.Rejected
            if (!isTemplateImportContentUri(uri) || intent.selector != null ||
                intent.hasExtra(Intent.EXTRA_STREAM) || intent.hasExtra(Intent.EXTRA_TEXT) ||
                intent.hasExtra(Intent.EXTRA_HTML_TEXT)
            ) return TemplateImportPick.Rejected
            val clip = intent.clipData
            if (clip != null) {
                if (clip.itemCount != 1) return TemplateImportPick.Rejected
                val item = clip.getItemAt(0)
                if (item.uri != uri || item.intent != null || item.text != null || item.htmlText != null) {
                    return TemplateImportPick.Rejected
                }
            }
            TemplateImportPick.Selected(uri)
        } catch (_: RuntimeException) {
            TemplateImportPick.Rejected
        }
    }
}

internal fun registerTemplateImportDocument(
    registry: ActivityResultRegistry,
    key: String,
    callback: (TemplateImportPick<Uri>) -> Unit,
): TemplateImportPickerLauncher {
    val launcher = registry.register(key, TemplateImportDocumentContract()) { callback(it) }
    return object : TemplateImportPickerLauncher {
        override fun launch() = launcher.launch(Unit)
        override fun unregister() = launcher.unregister()
    }
}

/** This is only called by the bounded read worker for its selected URI, never by a picker callback. */
internal fun openTemplateImportStream(context: Context, uri: Uri): InputStream? {
    require(isTemplateImportContentUri(uri))
    return context.applicationContext.contentResolver.openInputStream(uri)
}
