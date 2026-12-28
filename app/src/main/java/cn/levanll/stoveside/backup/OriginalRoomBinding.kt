package cn.levanll.stoveside.backup

import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.StoveApp
import cn.levanll.stoveside.data.StoveDatabase
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Inactive original app/reference/path witness. It does not grant read,
 * replacement, preference or timer authority and is not a Room FD witness.
 * Neither capture nor verification opens, creates or closes a database.
 */
internal class OriginalRoomBinding private constructor(
    private val app: StoveApp,
    private val database: StoveDatabase,
    private val paths: Paths,
) {
    /** No DB handle is exposed by this binding. A later paired owner must verify again. */
    fun stillSameOpenedRoom(): Boolean = bounded {
        currentApp() === app && StoveDatabase.peekExistingOpen() === database &&
            observe(app) == paths && StoveDatabase.peekExistingOpen() === database &&
            currentApp() === app
    } ?: false

    private data class Identity(val dev: Long, val ino: Long, val mode: Int, val uid: Int, val links: Long)
    private data class Entry(val canonical: File, val identity: Identity)
    private data class Paths(val root: Entry, val directory: Entry, val file: Entry)

    companion object {
        private const val ORIGINAL = "cn.levanll.stoveside"

        private inline fun <T> bounded(body: () -> T): T? = try { body() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }

        private fun currentApp(): StoveApp? {
            // A debug or Next process must refuse before any DB/path access.
            if (BuildConfig.APPLICATION_ID != ORIGINAL) return null
            val app = StoveApp.instance
            return app.takeIf {
                it.applicationContext === it && it.packageName == ORIGINAL &&
                    it.applicationInfo.packageName == ORIGINAL &&
                    it.applicationInfo.uid == Process.myUid() && !it.isDeviceProtectedStorage
            }
        }

        /**
         * This only binds an existing already-open original singleton.
         * Derive the default fixed Room path directly from app metadata:
         * Context.getDatabasePath can create its parent, so do not call it.
         * Platform-managed ancestors may be aliases; each owned terminal
         * entry must be nonlink and canonically the expected direct child.
         */
        fun capture(): OriginalRoomBinding? = bounded {
            val app = currentApp() ?: return@bounded null
            val db = StoveDatabase.peekExistingOpen() ?: return@bounded null
            val first = observe(app) ?: return@bounded null
            if (StoveDatabase.peekExistingOpen() !== db || currentApp() !== app) return@bounded null
            val again = observe(app) ?: return@bounded null
            if (first != again || StoveDatabase.peekExistingOpen() !== db || currentApp() !== app) return@bounded null
            OriginalRoomBinding(app,db,first)
        }

        private fun identity(s: StructStat) = Identity(s.st_dev,s.st_ino,s.st_mode,s.st_uid,s.st_nlink)
        private fun entry(file: File, uid: Int, directory: Boolean): Entry? {
            val raw = Os.lstat(file.path)
            val id = identity(raw)
            if (raw.st_uid != uid || (if (directory) !OsConstants.S_ISDIR(raw.st_mode)
                    else !OsConstants.S_ISREG(raw.st_mode) || raw.st_nlink != 1L)) return null
            val canonical = file.canonicalFile
            if (identity(Os.stat(file.path)) != id || identity(Os.lstat(canonical.path)) != id ||
                identity(Os.lstat(file.path)) != id || file.canonicalFile != canonical) return null
            return Entry(canonical,id)
        }

        private fun observe(app: StoveApp): Paths? {
            val rawRoot = app.applicationInfo.dataDir ?: return null
            val rootFile = File(rawRoot)
            if (!rootFile.isAbsolute || rootFile.name != ORIGINAL) return null
            val uid = Process.myUid()
            val root = entry(rootFile,uid,true) ?: return null
            val directoryFile = File(rootFile,"databases")
            val directory = entry(directoryFile,uid,true) ?: return null
            if (directory.canonical != File(root.canonical,"databases")) return null
            val dbFile = File(directoryFile,"stoveside.db")
            val file = entry(dbFile,uid,false) ?: return null
            if (file.canonical != File(directory.canonical,"stoveside.db")) return null
            // Revisit all owned terminal entries, not just the DB leaf.
            if (entry(rootFile,uid,true) != root || entry(directoryFile,uid,true) != directory ||
                entry(dbFile,uid,false) != file) return null
            return Paths(root,directory,file)
        }
    }
}
