package cn.levanll.stoveside.backup

import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CancellationException

/**
 * Inactive Stage D2 app-private Store. No product call site.
 *
 * Use only scoped(): its synchronous caller owns every close attempt and
 * must not report snapshot completion until physical drain is confirmed.
 * No finalizer, path fallback, overwrite, deletion or arbitrary directory.
 */
internal class PrivateSnapshotArchiveStore(private val context: Context) :
    BackupSnapshotArchive.Store, Closeable {

    private data class Identity(val dev: Long, val ino: Long, val uid: Int, val mode: Int)
    private var parentRaw: FileDescriptor? = null
    private var parent: ParcelFileDescriptor? = null
    private var directoryRaw: FileDescriptor? = null
    private var directory: ParcelFileDescriptor? = null
    private var writer: FileDescriptor? = null
    private var anchor: FileDescriptor? = null // separately opened O_RDONLY, never writer dup
    private var reader: FileDescriptor? = null
    private var parentPath: String? = null
    private var parentEntryPath: String? = null
    private var parentIdentity: Identity? = null
    private var directoryIdentity: Identity? = null
    private var fileIdentity: Identity? = null
    private var entryPath: String? = null
    private var directoryCreated = false
    private var entered = false
    @Volatile private var ownerThread: Thread? = null
    private var attempted = false
    private var closed = false
    private var closeUnconfirmed = false
    private var outputCloseAttempted = false
    private var outputSynced = false
    private var readerOpened = false
    private var readerCloseAttempted = false
    private var written = 0
    private var readCount = 0
    private var eof = false

    @Volatile var drainConfirmed: Boolean = false
        private set

    /**
     * Constructor is inert. Only this exact scope can invoke createNew.
     * Every exit (including fatal/cancellation) attempts retained closes
     * exactly once; the strongest terminal failure propagates.
     * If drainConfirmed is false the caller must not release its import owner.
     */
    fun <T> scoped(block: (BackupSnapshotArchive.Store) -> T): T {
        enter()
        val body = runCatching { block(this) }
        val finish = runCatching { close() }
        val failure = choose(body.exceptionOrNull(), finish.exceptionOrNull())
        if (failure != null) throw failure
        return body.getOrThrow()
    }

    @Synchronized private fun enter() {
        requireState(!entered && !closed)
        entered = true
        ownerThread = Thread.currentThread()
    }

    override fun createNew(archiveId: String): BackupSnapshotArchive.CreatedArchive {
        owned()
        requireState(!attempted && uuid.matches(archiveId))
        attempted = true
        // Lazy and fixed: no backup/device-transfer inclusion for these
        // sensitive archives, without changing the existing app backup policy.
        openDirectories()
        val path = directoryPath() + "/" + archiveId + ".json"
        entryPath = path
        val fd = Os.open(path, OsConstants.O_WRONLY or OsConstants.O_CREAT or
            OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or closeOnExecFlag(), FILE_MODE)
        writer = fd
        fileIdentity = checkedFile(Os.fstat(fd), 0)
        verifyEntry(0)
        // Keep a separate read-only reference while writer is live, so an
        // unlink/recreate cannot reuse the still-open inode.
        val held = Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or closeOnExecFlag(), 0)
        anchor = held
        verifyLive(0, fd)
        return BackupSnapshotArchive.CreatedArchive(outputStream()) { openIndependentRead() }
    }

    private fun owned() {
        requireState(entered && !closed && Thread.currentThread() === ownerThread)
    }

    private fun openDirectories() {
        owned()
        // Normalize lazily to the platform-managed original app context.
        // An arbitrary/wrapped directory or foreign package is not a Store root.
        val app = context.applicationContext
            ?: throw IOException("archive application context unconfirmed")
        requireState(app.packageName == context.packageName &&
            (app.packageName == "cn.levanll.stoveside" || app.packageName == "cn.levanll.stoveside.debug") &&
            app.applicationInfo.uid == Process.myUid())
        val requested = app.noBackupFilesDir.absoluteFile
        val lexical = Os.lstat(requested.path)
        requireState(OsConstants.S_ISDIR(lexical.st_mode) && lexical.st_uid == Process.myUid())
        val path = requested.canonicalFile.path
        parentEntryPath = requested.path
        parentPath = path
        val first = Os.lstat(path)
        requireState(OsConstants.S_ISDIR(first.st_mode) && first.st_uid == Process.myUid())
        parentIdentity = identity(first)
        requireState(identity(lexical) == parentIdentity && identity(Os.stat(path)) == parentIdentity)
        val p = Os.open(path, directoryFlags(), 0)
        parentRaw = p
        requireState(identity(Os.fstat(p)) == parentIdentity)
        parent = ParcelFileDescriptor.dup(p)
        parentRaw = null
        closeFd(p)
        verifyParent()

        val root = parentProcPath() + "/" + DIRECTORY
        try {
            Os.mkdir(root, DIRECTORY_MODE)
            directoryCreated = true
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EEXIST) throw e
        }
        directoryIdentity = checkedDirectory(Os.lstat(root))
        requireState(identity(Os.stat(root)) == directoryIdentity)
        val dir = Os.open(root, directoryFlags(), 0)
        directoryRaw = dir
        requireState(checkedDirectory(Os.fstat(dir)) == directoryIdentity)
        directory = ParcelFileDescriptor.dup(dir)
        directoryRaw = null
        closeFd(dir)
        verifyDirectories()
    }

    // Public getFd() is a borrowed number for own proc lookup only. Never
    // adopt, detach or close that number. PFD owns its separate duplicate.
    private fun parentProcPath() = "/proc/self/fd/" + checkNotNull(parent).fd
    private fun directoryPath() = "/proc/self/fd/" + checkNotNull(directory).fd

    private fun verifyParent() {
        owned()
        val expected = checkNotNull(parentIdentity)
        val path = checkNotNull(parentPath)
        val lexical = checkNotNull(parentEntryPath)
        val fd = checkNotNull(parent).fileDescriptor
        requireState(identity(Os.lstat(lexical)) == expected && identity(Os.stat(lexical)) == expected &&
            identity(Os.lstat(path)) == expected && identity(Os.stat(path)) == expected &&
            identity(Os.fstat(fd)) == expected && identity(Os.stat(parentProcPath())) == expected)
    }

    private fun verifyDirectories() {
        verifyParent()
        val expected = checkNotNull(directoryIdentity)
        val root = parentProcPath() + "/" + DIRECTORY
        requireState(checkedDirectory(Os.lstat(root)) == expected &&
            checkedDirectory(Os.stat(root)) == expected &&
            checkedDirectory(Os.fstat(checkNotNull(directory).fileDescriptor)) == expected &&
            checkedDirectory(Os.stat(directoryPath())) == expected)
    }

    private fun verifyEntry(size: Int) {
        verifyDirectories()
        val path = checkNotNull(entryPath)
        val expected = checkNotNull(fileIdentity)
        requireState(checkedFile(Os.lstat(path), size) == expected &&
            checkedFile(Os.stat(path), size) == expected)
    }

    private fun verifyLive(size: Int, fd: FileDescriptor) {
        verifyEntry(size)
        val expected = checkNotNull(fileIdentity)
        requireState(checkedFile(Os.fstat(checkNotNull(anchor)), size) == expected &&
            checkedFile(Os.fstat(fd), size) == expected)
    }

    private fun outputStream() = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            owned()
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            requireState(!outputCloseAttempted && len <= BackupV1Decoder.MAX_BYTES - written)
            val fd = checkNotNull(writer)
            verifyLive(written, fd)
            var at = off
            val end = off + len
            while (at < end) {
                val count = Os.write(fd, b, at, end - at)
                requireState(count in 1..(end - at))
                at += count
                written += count
            }
            verifyLive(written, fd)
        }

        override fun flush() {
            owned()
            requireState(!outputCloseAttempted)
            verifyLive(written, checkNotNull(writer))
        }

        override fun close() {
            requireState(Thread.currentThread() === ownerThread)
            if (outputCloseAttempted) return
            owned()
            outputCloseAttempted = true
            val fd = checkNotNull(writer)
            val sync = runCatching {
                verifyLive(written, fd)
                Os.fsync(fd)
                Os.fsync(checkNotNull(directory).fileDescriptor)
                if (directoryCreated) Os.fsync(checkNotNull(parent).fileDescriptor)
                verifyLive(written, fd)
            }
            writer = null
            val finish = runCatching { closeFd(fd) }
            val failure = choose(sync.exceptionOrNull(), finish.exceptionOrNull())
            if (failure != null) throw failure
            outputSynced = true
        }
    }

    private fun openIndependentRead(): InputStream {
        owned()
        requireState(!readerOpened && outputSynced && writer == null)
        readerOpened = true
        verifyLive(written, checkNotNull(anchor))
        val fd = Os.open(checkNotNull(entryPath),
            OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or closeOnExecFlag(), 0)
        reader = fd
        verifyLive(written, fd)
        return object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one,0,1) < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                owned()
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                requireState(!readerCloseAttempted)
                if (len == 0) return 0
                val current = checkNotNull(reader)
                verifyLive(written, current)
                val request = minOf(len, written - readCount + 1)
                val n = Os.read(current, b, off, request)
                requireState(n in 0..request && n <= written - readCount)
                readCount += n
                verifyLive(written, current)
                if (n == 0) eof = true
                return if (n == 0) -1 else n
            }

            override fun close() {
                requireState(Thread.currentThread() === ownerThread)
                if (readerCloseAttempted) return
                owned()
                readerCloseAttempted = true
                val verification = runCatching {
                    requireState(readCount == written && eof)
                    verifyLive(written, checkNotNull(reader))
                }
                // Positive D1 result requires all applicable descriptors
                // closed before its receipt can be minted.
                val finish = runCatching { this@PrivateSnapshotArchiveStore.close() }
                val failure = choose(verification.exceptionOrNull(), finish.exceptionOrNull())
                if (failure != null) throw failure
            }
        }
    }

    /**
     * No file deletion. Each tracked resource is taken before the close
     * attempt, never retried after failure (fd number could be reused).
     * All applicable closes are attempted even if one fails.
     */
    override fun close() {
        if (entered) requireState(Thread.currentThread() === ownerThread)
        if (closed) {
            if (!drainConfirmed) throw IOException("archive drain unconfirmed")
            return
        }
        closed = true
        var failure: Throwable? = null
        fun record(action: () -> Unit) {
            try { action() } catch (t: Throwable) { failure = choose(failure, t) }
        }
        reader?.let { fd -> reader = null; record { closeFd(fd) } }
        writer?.let { fd -> writer = null; record { closeFd(fd) } }
        anchor?.let { fd -> anchor = null; record { closeFd(fd) } }
        directoryRaw?.let { fd -> directoryRaw = null; record { closeFd(fd) } }
        directory?.let { fd -> directory = null; record { closePfd(fd) } }
        parentRaw?.let { fd -> parentRaw = null; record { closeFd(fd) } }
        parent?.let { fd -> parent = null; record { closePfd(fd) } }
        drainConfirmed = !closeUnconfirmed
        failure?.let { throw it }
        if (!drainConfirmed) throw IOException("archive drain unconfirmed")
    }

    private fun closeFd(fd: FileDescriptor) {
        try { Os.close(fd) } catch (t: Throwable) { closeUnconfirmed = true; throw t }
    }
    private fun closePfd(fd: ParcelFileDescriptor) {
        try { fd.close() } catch (t: Throwable) { closeUnconfirmed = true; throw t }
    }

    private fun checkedDirectory(s: StructStat): Identity {
        requireState(OsConstants.S_ISDIR(s.st_mode) && s.st_uid == Process.myUid() &&
            (s.st_mode and MODE_MASK) == DIRECTORY_MODE)
        return identity(s)
    }
    private fun checkedFile(s: StructStat, size: Int): Identity {
        requireState(OsConstants.S_ISREG(s.st_mode) && s.st_uid == Process.myUid() &&
            (s.st_mode and MODE_MASK) == FILE_MODE && s.st_nlink == 1L &&
            s.st_size == size.toLong())
        return identity(s)
    }
    private fun identity(s: StructStat) = Identity(s.st_dev, s.st_ino, s.st_uid, s.st_mode)
    private fun requireState(ok: Boolean) { if (!ok) throw IOException("archive ownership or state unconfirmed") }

    private fun rank(t: Throwable) = when {
        t !is Exception -> 3
        t is CancellationException -> 2
        else -> 1
    }
    private fun choose(first: Throwable?, second: Throwable?): Throwable? = when {
        first == null -> second
        second == null || rank(first) >= rank(second) -> first
        else -> second
    }

    companion object {
        const val DIRECTORY = "stoveside-snapshot-archives-v1"
        private const val DIRECTORY_MODE = 448 // 0700
        private const val FILE_MODE = 384 // 0600
        private const val MODE_MASK = 4095
        // O_DIRECTORY is not public in SDK34. Pre/post exact directory
        // identity is mandatory before retaining or using the descriptor;
        // O_NONBLOCK avoids blocking if an entry becomes a FIFO at open.
        private fun directoryFlags() = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or
            OsConstants.O_NONBLOCK or closeOnExecFlag()

        // Public O_CLOEXEC is API27+. No hidden numeric flag or reflection.
        // This inactive adapter never executes processes or hands off FDs.
        private fun closeOnExecFlag() =
            if (Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
