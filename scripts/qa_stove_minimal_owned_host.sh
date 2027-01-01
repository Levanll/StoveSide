#!/usr/bin/env bash
set -euo pipefail
[[ $# == 3 && "${GITHUB_RUN_ATTEMPT:-}" == 1 && "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${RUNNER_OS:-}" == Linux && "${RUNNER_ARCH:-}" == X64 && "${GITHUB_ACTIONS:-}" == true && "$(id -u)" != 0 ]]
[[ -z "${QA_READ_TOKEN+x}" ]]
old_apk="$(realpath -e -- "$1")"; candidate_apk="$(realpath -e -- "$2")"; fixture_manifest="$(realpath -e -- "$3")"
test -f "$old_apk" && test ! -L "$old_apk" && test -f "$candidate_apk" && test ! -L "$candidate_apk" && test -f "$fixture_manifest" && test ! -L "$fixture_manifest"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK is unavailable}}"
aapt="$sdk_root/build-tools/34.0.0/aapt"; analyzer="$sdk_root/cmdline-tools/latest/bin/apkanalyzer"; signer="$sdk_root/build-tools/34.0.0/apksigner"
python3 scripts/qa_stove_minimal_owned_upgrade.py --preflight --old-apk "$old_apk" --candidate-apk "$candidate_apk" --fixture "$fixture_manifest" --aapt "$aapt" --analyzer "$analyzer" --signer "$signer"
export LC_ALL=C
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK is unavailable}}"
adb="$sdk_root/platform-tools/adb"
emulator="$sdk_root/emulator/emulator"
[[ -c /dev/kvm && -x "$adb" && -x "$emulator" ]]
command -v setfacl >/dev/null
command -v getfacl >/dev/null
runner_user="$(id -un)"
[[ "$(id -u)" != 0 ]]
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_OS:-}" == Linux && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
test ! -L /dev/kvm
umask 077
scratch="$(mktemp -d "$RUNNER_TEMP/stove-original-room.XXXXXXXX")"
runner_temp="$(realpath -e -- "$RUNNER_TEMP")"
scratch="$(realpath -e -- "$scratch")"
scratch_id="$(stat -c "%d:%i" -- "$scratch")"
kvm_id="$(stat -Lc "%d:%i:%t:%T" -- /dev/kvm)"
[[ -n "$kvm_id" && "$(realpath -e -- /dev/kvm)" == /dev/kvm && ! -L /dev/kvm ]]
acl="$(getfacl --absolute-names /dev/kvm)"
# Accept one exact absolute device header; never restore from a filesystem path.
[[ "$(grep -Fxc '# file: /dev/kvm' <<< "$acl")" == 1 ]]
[[ "$(grep -c '^# file:' <<< "$acl")" == 1 ]]
[[ -c /dev/kvm && ! -L /dev/kvm && "$(realpath -e -- /dev/kvm)" == /dev/kvm && "$(stat -Lc "%d:%i:%t:%T" -- /dev/kvm)" == "$kvm_id" ]]
readonly kvm_id acl runner_temp scratch scratch_id
proc=""
identity=""
owned=false
serial=emulator-5582
name="github_stove_old_discovery_${GITHUB_RUN_ID}_${GITHUB_RUN_ATTEMPT}"
proc_identity() {
  awk '{print $22}' "/proc/$proc/stat" 2>/dev/null
}
same_process() {
  local observed
  [[ -n "$proc" && -n "$identity" ]] || return 1
  observed="$(proc_identity)" || return 1
  [[ "$observed" == "$identity" ]]
}
own_scratch() {
  local observed
  [[ -d "$scratch" && ! -L "$scratch" ]] || return 1
  observed="$(realpath -e -- "$scratch")" || return 1
  [[ "$observed" == "$scratch" ]] || return 1
  observed="$(dirname -- "$scratch")" || return 1
  [[ "$observed" == "$runner_temp" ]] || return 1
  observed="$(basename -- "$scratch")" || return 1
  [[ "$observed" == stove-original-room.* ]] || return 1
  observed="$(stat -c "%d:%i" -- "$scratch")" || return 1
  [[ "$observed" == "$scratch_id" ]]
}
ports_free() {
  timeout 10s python3 - <<'PY'
import socket
from contextlib import ExitStack
with ExitStack() as stack:
    for port in (5582, 5583):
        sock=stack.enter_context(socket.socket())
        sock.bind(("127.0.0.1", port))
PY
}
own_kvm() {
  [[ -c /dev/kvm && ! -L /dev/kvm &&
     "$(realpath -e -- /dev/kvm)" == /dev/kvm &&
     "$(stat -Lc "%d:%i:%t:%T" -- /dev/kvm)" == "$kvm_id" ]]
}
diagnostic() { printf 'ORIGINAL_ROOM_CLEANUP_DIAGNOSTIC_%s=%s\n' "$1" "$2"; }
wait_ports_free() {
  timeout 90s python3 - <<'PY'
import re, socket, time
from contextlib import ExitStack

ports = (5582, 5583)
deadline = time.monotonic() + 85
cap = 2 * 1024 * 1024

# Passive exact-local-port state observation; do not output any addresses,
# PIDs, socket inode, remote endpoints or full kernel table.
def port_states():
    states = {port: set() for port in ports}
    try:
        for path, address_len in (("/proc/net/tcp", 8), ("/proc/net/tcp6", 32)):
            with open(path, "rb") as table:
                data = table.read(cap + 1)
            if len(data) > cap:
                raise ValueError
            lines = data.decode("ascii", errors="strict").splitlines()
            if not lines or "local_address" not in lines[0].split() or "st" not in lines[0].split():
                raise ValueError
            for line in lines[1:]:
                cols = line.split()
                if len(cols) < 4:
                    raise ValueError
                local = cols[1]
                if re.fullmatch(r"[0-9A-Fa-f]{" + str(address_len) + r"}:[0-9A-Fa-f]{4}", local) is None:
                    raise ValueError
                port = int(local[-4:], 16)
                if port not in states:
                    continue
                state = cols[3].upper()
                if re.fullmatch(r"[0-9A-F]{2}", state) is None:
                    raise ValueError
                states[port].add(state)
    except (OSError, UnicodeError, ValueError):
        return {port:"UNKNOWN" for port in ports}
    result = {}
    for port, values in states.items():
        if "0A" in values:
            result[port] = "LISTEN_PRESENT"
        elif values - {"06"}:
            result[port] = "OTHER_PRESENT"
        elif values:
            result[port] = "TIME_WAIT_ONLY"
        else:
            result[port] = "NONE"
    return result

# Same exact loopback bind as V1, but keep both sockets held at once.
# No SO_REUSEADDR, SO_REUSEPORT, connect, listen or process signal.
def exclusive_bind():
    result = {port: False for port in ports}
    with ExitStack() as stack:
        for port in ports:
            try:
                sock = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_STREAM))
                sock.bind(("127.0.0.1", port))
                result[port] = True
            except OSError:
                pass
    return result

