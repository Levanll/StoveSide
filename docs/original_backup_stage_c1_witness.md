# StoveSide original backup Stage C1: coherent typed read witness (source only)

Stage A strictly admits legacy v1; Stage B separates review, consent,
owned admission, archival reservation and transaction reservation. Stage C1
adds a fixed read-only capture contract and deterministic typed witness.
Its adapter is controlled synthetic test data, not actual Room, SQLite,
Android preference IO, provider IO, timers or alarm execution.

## Capture boundary and exact current evidence

The internal source callback must hold one coherent database read and
exclude relevant cook mutations, all timer/alarm/notification/preview
ownership changes and preference mutation for its complete duration. The
callback is synchronous, same thread and exactly once; its close must be
reported successful. Before and after reading, and immediately before
returning the witness, the same referential epoch plus each exclusion
and affirmative timer quiescence are required. Running cooks and
running/pending child steps block admission. Unknown or mismatched
states block; quiet database rows alone never establish timer safety.

Current production TimerService, AlarmService, AlarmAck, receiver,
notification and ViewModel paths do not supply one authoritative shared
mutation/quiescence fence. Do not construct a production Source or
assert QUIESCENT based on absent running rows, inactive-looking UI,
elapsed time, process-local acknowledgement or blanket stopService.
A later reviewed ownership adapter must actually enforce the fence,
including stale broadcasts/real alarms, and an independently owned
in-memory Room fixture must exercise the fixed read plan. Actual
destructive transaction remains separately gated.

The fixed plan reads user_version, foreign_keys, integrity_check,
foreign_key_check, sqlite_master, Room identity, all four table_info/
foreign-key/index descriptions and six index column lists, sqlite_sequence
and four complete tables in id order. Table and column identities, affinities,
nullability, primary key, known cascade FKs, index columns/uniqueness, origin
and partial flags are checked. Known schema object names are checked and
raw sqlite_master DDL is captured without canonicalizing text. Optional
Android metadata table schema is captured; Android metadata **rows** and
physical page/WAL/layout are not part of this witness. Unknown schema
objects, metadata/integrity mismatch, malformed typed values or divergent
expected relationship/order reject instead of attempting repair. Known
Room identity must be an exact one-row identity-shaped value; no
shipped database identity-hash pin is claimed in C1. Real observed
Room schema validation is a separate in-memory runtime lane.

The Source must enforce each query's row/column/text/deadline bound
**before** buffering cursor values. Stage C1 also verifies bounded
counts and exact INTEGER/TEXT/NULL cells. Every row list, cell list and
preference map uses explicit bounded detached iteration (cap+1 sentinel,
pre/post observed size equals exact iterator count; expected row column
count; duplicate preference keys rejected). No singleton size-optimized
copy can silently discard a newly appearing record. Iterator failure,
growth, shrinkage or count inconsistency returns HOLD. Detached collections
are immutable; this is still not atomic ownership of an arbitrary mutable
collection, and the actual adapter must hold the coherent fence and return
immutable observations. Unsupported storage classes, malformed Unicode or
NUL reject and aggregate UTF-8 text is limited to
8 MiB and the total four-table rows to 20,000. This is not a guarantee of
SQLite/provider execution duration or capture memory outside the port.
No raw exception, document, path or SQL outcome detail is emitted.

Relevant raw preferences are the complete current stoveside_prefs
key/value map: only lang and alarm_mode are admitted, including absent
versus explicitly stored values and known exact types/enums. Effective
I18n and AlarmPrefs must agree with the stored value/default under the
held mutation fence. Unknown key/type or disagreement blocks. This
does not claim atomic durable SharedPreferences persistence, OS settings
or alarm state; later actual adapters must prove their own scopes.

sqlite_sequence entries must be typed, unique and limited to the
four declared tables. Their values must cover actual positive unique
table maxima; absent sequence is permitted only on an empty table.
The Stage B precommit gate separately checks future ID headroom.

## Two different digests, no legacy recovery guarantee

The full typed witness uses domain-separated SHA-256 over length-prefixed
typed values and exact fixed query order, including every four-table field,
CookStep primary ids, is_builtin, updated_at, schema/FK/index/Room metadata,
sequence and raw/effective preferences (absence distinguished). It is a
logical typed snapshot witness, not physical database bytes.

The separate legacy v1 projection maps from those same rows, retaining
historical step_id without forcing a live template relationship and
preserving null versus zero, all original wire values, relationships,
status and durations. It is validated through Stage A with a bounded
Gson writer. Its immutable typed projection uses exportedAt=0 solely
as a witness sentinel, **not** a ready file for export. A future writer
must set its actual export time and independently read back/decode the
archive. The domain-separated v1 projection digest ignores only export
time and presentation order (canonical identity/order sorting) so that
the actual archive's decode can be compared to the coherent projection;
it never substitutes the full typed state digest.

The v1 wire omits is_builtin, updated_at, CookStep primary id,
sqlite_sequence and alarm preferences. Therefore matching v1 projection
does not establish exact backup, full recovery, rollback, no data loss
or successful signed update. No archive file is created and no existing
file is read, removed, restored or overwritten in this stage. No
production call site, permission, real user data, network, release or
signature. Root dual source review + actual formal CI only; actual
Room/SAF/transaction and signed upgrade evidence remain separate.
