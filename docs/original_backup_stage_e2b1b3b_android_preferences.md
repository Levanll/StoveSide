# E2b1-B3B inactive Android synthetic preference adapter

Only exact original debug package/UID/API34 can construct this fixed
synthetic SharedPreferences writer. No production prefs factory, arbitrary
filename/context, I18n/AlarmPrefs/Settings/StoveApp callsite or import API.
Existing ordinary setters and unsafe legacy restore unchanged; final
integration must retire old direct restore path (which calls I18n.set on
IO) before Main-only ordinary setter activation. No public release claim.

Exact B3A PreferenceTicket atomically reserves one physical attempt across
all adapter instances/threads before any edit or fixture suspension.
Permit binds exact adapter object/key/value and is never reset after false,
throw, cancellation, or revoke; duplicate/forged/mismatched attempts fail
before effects. Exact permit required before and inside Dispatchers.IO,
before actual commit and after actual physical return/typed readback.
Only fixed known key and value, one actual editor putString/commit;
no apply/clear/remove/retry/compensation. Malformed prior/after observation
cannot mint authority but does not deny the exact ordinary preference
choice: actual write attempted once if exact ticket valid. Outcome
VERIFIED only on actual commit true and strict full-map transition.
False, ordinary exception, malformed or unrelated drift are explicit
unconfirmed enum; no rollback or raw error output. Cancellation/fatal are
not swallowed; canceled result never establishes verification. Actual
disk persistence uses Android commit contract and separate fresh process
verification, not in-memory map alone.

Projected synthetic API34 fixture only: app debug/test exact pair, fixed
synthetic preference namespace, real B3A Main queue with controlled first
gate and three explicit choices (absent -> zh -> en -> vibrate), real
off-Main commit and exact direct/typed readback per operation, true
terminal accounting and stable state. First synthetic reservation held
before IO: actual concurrent second adapter refused with empty raw state;
repeated attempt on same ticket refused after each verified write.
Pure deterministic cross-adapter/concurrent/forged/wrong binding and stale
permit tests; no actual production commitment. Actual second fresh process reads
both exact persisted keys; host requires distinct positive PID from
each instrumentation terminal result, exact phases WROTE then REOPENED,
owned synthetic target force-stop between methods if needed, no uninstall,
clear or replacement, same app/test hash/size/cert/UID runtime identity.
Check fresh production prefs empty and production database metadata absent
before/after; no production DB opens, preference writes, Activity, timer,
network, SAF or user data. Whole exact disposable AVD teardown only.
Actual runtime/older API acceptance, ordinary production integration and
signed original parity separate. No remote.