def emit(label, states, bound):
    for port in ports:
        print(f"ORIGINAL_ROOM_CLEANUP_DIAGNOSTIC_PORT_{port}_{label}_STATE={states[port]}", flush=True)
        print(f"ORIGINAL_ROOM_CLEANUP_DIAGNOSTIC_PORT_{port}_{label}_BIND={'YES' if bound[port] else 'NO'}", flush=True)

first = True
while True:
    states = port_states()
    bound = exclusive_bind()
    if first:
        emit("INITIAL", states, bound)
        first = False
    now = time.monotonic()
    # UNKNOWN or another observed local listener/active connection is not
    # accepted even if the loopback bind itself happens to succeed.
    passed = all(bound[p] and states[p] in {"NONE", "TIME_WAIT_ONLY"} for p in ports)
    if passed and now < deadline:
        emit("TERMINAL", states, bound)
        print("ORIGINAL_ROOM_CLEANUP_DIAGNOSTIC_PORT_WAIT=YES", flush=True)
        raise SystemExit(0)
    if now >= deadline:
        emit("TERMINAL", states, bound)
        print("ORIGINAL_ROOM_CLEANUP_DIAGNOSTIC_PORT_WAIT=NO", flush=True)
        raise SystemExit(2)
    time.sleep(min(1, deadline - now))
