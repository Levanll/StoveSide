#!/usr/bin/env bash
set -euo pipefail
# Fresh GitHub-hosted disposable VM only. Local debug app/test APKs; synthetic UI, no private artifacts.
stage() { echo "QA_STOVE_VISUAL_PREFLIGHT=$1"; }
test "$#" = 1
stage HOSTED_LINUX
test "${GITHUB_ACTIONS:-}" = true
test "${GITHUB_RUN_ATTEMPT:-}" = 1
test "${GITHUB_EVENT_NAME:-}" = push
test "${RUNNER_OS:-}" = Linux
test "${RUNNER_ENVIRONMENT:-}" = github-hosted
test "$(id -u)" != 0
umask 077
export LC_ALL=C.UTF-8 PYTHONDONTWRITEBYTECODE=1
stage PRIVATE_ROOT
tmp_parent="$(realpath -e -- "$RUNNER_TEMP")" || exit 2
test "$tmp_parent" = "$RUNNER_TEMP" || exit 2
parent_pin="$(stat -c '%d:%i:%u:%a' -- "$tmp_parent")" || exit 2
test "$parent_pin" = "${STOVE_VISUAL_PARENT_PIN:-}" || exit 2
root_arg="$1"
test ! -L "$root_arg" && test -d "$root_arg" || exit 2
root="$(realpath -e -- "$root_arg")" || exit 2
test "$root_arg" = "$root" || exit 2
case "$(basename "$root")" in stove-recipes-visual-*) ;; *) exit 2;; esac
tmp_parent="$(realpath -e -- "$RUNNER_TEMP")" || exit 2
test "$(dirname "$root")" = "$tmp_parent" || exit 2
root_uid="$(id -u)" || exit 2
root_pin="$(stat -c '%d:%i:%u:%a' -- "$root")" || exit 2
[[ "$root_pin" =~ ^[0-9]+:[1-9][0-9]*:${root_uid}:700$ ]] || exit 2
test "$root_pin" = "${STOVE_VISUAL_ROOT_PIN:-}" || exit 2
QA_ROOT_PIN="$root_pin"; QA_ROOT_PARENT_PIN="$parent_pin"
export QA_ROOT_PIN QA_ROOT_PARENT_PIN
root_now() {
    local observed canonical parent current_parent
    test ! -L "$root" && test -d "$root" || return 1
    canonical="$(realpath -e -- "$root")" || return 1
    parent="$(realpath -e -- "$RUNNER_TEMP")" || return 1
    test "$canonical" = "$root" && test "$parent" = "$tmp_parent" || return 1
    current_parent="$(stat -c '%d:%i:%u:%a' -- "$tmp_parent")" || return 1
    test "$current_parent" = "$parent_pin" || return 1
    test "$(dirname "$root")" = "$tmp_parent" || return 1
    observed="$(stat -c '%d:%i:%u:%a' -- "$root")" || return 1
    test "$observed" = "$root_pin" && test ! -L "$root" || return 1
}
root_now || exit 2
serial=emulator-5562
pid=""
identity=""
avd=""
acl=""
kvm_pin=""
runtime_started=false
runtime_terminal=""
pid_start() {
    local line rest
    local -a fields
    [[ "$pid" =~ ^[1-9][0-9]*$ ]] || return 1
    IFS= read -r line 2>/dev/null < "/proc/$pid/stat" || return 1
    rest="${line##*) }"
    read -r -a fields <<< "$rest" || return 1
    [[ "${#fields[@]}" -ge 20 && "${fields[0]}" != Z && "${fields[19]}" =~ ^[1-9][0-9]*$ ]] || return 1
    printf '%s' "${fields[19]}"
}
pid_owned() {
    local current
    [[ "$identity" =~ ^[1-9][0-9]*$ ]] || return 1
    current="$(pid_start)" || return 1
    test "$current" = "$identity"
}
# Cleanup-only exact starttime read accepts an unreaped zombie but never
# grants signal authority; pid_owned() above remains the only signal gate.
cleanup_pid_start() {
    local line rest
    local -a fields
    [[ "$pid" =~ ^[1-9][0-9]*$ ]] || return 1
    IFS= read -r line < "/proc/$pid/stat" || return 1
    [[ "$line" == "$pid ("* ]] || return 1
    rest="${line##*) }"
    read -r -a fields <<< "$rest" || return 1
    [[ "${#fields[@]}" -ge 20 && "${fields[0]}" =~ ^[RSDZTtXxKWPI]$ &&
       "${fields[19]}" =~ ^[1-9][0-9]*$ ]] || return 1
    printf '%s' "${fields[19]}"
}
cleanup_pid_present() {
    test -e "/proc/$pid/stat"
}
cleanup_wait_absent() {
    local observed i
    # Read-only bounded settling. Never signal or wait on a PID with an
    # ambiguous/replaced identity. A still-readable exact zombie may disappear
    # after the shell reaps it, without changing any earlier failed gate.
    [[ "$pid" =~ ^[1-9][0-9]*$ && "$identity" =~ ^[1-9][0-9]*$ ]] || return 1
    for ((i=0;i<=15;i++)); do
        if ! cleanup_pid_present; then return 0; fi
        if observed="$(cleanup_pid_start)"; then
            if test "$observed" != "$identity"; then
                cleanup_observation PROC_DRAIN_IDENTITY NO
                return 1
            fi
        else
            # The exact path may disappear between the presence check and read.
            if ! cleanup_pid_present; then return 0; fi
            cleanup_observation PROC_DRAIN_READ NO
            return 1
        fi
        if test "$i" = 15; then
            cleanup_observation PROC_DRAIN_TIMEOUT YES
            return 1
        fi
        sleep 1
    done
    return 1
}
device_rows() {
    local listing rows
    listing="$(timeout 10s adb devices 2>/dev/null | head -c 8193)" || return 1
    test "${#listing}" -le 8192 || return 1
    rows="$(printf '%s\n' "$listing" | awk 'NR==1 {if ($0!="List of devices attached") exit 2; next} NF {if (NF!=2) exit 2; print $1 " " $2}')" || return 1
    printf '%s' "$rows"
}
owner_now() {
    local rows observed
    pid_owned || return 1
    rows="$(device_rows)" || return 1
    test "$rows" = "$serial device" || return 1
    observed="$(timeout 10s adb -s "$serial" emu avd name 2>/dev/null | head -c 8193)" || return 1
    test "${#observed}" -le 8192 || return 1
    observed="${observed//$'\r'/}"
    test "$observed" = "$avd"$'\nOK' || return 1
    rows="$(device_rows)" || return 1
    test "$rows" = "$serial device" || return 1
    pid_owned || return 1
}
cleanup() {
    status=$?
    trap - EXIT
    clean=true
    # Diagnostic receipts are fixed literals only and never affect the original predicates.
    local -a cleanup_observations=()
    cleanup_observation() { cleanup_observations+=("QA_STOVE_VISUAL_CLEANUP_$1=$2"); }
    # Python exit3 explicitly means unresolved owned command/session/pipe cleanup.
    # Stop the exact known emulator if safe, but retain root and report HOLD.
    if test "$status" = 3; then clean=false; cleanup_observation ENTRY_NOT_UNRESOLVED_DRAIN NO; else cleanup_observation ENTRY_NOT_UNRESOLVED_DRAIN YES; fi
    if test "$runtime_started" = true; then
        # Only an explicitly observed runtime return 0/2 admits scratch
        # cleanup, and only with an expected overall shell terminal status.
        # Interrupted/unknown/aborted runtime is not a clean drain witness.
        case "$runtime_terminal:$status" in
            0:0|0:2|2:2) cleanup_observation RUNTIME_TERMINAL_ADMITTED YES ;;
            *) clean=false; cleanup_observation RUNTIME_TERMINAL_ADMITTED NO ;;
        esac
    fi
    if test "$status" = 0; then cleanup_observation ENTRY_SUCCESS YES; else cleanup_observation ENTRY_SUCCESS NO; fi
    if test -n "$pid"; then
        # No stale "owned" flag; the exact process+AVD+full serial admission
        # is rechecked immediately before an emu kill.
        if owner_now; then
            if timeout 10s adb -s "$serial" emu kill >/dev/null 2>&1; then cleanup_observation EMU_KILL YES; else clean=false; cleanup_observation EMU_KILL NO; fi
            cleanup_observation EMU_OWNER YES
        else cleanup_observation EMU_OWNER NO; fi
        for _ in $(seq 1 15); do
            if ! pid_owned; then break; fi
            sleep 1
        done
        if pid_owned; then
            if kill -TERM "$pid" 2>/dev/null; then cleanup_observation TERM YES; else clean=false; cleanup_observation TERM NO; fi
            for _ in $(seq 1 10); do
                if ! pid_owned; then break; fi
                sleep 1
            done
            if pid_owned; then
                if kill -KILL "$pid" 2>/dev/null; then cleanup_observation KILL YES; else clean=false; cleanup_observation KILL NO; fi
            fi
        fi
        # Reap only following a bounded exact absence witness; no signal
        # is sent by the read-only drain helper. Recheck before wait and keep
        # earlier failures sticky even if the old process later disappears.
        if cleanup_wait_absent && ! cleanup_pid_present; then
            wait "$pid" 2>/dev/null || true
            cleanup_observation PROC_ABSENT YES
        else
            clean=false
            cleanup_observation PROC_ABSENT NO
            if pid_owned; then cleanup_observation PROC_REMAINING_IDENTITY YES
            else cleanup_observation PROC_REMAINING_IDENTITY NO; fi
        fi
        for _ in $(seq 1 10); do
            rows="$(device_rows)" || { clean=false; cleanup_observation ROW_POLL NO; break; }
            if test -z "$rows"; then break; fi
            sleep 1
        done
        if rows="$(device_rows)"; then cleanup_observation FINAL_ROWS_READ YES; else clean=false; cleanup_observation FINAL_ROWS_READ NO; fi
        if test -n "$rows" || test -e "/proc/$pid/stat"; then clean=false; cleanup_observation FINAL_ROWS_PROC_EMPTY NO; else cleanup_observation FINAL_ROWS_PROC_EMPTY YES; fi
    fi
    if test -n "$acl"; then
        if root_now && test -c /dev/kvm && test ! -L /dev/kvm &&
           current_kvm="$(stat -c '%d:%i:%t:%T' -- /dev/kvm)" && test "$current_kvm" = "$kvm_pin" &&
           test -f "$acl" && test ! -L "$acl"; then
            if sudo -n setfacl --restore="$acl" >/dev/null 2>&1; then cleanup_observation ACL_RESTORE YES; else clean=false; cleanup_observation ACL_RESTORE NO; fi
            if ! getfacl --absolute-names /dev/kvm 2>/dev/null | cmp -s -- "$acl" -; then clean=false; cleanup_observation ACL_COMPARE NO; else cleanup_observation ACL_COMPARE YES; fi
            cleanup_observation ACL_PIN YES
        else clean=false; cleanup_observation ACL_PIN NO; fi
    fi
    # Do not even traverse a replacement directory. Recheck exact pinned
    # device/inode/owner/mode and canonical nonlink path before each operation.
    if test "$clean" = true && root_now; then
        if links="$(find -P "$root" -xdev -type l -print -quit)"; then cleanup_observation ROOT_LINK_SCAN YES; else clean=false; cleanup_observation ROOT_LINK_SCAN NO; fi
        if test "$clean" = true && test -z "$links" && root_now; then
            if timeout 30s rm -rf --one-file-system -- "$root"; then cleanup_observation ROOT_REMOVE YES; else clean=false; cleanup_observation ROOT_REMOVE NO; fi
            if test ! -e "$root" && test ! -L "$root"; then cleanup_observation ROOT_ABSENT YES; else clean=false; cleanup_observation ROOT_ABSENT NO; fi
            cleanup_observation ROOT_REMOVE_ADMISSION YES
        else
            clean=false
            cleanup_observation ROOT_REMOVE_ADMISSION NO
            if test -n "$links"; then cleanup_observation ROOT_LINK_PRESENT YES; else cleanup_observation ROOT_LINK_PRESENT NO; fi
        fi
        cleanup_observation ROOT_INITIAL_ADMISSION YES
    else
        if test "$clean" = true; then cleanup_observation ROOT_PRIOR_CLEAN YES; else cleanup_observation ROOT_PRIOR_CLEAN NO; fi
        clean=false
        cleanup_observation ROOT_INITIAL_ADMISSION NO
    fi
    printf '%s\n' "${cleanup_observations[@]}" || true
    if test "$clean" = true; then echo 'QA_STOVE_VISUAL_CLEANUP=PASS'; else echo 'QA_STOVE_VISUAL_CLEANUP=HOLD'; fi
    if test "$status" = 0 && test "$clean" = true; then
        echo 'QA_STOVE_VISUAL_GATE=PASS'
        exit 0
    fi
    echo 'QA_STOVE_VISUAL_GATE=HOLD'
    exit 2
}
trap cleanup EXIT
stage DEBUG_APK_PAIR
test -z "${QA_READ_TOKEN+x}" && test -z "${GH_TOKEN+x}" && test -z "${GITHUB_TOKEN+x}" || exit 2
root_now || exit 2
test "$(ls -A -- "$root")" = "$(printf 'app.apk\ntest.apk')" || exit 2
for file in "$root/app.apk" "$root/test.apk"; do test -f "$file" && test ! -L "$file" || exit 2; done
stage KVM_DEVICE
test -c /dev/kvm
test ! -L /dev/kvm
if ! test -r /dev/kvm || ! test -w /dev/kvm; then
    stage KVM_ACL
    # Exact local device on a fresh GitHub-hosted disposable VM only.
    # Never use chmod or modify any other user/device/host setting.
    command -v setfacl >/dev/null
    command -v getfacl >/dev/null
    root_now || exit 2
    kvm_pin="$(stat -c '%d:%i:%t:%T' -- /dev/kvm)" || exit 2
    acl="$root/kvm.acl"
    getfacl --absolute-names /dev/kvm >"$acl" 2>/dev/null || exit 2
    test "$(stat -c '%d:%i:%t:%T' -- /dev/kvm)" = "$kvm_pin" || exit 2
    test -c /dev/kvm && test ! -L /dev/kvm || exit 2
    sudo -n setfacl -m "u:$(id -un):rw" /dev/kvm >/dev/null 2>&1
