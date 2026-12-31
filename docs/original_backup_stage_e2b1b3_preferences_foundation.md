# E2b1-B3A inactive preference writer and transition foundation

No real SharedPreferences/Android/Room/SAF calls or production restore.
Existing I18n.set/toggle and AlarmPrefs.set remain unchanged until separately
reviewed actual app-owned writer integration; existing unsafe legacy direct
restore remains explicit release blocker. No actual refresh authority change.

The bridge admits PREFERENCE synchronously through the same referential
ledger before any immediate UI publication. Future caller must be Main
and use process application scope, never Activity-owned scope. Queue the
actual worker before invoking publish, even if publish synchronously
reenters; undispatched mutex entry assigns FIFO order before publication,
then waits on exact one-use publication completion. Both language and alarm
mode use the same mutex through physical callback and status result. Ordinary
overflow continues with sticky unknown; true import busy rejects before
publication. No actual import admission exposed. A preference ticket only
exists as active capability inside that exact physical callback; cross-owner,
forged, queued, stale and completed tickets cannot authorize work.

Any cancellation, failed/false result, thrown publication or callback,
missing actual verification or uncertain completion retires into sticky
unknown (never positive drain), even if no physical persistence happened.
The process scope receives actual exceptions; no blind retry or swallowing.
Only actual clean completion and verified physical result can retire tracked
work positively. Future UI callbacks report status only, never overwrite a
newer accepted logical choice. The adapter must commit exactly once off-main,
wait physical return, verify full raw before/after maps and return true only
with actual commit true and exact transition evidence.

Strict raw preference transition captures at most two present known string
keys, exact allowed wire values, bounded detached iteration with pre/post
size/exhaustion and duplicate rejection. Absent default differs from explicit
default. Whole raw after map changes only selected key; same effective
ordinary explicit choice still writes that key, as in existing UI. Null,
unknown keys/types/values/iterator ambiguity, forged captures or false
commit return cannot mint success; actual cancellation/fatal propagates.
Pure capture is not independent provenance or an actual persistence receipt.
Future trusted adapter owns detached observations; if raw malformed ordinary
user choice may still physically run but cannot claim import authority.

Separate future integration: no prior apply() remains outside writer
accounting; actual app startup fixed SharedPreferences ownership,
ordinary Main caller and off-Main physical commit/readback; live OS alarms
and ordinary runtime always remain responsive. Never infer durability from
a later empty commit or in-memory preference map. Import language separately
after verified DB target, never via ordinary setter; partial failure explicit,
no lossy DB rollback. Read-only display refresh separate from actionable
import preview epoch; actual timer/notification occurrence safety unaffected.
Actual old signed function parity remains a separate release gate.

Synthetic tests only: reentrant UI publication retains FIFO, exact capability
and physical completion, canceled queued publication and false result hold
after later ordinary success, overflow allows ordinary and safety, exact
absent/explicit default + other raw preservation, malformed/growing/duplicate
maps, detached map, forged capture and cancellation/fatal iterator. No remote.