PY
}
cleanup() {
  status=$?
  trap - EXIT
  set +e
  clean=true
  kill_gate=NOT_RUN
  wait_gate=NOT_RUN
  term_gate=NOT_RUN
  kill_signal_gate=NOT_RUN
  serial_after_process_gate=NOT_RUN
  scratch_recheck_gate=NOT_RUN
  serial_gate=NOT_RUN
  scratch_gate=NOT_RUN
  kvm_before_gate=NOT_RUN
  acl_restore_gate=NOT_RUN
  kvm_after_gate=NOT_RUN
  acl_equal_gate=NOT_RUN
  ports_wait_gate=NOT_RUN
  after_wait_owner_gate=NOT_RUN
  scratch_remove_gate=NOT_RUN
  scratch_absent_gate=NOT_RUN
  if [[ -n "$proc" ]]; then
    if [[ "$owned" == true ]] && same_process; then
      observed="$(timeout 10s "$adb" -s "$serial" emu avd name 2>/dev/null | head -n1 | tr -d '\r')"
      if [[ "$observed" == "$name" ]]; then
        if timeout 10s "$adb" -s "$serial" emu kill >/dev/null 2>&1; then kill_gate=YES
        else kill_gate=NO; clean=false; fi
      else kill_gate=NO; clean=false; fi
    fi
    for _ in $(seq 1 10); do same_process || break; sleep 1; done
    if same_process; then
      if kill -TERM "$proc" 2>/dev/null; then term_gate=YES; else term_gate=NO; clean=false; fi
    fi
    for _ in $(seq 1 10); do same_process || break; sleep 1; done
    if same_process; then
      if kill -KILL "$proc" 2>/dev/null; then kill_signal_gate=YES; else kill_signal_gate=NO; clean=false; fi
    fi
    for _ in $(seq 1 5); do same_process || break; sleep 1; done
    if ! same_process || [[ "$(awk '{print $3}' "/proc/$proc/stat" 2>/dev/null)" == Z ]]; then
      wait "$proc" 2>/dev/null || true
    else clean=false; fi
    for _ in $(seq 1 10); do
      listing="$(timeout 3s "$adb" devices 2>/dev/null)" || { clean=false; break; }
      if ! awk 'NR>1 {print $1}' <<< "$listing" | grep -Fxq "$serial"; then break; fi
      sleep 1
    done
    if listing="$(timeout 3s "$adb" devices 2>/dev/null)" &&
        ! awk 'NR>1 {print $1}' <<< "$listing" | grep -Fxq "$serial"; then serial_after_process_gate=YES
    else serial_after_process_gate=NO; clean=false; fi
    if same_process; then wait_gate=NO; clean=false; else wait_gate=YES; fi
  fi
  if own_scratch; then scratch_gate=YES; else scratch_gate=NO; clean=false; fi
  if own_kvm; then
    kvm_before_gate=YES
    if sudo -n setfacl --restore=- <<< "$acl" >/dev/null 2>&1; then acl_restore_gate=YES
    else acl_restore_gate=NO; clean=false; fi
    if own_kvm; then
      kvm_after_gate=YES
      if after_acl="$(getfacl --absolute-names /dev/kvm 2>/dev/null)" && [[ "$after_acl" == "$acl" ]]; then acl_equal_gate=YES
      else acl_equal_gate=NO; clean=false; fi
    else kvm_after_gate=NO; clean=false; fi
  else kvm_before_gate=NO; clean=false; fi
  if listing="$(timeout 3s "$adb" devices 2>/dev/null)" &&
      ! awk 'NR>1 {print $1}' <<< "$listing" | grep -Fxq "$serial"; then
    serial_gate=YES
  else serial_gate=NO; clean=false; fi
  # Only wait after all owner/process/ACL checks passed. No other process is touched.
  if [[ "$clean" == true ]]; then
    if wait_ports_free 2>/dev/null; then ports_wait_gate=YES
    else ports_wait_gate=NO; clean=false; fi
  else clean=false; fi
  # Waiting did not grant ownership to a new process. Recheck the exact
  # old process/serial and unchanged ACL before considering scratch removal.
  if [[ "$ports_wait_gate" == YES ]]; then
    if ! same_process && listing="$(timeout 3s "$adb" devices 2>/dev/null)" &&
        ! awk 'NR>1 {print $1}' <<< "$listing" | grep -Fxq "$serial" &&
        own_kvm && after_acl="$(getfacl --absolute-names /dev/kvm 2>/dev/null)" &&
        [[ "$after_acl" == "$acl" ]]; then
      after_wait_owner_gate=YES
    else after_wait_owner_gate=NO; clean=false; fi
  fi
  if own_scratch; then scratch_recheck_gate=YES; else scratch_recheck_gate=NO; clean=false; fi
  if [[ "$clean" == true ]] && [[ "$scratch_recheck_gate" == YES ]]; then
    if timeout 30s rm -rf --one-file-system -- "$scratch" >/dev/null 2>&1; then scratch_remove_gate=YES
    else scratch_remove_gate=NO; clean=false; fi
    if [[ ! -e "$scratch" && ! -L "$scratch" ]]; then scratch_absent_gate=YES
    else scratch_absent_gate=NO; clean=false; fi
  else clean=false; fi
  diagnostic EMU_KILL "$kill_gate"
  diagnostic TERM_SIGNAL "$term_gate"
  diagnostic KILL_SIGNAL "$kill_signal_gate"
  diagnostic PROCESS_GONE "$wait_gate"
  diagnostic SERIAL_AFTER_PROCESS "$serial_after_process_gate"
  diagnostic SERIAL_ABSENT "$serial_gate"
  diagnostic SCRATCH_IDENTITY "$scratch_gate"
  diagnostic KVM_BEFORE "$kvm_before_gate"
  diagnostic ACL_RESTORE "$acl_restore_gate"
  diagnostic KVM_AFTER "$kvm_after_gate"
  diagnostic ACL_EQUAL "$acl_equal_gate"
  diagnostic PORT_WAIT_RESULT "$ports_wait_gate"
  diagnostic AFTER_WAIT_OWNER "$after_wait_owner_gate"
  diagnostic SCRATCH_RECHECK "$scratch_recheck_gate"
  diagnostic SCRATCH_REMOVE "$scratch_remove_gate"
  diagnostic SCRATCH_ABSENT "$scratch_absent_gate"
  if [[ "$clean" == true ]]; then
    diagnostic CLEANUP YES
    echo STOVE_OLD_DISCOVERY_CLEANUP=passed
  else
    diagnostic CLEANUP NO
    echo STOVE_OLD_DISCOVERY_CLEANUP=HOLD
    status=1
  fi
  if [[ "$status" == 0 && "$clean" == true ]]; then
    diagnostic FINAL_GATE YES
    echo STOVE_OLD_DISCOVERY_FINAL_GATE=passed
  fi
  exit "$status"
}
trap cleanup EXIT
own_scratch
own_kvm
sudo -n setfacl -m "u:$runner_user:rw" /dev/kvm >/dev/null 2>&1
own_kvm
[[ -r /dev/kvm && -w /dev/kvm ]]
timeout 30s "$emulator" -accel-check
echo EMULATOR_ACCEL_CHECK=passed
export ANDROID_USER_HOME="$scratch/user"
export ANDROID_AVD_HOME="$scratch/avd"
mkdir -p "$ANDROID_USER_HOME" "$ANDROID_AVD_HOME"
[[ "$(timeout 15s "$adb" devices | tr -d '\r' | sed '/^List of devices attached$/d;/^[[:space:]]*$/d')" == "" ]]
ports_free
timeout 90s avdmanager create avd --name "$name" --package 'system-images;android-34;default;x86_64' <<< no
# Same standard hosted resource gate, no larger or paid runner.
memory_args=()
memory_pair() {
  awk '
    $1=="MemTotal:" { if ($2 !~ /^[0-9]+$/ || $3!="kB") bad=1; total=$2; nt++ }
    $1=="MemAvailable:" { if ($2 !~ /^[0-9]+$/ || $3!="kB") bad=1; avail=$2; na++ }
    END {
      if (bad || nt!=1 || na!=1 || total<=0 || avail<=0 || avail>total) exit 2
      printf "%s;%s", total, avail
    }'
}
if true; then
  own_scratch && own_kvm || exit 2
  host_memory="$(memory_pair < /proc/meminfo)" || exit 2
  IFS=';' read -r host_total host_available extra <<< "$host_memory"
  [[ "$host_total" =~ ^[1-9][0-9]{0,8}$ && "$host_available" =~ ^[1-9][0-9]{0,8}$ && -z "$extra" ]]
  printf 'STOVE_OLD_DISCOVERY_HOST_MEMORY_KIB=%s;%s\n' "$host_total" "$host_available"
  (( host_available >= 6*1024*1024 )) || { echo STOVE_OLD_DISCOVERY_SAF_HOST_MEMORY=HOLD; exit 2; }
  echo STOVE_OLD_DISCOVERY_SAF_HOST_MEMORY=PASS
  memory_args=(-memory 3072)
  echo STOVE_OLD_DISCOVERY_AVD_MEMORY_REQUEST_MB=3072
