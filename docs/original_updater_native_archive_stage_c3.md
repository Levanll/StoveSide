# Original updater C3: inactive native private storage and archive observation

This source-only tranche is not connected to any UI, updater, network, installer,
or signing/release path. It uses the existing C2 exact file token/stage/receipt
and the separately reviewed C1 evidence model. No old public APK or user data
is accessed by the implementation. Original legacy update behavior is unchanged.

## Storage and native integrity boundary

One native store per admitted C2 stage. Create a random exclusive APK in
the private cache subdirectory with mode 0700, from a known own original
nondebug app or exact original debug fixture. Keep a separate read-only
same-inode anchor while the writer is active and until verified exact unlink
or descriptor-only terminal abandonment. The write descriptor closes before
seal; mode 0400, lstat/fstat same path/device/inode/UID/type/nlink/size and
private parent observations bind the readback and PM call to the owned lease.
Creation failure, observed path replacement, close failure or identity
ambiguity cannot authorize an unlink by name. Once uncertain, no further
path/data effects; only known never-attempted descriptors may be detached and
closed once after the active effect has drained. Uncertain close is not retried.
Failed or unconfirmed cleanup must quarantine future work at the future real
process/session owner; this source does not implement that process owner.
There is no same-UID hostile-code, unobservable ABA or atomic unlinkat proof.
Public Os.remove is used; no hidden directory constants or methods.
API27+ public O_CLOEXEC is used on every open; on API24–26 the public flag
is unavailable and no atomic CLOEXEC assurance is claimed. No subprocess or
FD handoff is done here. All actual writers/exec paths must be audited before
enablement. Native operation durations are not hard-preempted; C2 checkpoints
and monotonic deadlines bound its own loop, not native PM or OS internals.

## Archive and signer witness

The original signer pin is the independently observed public v1.0.7/code8
APK certificate c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a,
actual run 52160539757/job 161292181558, full file
d5a98668c37621e23bd9489512e05f01481dd19dee2499e92722f11d0d39575d, complete
equal current signer sets verified by official apksigner across API24–34.
No debug pin or rotation-history fallback. API24–27 public GET_SIGNATURES and
API28+ GET_SIGNING_CERTIFICATES/apkContentsSigners (not history) call the
platform's archive verification path, as observed in official AOSP source
android-7.0.0_r1 and android-14.0.0_r1. On API28+, hasMultipleSigners() must agree with the full current signer
array cardinality (one means false; two through eight means true). No history
fallback or truncation. The adapter checks anchored identity
and current owner before/after the PM call even on throw, with independent
C2 readback before/after; a null/failed PM verification never falls back to
metadata-only. Bounded complete current signer set and canonical version,
actual positive versionCode, monolithic original package and nondebug original
installed process UID/pin are required for production evidence. Diagnostic
debug archive evidence cannot satisfy production eligibility; metadata-only
is a distinct typed observation with no signing authority. C1 still requires
current ticket/receipt, exact file and signer, strict newer actual code and
fresh explicit install check. AOSP evidence does not prove every OEM behavior.
Actual native API24/34 positive and CRC-valid digest-tamper checks are mandatory
before enabling. Real transport, process-wide worker drain/quarantine, installed
evidence/check consent integration, FileProvider/installer handoff and signing
release are separate gates.

## Projected isolated QA (not yet implemented or run)

Compile exact original debug/app test pair first. Then fresh, separately
reviewed API34 and API24 runs on exact known official image identity, network
disabled before install and read back at terminal, no existing package or user
data, app/test installed pulled bytes match host. Ordinary app initialization
may read default preferences; no Activity, timer, Cook, service, DB or actual
HTTP/provider/installer operation. Test reads only its own fresh base.apk
with bounded size and exact host digest. Fake C1 ticket and source with known
synthetic metadata drive the actual C2/native store. Five fixed methods:

1. Valid archive native signing flag gives actual original debug package,
   version/code and host debug current signer, metadata-only positive;
   original production verify unavailable. On API28+, independently observe the
   actual platform current signer count=1 and hasMultipleSigners=false in the
   fixture and assert both, with exact equality to the host signer witness.
   No actual production pin override.
2. Host changes exactly one stored nonmanifest ZIP member byte and matching
   local/central CRC fields, validates all ZIP CRCs, unchanged manifest/size,
   and official apksigner content-digest mismatch specifically. Device uses
   bounded patches over exact own debug archive; C2 intentionally expects
   tampered synthetic digest, metadata-only still positive, signing unavailable.
3. Native path replacement/unlinked anchor keeps original inode pinned;
   no delete substitute, terminal descriptor-only abandonment, no path scans;
   fixture removes only its own exact synthetic replacement after observation.
4. Active/reentrant discard denied; fixture seam actual single close then
   throws simulated close uncertainty; known remaining FD detached and closed
   once after drain, no retry of attempted close, no path observation after
   uncertainty. No claim real OS close failure.
5. Stale/forged receipt and current-owner cancellation during observation
   denied, fatal/cancellation ordering and exact cleanup witnesses.

Host fixture own size/ZIP bounds, no tampered install, no upload, no older
public APK; validated exact debug signer not production. Strict test start/pass,
runner status/exit/no skips, terminal image/offline/bytes and cleanup. API34
fingerprint google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys;
API24 historical image Android/sdk_google_phone_x86_64/generic_x86_64:7.0/NYC/6696031:userdebug/dev-keys
only if actual same revision and model. API24 no airplane claim; wifi/mobile
disabled and twice no active default network. Use proven bounded strict
simultaneous no-reuse port rebind and exact owned scratch/ACL cleanup.
