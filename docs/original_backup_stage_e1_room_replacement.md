# Original backup Stage E1: inactive owned in-memory Room replacement

This stage is deliberately not called by Settings, BackupService, the
production database singleton, timers, services, or preference writers.
It admits only Room with a null databaseName and an exact :memory:
connection. The fault seam and supplied prefs/fence are synthetic-only.
No actual production import/restore, user data, or older API compatibility
is claimed. E2 all-writer/OS timer ownership and E3 UI/SAF are required
separate release blockers.

C1 exposes complete detached typed rows and relevant preferences alongside
its validated baseline/projection. Its existing immutable bounded capture,
schema/query validation and digests remain; cancellation propagates. The
same exact thread, Room transaction, readable/writable connection identity
and external epoch are checked before each read/write boundary. The in-body
capture owns a synchronous read callback within the enclosing transaction,
not a claim that the enclosing transaction has closed. Outside it, capture
uses its own Room withTransaction and only returns after it unwinds.

Stage B reserves one referential RoomAttempt under its existing exact
owner and CommitPermit. While the attempt has no registered verified
terminal observation, finishCommit cannot release it (including
reentrant synthetic equal digest); after a verified target/prior outcome
only the exact registered observation and digest may be submitted. This
pure admission does not independently prove actual DB drain; the inactive
adapter is the trusted exact worker. Existing pure protocol tests without
a claimed RoomAttempt remain synthetic, not production transaction proof.
Successful committed resolution after separate language/final-state
verification remains an integration task, not a reset escape here.

One outer Room withTransaction: fresh full typed preimage equals prior
and permit baseline before any clear. Expected target is constructed from
that actual immutable preimage and validated v1 replacement, not from
observed post-write rows. Preserve legacy explicit recipe/step/cook IDs,
legacy recipe is_builtin=false/updated_at=createdAt, historical step_id,
all notes/status/time data. Generated cook_steps IDs follow original input
traversal from retained previous sequence high water, exact checked
headroom. Existing sequence rows persist across clear; inserted explicit
IDs increase high-water only when required. No SQL sequence setters.
Empty explicit replacement leaves old sequences. Equal prior/target
already-empty is HOLD, not ambiguous rollback or success.

Existing DAO clear child→parent, insert parent→child, abort semantics and
exact returned IDs. Full typed rows, unchanged schema/room metadata,
foreign key/integrity/index/types, sequence and controlled raw/effective
prefs, v1 projection with old language verified inside transaction after
writes and again immediately pre-return. All faults/cancellation throw
through Room body; no catch that converts failure into commit, no v1
snapshot restore, fallback or retry. After withTransaction returns or
throws, a separate coherent read transaction observes exact target or
prior. Only known successful body/return+exact target registers verified
commit. Only the exact in-body propagated ordinary error after a
destructive step, before successful body return, and independent full
prior equality registers prior verification; this is not a universal OS
rollback guarantee. Unknown close/response, mismatching states, same
prior/target, cancellation/fatal or loss of ownership are held. Cursor
close attempted once; highest non-Exception/fatal then cancellation then
ordinary takes precedence. Cancellation/fatal propagates, no positive
registration. No physical transaction or import owner release on HOLD.
The synthetic fixture independently observes the physical rows/sequences
and exact prior state after failure; real external lifecycle drain is
not claimed.

Language remains untouched inside Room and in the synthetic fixture.
TargetVerified reports requested imported language separately; real
integration must apply/readback prefs under the same external owner
after verified DB commit and report partial/unknown if language fails.
No compensating DB restore. Legacy v1 archive omits primary cook-step IDs,
recipe hidden fields, sequence and alarm preferences; it is not full
recovery. D1/D2 file proof separate.

Projected API34 disposable original-debug fixture: own in-memory Room,
real DAO/Room transactions with controlled fake timer/prefs (actual app
prefs unchanged); exact Stage B/D1 synthetic in-memory archive receipt,
not actual D2 re-test. Independent literal typed SQL oracle high-water
and absent-sequence positive replacement, exact generated IDs, all six
destructive checkpoint injected throws, late silent drift, cancellation,
stale baseline/unknown ownership no deletion, explicit empty and
already-empty HOLD, reentrant/forged completion and permit replay
rejected. No actual prod DB, Room schema change, service or SAF.
