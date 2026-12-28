package cn.levanll.stoveside.update

import android.content.Context
import android.os.Process
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * Inactive native private storage port. One instance per deliberate C2 stage.
 * Trusted same-process exclusive ownership; no public path or FileProvider URI.
 * Checks are observations, not an atomic defense against hostile same-UID code.
 */
internal class AndroidPrivateApkStore(
    context: Context,
    // Trusted test seam: production composite always uses the actual Os.close.
    private val closeDescriptor: (FileDescriptor) -> Unit = { Os.close(it) }
) : OriginalPrivateApkStage.PrivateStore {
    private val app = context.applicationContext
    private val uid = Process.myUid()
    // Public SDK exposes O_CLOEXEC only from API 27; no hidden flag fallback.
    private val cloexec = if (Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0
    private var attempted = false
    private var owned: OwnedLease? = null

    private data class Node(val dev: Long, val ino: Long)
    private fun node(stat: StructStat) = Node(stat.st_dev, stat.st_ino)
    private fun safe(ok: Boolean) { if (!ok) throw IOException("Private update object unavailable") }
    private fun directory(stat: StructStat): Boolean =
        OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == uid
    private fun privateDirectory(stat: StructStat): Boolean =
        directory(stat) && (stat.st_mode and 0x1ff) == 0x1c0
    private fun regular(stat: StructStat): Boolean =
        OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == uid && stat.st_nlink == 1L &&
            stat.st_size in 0L..OriginalReleaseMetadata.MAX_APK_BYTES
    private fun writeMode(stat: StructStat) = (stat.st_mode and 0x1ff) == 0x180
    private fun readMode(stat: StructStat) = (stat.st_mode and 0x1ff) == 0x100

    override fun createExclusive(token: OriginalFileToken): OriginalPrivateApkStage.Lease {
        safe(!attempted)
        attempted = true
        safe(AndroidOriginalArchiveInspector.knownOwnPackage(app) && app.applicationInfo.uid == uid)
        val cache = app.cacheDir.canonicalFile
        val cacheStat = Os.lstat(cache.path)
        safe(directory(cacheStat))
        // Deliberately outside the legacy external-files FileProvider mapping.
        val root = File(cache, "original-update-owned")
        try { Os.mkdir(root.path, 0x1c0) } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EEXIST) throw e
        }
        val rootStat = Os.lstat(root.path)
        safe(privateDirectory(rootStat) && node(Os.lstat(cache.path)) == node(cacheStat))
        val file = File(root, UUID.randomUUID().toString() + ".apk")
        val fd = Os.open(file.path, OsConstants.O_CREAT or OsConstants.O_EXCL or
            OsConstants.O_NOFOLLOW or cloexec or OsConstants.O_WRONLY, 0x180)
        var anchor: FileDescriptor? = null
        try {
            val stat = Os.fstat(fd)
            val atPath = Os.lstat(file.path)
            safe(regular(stat) && writeMode(stat) && stat.st_size == 0L &&
                regular(atPath) && node(atPath) == node(stat) &&
                node(Os.lstat(root.path)) == node(rootStat))
            // Independent read-only anchor pins this exact inode even if its
            // pathname is unlinked/evicted. A writable duplicate is not used.
            val readAnchor = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or
                cloexec, 0)
            anchor = readAnchor
            val anchorStat = Os.fstat(readAnchor)
            val afterOpen = Os.lstat(file.path)
            safe(regular(anchorStat) && writeMode(anchorStat) && node(anchorStat) == node(stat) &&
                regular(afterOpen) && writeMode(afterOpen) && node(afterOpen) == node(stat) && afterOpen.st_size == 0L &&
                anchorStat.st_size == 0L && node(Os.lstat(root.path)) == node(rootStat) &&
                node(Os.lstat(cache.path)) == node(cacheStat))
            val lease = OwnedLease(token, cache, node(cacheStat), root, node(rootStat),
                file, node(stat), fd, readAnchor)
            owned = lease
            return lease
        } catch (failure: Throwable) {
            // No unlink based solely on a name from a failed/unverified creation.
            closeCreationAfterFailure(fd, anchor, failure)
        }
    }

    // Called only by the trusted archive inspector after an exact C2 recheck.
    // No caller-supplied pathname; PM observes only the current sealed lease.
    internal fun archiveInfo(token: OriginalFileToken, flags: Int, checkpoint: () -> Unit): android.content.pm.PackageInfo? {
        safe(flags == 0 || flags == AndroidOriginalArchiveInspector.signingFlags())
        val lease = owned ?: return null
        if (lease.token !== token) return null
        return lease.observeArchive(flags, checkpoint)
    }

    /** Internal in-memory retained-resource uncertainty after native PM
     * observation (including throw/close). No pathname/FD read, cleanup or
     * positive physical proof. Wrong/missing token is uncertainty. */
    internal fun retainedResourceUncertain(token:OriginalFileToken):Boolean {
        val exact=owned?:return true
        return exact.token!==token||exact.retainedResourceUncertain()
    }

    /** Internal exact anchored source for the reviewed PackageInstaller copy.
     * The inspector must first bind the current C2 minted receipt and C1 accepted
     * witness. No path/URI escapes this store. */
    internal fun openExactSealedRead(token: OriginalFileToken): InputStream {
        val lease = owned ?: throw IOException("Private update object unavailable")
        safe(lease.token === token)
        return lease.openSealedRead()
    }

    // Test-only access is deliberately not part of the product API: fixture
    // introspects its own synthetic directory via Context and known file count.
    private inner class OwnedLease(
        override val token: OriginalFileToken,
        private val cache: File,
        private val cacheNode: Node,
        private val root: File,
        private val rootNode: Node,
        private val file: File,
        private val fileNode: Node,
        private var initialFd: FileDescriptor?,
        private var anchor: FileDescriptor?
    ) : OriginalPrivateApkStage.Lease {
        private var writerOpened = false
        private var writerClosed = false
        private var sealed = false
        private var sealedSize = 0L
        private var discarded = false
        private var readers = 0
        private var uncertain = false
        private var terminal = false
        private var disposing = false
        private var writerActive = false
        private var activeReaders = 0
        private var nativeOps = 0

        fun retainedResourceUncertain():Boolean =
            uncertain||terminal||disposing||discarded||!sealed||!writerClosed||initialFd!=null||anchor==null||
                readers!=0||activeReaders!=0||nativeOps!=0||writerActive

        private fun idleForDispose() = !writerActive && activeReaders == 0 && nativeOps == 0
        private fun canUse() = !terminal && !disposing && !uncertain && !discarded
        private inline fun <T> nativeOperation(block: () -> T): T {
            safe(canUse() && nativeOps == 0)
            nativeOps++
            try { return block() } finally { nativeOps-- }
        }

        // Descriptor-only terminal abandonment. No pathname observation,
        // read or unlink, no already-attempted FD, detach before sole close.
        // An uncertain OS close is never retried, even if physically open.
        private fun abandonKnown(primary: Throwable? = null): Boolean {
            safe(idleForDispose())
            terminal = true
            uncertain = true
            val writer = initialFd
            val pinned = anchor
            initialFd = null
            anchor = null
            var failure = primary
            fun closeNeverAttempted(fd: FileDescriptor?) {
                if (fd == null) return
                try { closeOwnedFd(fd) } catch (close: Throwable) {
                    failure = failure?.let { merge(it, close) } ?: close
                }
            }
            closeNeverAttempted(writer)
            closeNeverAttempted(pinned)
            failure?.let { throw it }
            return false
        }

        // Any observed identity ambiguity or close failure invalidates this
        // lease permanently. Closing an acquired descriptor is still required
        // exactly once, but no further data/path effect or unlink is admitted.
        private inline fun <T> identity(block: () -> T): T {
            safe(!uncertain)
            try { return block() } catch (failure: Throwable) {
                uncertain = true
                throw failure
            }
        }
        private fun closeOwnedFd(fd: FileDescriptor) {
            try { closeDescriptor(fd) } catch (failure: Throwable) {
                uncertain = true
                throw failure
            }
        }
        private fun closeOwnedAfterFailure(fd: FileDescriptor, failure: Throwable): Nothing {
            try { closeOwnedFd(fd) } catch (close: Throwable) { throw merge(failure, close) }
            throw failure
        }
        private inline fun <T> closeOwnedWithPriority(fd: FileDescriptor, block: () -> T): T {
            var failure: Throwable? = null
            try { return block() }
            catch (t: Throwable) { failure = t; throw t }
            finally {
                try { closeOwnedFd(fd) } catch (close: Throwable) {
                    throw failure?.let { merge(it, close) } ?: close
                }
            }
        }

        private fun pathStat(): StructStat = identity {
            safe(!discarded)
            val c = Os.lstat(cache.path)
            val r = Os.lstat(root.path)
            val f = Os.lstat(file.path)
            val pinned = Os.fstat(anchor ?: throw IOException("Private update anchor unavailable"))
            safe(directory(c) && node(c) == cacheNode &&
                privateDirectory(r) && node(r) == rootNode &&
                regular(f) && node(f) == fileNode && regular(pinned) && node(pinned) == fileNode &&
                pinned.st_size == f.st_size && pinned.st_mode == f.st_mode)
            f
        }
        private fun sameFd(fd: FileDescriptor, expectSealed: Boolean): StructStat = identity {
            val atPath = pathStat()
            val stat = Os.fstat(fd)
            safe(regular(stat) && node(stat) == fileNode && node(atPath) == fileNode &&
                stat.st_size == atPath.st_size)
            if (expectSealed) safe(readMode(stat) && readMode(atPath) && stat.st_size == sealedSize)
            stat
        }
        private fun newReadFd(): FileDescriptor {
            val before = pathStat()
            if (sealed) identity { safe(readMode(before) && before.st_size == sealedSize) }
            val fd = identity { Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or
                cloexec, 0) }
            try {
                sameFd(fd, sealed)
                return fd
            }
            catch (failure: Throwable) { closeOwnedAfterFailure(fd, failure) }
        }

        override fun openWriter(): OutputStream {
            safe(canUse() && !writerOpened && !sealed && nativeOps == 0)
            val fd = initialFd ?: throw IOException("Private update object unavailable")
            identity {
                val before = sameFd(fd, false)
                safe(writeMode(before) && before.st_size == 0L)
            }
            writerOpened = true
            writerActive = true
            initialFd = null
            return object : OutputStream() {
                private var closed = false
                private var count = 0L
                override fun write(b: Int) { write(byteArrayOf(b.toByte()), 0, 1) }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    safe(canUse() && !closed && off >= 0 && len >= 0 && off <= b.size && len <= b.size - off &&
                        len.toLong() <= OriginalReleaseMetadata.MAX_APK_BYTES - count)
                    val before = sameFd(fd, false)
                    identity { safe(writeMode(before) && before.st_size == count) }
                    var done = 0
                    while (done < len) {
                        val n = Os.write(fd, b, off + done, len - done)
                        safe(n in 1..(len - done))
                        done += n
                        count += n.toLong()
                    }
                    val after = sameFd(fd, false)
                    identity { safe(writeMode(after) && after.st_size == count) }
                }
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        closeOwnedFd(fd)
                        identity { safe(writeMode(pathStat())) }
                        writerClosed = true
                    } finally { writerActive = false }
                }
            }
        }

        override fun seal(): Boolean {
            if (!canUse() || !writerOpened || !writerClosed || sealed || writerActive || nativeOps != 0) return false
            return nativeOperation {
                val fd = newReadFd()
                var size = 0L
                closeOwnedWithPriority(fd) {
                    val stat = sameFd(fd, false)
                    identity { safe(writeMode(stat) && stat.st_size in 1L..OriginalReleaseMetadata.MAX_APK_BYTES) }
                    size = stat.st_size
                    identity { Os.fchmod(fd, 0x100) }
                    val after = sameFd(fd, false)
                    identity { safe(readMode(after) && readMode(pathStat()) && after.st_size == size) }
                }
                sealedSize = size
                val finalStat = pathStat()
                identity { safe(readMode(finalStat) && finalStat.st_size == sealedSize) }
                sealed = true
                true
            }
        }

        override fun observeSealed(): OriginalPrivateApkStage.SealedObservation = nativeOperation {
            safe(sealed && writerClosed && !writerActive && activeReaders == 0 && readers == 0)
            val stat = pathStat()
            identity { safe(readMode(stat) && stat.st_size == sealedSize) }
            OriginalPrivateApkStage.SealedObservation(token, true, true, true, stat.st_size)
        }

        override fun openSealedRead(): InputStream {
            safe(canUse() && sealed && readers == 0 && activeReaders == 0)
            return nativeOperation {
                val fd = newReadFd()
                readers += 1
                activeReaders += 1
                object : InputStream() {
                    private var closed = false
                    override fun read(): Int {
                        val b = ByteArray(1)
                        return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 255
                    }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        safe(canUse() && !closed && off >= 0 && len >= 0 && off <= b.size && len <= b.size - off)
                        if (len == 0) return 0
                        sameFd(fd, true)
                        val count = Os.read(fd, b, off, len)
                        safe(count in 0..len)
                        sameFd(fd, true)
                        return if (count == 0) -1 else count
                    }
                    override fun close() {
                        if (closed) return
                        closed = true
                        try {
                            closeOwnedFd(fd)
                            identity {
                                val after = pathStat()
                                safe(readMode(after) && after.st_size == sealedSize)
                            }
                            readers -= 1
                        } finally { activeReaders -= 1 }
                    }
                }
            }
        }

        fun observeArchive(flags: Int, checkpoint: () -> Unit): android.content.pm.PackageInfo? {
            safe(canUse() && sealed && readers == 0 && activeReaders == 0)
            return nativeOperation {
                val fd = newReadFd()
                val info = closeOwnedWithPriority(fd) {
                    checkpoint()
                    sameFd(fd, true)
                    var result: android.content.pm.PackageInfo? = null
                    var failure: Throwable? = null
                    try {
                        @Suppress("DEPRECATION")
                        result = app.packageManager.getPackageArchiveInfo(file.path, flags)
                    } catch (t: Throwable) { failure = t }
                    // Observe immediately after PM (also on throw), before any owner callback.
                    try { sameFd(fd, true) } catch (observation: Throwable) {
                        failure = failure?.let { merge(it, observation) } ?: observation
                    }
                    // Owner revocation must remain terminal even if PM failed.
                    try { checkpoint() } catch (stale: Throwable) {
                        failure = failure?.let { merge(it, stale) } ?: stale
                    }
                    // The callback may itself change the path; sticky uncertainty admits no more effects.
                    try { sameFd(fd, true) } catch (observation: Throwable) {
                        failure = failure?.let { merge(it, observation) } ?: observation
                    }
                    failure?.let { throw it }
                    result
                }
                identity {
                    val after = pathStat()
                    safe(readMode(after) && after.st_size == sealedSize)
                }
                info
            }
        }

        override fun discard(): Boolean = discardInternal(null)

        override fun discardForRetirement(checkpoint:()->Unit):Boolean = discardInternal(checkpoint)

        private fun discardInternal(beforeRemove:(()->Unit)?):Boolean {
            if (terminal || disposing || !idleForDispose()) return false
            disposing = true
            try {
                if (uncertain || discarded || readers != 0 || writerOpened && !writerClosed)
                    return abandonKnown()
                // Dispose only an exact still-owned path; no recursive cleanup or retry.
                return discardExact(beforeRemove)
            } catch (failure: Throwable) {
                // Only known, never-attempted FD refs are abandoned after drain.
                // If abandonKnown already detached refs, this cannot retry them.
                if (terminal) throw failure
                return abandonKnown(failure)
            } finally { disposing = false }
        }

        private fun discardExact(beforeRemove:(()->Unit)?): Boolean {
            val fd = initialFd
            initialFd = null
            if (fd != null) closeOwnedFd(fd)
            pathStat()
            // Keep anchor live until exact unlink and absence/nlink0 are observed.
            val pinned = anchor ?: throw IOException("Private update anchor unavailable")
            // Exact normal retirement authority inside the actual native unlink
            // boundary; mandatory cleanup passes null and never needs C1.
            identity { beforeRemove?.invoke(); Os.remove(file.path) }
            discarded = true
            identity {
                val absent = try { Os.lstat(file.path); false } catch (e: ErrnoException) {
                    if (e.errno == OsConstants.ENOENT) true else throw e
                }
                val c = Os.lstat(cache.path)
                val r = Os.lstat(root.path)
                val after = Os.fstat(pinned)
                safe(absent && directory(c) && node(c) == cacheNode &&
                    privateDirectory(r) && node(r) == rootNode &&
                    OsConstants.S_ISREG(after.st_mode) && after.st_uid == uid &&
                    node(after) == fileNode && after.st_nlink == 0L)
            }
            // No retry even if this final close is uncertain; no new authority.
            anchor = null
            closeOwnedFd(pinned)
            terminal = true
            return true
        }
    }

    private fun priority(t: Throwable) = when (t) {
        is Error -> 3
        is CancellationException -> 2
        is Exception -> 1
        else -> 3
    }
    private fun merge(first: Throwable, next: Throwable): Throwable {
        if (first === next) return first
        return if (priority(next) > priority(first)) {
            next.addSuppressed(first); next
        } else { first.addSuppressed(next); first }
    }
    private fun closeCreationAfterFailure(fd: FileDescriptor, anchor: FileDescriptor?, failure: Throwable): Nothing {
        var terminal = failure
        if (anchor != null) try { closeDescriptor(anchor) }
        catch (close: Throwable) { terminal = merge(terminal, close) }
        try { closeDescriptor(fd) } catch (close: Throwable) { terminal = merge(terminal, close) }
        throw terminal
    }
}
