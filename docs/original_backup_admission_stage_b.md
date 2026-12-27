# Original-package backup v1 admission: Stage B pure owner protocol

This source-only step builds on Stage A's strict decoder. It adds no Settings
screen, picker, provider read, archive write, database transaction, preference
write, updater, timer or alarm call. It does not enable an existing import.
All evidence below is assertion data from future independently checked adapters;
the pure controller cannot prove an actual device action or data retention.

## Ownership and explicit consent

Each operation owns a referential token. One selection at a time. A bounded
detached byte copy is decoded and hashed together; a successful read creates
only a review summary (recipe/cook counts and distinct choice), not a write.
A nonempty decoded v1 requires explicit REPLACE_WITH_V1. A structurally valid
empty v1 requires explicit CLEAR_EXPLICIT_EMPTY; absent/malformed arrays
cannot acquire either choice. Wrong choice does not authorize a replacement.
The selected replacement and its digest remain private to the owner; mutable
caller bytes and stale callbacks cannot replace the accepted data.

The decode runs outside the state lock, but duplicate decode admission is
rejected and cancellation drains an in-flight decode before a new owner.
Cancellation of a selection/reader also enters a drain state until the
future adapter reports a terminal no-bytes callback or terminal bytes (which
are discarded). The actual provider reader remains future work, must be
bounded before buffering, only report terminal completion after its IO has
drained, and never relabel a stale result. The archive reservation
also drains on cancellation: late results are discarded before a new owner.
Snapshot and commit reservations are referential, one-use; wrong owner or
ticket is stale. Once a commit is reserved, cancellation cannot claim no
write happened or start another replacement.

## Current-state and sequence admission

The future actual adapter must obtain a coherent complete typed witness:
four tables, storage types, schema/foreign-key/integrity metadata, sequences
and relevant exact preferences. The v1 projection must be independently
canonicalized separately; its digest is not the typed state digest. Current
cook state and current timer/alarm safety must each be affirmatively quiescent.
Active or Unknown blocks, as does malformed/missing sequence evidence, with
no automatic retry. A current nullable sqlite_sequence is accepted only when
actual max id is zero; otherwise it must be nonnegative and at least current
max id. DELETE does not reset sqlite_sequence. The prospective maximum combines
existing sequence and the largest explicitly imported identity. Each generated
CookStep id additionally consumes one unit. All four tables must reserve at
least 20,000 more ids, avoiding a Long overflow or immediately exhausted
sequence; this modest bound does not guarantee arbitrary future inserts.
Large ids or ambiguous old imports are rejected without editing source files
or the live database. Source admission and sequence admission do not silently
normalize historical data.

## Archive and transaction boundary

The future archive adapter must use a genuinely unique no-clobber identifier,
close successfully and independently read back bytes, verify the canonical v1
projection and bind it to the same complete typed baseline. The pure receipt
checks only fixed digest shapes, exact asserted matches and no-clobber/close
flags bound to the current snapshot reservation; it cannot itself establish
actual path ownership, uniqueness or external durability. No archive can
establish a full Room or timer recovery because legacy v1 is lossy (recipe
isBuiltin/updatedAt, CookStep primary id, sqlite_sequence, alarm prefs absent).
The adapter must retain a known-good archive on all failure paths, never
prune or overwrite unrelated archives.

A commit reservation additionally requires an independently re-read complete
current baseline exactly equal to the archived one, including sequences and
both quiescence signals. This is still not a transaction. Before clearing or
writing, the future actual DAO adapter must serialize the operation and
revalidate that baseline and runtime quiescence *inside* its actual transaction
boundary. If this cannot be proven, do not execute. No unknown timer assumption
or blanket AlarmService.stop is acceptable.

Terminal outcome is not inferred from a return or exception. An explicitly
reported rollback is accepted by this pure protocol only when complete typed
post-state equals the prior baseline witness; there is no fallback restore
operation. Unknown/mismatched outcomes, and even a reported commit until actual
verification, remain locked HOLD; no cancel/reset escape or fresh replacement
is offered in this stage. An independently reviewed verification/reconciliation
adapter must establish actual typed rows, generated ids/sequences, preferences,
transaction outcome and legacy loss disclosures before any commit success is
reported or new operation admitted. Stage B therefore is not production ready
and must not be wired as-is.

Tests use only synthetic data and assertions, with deterministic concurrent
owner/commit admission races. The Stage B protocol is not a claim that actual
Room/SAF/OS quiescence or signed upgrade has passed. No release, signature,
permission, network access, real user data or production action.