else
  echo STOVE_OLD_DISCOVERY_AVD_MEMORY_REQUEST_MB=UNCHANGED_DEFAULT
fi
"$emulator" -avd "$name" -port 5582 -accel on -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader "${memory_args[@]}" > "$scratch/emulator.log" 2>&1 &
proc=$!
identity="$(proc_identity)"
[[ -n "$identity" ]]
booted=0
deadline=$((SECONDS + 360))
while (( SECONDS < deadline )); do
  if ! same_process; then echo AVD_PROCESS_EXITED; exit 1; fi
  ready="$(timeout 8s "$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r' || true)"
  if [[ "$ready" == 1 ]] && timeout 8s "$adb" -s "$serial" shell pm path android >/dev/null 2>&1; then
    details="$(timeout 8s "$adb" -s "$serial" emu avd name | tr -d '\r')"
    [[ "$(printf '%s\n' "$details" | sed -n '1p')" == "$name" ]]
    owned=true
    booted=1
    break
  fi
  sleep 3
done
[[ "$booted" == 1 ]]
[[ "$(timeout 15s "$adb" devices | tr -d '\r' | sed '/^List of devices attached$/d;/^[[:space:]]*$/d')" == "$serial"$'\t'device ]]
expected_model='Android SDK built for x86_64'
expected_fingerprint='Android/sdk_phone64_x86_64/emu64x:14/UE1A.230829.036.A1/11228894:userdebug/test-keys'
readonly expected_model expected_fingerprint
if ! api="$(timeout 8s "$adb" -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')" ||
   ! fingerprint="$(timeout 8s "$adb" -s "$serial" shell getprop ro.build.fingerprint | tr -d '\r')" ||
   ! hardware="$(timeout 8s "$adb" -s "$serial" shell getprop ro.hardware | tr -d '\r')" ||
   ! model="$(timeout 8s "$adb" -s "$serial" shell getprop ro.product.model | tr -d '\r')" ||
   ! system_fingerprint="$(timeout 8s "$adb" -s "$serial" shell getprop ro.system.build.fingerprint | tr -d '\r')" ||
   ! build_type="$(timeout 8s "$adb" -s "$serial" shell getprop ro.build.type | tr -d '\r')" ||
   ! abi="$(timeout 8s "$adb" -s "$serial" shell getprop ro.product.cpu.abi | tr -d '\r')"; then
  echo STOVE_OLD_DISCOVERY_EXACT_AOSP_BOOT=COMMAND_HOLD
  exit 2
