# E2b1-B1 ordinary writer entrypoint accounting

App callsite slice only: one inert-capability BackupRuntimeBridge on
StoveApp; no import reservation API or actual C1 timer/prefs quiescence
proof exposed and no production restore activation. Legacy BackupService
direct DAO import is still an unreviewed separate old path, not claimed
safe or covered; replace/remove fallback before release.

All twelve ordinary repository mutation entrypoints require exact live
bridge WriterTicket. Read methods unchanged. Existing saveRecipe update
and step replacement are still the original operation and no new SQL
behavior/transaction claim. Repository throws original error and marks
uncertain accounting; structured coroutine completion retires into
sticky import/read-authority HOLD but normal work continues.

StoveViewModel save/delete/start cook, delete/complete/start/pause/extend
step, note writes acquire ticket synchronously at entry before launch;
keep it through DAO result, existing timer/AlarmAck/start/stop request
and UI callback/refresh until structured coroutine completion. Writer authority itself retires in
body finally (completion handler also covers canceled-before-start), while
ledger ticket persists through structured completion. No
silent queued action or success on future exclusive import busy; current
bridge has no import owner entrypoint and capacity fallback preserves
ordinary actions. Existing failure enum feedback retained; editor busy
callback resets saving and keeps draft with existing generic failure
message. No claim actual future import UX done. MainActivity startup
read/dispatch accounted and always falls back to safety path if busy/
capacity. VM preview/ack safety action always runs with accounting, no
change to existing alarm behavior or real service stop policy.

Two JVM fake-DAO tests cover all twelve mutation entrypoints rejecting
forged/wrong bridge tickets before any DAO invocation, valid legacy
new/edit save sequence under one exact ticket, stale after completion
no DAO. Existing bridge tests prove queued/canceled/unknown/capacity.
No actual Android timer, production DB or user data. Actual app writer
parity and lifecycle/notification/prefs/refresh authority accounting
remain separate B2/E3 checks, no production import enable or release.
