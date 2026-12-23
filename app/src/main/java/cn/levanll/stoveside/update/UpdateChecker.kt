package cn.levanll.stoveside.update

import cn.levanll.stoveside.BuildConfig

/** Next has no trusted update descriptor source or independently pinned signer yet. */
internal class NextUpdateChannelUnavailable : IllegalStateException("next_update_channel_unavailable")

object UpdateChecker {

    data class Release(
        val tag: String,
        val versionName: String,
        val versionCode: Int,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
        val sizeBytes: Long,
        val sha256: String?,
    )

    // No legacy endpoint, network fallback, or descriptor-derived trust.
    suspend fun check(): Result<Release> = Result.failure(NextUpdateChannelUnavailable())

    /**
     * 比较版本：优先用 tag 里的语义版本（v1.0.1 → 1.0.1），
     * 因为 GitHub tag 只保证 versionName，versionCode 不在 tag 里。
     */
    fun hasUpdate(remote: Release): Boolean = compareVersions(remote.versionName, BuildConfig.VERSION_NAME) > 0

    fun compareVersions(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").split('.', '-')
        val pb = b.trim().removePrefix("v").split('.', '-')
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrNull(i)?.toIntOrNull() ?: 0
            val y = pb.getOrNull(i)?.toIntOrNull() ?: 0
            if (x != y) return if (x > y) 1 else -1
        }
        return 0
    }
}