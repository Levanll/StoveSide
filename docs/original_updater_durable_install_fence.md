# Original updater durable install fence: pure wire

This inactive wire models four bounded immutable slots for a future private no-backup store. It does not read or write any file, create a session, invoke any OS component, authorize a commit, or alter existing updater/Settings/backup/timer behavior.

* CLAIM: exact original package and independently verified original signer pin, opaque nonsecret token, prior installed version/code, target version/actual code, bounded APK byte count and SHA-256. Write and verify durably before any createSession effect.
* KNOWN: same token and exact positive returned Session ID; verify durably before further native effect.
* READY: same token/ID and exact bytes/digest, plus source-cleared witness. Future trusted integrated worker must independently verify staged copy and fresh C1 evidence, then dispose exact private source file and prove actual cleanup before recording this slot. Codec does not prove those effects.
* COMMIT_ATTEMPTED: same token/ID, durably before final one-shot reserve; no disk marker is commit permission.

Every nonempty proper prefix, malformed byte/field, wrong package/pin, mismatch or missing predecessor is invalid/held. Correct partial and full observations are also held; even NoSlotsObserved is not allocation authority without independently verified physical absence, process lease and trusted store. Null means actual exact absent only; storage uncertainty is not null. No stage can be used to resume or infer whether commit occurred. A terminal cleanup interrupted after deleting a successor may leave an earlier valid prefix, so earlier stage does not prove an irreversible native action never occurred. The future trusted terminal policy must not infer permission from phase regression.

Future actual store must refuse any unknown, nonregular/link, malformed, stale or uncertain slot, enforce exact private canonical/noBackup root, exclusive new files, file/parent durability, readback and owned identity, and clear only after exact verified physical terminal with all resources resolved (claim last). A successful self-update may kill the process before final callback; verified exact target installed plus exact known absent and prior durable cleared-source witness may be explicitly reconciled without new allocation. Unknown create/commit failure is held; no enumeration, no automatic resume/prompt/abandon/retry. No user data or secrets.

The JVM source tests cover canonical round-trip, all 16 presence combinations, every truncated prefix, strict grammar/ASCII, bounds, actual code not inferred, exact token/ID/size/digest and source witness, stale/wrong/mutated input and claim-last deletion lattice. No actual native store or product integration acceptance yet.