fi
if [[ "$api" != 34 || "$hardware" != ranchu || "$model" != "$expected_model" ||
      "$fingerprint" != "$expected_fingerprint" || "$system_fingerprint" != "$expected_fingerprint" ||
      "$build_type" != userdebug || "$abi" != x86_64 ]]; then
  echo STOVE_OLD_DISCOVERY_EXACT_AOSP_BOOT=IDENTITY_HOLD
  exit 2
fi
readonly model fingerprint hardware api system_fingerprint build_type abi
printf 'QA_ANDROID_API=%s\nQA_ANDROID_HARDWARE=%s\nQA_ANDROID_MODEL=%s\nQA_ANDROID_FINGERPRINT=%s\n' "$api" "$hardware" "$model" "$fingerprint"
echo STOVE_OLD_DISCOVERY_EXACT_AOSP_BOOT=PASS
echo ANDROID_API34_BOOT=passed

stage() { printf 'STOVE_OLD_DISCOVERY_PREFLIGHT=%s\n' "$1"; }
shell() { timeout 20s "$adb" -s "$serial" shell "$@" 2>/dev/null | tr -d '\r'; }
host_receipt() { printf 'STOVE_MINIMAL_HOST_%s=%s\n' "$1" "$2"; }
# Values stay inside this shell; only fixed predicate labels are printed.
host_read_equals() {
    local label="$1" wanted="$2" observed
    shift 2
    if ! observed="$("$@")"; then host_receipt "$label" COMMAND_HOLD; return 1; fi
    if [[ "$observed" != "$wanted" ]]; then host_receipt "$label" VALUE_HOLD; return 1; fi
    host_receipt "$label" PASS
}
host_guard() {
    local label="$1" rc
    shift
    if "$@"; then host_receipt "$label" PASS
    else rc=$?; host_receipt "$label" HOLD; return "$rc"; fi
}
owned_now() {
    local found normalized
    [[ "$owned" == true ]] || { host_receipt OWNER_ADMISSION HOLD; return 1; }
    same_process || { host_receipt OWNER_PROCESS_BEFORE HOLD; return 1; }
    found="$(timeout 8s "$adb" -s "$serial" emu avd name 2>/dev/null | tr -d '\r')" || { host_receipt OWNER_AVD COMMAND_HOLD; return 1; }
    [[ "$found" == "$name"$'\nOK' ]] || { host_receipt OWNER_AVD VALUE_HOLD; return 1; }
    found="$(timeout 10s "$adb" devices 2>/dev/null | tr -d '\r')" || { host_receipt OWNER_DEVICES COMMAND_HOLD; return 1; }
    normalized="$(printf '%s\n' "$found" | head -n1)" || { host_receipt OWNER_DEVICE_HEADER COMMAND_HOLD; return 1; }
    [[ "$normalized" == 'List of devices attached' ]] || { host_receipt OWNER_DEVICE_HEADER VALUE_HOLD; return 1; }
    normalized="$(printf '%s\n' "$found" | sed '1d;/^[[:space:]]*$/d')" || { host_receipt OWNER_DEVICE_SERIAL COMMAND_HOLD; return 1; }
    [[ "$normalized" == "$serial"$'\t'device ]] || { host_receipt OWNER_DEVICE_SERIAL VALUE_HOLD; return 1; }
    host_read_equals OWNER_BOOT 1 shell getprop sys.boot_completed || return 1
    host_read_equals OWNER_API 34 shell getprop ro.build.version.sdk || return 1
    host_read_equals OWNER_HARDWARE ranchu shell getprop ro.hardware || return 1
    host_read_equals OWNER_MODEL "$model" shell getprop ro.product.model || return 1
    host_read_equals OWNER_FINGERPRINT "$fingerprint" shell getprop ro.build.fingerprint || return 1
    host_read_equals OWNER_SYSTEM_FINGERPRINT "$system_fingerprint" shell getprop ro.system.build.fingerprint || return 1
    host_read_equals OWNER_BUILD_TYPE userdebug shell getprop ro.build.type || return 1
    host_read_equals OWNER_ABI x86_64 shell getprop ro.product.cpu.abi || return 1
    same_process || { host_receipt OWNER_PROCESS_AFTER HOLD; return 1; }
}
owned_now
stage AIRPLANE_ENABLE
shell cmd connectivity airplane-mode enable >/dev/null
stage WIFI_DISABLE
owned_now
shell svc wifi disable >/dev/null
stage MOBILE_DATA_DISABLE
owned_now
shell svc data disable >/dev/null
# Separate no-app diagnostic proved this exact extra setting
# on a fresh owned API34 AVD; no retry or weakened predicate.
stage MOBILE_DATA_GLOBAL_DISABLE
owned_now
shell settings put global mobile_data 0 >/dev/null
owned_now
global_mobile_data="$(shell settings get global mobile_data)"
[[ "$global_mobile_data" == 0 ]]
echo STOVE_OLD_DISCOVERY_GLOBAL_MOBILE_DATA_READBACK=ZERO
owned_now
offline() {
    local a m w d
    a="$(shell settings get global airplane_mode_on)" || { host_receipt OFFLINE_AIRPLANE COMMAND_HOLD; return 1; }
    m="$(shell settings get global mobile_data)" || { host_receipt OFFLINE_MOBILE_DATA COMMAND_HOLD; return 1; }
    w="$(shell cmd wifi status)" || { host_receipt OFFLINE_WIFI COMMAND_HOLD; return 1; }
    d="$(shell dumpsys connectivity | sed 's/^[[:space:]]*//')" || { host_receipt OFFLINE_NETWORK COMMAND_HOLD; return 1; }
    [[ "$a" == 1 ]] || { host_receipt OFFLINE_AIRPLANE VALUE_HOLD; return 1; }
    [[ "$m" == 0 ]] || { host_receipt OFFLINE_MOBILE_DATA VALUE_HOLD; return 1; }
    grep -qi 'Wifi is disabled' <<< "$w" || { host_receipt OFFLINE_WIFI VALUE_OR_READ_HOLD; return 1; }
    grep -Fxq 'Active default network: none' <<< "$d" || { host_receipt OFFLINE_NETWORK VALUE_OR_READ_HOLD; return 1; }
}
# One initial configuration only. Read-only convergence on the exact
# owned emulator, with each command bounded by the shared deadline.
stage OFFLINE_STABLE
end=$((SECONDS+45))
bounded_read() {
    local max="$1" limit
    shift
    limit=$((end-SECONDS))
    test "$limit" -gt 0 || return 2
    if test "$limit" -gt "$max"; then limit="$max"; fi
    timeout "${limit}s" "$@" 2>/dev/null | tr -d '\r'
}
poll_shell() { bounded_read 20 "$adb" -s "$serial" shell "$@"; }
poll_owned() {
    local found
    test "$owned" = true && test -n "$identity" && test -e "/proc/$proc/stat" || return 2
    test "$(awk '{print $22}' "/proc/$proc/stat")" = "$identity" || return 2
    found="$(bounded_read 8 "$adb" -s "$serial" emu avd name)" || return 2
    test "$found" = "$name"$'\nOK' || return 2
    found="$(bounded_read 10 "$adb" devices)" || return 2
    test "$(printf '%s\n' "$found" | head -n1)" = 'List of devices attached' || return 2
    test "$(printf '%s\n' "$found" | sed '1d;/^[[:space:]]*$/d')" = "$serial"$'\tdevice' || return 2
    found="$(poll_shell getprop ro.build.version.sdk)" || return 2
    test "$found" = 34 || return 2
    found="$(poll_shell getprop ro.hardware)" || return 2
    test "$found" = ranchu || return 2
    found="$(poll_shell getprop ro.product.model)" || return 2
    test "$found" = "$model" || return 2
    found="$(poll_shell getprop ro.build.fingerprint)" || return 2
    test "$found" = "$fingerprint" || return 2
    found="$(poll_shell getprop ro.system.build.fingerprint)" || return 2
    test "$found" = "$system_fingerprint" || return 2
    found="$(poll_shell getprop ro.build.type)" || return 2
    test "$found" = userdebug || return 2
    found="$(poll_shell getprop ro.product.cpu.abi)" || return 2
    test "$found" = x86_64 || return 2
    test -e "/proc/$proc/stat" || return 2
    test "$(awk '{print $22}' "/proc/$proc/stat")" = "$identity" || return 2
}
readiness() {
    local a m w d normalized aok=NO mok=NO wok=NO dok=NO rc
    poll_owned || return 2
    stage OFFLINE_READ_AIRPLANE
    a="$(poll_shell settings get global airplane_mode_on)" || return 2
    if test "$a" = 1; then aok=YES; fi
    printf 'STOVE_OLD_DISCOVERY_OFFLINE_AIRPLANE=%s\n' "$aok"
    stage OFFLINE_READ_MOBILE_DATA
    m="$(poll_shell settings get global mobile_data)" || return 2
    if test "$m" = 0; then mok=YES; fi
    printf 'STOVE_OLD_DISCOVERY_OFFLINE_MOBILE_DATA=%s\n' "$mok"
    stage OFFLINE_READ_WIFI
    w="$(poll_shell cmd wifi status)" || return 2
    if grep -qi 'Wifi is disabled' <<< "$w"; then wok=YES; else rc=$?; test "$rc" = 1 || return 2; fi
    printf 'STOVE_OLD_DISCOVERY_OFFLINE_WIFI=%s\n' "$wok"
    stage OFFLINE_READ_DEFAULT_NETWORK
    d="$(poll_shell dumpsys connectivity)" || return 2
    normalized="$(printf '%s\n' "$d" | sed 's/^[[:space:]]*//')" || return 2
    if grep -Fxq 'Active default network: none' <<< "$normalized"; then dok=YES; else rc=$?; test "$rc" = 1 || return 2; fi
    printf 'STOVE_OLD_DISCOVERY_OFFLINE_DEFAULT_NETWORK=%s\n' "$dok"
    poll_owned || return 2
    test "$SECONDS" -lt "$end" || return 2
    if test "$aok" = YES && test "$mok" = YES && test "$wok" = YES && test "$dok" = YES; then
        return 0
    fi
    return 1
}
stable=0
while test "$SECONDS" -lt "$end"; do
    if readiness; then
        stable=$((stable+1))
        printf 'STOVE_OLD_DISCOVERY_OFFLINE_STABLE_COUNT=%s\n' "$stable"
        if test "$stable" = 2; then break; fi
    else
        rc=$?
        if test "$rc" != 1; then echo STOVE_OLD_DISCOVERY_OFFLINE_READINESS=COMMAND_OR_OWNER_HOLD; exit 2; fi
        stable=0
        echo STOVE_OLD_DISCOVERY_OFFLINE_READINESS=UNREADY
    fi
    test "$SECONDS" -lt "$end" || exit 2
    sleep 1
