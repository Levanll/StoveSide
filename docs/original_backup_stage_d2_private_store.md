# Original backup Stage D2: inactive app-private archive Store

This Android-specific Store is deliberately not wired to Settings,
BackupService, import, restore, Room, preferences, timers or alarms.
Stage C2 actual API34 in-memory Room witness and Stage D1 V3 formal
protocol are separate evidence. D2 source compile alone establishes no
actual storage behavior.

The constructor is inert. The synchronous owner must call scoped();
createNew is admitted only on that scope's thread, once. Stream close
checks the exact owner thread before reading or changing first-close
state or touching any descriptor; same-owner repeated close is inert.
The application context is resolved lazily and must match the input
package, original release/debug package identity and current process UID.
The directory is fixed to its noBackupFilesDir/stoveside-snapshot-archives-v1,
with no caller path, provider/document access, storage permission or
fallback. Android documents noBackupFilesDir as excluded from platform
automatic backup (including platform backup rule inclusions); existing
allowBackup/manifest/legacy backup behavior is untouched. This does
not promise protection from arbitrary third-party transfer or malicious
same-UID code. The platform-managed application no-backup parent and its
ancestors are trusted; a hostile custom Context or same-UID code is not
an adversarial security boundary. See Android's official Context and Auto Backup docs:
https://developer.android.com/reference/android/content/Context#getNoBackupFilesDir()
https://developer.android.com/identity/data/autobackup

The actual owner creates/opens the fixed 0700 directory lazily after D1
validation. Lexical and canonical parent directory identity, app UID,
directory descriptor fstat and own proc-fd stat identity must agree.
Public ParcelFileDescriptor.dup owns a separate descriptor; its borrowed
integer is used only for the literal in-process /proc/self/fd path while
that PFD stays open, never adopted, detached or closed as an integer.
Use directory-relative fixed child names and public Android Os APIs.
O_DIRECTORY is not public in SDK34. A directory open uses O_RDONLY,
O_NOFOLLOW and O_NONBLOCK (public API21), plus the API-guarded close-on-exec
flag. Exact directory identity/type is verified before open and again
with fstat before any use; this is not an atomic directory-only open.
O_NONBLOCK also prevents a FIFO substituted at a read-only archive
open from making the open wait; unexpected object types/identities
still fail closed. Reject unsupported/denied proc/self/fd without a
less safe path fallback. O_CLOEXEC is public API27+, so on API24–26
there is no public atomic close-on-exec flag in these opens (no hidden
numeric constant, reflection or fallback). The inactive adapter does
not execute subprocesses or hand off descriptors; any future bridge
must exclude concurrent exec/FD exposure or hold on older platforms.
The API34 fixture does not establish API24–26 compatibility. See:
https://developer.android.com/reference/android/system/Os
https://developer.android.com/reference/android/system/OsConstants
https://developer.android.com/reference/android/os/ParcelFileDescriptor

Archives are a validated lowercase UUID plus .json. Atomic
O_CREAT|O_EXCL|O_NOFOLLOW (plus O_CLOEXEC on API27+) write open at
mode0600 never truncates
or opens an existing name for writing. The actual created file must be
regular, own UID, exact private mode, single link and matching entry/
descriptor dev+inode+size. Before writer close, separately open and
retain an exact same-object O_RDONLY anchor (not a writable dup), so
unlink/recreate cannot reuse the still-open inode. The independent
read callback uses the pinned directory and live anchor identity, not
merely an equal-byte name. Recheck parent/root/entry and actual file
descriptors at each boundary. A path replacement, alias, extra link,
unexpected type/permission/size or unknown state fails closed.

Output is raw bounded partial-write handling (zero progress is failure).
Successful output close requires file fsync, directory fsync, newly
created directory parent fsync and exact identity checks, then one
write-descriptor close. Independent read is bounded, tracks exact size
and EOF, verifies same-object identity and requires successful close of
read descriptor, retained read-only anchor, directory and parent before
D1 can mint a positive receipt. This is not a universal power-loss or
same-UID adversary guarantee: the trusted future bridge must maintain
actual external ownership/exclusion, cancellation/drain and verify its
own runtime scope.

The Closeable scope always attempts every retained descriptor close
once, including pre-read failures, store/open/read/write/flush failures,
owner cancellation, Fatal or CancellationException. First highest rank
non-Exception/Fatal, then cancellation, then ordinary wins. A descriptor
whose close throws is never retried (descriptor number may be reused);
drainConfirmed remains false. Do not call snapshotCompleted(null) or
allow new import ownership until actual external drain is known. On
success applicable leases close in input.close before D1 mint; outer
scope close is idempotent. No finalizer, deletion, overwrite, pruning,
retry or restoration of an uncertain archive; an attempted creation
may leave a file or empty directory. Existing files are not inspected
or removed except exact collision admission/identity checks of the
newly created object.

Separate actual API34 fresh original debug fixture: controlled C1-ready
literal projection and fake ownership only, real D1 protocol and D2
fixed no-backup directory; actual exclusive file write, sync+close,
independent read/decoded projection, exact bytes/digest/identity;
a deterministic foreign-thread output and input close is rejected before
state/descriptor changes and the owner then completes exact same-object
write/read; repeated same-owner close remains inert; existing synthetic
same-ID sentinel unchanged, controlled
same-name equal-byte replacement under retained anchor rejected;
reentrant Store cannot prepare commit before minted drain, no actual
commit. Cleanup only exact newly created fixture objects with identity
checks, no broad remove. No actual production timer quiescence, user
data, import/restore, file export provider or signed upgrade claim.
