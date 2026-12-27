# E2b2 named synthetic on-disk legacy-v1 replacement (inactive)

E1 actual in-memory transaction and D2 actual private archive already
green. This small extension admits only an exact debug-only synthetic
named Room lease in E1, not the production singleton or arbitrary
database. No Settings, ordinary app, timer, provider or preference
callsite. API34 original debug package/UID, explicit unique fixed prefix
UUID name, never stoveside.db. Exclusive nofollow reservation mode0600,
no existing DB/known sidecars, exact app-private canonical parent.
Same regular own UID/GID, dev/inode, link count and exact name/path/Room
instance/connection, backed by a separate O_RDONLY NONBLOCK/NOFOLLOW
anchor obtained while exclusive reservation writer remains live. Android 14 SQLiteOpenHelper sets private DB
permissions to 0660 after open (AOSP android-14.0.0_r1
core/java/android/database/sqlite/SQLiteOpenHelper.java,
setFilePermissionsForDb); both 0600 and 0660 are accepted only under the
private app parent, no world bits. Reservation itself exact0600.
This path is solely controlled synthetic storage, not proof of live
descriptor inode against hostile same-UID writes. Production named DB
ownership remains separate. Foreign named DB rejected before opening.
Existing E1 in-memory guard/path unchanged.

Lifecycle close/reopen/final anchor close on exact fixture owner thread;
Room read/transaction verify can use its owned worker thread. Verify fstat
of retained read-only anchor and lexical/path stat/lstat identity before
and after DB close and throughout exact reopened lease; original open
inode cannot be recycled. Only a clean previous instance can reopen.
Last physically closed DB permits one final anchor close, preserving
highest terminal failure (no success if identity/drain unconfirmed).
If physical close is uncertain, retain anchor until whole disposable
device teardown. No deletion of named DB, sidecars or archive files by
fixture or adapter, no unanchored path cleanup. Only known isolated AVD
process/ACL/scratch teardown removes synthetic state.

Projected actual API34 one-method fixture on fresh isolated original
debug package: actual production db filename absent before/after (metadata
only, never access contents); actual app prefs unchanged. Two fresh
unique named DBs, literal old full typed rows incl archived/done history,
removed source stepId and retained high sequences, Unicode/CRLF notes.
Incoming valid legacy Gson v1 explicit archived cook/terminal steps.
Stage A/B exact review/consent, real D1/D2 private UUID archive exclusive
closed/readback exact prior v1 bytes/projection/digest before reserving
Room commit; same strict C1/Stage B/E1 transaction. One positive exact
independent typed target/metadata/seq/prefs and one late insert fault
prior verified, both database close/reopen exact same file and fresh
typed digest; archived state and requested language retained separately,
actual prefs not written. Exact prior archive still exists and byte
digest unchanged after both operations, never used as recovery. E1 six
in-memory fault/cancellation cases not repeated. Exact own DB leases physically closed, anchor closed once; archives
verified and retained, no DB/sidecar/archive path deletion. Whole owned
disposable AVD teardown required; no real data/device timer.
No production restore, SAF/UI or quiescence, older API or signed upgrade
claim. Existing D2 API34 no-app/global0 strict hosted run prerequisite
same, no relaxed predicates or blind repeats.
