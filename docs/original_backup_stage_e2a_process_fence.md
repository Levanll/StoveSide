# Original backup E2a: inactive process ownership ledger

Source-only pure model, no production callsite or OS/device work. E1
in-memory transaction/Stage B receipt and E2 actual ownership bridge are
separate. RuntimeFacts are trusted caller observations, not proof; no
default quiescent state, no timer/service/notification inspection here.
Seven explicit facts cook/timer/alarm/notification/preview/pending OS
callbacks/preferences must all be QUIESCENT and no tracked work/service
or untracked safety latch when admission/reservation/verification occurs.

Acquire ordinary exact ticket before launching work, retain through DB
and postwrite timer/notification requests, preference persistence and
publication, startup read/dispatch, until actual drain. Busy import
rejects new ordinary user request (no stale queued action). Refresh read
epoch is referential, unchanged only while relevant operations do not
mutate process state; stale publication rejected, no actual UI wiring.
No arbitrary epoch string or replacement equality token. After untracked
safety overflow, actionable read epoch/publication is also denied even
when tracked tickets drain. A separate display-only read without action
authority would need review; real safety paths still run.

Safety path does not wait or get denied by import: beginSafety and service
request/unknown lifecycle invalidate import first, then track exact ticket.
A null safety/request ticket at capacity explicitly means continue safety
action untracked and latch all imports unknown for this process, not
suppress alarm/service. No reset of this latch. Pending request registered
before calling OS, live/stopping/unknown separate. Stop request or failed
request with uncertain enqueue is not physical drain. Keep outstanding
tokens for all requests/instances; exact old callback cannot clear new
one. Unknown lifecycle resolves only by exact actual physical drain.
This pure model has no knowledge of OS request identity/active job and
does not claim absence of unobserved sticky restart/notification callbacks.

One import owner acquired from referential epoch + explicit external
facts only when idle. An ACTIVE or UNKNOWN external fact observed while
that owner exists permanently invalidates it, even if later quiescent;
precommit can only physically drain then start new consent/ownership, and
reserved commit remains held. Before commit, safety invalidation/cancellation
makes reservation impossible but keeps owner until actual reader/archive
drain; real safety work can continue. Reserve once on fresh exact owner
epoch and facts. After reserve, cancellation reports already reserved;
unexpected real/unknown safety event still admitted and invalidates,
leaves commit unconfirmed/held, no false release. This is not proof a real
alarm can safely coexist with destructive transaction; production E2b
must prove actual exclusion before reserve, or HOLD activation. Only same
owner, verified terminal target/prior, fresh valid epoch/facts and proven
physical drain allow release. Caller also must independently prove exact
Stage B/E1 receipt/provenance and separate language/final-state
verification; pure terminal enum is not evidence. No reset escape for
uncertain commit.

14 JVM deterministic tests cover all seven active/unknown facts, ordinary
queued/drain/epoch, preference/startup, pending/live/stop/unknown and exact
stale service events, safety priority before/after reserve, pending OS
request, cancellation, one commit/verified release, unknown/failure
terminal, referential tokens and capacity safety overflow latch. No real
timers/sound/vibration, DB, preferences, user data or restore.

E2b remains necessary: all-writer audit, actual process lifecycle and
pending-OS callback registration/drain, actual notification occurrence
identity (currently shared PendingIntent request100+UPDATE_CURRENT and
global stop, due notification arithmetic Int wrap/collision), no service
stop or notification clearing to manufacture quiescence, no suppression
of real cooking alarms. Async SharedPreferences.apply is not physical
drain. Existing unrelated alarm stop gap is not fixed. E3 UI/SAF consent,
actual older API and signed-original upgrade remain release gates.
