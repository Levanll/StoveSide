package cn.levanll.stoveside.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.security.MessageDigest

/**
 * 下载 + 安装。下载目录固定在应用外部私有目录 updates/，
 * 卸载即清理，也不会落到系统内部存储之外的位置。
 */
object ApkInstaller {

    private fun updatesPath(ctx: Context): File? =
        ctx.getExternalFilesDir(null)?.let { File(it, "updates") }

    fun updatesDir(ctx: Context): File = checkNotNull(updatesPath(ctx)).apply {
        check(isDirectory || mkdirs())
    }

    // Metadata eligibility only; Android still verifies the signature and asks the user.
    @Suppress("DEPRECATION") // int-flags API also works on API 24–32.
    internal fun checkDownloadedArchive(ctx: Context, apk: File): UpdateArchiveCheck = try {
        val root = updatesPath(ctx)?.canonicalFile
        val candidate = apk.canonicalFile
        if (root == null || candidate.parentFile != root || !candidate.isFile || !candidate.canRead()) {
            UpdateArchiveCheck.UNREADABLE
        } else {
            val packages = ctx.packageManager
            val installed = packages.getPackageInfo(ctx.packageName, 0)
            val archive = packages.getPackageArchiveInfo(candidate.path, 0)?.let {
                UpdateArchiveMetadata(it.packageName, PackageInfoCompat.getLongVersionCode(it))
            }
            checkUpdateArchive(ctx.packageName, PackageInfoCompat.getLongVersionCode(installed), archive)
        }
    } catch (_: Exception) {
        UpdateArchiveCheck.UNREADABLE
    }

    fun canInstall(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.packageManager.canRequestPackageInstalls()
        } else true

    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ctx.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${ctx.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
