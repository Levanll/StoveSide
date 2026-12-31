# Original updater process lease and actual worker drain (inactive)

Exact original candidate, no UI/HTTP/installer activation. This coordinator owns
only opaque root ticket, exact worker token and physical resource disposition.
It does not directly store a Context, Activity, data, offer, URI or receipt.
Exact attached Job reference remains in worker until actual completion to
check real Job.isActive after a blocking effect. Caller owns exact handle and
exact physical resource. Main-only holder updates;
atomic token validity, exact attached actual Job.isActive and sticky quarantine
are required at normal checkpoints. This is cooperative, not preemption; next
checkpoint after a blocking effect refuses even direct Job/parent cancellation.
Normal root lease extends over current offer/retained verified file and the
actual worker. New operation requires exact still-live holder and no worker;
new root requires no holder and no quarantine. Retire invalidates current normal
worker before caller cancels only its handle; cancel also invalidates exact
handle. Root recreation/navigation cannot release a physically running worker
or retained file. Independent cleanup lane can act on retired exact retained
resource only, using live independent caller scope; no auto retry/new
acquisition. Caller may not use detached jobs, cleanup belongs to structured
worker finally (NonCancellable IO where needed).

Mark possible physical resource BEFORE acquisition; mark retained only exact
still-owned result, or cleared only actual verified cleanup. Missing final
disposition or failed close/discard is unconfirmed, sticky process quarantine,
no invented clean or forced unlock. Existing retained resource is Possible
during any new operation; caller must explicitly reassert retained or cleared
after exact worker. Cleanup returning retained is unconfirmed. No state in this
model proves native physical state by itself; trusted adapter/bridge must call
correctly. Unconfirmed callback wires to HTTPS/C2/native/Session boundary, no
later success resets it. Process death resets in-memory lease, no auto resume,
no path scan or arbitrary OS session cleanup; old orphan remains outside
authority or system retention. No new normal work after process quarantine.

Actual CoroutineStart.LAZY Job is created after token attach, completion hook
registered before start, hook posts typed completion (no raw Throwable) on
independent Main Handler. Parent canceled before start may complete synchronously;
never start/cancel a replacement job, exact handle only. Start/registration
failure quarantines, no fake completion. No release on cancel request alone;
only exact actual Job completion delivered Main. Failed Main post quarantine.
Main state mutation before callback; stale/duplicate/reentrant completion can't
release new holder. Callback gets disposition/retired/publish; publish false
on actual Cancelled completion even without explicit retirement, after cancellation token invalidation, retirement or uncertainty. Even retained
old root drain callback must schedule exact physical cleanup without UI
publication; callback failure retaining authority quarantines. Actual root
integration must prove correct caller wiring, handle cancellation, exact
retained resource transfer and worker drain; this file is not an update UI.

Eleven JVM tests actual structured coroutine jobs/latches and queue-backed Main
handoff only, no Android calls: cancel with held NonCancellable close and actual
join before old release, retained exact cleanup, sticky/missing disposition,
canceled-before-start without prior retire and verified-clean cancellation, stale/reentrant replacement, cancel completed pre-handoff,
actual parent/direct Job cancellation while a non-suspending effect is held,
next checkpoint CE and zero further effects, post failure quarantine, off-Main rejection and retained callback failure.
Future actual Main Handler API24/34 and real Settings lifecycle fixture required,
then native PackageInstaller copy/session boundary and explicit user confirmation.
No actual network/session/install/user data or remote.