done
test "$stable" = 2
test "$SECONDS" -lt "$end"
echo STOVE_OLD_DISCOVERY_OWNED_OFFLINE=PASS
if true; then
  # Read-only margin gate on the same owned offline guest. No retry
  # after shell/fork, owner, offline or parse errors. Await only
  # valid but low MemAvailable and cap the whole readiness period.
  mem_deadline=$((SECONDS + 30))
  end="$mem_deadline" # same bounded_read/readiness functions, new explicit resource deadline
  mem_stable=0
  mem_attempts=0
  while (( SECONDS < mem_deadline && mem_attempts < 5 )); do
    readiness || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_OWNER_OR_OFFLINE=HOLD; exit 2; }
    mem_attempts=$((mem_attempts+1))
    guest_memory_raw="$(poll_shell cat /proc/meminfo)" || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_COMMAND=HOLD; exit 2; }
    guest_memory="$(memory_pair <<< "$guest_memory_raw")" || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_PARSE=HOLD; exit 2; }
    IFS=';' read -r guest_total guest_available extra <<< "$guest_memory"
    [[ "$guest_total" =~ ^[1-9][0-9]{0,8}$ && "$guest_available" =~ ^[1-9][0-9]{0,8}$ && -z "$extra" ]]
    printf 'STOVE_OLD_DISCOVERY_GUEST_MEMORY_KIB=%s;%s;%s\n' "$mem_attempts" "$guest_total" "$guest_available"
    readiness || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_OWNER_OR_OFFLINE=HOLD; exit 2; }
    (( guest_total >= 2500*1024 )) || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_TOTAL=HOLD; exit 2; }
    if (( guest_available >= 512*1024 )); then
      mem_stable=$((mem_stable+1))
      if (( mem_stable == 2 )); then break; fi
    else
      mem_stable=0
    fi
    (( SECONDS < mem_deadline )) || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_DEADLINE=HOLD; exit 2; }
    sleep 2
  done
  (( mem_stable == 2 && SECONDS < mem_deadline )) || { echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_READY=HOLD; exit 2; }
  echo STOVE_OLD_DISCOVERY_SAF_RESOURCE_READY=PASS