fi
stage KVM_ACCESS
test -w /dev/kvm
test -r /dev/kvm
stage SDK_ROOT
ANDROID_SDK_ROOT="$(realpath -e -- "${ANDROID_SDK_ROOT:-${ANDROID_HOME:?SDK unavailable}}")" || exit 2
export ANDROID_SDK_ROOT
export ANDROID_HOME="$ANDROID_SDK_ROOT"
test -d "$ANDROID_SDK_ROOT"
export ANDROID_AVD_HOME="$root/avd"
export ANDROID_USER_HOME="$root/user"
export ANDROID_EMULATOR_HOME="$ANDROID_USER_HOME"
stage AVD_ROOT
root_now || exit 2
mkdir -m 700 "$ANDROID_AVD_HOME" "$ANDROID_USER_HOME"
avd="stove-recipes-$(basename "$root" | tr -cd 'a-zA-Z0-9')"
image="system-images;android-34;google_apis;x86_64"
stage SDK_CMDLINE_PAIR
sdk=""
# Exact known candidates from earlier successful API34 hosted QA. Require
# both official regular executables to resolve together under this SDK.
for candidate in "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin" \
                 "$ANDROID_SDK_ROOT/cmdline-tools/12.0/bin" \
                 "$ANDROID_SDK_ROOT/tools/bin"; do
    if ! test -d "$candidate"; then continue; fi
    dir="$(realpath -e -- "$candidate")"
    case "$dir" in "$ANDROID_SDK_ROOT"/cmdline-tools/*/bin|"$ANDROID_SDK_ROOT"/tools/bin) ;; *) continue;; esac
    if test -f "$dir/sdkmanager" && test -x "$dir/sdkmanager" &&
       test "$(realpath -e -- "$dir/sdkmanager")" = "$dir/sdkmanager" &&
       test -f "$dir/avdmanager" && test -x "$dir/avdmanager" &&
       test "$(realpath -e -- "$dir/avdmanager")" = "$dir/avdmanager"; then
        sdk="$dir"
        break
    fi
done
test -n "$sdk"
stage SDKMANAGER
test -f "$sdk/sdkmanager"
test -x "$sdk/sdkmanager"
stage AVDMANAGER
test -f "$sdk/avdmanager"
test -x "$sdk/avdmanager"
# Earlier successful hosted API34 QA installed these exact official packages
# before checking emulator and adb. Missing emulator on a fresh VM is normal.
stage SDK_PACKAGE_INSTALL
root_now || exit 2
timeout 8m "$sdk/sdkmanager" --sdk_root="$ANDROID_SDK_ROOT" --install emulator platform-tools "build-tools;34.0.0" "$image" </dev/null >/dev/null 2>&1
root_now || exit 2
stage SDK_EMULATOR
test -x "$ANDROID_SDK_ROOT/emulator/emulator"
stage SDK_ADB
test -x "$ANDROID_SDK_ROOT/platform-tools/adb"
export PATH="$ANDROID_SDK_ROOT/platform-tools:$PATH"
stage ADB_EMPTY
timeout 25s adb start-server >/dev/null 2>&1
rows="$(device_rows)" || exit 2
test -z "$rows" || exit 2
# Port ownership checked before launching, then via AVD name/serial.
stage PORTS_FREE
python3 - <<'PY'
import socket
for p in (5562,5563):
    with socket.socket() as s:
        s.bind(("127.0.0.1",p))
PY
stage SDK_IMAGE
test -d "$ANDROID_SDK_ROOT/system-images/android-34/google_apis/x86_64"
stage AVD_CREATE
root_now || exit 2
printf 'no\n' | timeout 60s "$sdk/avdmanager" create avd --name "$avd" --package "$image" --device "pixel_6" >/dev/null 2>&1
stage AVD_START
root_now || exit 2
"$ANDROID_SDK_ROOT/emulator/emulator" -avd "$avd" -port 5562 \
   -no-window -no-audio -no-snapshot -wipe-data -memory 3072 -gpu swiftshader_indirect \
   -camera-back none -camera-front none -no-boot-anim >/dev/null 2>&1 &
pid=$!
identity="$(pid_start)" || exit 2
stage AVD_BOOT
deadline=$((SECONDS+360))
boot=false
while test "$SECONDS" -lt "$deadline"; do
    pid_owned || exit 2
    if owner_now; then
        complete="$(timeout 15s adb -s "$serial" shell getprop sys.boot_completed | head -c 8193 | tr -d '\r')" || exit 2
        test "${#complete}" -le 8192 || exit 2
        if test "$complete" = 1 && test "$SECONDS" -lt "$deadline"; then boot=true; break; fi
    fi
    sleep 2
done
stage AVD_OWNED
test "$boot" = true && test "$SECONDS" -lt "$deadline" || exit 2
owner_now || exit 2
stage DEVICE_PREFLIGHT
shell_read() {
    owner_now || return 2
    timeout 15s adb -s "$serial" shell "$@" 2>/dev/null | head -c 2097153
}
shell_effect() {
    owner_now || return 2
    timeout 20s adb -s "$serial" shell "$@" >/dev/null 2>&1 || return 2
    owner_now
}
observed="$(shell_read id -u | tr -d '\r')" || exit 2
test "$observed" = 2000
observed="$(shell_read am get-current-user | tr -d '\r')" || exit 2
test "$observed" = 0
observed="$(shell_read getprop ro.build.version.sdk | tr -d '\r')" || exit 2
test "$observed" = 34
observed="$(shell_read getprop ro.product.model | tr -d '\r')" || exit 2
test "$observed" = sdk_gphone64_x86_64
observed="$(shell_read getprop ro.hardware | tr -d '\r')" || exit 2
test "$observed" = ranchu
observed="$(shell_read getprop ro.build.fingerprint | tr -d '\r')" || exit 2
test "$observed" = google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys
shell_effect wm size 1080x1920
shell_effect wm density 160
shell_effect settings put system font_scale 1.0
shell_effect cmd connectivity airplane-mode enable
shell_effect svc wifi disable
shell_effect svc data disable
shell_effect settings put global mobile_data 0

offline_state() {
    local observed
    root_now || return 2
    observed="$(shell_read settings get global airplane_mode_on | tr -d '\r')" || return 2
    test "$observed" = 1 || return 2
    observed="$(shell_read settings get global mobile_data | tr -d '\r')" || return 2
    test "$observed" = 0 || return 2
    shell_read cmd wifi status >"$root/wifi.txt" || return 2
    shell_read dumpsys connectivity >"$root/network.txt" || return 2
    python3 - "$root/wifi.txt" "$root/network.txt" 2>/dev/null <<'PY'
import pathlib,re,sys
def reserved_lines(raw,key):
    # Strict exact LF or uniform CRLF framing. Python splitlines() accepts
    # many control/Unicode separators; these cannot enter the evidence parser.
    malformed="<malformed_reserved_header>"
    if type(raw) is not str:return [malformed]
    if any((ord(c)<32 and c not in "\t\n\r") or 127<=ord(c)<=159 or c in "\u2028\u2029" for c in raw):
        return [malformed]
    if "\r" in raw:
        residual=raw.replace("\r\n","")
        if "\r" in residual or "\n" in residual:return [malformed]
        lines=raw.split("\r\n")
    else:lines=raw.split("\n")
    def compact(line):return re.sub(r"[^a-z0-9]","",line.casefold())
    found=[]
    compacted=[compact(line) for line in lines]
    for i,normalized in enumerate(compacted):
        if normalized.startswith(key):found.append(lines[i].strip(" \t"))
        elif normalized and key.startswith(normalized):
            # Scan every relevant fragment, not an arbitrary number of
            # following lines. Empty rows consume input positions, each
            # nonempty matching fragment consumes finite key length.
            joined=normalized
            for j in range(i+1,len(compacted)):
                part=compacted[j]
                if not part:continue
                joined+=part
                if joined.startswith(key) or not key.startswith(joined):break
            # Split or even standalone partial reserved prefixes are
            # malformed; no competing partial header may be ignored.
            # Stop at the first such witness, no quadratic rescanning.
            return [malformed]
    return found
def read(p):
    b=pathlib.Path(p).read_bytes()
    assert 0<len(b)<=2097152
    return b.decode("utf-8","strict")
assert reserved_lines(read(sys.argv[1]),"wifiis")==["Wifi is disabled"]
assert reserved_lines(read(sys.argv[2]),"activedefaultnetwork")==["Active default network: none"]
PY
}
stage OFFLINE
for _ in $(seq 1 30); do
    if offline_state; then sleep 1; offline_state && break; fi
    sleep 1
done
offline_state || exit 2
sleep 1
offline_state || exit 2
echo QA_STOVE_VISUAL_OFFLINE=PASS

stage NO_APP
for suffix in "" .test .debug .debug.test .next .next.test .next.debug .next.debug.test; do
    owner_now || exit 2
    listed="$(shell_read pm list packages -u --user 0 "cn.levanll.stoveside$suffix")" || exit 2
    test -z "$listed" || exit 2
done
offline_state || exit 2
echo QA_STOVE_VISUAL_ABSENCE=PASS

stage LOCAL_DEBUG_INSTALL
for file in app.apk test.apk; do
    owner_now || exit 2
    offline_state || exit 2
    out="$(timeout 60s adb -s "$serial" install "$root/$file" 2>/dev/null)" || exit 2
    out="${out//$'\r'/}"
    case "$out" in Success|$'Performing Streamed Install\nSuccess') ;; *) exit 2;; esac
done
owner_now || exit 2
offline_state || exit 2
echo QA_STOVE_VISUAL_DEBUG_INSTALL=PASS

stage TEST_MATRIX
root_now || exit 2
runtime_started=true
# Bound capture at one MiB plus a sentinel byte. Timeout, transport failure,
# or cap-triggered pipe break are unresolved and retain the owned scratch.
if timeout 240s adb -s "$serial" shell am instrument -w -r -e disposableEmulator true \
    -e class cn.levanll.stoveside.CookingAwakeActivityTest#explicitCookingVisitVoteAndLifecycle \
    cn.levanll.stoveside.debug.test/androidx.test.runner.AndroidJUnitRunner 2>&1 |
    head -c 1048577 >"$root/instrument.txt"; then
    runtime_terminal=0
else
    runtime_terminal=$?
    echo QA_STOVE_VISUAL_RUNNER_RESULT=TRANSPORT_UNCONFIRMED
    exit 3
fi
owner_now || exit 3
offline_state || exit 3
root_now || exit 3
# Android 14 raw status writes each bundle key then its exact code.
# AndroidX runner 1.6.2 supplies runner 1/start, 0/pass, -1/error
# (deprecated), -2/failure, -3/ignored, -4/assumption. Only our exact
# fixed test-origin key may accompany code 2; no other progress admitted.
if python3 - "$root/instrument.txt" <<'PY'
import pathlib,sys

EXPECTED = ["ADMISSION","FIXTURE","CONTENT","CATALOG"]
for i in range(1,6):
    for lang in ("ZH","EN"):
        p=f"P{i}_{lang}_"
        EXPECTED += [p+x for x in ("PROFILE","TOGGLE","LABEL","HELP","ON","SCROLL","SCROLL_SEARCH_RETURN")]
        if i == 4:
            EXPECTED.append(p+"SCROLL_USER_INITIAL")
            EXPECTED += [p+"SCROLL_USER_INITIAL_"+x for x in ("LIST_FETCH","TEXT_COUNTS","DIRECT_OWNER","RAW_OWNER","LIST_UNMERGED","LAYOUT_CHAIN")]
            EXPECTED += [p+"SCROLL_USER_INITIAL_LAYOUT_"+node+"_"+field for node in ("LIST","OWNER","TARGET") for field in ("ATTACHED","PLACED","ACTIVE","SIZE","ANCESTORS")]
            EXPECTED += [p+"SCROLL_USER_INITIAL_"+x for x in ("SEMANTIC_CHAIN","RECT_FETCH","RECT_FINITE","LIST_FIT","TARGET_FIT","SLOP")]
            for slot in range(1,6):
                EXPECTED += [p+f"SCROLL_USER_SLOT{slot}_PLAN",p+f"SCROLL_USER_SLOT{slot}_PROGRESS"]
            EXPECTED.append(p+"SCROLL_USER_REACHED")
        EXPECTED += [p+x for x in ("SCROLL_DISPLAY","SCROLL_VOTE","OFF","DONE")]
EXPECTED += ["EXTERNAL_VOTES","TAB_REVOKE","PAUSE_REVOKE","STOP_REVOKE","RECREATE_REVOKE","PRESERVATION","LAST_COOK_REVOKE","NEW_COOK_NO_REACQUIRE","MATRIX_DONE"]
LAYOUT_ANCESTOR_STAGES={f"P4_{lang}_SCROLL_USER_INITIAL_LAYOUT_{node}_ANCESTORS" for lang in ("ZH","EN") for node in ("LIST","OWNER","TARGET")}
LAYOUT_FAILURE_CATEGORIES={"DEPTH","ATTACHED","PLACED","DEACTIVATED"}
CLASS="class=cn.levanll.stoveside.CookingAwakeActivityTest"
METHOD="test=explicitCookingVisitVoteAndLifecycle"
NAMES={"0":"PASS","-1":"ERROR","-2":"FAILURE","-3":"IGNORED","-4":"ASSUMPTION"}
LIMIT=1048576

def result(raw):
    if type(raw) is not bytes or not 0<len(raw)<=LIMIT:return 3,"CAP_OR_EMPTY",[]
    try: text=raw.decode("utf-8","strict")
    except UnicodeError:return 3,"ENCODING",[]
    if any(ord(c)<32 and c not in "\t\r\n" or 127<=ord(c)<=159 or c in "\u2028\u2029" for c in text):
        return 3,"FRAMING",[]
    if "\r" in text and ("\r" in text.replace("\r\n","") or "\n" in text.replace("\r\n","")):
        return 3,"FRAMING",[]
    if not text.endswith("\n"):return 3,"FRAMING",[]
    lines=text.replace("\r\n","\n").split("\n")
    if lines.count("INSTRUMENTATION_CODE: -1")!=1 or next((x for x in reversed(lines) if x), "")!="INSTRUMENTATION_CODE: -1" or any(
        line.startswith(("INSTRUMENTATION_FAILED:","INSTRUMENTATION_ABORTED:","INSTRUMENTATION_RESULT: shortMsg=","INSTRUMENTATION_RESULT: longMsg=","onError:"))
        for line in lines):
        return 3,"TERMINAL_UNCONFIRMED",[]
    # AOSP raw TextStatusReporter writes one result row per Bundle key.
    # Ordinary multi-line stream continuation remains unchanged.
    result_keys=set()
    for line in lines:
        if line.startswith("INSTRUMENTATION_RESULT"):
            if not line.startswith("INSTRUMENTATION_RESULT: "):
                return 3,"RESULT_FRAMING",[]
            key,sep,_=line[len("INSTRUMENTATION_RESULT: "):].partition("=")
            if not sep or not key or any(c.isspace() for c in key) or key in result_keys:
                return 3,"RESULT_FRAMING",[]
            result_keys.add(key)
    pending=[];groups=[];terminal=False
    for line in lines:
        if line.startswith("INSTRUMENTATION_STATUS: "):
            if terminal:return 3,"FRAMING",[]
            pending.append(line[len("INSTRUMENTATION_STATUS: "):])
        elif line.startswith("INSTRUMENTATION_STATUS:"):
            return 3,"FRAMING",[]
        elif line.startswith("INSTRUMENTATION_STATUS_CODE:"):
            if terminal or not line.startswith("INSTRUMENTATION_STATUS_CODE: "):return 3,"FRAMING",[]
            groups.append((line[len("INSTRUMENTATION_STATUS_CODE: "):],pending))
            pending=[]
        elif line.startswith("INSTRUMENTATION_CODE:"):
            if terminal or pending or line!="INSTRUMENTATION_CODE: -1":return 3,"TERMINAL_UNCONFIRMED",[]
            terminal=True
    if pending or not terminal or len(groups)<2:return 3,"FRAMING",[]
    if groups[0][0]!="1" or groups[-1][0] not in NAMES:return 3,"RUNNER_STATUS_UNKNOWN",[]
    for code,fields in (groups[0],groups[-1]):
        if [f for f in fields if f.startswith("class=")]!=[CLASS] or [f for f in fields if f.startswith("test=")]!=[METHOD] or any(
            f.startswith(("qa_stove_stage","qa_stove_failure","qa_stove_layout_failure")) for f in fields):
            return 3,"RUNNER_IDENTITY",[]
    if lines.count("INSTRUMENTATION_STATUS: "+CLASS)!=2 or lines.count("INSTRUMENTATION_STATUS: "+METHOD)!=2:
        return 3,"RUNNER_IDENTITY",[]
    seen=[];failure=None;layout_failure=None
    for code,fields in groups[1:-1]:
        if code!="2" or len(fields)!=1:return 3,"UNKNOWN_PROGRESS",seen
        value=fields[0]
        if value.startswith("qa_stove_stage="):
            stage=value[len("qa_stove_stage="):]
            if failure is not None or layout_failure is not None or len(seen)>=len(EXPECTED) or stage!=EXPECTED[len(seen)]:
                return 3,"UNEXPECTED_PROGRESS",seen
            seen.append(stage)
        elif value.startswith("qa_stove_layout_failure="):
            category=value[len("qa_stove_layout_failure="):]
            if failure is not None or layout_failure is not None or not seen or seen[-1] not in LAYOUT_ANCESTOR_STAGES or category not in LAYOUT_FAILURE_CATEGORIES:
                return 3,"UNEXPECTED_LAYOUT_FAILURE_RECEIPT",seen
            layout_failure=category
        elif value.startswith("qa_stove_failure="):
            value=value[len("qa_stove_failure="):]
            if failure is not None or value!=(seen[-1] if seen else "BEFORE_FIRST_STAGE"):
                return 3,"UNEXPECTED_FAILURE_RECEIPT",seen
            failure=value
        else:return 3,"UNKNOWN_PROGRESS",seen
    name=NAMES[groups[-1][0]]
    if layout_failure is not None and (failure is None or name!="FAILURE"):
        return 3,"LAYOUT_FAILURE_UNCONFIRMED",seen
    ok_lines=[line for line in lines if line.startswith("OK (")]
    if name=="PASS":
        if seen!=EXPECTED or failure is not None or ok_lines!=["OK (1 test)"] or any(
            line.startswith(("INSTRUMENTATION_STATUS: stack=", "FAILURES!!!", "Tests run:")) for line in lines):
            return 3,"SUCCESS_UNCONFIRMED",seen
        return 0,name,seen
    if ok_lines:return 3,"CONFLICTING_TERMINAL",seen
    # Exact runner start + known terminal non-success is a clean test HOLD;
    # no success inference, even if every progress stage was received.
    return 2,name if layout_failure is None else name+"_LAYOUT_"+layout_failure,seen

def main(path):
    try:
        with pathlib.Path(path).open("rb") as stream: raw=stream.read(LIMIT+1)
        code,label,seen=result(raw)
    except Exception:
        code,label,seen=3,"READ_UNCONFIRMED",[]
    print("QA_STOVE_VISUAL_RUNNER_RESULT="+label)
    print("QA_STOVE_VISUAL_PROGRESS_COUNT="+str(len(seen)))
    print("QA_STOVE_VISUAL_LAST_STAGE="+(seen[-1] if seen else "BEFORE_FIRST_STAGE"))
    return code

if __name__=="__main__":sys.exit(main(sys.argv[1]))
PY
then
    :
else
    receipt_status=$?
    case "$receipt_status" in 2) exit 2;; *) exit 3;; esac
fi
echo QA_STOVE_VISUAL_COMPONENT_MATRIX=5_PROFILES_2_LANGUAGES_PASS
echo QA_STOVE_VISUAL_NO_ARTIFACT_OR_RELEASE=PASS
