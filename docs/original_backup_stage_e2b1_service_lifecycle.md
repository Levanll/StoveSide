# E2b1-B2 real service callsite accounting, no restore

Original TimerService and AlarmService start/stop APIs, alarms, media,
vibration, notifications, due logic, START_STICKY and receiver semantics
remain as in original; no real service/timer execution or new restore
entrypoint. This source slice only records process ownership.
StoveApp exposes nullable bridge lookup so missing accounting cannot
prevent existing safety action. Pending exact nonce registered before
Android service start call, actual intent extra private local mapping.
If accounting capacity/ordinary failure unavailable, existing dispatch
still runs and ledger holds imports; malformed/old/null nonce unknown.
OS enqueue exception is uncertain unless before dispatch; preserve
original exception unless stronger fatal/cancellation, no blind retry.
No source change to notification occurrence identity/global-stop gap yet.

onCreate records exact instance unknown token even before onStartCommand
(known pending request separate); one exact WorkerToken per instance at
creation, TimerService actual job callback captures exact token; late
completion/start cannot inherit another instance's receipt.
TimerService launch attempted flag set before scope.launch, so no
fictional no-worker drain after uncertain launch/registration; known no
launch or actual job completion required. If native startForeground throws
before launch, partial activation is still uncertain and cannot inherit
positive no-job teardown; sticky unknown is recorded and original error
propagates without retry. Scope cancellation, stop
request and onDestroy alone not drain; both worker/lifecycle required.
AlarmService synchronous lifetime token, existing player stop+release,
vibration cancel, wakelock release and foreground notification cleanup
attempts unchanged; any unconfirmed resource action marks unknown drain.
Every ambiguous native setup/activation failure (media construction/prepare/
start, vibration, wakelock acquisition, foreground/notification dispatch)
marks exact instance resources unknown, before terminal callbacks. Existing
swallowed exceptions remain swallowed and propagating exceptions remain
propagating; no extra resource cleanup attempts. Unknown is sticky even
if the native wrapper was never assigned or later release reports success.
Late uncertainty also permanently denies import/read authority.
No import-triggered service stop/notification cancel. Both real receiver
actions (TimerService.start and exact old ack/global stop) still always
run under safety accounting when possible, not suppressed; old global
unrelated-stop/alias behavior explicitly not fixed.

Actual process lifecycle observation not proof of all Android pending
callbacks or active posted notifications. No import API exposed;
current legacy direct DAO BackupService remains unsafe/unclaimed until
E3 replacement. Future sticky/late occurrence revalidation, notification
identity, actual preference drain, refresh authority and complete
quiescence proof remain release-critical. Existing pure bridge tests
plus new deterministic onCreate-before-start unknown tracking/lifecycle+
worker receipt; no real sound/vibration/data. Actual original safety/
function parity and signed upgrade separate required acceptance.

Original development guard retains all historical literal pins and only
explicit exact source-reviewed B2 callsite hashes (TimerService,
AlarmService, AlarmReceiver, AlarmDismissReceiver); prior B1 reviewed
pins unchanged, no other release/package/manifest/signer/workflow/public
baseline change. Actual runtime parity is not established by source pin.