fi
# Only public original old APK; never debug, Next or candidate.
for pkg in cn.levanll.stoveside cn.levanll.stoveside.test cn.levanll.stoveside.debug cn.levanll.stoveside.debug.test cn.levanll.stoveside.next cn.levanll.stoveside.next.test cn.levanll.stoveside.next.debug cn.levanll.stoveside.next.debug.test; do
  printf 'STOVE_OLD_DISCOVERY_ABSENCE_CHECK=%s\n' "$pkg"
  existing="$(timeout 12s "$adb" -s "$serial" shell pm list packages -u "$pkg" | tr -d '\r')" || { printf 'STOVE_OLD_DISCOVERY_ABSENCE_COMMAND_HOLD=%s\n' "$pkg"; exit 2; }
  if grep -Fxq "package:$pkg" <<< "$existing"; then echo PACKAGE_ALREADY_PRESENT; exit 1; else
      test "$?" = 1 || exit 2
  fi
  printf 'STOVE_OLD_DISCOVERY_ABSENT=%s\n' "$pkg"
done
host_guard PRE_ROOT_OWNER owned_now || exit $?
host_guard PRE_ROOT_OFFLINE offline || exit $?
host_read_equals PRE_ROOT_USER 0 shell am get-current-user || exit $?
host_read_equals PRE_ROOT_UID 2000 shell id -u || exit $?
# Root capability is proved in the no-app guest first. The adbd restart
# never authorizes a different serial or AVD. No remount/guest writes.
root_reply() { timeout 15s "$adb" -s "$serial" root 2>/dev/null | tr -d '\r'; }
host_read_equals ROOT_REPLY "restarting adbd as root" root_reply || exit $?
root_wait() { timeout 25s "$adb" -s "$serial" wait-for-device >/dev/null 2>&1; }
host_guard ROOT_WAIT root_wait || exit $?
host_guard POST_ROOT_OWNER owned_now || exit $?
host_guard POST_ROOT_OFFLINE offline || exit $?
host_read_equals POST_ROOT_UID 0 shell id -u || exit $?
# Keep this expressly synthetic root transport stable. The package manager
# executes ordinary install / install -r without any verification bypass flag.
echo STOVE_MINIMAL_NO_APP_ROOT_OFFLINE=PASS
host_guard PRE_WAKE_SCRATCH own_scratch || exit $?
host_guard PRE_WAKE_OWNER owned_now || exit $?
host_guard PRE_WAKE_OFFLINE offline || exit $?
host_read_equals PRE_WAKE_UID 0 shell id -u || exit $?
wake_guest() { shell input keyevent KEYCODE_WAKEUP >/dev/null; }
dismiss_guest_keyguard() { shell wm dismiss-keyguard >/dev/null; }
host_guard WAKE wake_guest || exit $?
host_guard KEYGUARD dismiss_guest_keyguard || exit $?
host_guard PRE_GUEST_OWNER owned_now || exit $?
host_guard PRE_GUEST_OFFLINE offline || exit $?
host_read_equals PRE_GUEST_UID 0 shell id -u || exit $?
host_guard GUEST timeout 20m python3 scripts/qa_stove_minimal_owned_upgrade.py --adb "$adb" --serial "$serial" --avd "$name" --pid "$proc" --pid-start "$identity" --fingerprint "$fingerprint" --scratch "$scratch" --old-apk "$old_apk" --candidate-apk "$candidate_apk" --fixture "$fixture_manifest" --aapt "$aapt" --analyzer "$analyzer" --signer "$signer" || exit $?
host_guard FINAL_OWNER owned_now || exit $?
host_guard FINAL_OFFLINE offline || exit $?
host_read_equals FINAL_UID 0 shell id -u || exit $?
echo STOVE_MINIMAL_HOST_TERMINAL=PASS
