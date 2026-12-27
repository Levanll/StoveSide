# Original backup Stage D1: owned archive write/readback protocol

Stage A strictly admits legacy v1. Stage B separates selection, consent,
snapshot reservation and transaction reservation. Stage C1 computes separate
typed state and v1 projection witnesses; C2 actual disposable Room reads
tested that witness with **controlled fixture** preferences/timer ownership.
D1 adds only a pure archive writer and a narrow Stage B reservation claim.
It is not a production file/provider adapter and must not be wired as one.

## One reservation, one attempt

The exact active Stage B SNAPSHOT phase, owner and referential permit must
match. A single private operation-owned archive capability is claimed
before any work, even failed validation; recreating a writer for the
same permit, forging a permit/capability, using a stale owner or trying
concurrently cannot start a second archive. No reset, fallback, silent
retry or deletion is offered.
Current C1 baseline must equal the permit's baseline, both current-state
signals must be affirmatively quiescent, and digest shapes must be exact.
The current legacy projection's timestamp must be the C1 witness sentinel
0; a new positive actual export time is required from the adapter.

D1 encodes the legacy v1 model using the same pretty-printing Gson producer
configuration as existing BackupService, strict UTF-8 encoder and an
8 MiB bounded output buffer. The bounded stream rejects excess before
buffering additional output bytes; it cannot cap all JVM encoding work or
external IO. The result is independently passed through Stage A, checked
against the selected typed projection (including export timestamp), and
its canonical v1 projection SHA must match the C1 baseline. No actual
store call occurs on invalid baseline, id, timestamp, projection or encoding.

## Storage port contract (not an implementation)

The archive id is a canonical lowercase UUID, not a filesystem path.
The future store must bind this id to an actually unique private owned
archive, atomically create without clobbering, and never follow an
unverified path, open an existing object for write or truncate it.
The Store returns one immutable CreatedArchive lease containing the
owned output stream and its exact-object independent read callback.
There is no read-by-id/path-relookup Store operation. The callback must
verify that same actual newly created object identity, not merely a name
or equal bytes, after successful write/flush/close. Actual durability
(including any required sync), bounded/cancellable IO and path/object
ownership remain adapter gates. A pure port return is not
proof of those operations. D1 does not create directories, query files,
use Android permissions, or implement a real provider/storage adapter.

Before create, write/flush, independent read and final receipt the exact
owner/permit must still be active. Cancellation while external IO is in
flight may race a call already started; this protocol does not claim
that no bytes were sent. The operation must drain, retain any newly
created/partial or uncertain archive, and emit no accepted receipt.
The store has no deletion, replacement, pruning or retry method.

CancellationException is a terminal exception, not an ordinary Hold.
Any observed fatal/non-Exception Throwable likewise propagates. Every
acquired encoder/output/input resource is closed exactly once even if
its body fails. If body and close both fail, the first failure in the
highest priority wins: fatal/non-Exception, then cancellation, then
ordinary Exception. An ordinary body failure never suppresses a
terminal close failure (or the reverse higher-rank case); ordinary
failures are not attached as raw suppressed details by this protocol. Fatal/cancellation
propagates without receipt; the actual adapter must drain the operation,
conservatively retain any archive that may have been created and report
no accepted receipt. A terminal exception is never evidence that no
external bytes were written. No automatic retry or cleanup.

The output stream receives a detached copy, never the retained expected
bytes. Independent input read uses a bounded scratch buffer into a
private owned result, exact expected length and one-byte overrun sentinel,
with no zero-progress loop, premature EOF, invalid count or unbounded
read. Only clean input close, exact byte equality, exact SHA-256 and
separately decoded strict Stage A v1 projection matching the current
baseline yield a receipt. Failure after any attempted creation
conservatively flags that an object may remain (possibly an unrelated
pre-existing path whose ownership is not proven); never remove or repair it.

## Boundaries and evidence

A receipt asserts that the supplied store behaved according to this contract.
The writer holds the exact private operation capability until its acquired
resources have completed their close attempts and the synchronous protocol
ends. The controller registers only the exact referential receipt minted
by that capability after a successful writer drain. Unclaimed, active,
forged, copied or wrong-owner receipts (including a reentrant Store callback
during create/write/read) cannot advance PREPARED or release an active
owner. Exact minted receipt is consumed once. A canceled or failed writer
drains without minting. The Stage B tests use an explicit test-only
synthetic claim/finish helper to model that protocol, not production
archive provenance or a bypass. A future trusted adapter must submit only
the exact D1-minted receipt for that reservation after actual external
IO has physically drained and successful ownership, no-clobber, close
and independent readback are established. The pure drain marker means
the synchronous writer has exited after close attempts; it does not
prove external resources are physically closed after a failed close or
hidden asynchronous IO. For failure/cancel it must not report terminal
completion to Stage B until the external operation has actually drained.
No accepted receipt can be reported from a terminal/cancel/uncertain result.
It is not a proof of actual filesystem durability, production quiescence,
Room rollback, safe Restore or total data recovery. The v1 wire omits
is_builtin, updated_at, CookStep primary id, sqlite_sequence and alarm
preferences. Independently verify the full typed state separately.
Stage B still requires a fresh exact complete baseline and actual future
transaction ownership before any write. The future integration must
resolve actual runtime timer/alarm and preference fences; current production
service APIs do not demonstrate them. No restore, transaction, app UI,
production path, preference write, real alarm, network, user data or release
operation is added.

Separate actual disposable API34 archive fixture required: exact C2
in-memory state witness + controlled fake ownership, uniquely created
test-only file/directory with explicit root/path/object identity, atomic
CREATE_NEW/no-follow, sync+close, independent bounded readback, collision
sentinel unchanged, exact archive output and fresh typed state, cleanup
only identified fixture-created paths. No public app data or actual timer
state claim. This D1 V3 lane has seventeen synthetic JVM tests, including wrong
owner/forged/recreated permit, reentrant premature receipt/null and
commit attempts, exact referential receipt consumption, cancellation
across create/write/flush/read/close and encoding, terminal precedence
across body plus close, same-name equal-byte object replacement,
partial or uncertain writes, strict readback and one-use concurrent admission.
Existing Stage B ten synthetic tests explicitly emulate a claimed/drained
writer capability in test code only. Source
review and formal CI are independent of future filesystem/runtime evidence.
