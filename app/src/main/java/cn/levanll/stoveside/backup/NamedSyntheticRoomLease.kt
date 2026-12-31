package cn.levanll.stoveside.backup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.levanll.stoveside.BuildConfig
import cn.levanll.stoveside.data.StoveDatabase
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException

/**
 * Inactive debug-only named synthetic Room fixture lease.
 * No production filename or arbitrary DB/path constructor. The controlled
 * test solely owns this unique file; path checks are not a proof against
 * malicious same-UID descriptor replacement or a production DB fence.
 */
internal class NamedSyntheticRoomLease private constructor(
    private val context: Context,
    val name: String,
    val db: StoveDatabase,
    private val path: File,
    private val anchor: Anchor,
) : Closeable {
    private data class Identity(val dev: Long,val ino: Long,val uid: Int,val gid: Int)
    private val lifecycleThread = Thread.currentThread()
    @Volatile private var closed = false
    private var physicalClosed = false
    private var drained = false
    private var reopened = false
    private var finished = false

    internal fun verifyDatabase(actual: StoveDatabase) {
        checkState(!closed && actual === db && db.openHelper.databaseName == name)
    }

    internal fun verify(actual: StoveDatabase, sql: SupportSQLiteDatabase) {
        verifyDatabase(actual)
        checkState(db.openHelper.writableDatabase === sql && File(sql.path).canonicalFile == path.canonicalFile)
        verifyFile()
    }

    private fun verifyFile() {
        checkState(path.parentFile?.canonicalFile == context.getDatabasePath(name).parentFile?.canonicalFile &&
            path.canonicalFile == path.absoluteFile)
        anchor.verify(path)
    }

    private fun lifecycleOwner() { checkState(Thread.currentThread() === lifecycleThread) }

    override fun close() {
        lifecycleOwner()
        if (closed) { checkState(drained); return }
        closed = true
        val before=runCatching { verifyFile() }
        val finish=runCatching { db.close(); checkState(!db.isOpen); physicalClosed=true }
        val after=runCatching { verifyFile() }
        choose(choose(before.exceptionOrNull(),finish.exceptionOrNull()),after.exceptionOrNull())?.let { throw it }
        drained = true
    }

    /** Only after exact previous instance closed, same independently retained object. */
    fun reopen(): NamedSyntheticRoomLease {
        lifecycleOwner()
        checkState(closed && drained && !reopened && !finished)
        verifyFile()
        reopened = true
        return openOwned(context,name,path,anchor)
    }

    /** Last clean drained exact lease closes the retained FD once. No deletion. */
    fun finishFixture() {
        lifecycleOwner()
        checkState(closed && physicalClosed && !reopened && !finished)
        finished = true
        val verified=runCatching { verifyFile(); checkState(drained) }
        val finish=runCatching { anchor.closeOnce() }
        choose(verified.exceptionOrNull(),finish.exceptionOrNull())?.let { throw it }
        // DB, sidecars and archives deliberately retained. Only whole owned
        // disposable AVD teardown later removes its scratch; no path unlink.
    }

    /** Exact separate O_RDONLY object from the initial exclusive reservation. */
    private class Anchor(private val fd: FileDescriptor, private val identity: Identity) {
        private var closed=false
        @Synchronized fun verify(path:File) {
            checkState(!closed && checked(Os.fstat(fd)) == identity &&
                checked(Os.lstat(path.path)) == identity && checked(Os.stat(path.path)) == identity)
        }
        @Synchronized fun closeOnce() {
            checkState(!closed)
            closed=true
            Os.close(fd) // never retry a possibly reused descriptor
        }
    }

    companion object {
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private fun checkState(ok:Boolean) { if (!ok) throw IOException("synthetic Room ownership unconfirmed") }
        private fun checked(s:StructStat):Identity {
            checkState(OsConstants.S_ISREG(s.st_mode) && s.st_uid == Process.myUid() &&
                s.st_nlink == 1L && (s.st_mode and 4095) in listOf(384,432))
            // Android SQLiteOpenHelper resets private DB mode to 0660;
            // exclusive reservation begins at 0600. Both reject world bits.
            return Identity(s.st_dev,s.st_ino,s.st_uid,s.st_gid)
        }
        private fun infoOrNull(f:File):StructStat? = try { Os.lstat(f.path) }
        catch(e:ErrnoException) { if(e.errno == OsConstants.ENOENT) null else throw e }
        private fun related(f:File) = listOf(f,File(f.path+"-wal"),File(f.path+"-shm"),File(f.path+"-journal"))

        fun create(context:Context,id:String):NamedSyntheticRoomLease {
            checkState(BuildConfig.DEBUG && Build.VERSION.SDK_INT == 34 && uuid.matches(id))
            val app = checkNotNull(context.applicationContext)
            checkState(app.packageName == "cn.levanll.stoveside.debug" &&
                app.packageName == context.packageName && app.applicationInfo.uid == Process.myUid() &&
                (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            val name = "stoveside-replacement-fixture-$id.db"
            val requested = app.getDatabasePath(name).absoluteFile
            val parent = checkNotNull(requested.parentFile).canonicalFile
            val lexical = checkNotNull(requested.parentFile)
            val stat = Os.lstat(lexical.path)
            checkState(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid())
            val path = File(parent,name).absoluteFile
            checkState(path.name == name && path.canonicalFile == path &&
                requested.canonicalFile == path &&
                related(path).all { infoOrNull(it) == null })
            // Atomic exclusive fixture file reservation, then Room initializes
            // the same empty file. This test method runs only at API34.
            val fd = Os.open(path.path,OsConstants.O_WRONLY or OsConstants.O_CREAT or
                OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC,384)
            var held:FileDescriptor?=null
            val observed=runCatching {
                val statFd=Os.fstat(fd)
                checkState((statFd.st_mode and 4095)==384)
                val key=checked(statFd)
                checkState(checked(Os.lstat(path.path)) == key && checked(Os.stat(path.path)) == key)
                // Separate read-only anchor opened while exclusive writer
                // is live. An unlinked inode cannot be recycled behind it.
                val ro=Os.open(path.path,OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
                    OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC,0)
                held=ro
                checkState(checked(Os.fstat(ro)) == key && checked(Os.fstat(fd)) == key &&
                    checked(Os.lstat(path.path)) == key && checked(Os.stat(path.path)) == key)
                key
            }
            val finish=runCatching { Os.close(fd) }
            val failure=choose(observed.exceptionOrNull(),finish.exceptionOrNull())
            if(failure != null) {
                val closeHeld=runCatching { held?.let { Os.close(it) } }
                throw checkNotNull(choose(failure,closeHeld.exceptionOrNull()))
            }
            val anchor=try { Anchor(checkNotNull(held),observed.getOrThrow()) }
            catch(t:Throwable) {
                val closeHeld=runCatching { held?.let { Os.close(it) } }
                throw checkNotNull(choose(t,closeHeld.exceptionOrNull()))
            }
            return openOwned(app,name,path,anchor)
        }

        private fun openOwned(app:Context,name:String,path:File,anchor:Anchor):NamedSyntheticRoomLease {
            var created:StoveDatabase?=null
            try {
                checkState(BuildConfig.DEBUG && Build.VERSION.SDK_INT == 34 && app.packageName=="cn.levanll.stoveside.debug")
                anchor.verify(path)
                val db=Room.databaseBuilder(app,StoveDatabase::class.java,name).build()
                created=db
                val lease=NamedSyntheticRoomLease(app,name,db,path,anchor)
                lease.verify(db,db.openHelper.writableDatabase)
                return lease
            } catch(t:Throwable) {
                val db=created
                val finish=runCatching { db?.let { it.close(); checkState(!it.isOpen) } }
                // Retain uncertain anchor for whole disposable teardown if
                // actual DB close failed. No positive drain or path removal.
                val closeHeld=if(finish.isSuccess) runCatching { anchor.closeOnce() } else null
                throw checkNotNull(choose(choose(t,finish.exceptionOrNull()),closeHeld?.exceptionOrNull()))
            }
        }

        private fun rank(t:Throwable) = when {
            t !is Exception -> 3
            t is java.util.concurrent.CancellationException -> 2
            else -> 1
        }
        private fun choose(a:Throwable?,b:Throwable?):Throwable? = when {
            a == null -> b
            b == null || rank(a)>=rank(b) -> a
            else -> b
        }
    }
}
