# Original updater concrete HTTPS adapter (inactive)

This candidate introduces the actual public HttpsURLConnection implementation
for the existing B2 check and C2 selected APK stream seams. No UI/caller invokes
it and no actual network or app installation is performed. The original manual
Check/Download/Install remains current, but those legacy paths are not declared
safe by this source. The subsequent process owner and PackageInstaller boundary
must be reviewed together before wiring; API24 C3 remains HOLD before install.

Exact same original latest API, selected numeric asset URL, version UA,
application/octet-stream and identity accept encoding; one approved current
asset 302 on exact local CDN grammar only, no latest/second redirect. Shared
B2 validatedAssetRedirect has identical canonical URL/query policy. C2 selected
request must match exact ticket descriptor and one-use adapter source; C2
still independently verifies full expected size+digest/readback. Immutable
header occurrences indexed from platform API with exact bound128+sentinel and
status line, no lossy map. APK 200 exposed duplicate/mismatched length,
unsupported encoding, any exposed Transfer-Encoding or Content-Range rejected,
no response body opened on redirect/non200. No raw wire framing claim: actual
public API may normalize headers; later read-only exact GitHub witness needed,
not a reason to relax checks. App-level no retry, no fallback. Native DNS/TLS,
header processing, read and close may exceed cooperative deadline and platform
internals may retry; no hard preemption or raw transport claim. Per-connection
connect/read initial positive <=10s; later read timeout is best effort.

Default platform TLS/hostname verifier and system network policy, no proxy
bypass/custom trust/cert or app cookie/credential properties, instance
redirect/cache off. Refuse registered process CookieHandler before creation
and before connection. Static read-only audit exact base4dd16644: all 55
app/src/main Kotlin/Java files read; searched CookieHandler/CookieManager,
Authenticator, SSLContext.setDefault, setDefaultSSLSocketFactory,
setDefaultHostnameVerifier, per-connection SSL setters, ProxySelector,
System.setProperty, redirect setters and URL open calls. Only old
SettingsScreen URL.openStream and UpdateChecker URL.openConnection matched;
no application global customization. No claim third-party or hidden platform
global defaults introspection (Authenticator.getDefault is not a documented
public Android API); trusted process/all-writer assumption and dependency
audit before enablement. CookieHandler global can change unobservably;
platform authentication/cache/retries not under this adapter's raw control.
No intentional credential transmission, no raw URL/query/error logs. On
ordinary failures sanitize typed exception text; fatal and cancellation retain
priority, caller must never display/log arbitrary Throwable details.

Atomic Idle/exact unique Active lease/Quarantined admission prevents a concurrent caller from
crossing a failing close into a fresh open; one atomic transition, never release
Quarantined back to Idle. Both response and APK wrapper have atomic first-close
claims; duplicate close has no physical effect and cannot release a later exact
lease. Only the first close's real completion is cleanup evidence; exact worker
serializes read and close, cancellation only revokes owner/Job and waits drain,
never concurrently closes a blocking read. Exact acquired connection stored before post-open checkpoint; one active
response per adapter, bounded connection identity references forbid reuse.
Exact input stored before post-open checkpoint. Close input then disconnect
once on every success/refusal/cancellation, no body/error stream opened on
unsupported status. Unknown close/disconnect marks local sticky quarantine
and invokes trusted process owner callback before any later operation; actual
owner must retain through structured worker completion. Cancel still permits
cleanup, no blind retry. A trusted factory must own any partial acquisition
not returned. A normal disconnect return is a platform effect witness, not
proof native sockets or platform resources physically gone.

Twelve deterministic JVM groups use only subclassed fake HttpsURLConnection,
no actual network/TLS/URI/installer/user data. Cover exact request settings and
duplicate immutable headers, actual B2 check/one checksum redirect, 128 cap+sentinel/malformed, selected APK and
strict one-hop close order, invalid asset/redirect/headers, acquired connection
and body revoke, close/fatal+quarantine, status failure, deadline/concurrency plus actual concurrent close/quarantine latch, racing duplicate close for response and APK wrapper,
and reused closed connection refusal. Existing B2 pure tests retain shared
grammar and framing behavior. Formal Kotlin/JVM first; actual Android
API24/34 fake factory later, independent review, no production activation.
