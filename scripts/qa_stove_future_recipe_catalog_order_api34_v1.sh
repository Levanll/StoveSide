set -euo pipefail
export LC_ALL=C
[[ "$CATALOG_ORDER_QA_METHOD" == actualRecipeCatalogRoomOrderAndFixtureEvents ]] || exit 2
[[ "$GITHUB_RUN_ATTEMPT" == 1 && "$GITHUB_EVENT_NAME" == push ]] || exit 2
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK is unavailable}}"
adb="$sdk_root/platform-tools/adb"
emulator="$sdk_root/emulator/emulator"
[[ -c /dev/kvm && -x "$adb" && -x "$emulator" ]]
command -v setfacl >/dev/null
command -v getfacl >/dev/null
command -v setsid >/dev/null
runner_user="$(id -un)"
[[ "$(id -u)" != 0 ]]
[[ "${GITHUB_ACTIONS:-}" == true && "${RUNNER_OS:-}" == Linux && "${RUNNER_ENVIRONMENT:-}" == github-hosted ]]
test ! -L /dev/kvm
umask 077
runner_temp="$(realpath -e -- "$RUNNER_TEMP")" || exit 2
[[ "$runner_temp" == "$RUNNER_TEMP" && ! -L "$runner_temp" && -d "$runner_temp" ]]
runner_temp_id="$(stat -c '%d:%i:%u:%a' -- "$runner_temp")" || exit 2
runner_uid="$(id -u)" || exit 2
[[ "$(stat -c '%u' -- "$runner_temp")" == "$runner_uid" ]]
scratch="$(mktemp -d "$runner_temp/stove-catalog-order-device.XXXXXXXX")" || exit 2
[[ "$(realpath -e -- "$scratch")" == "$scratch" && ! -L "$scratch" ]]
scratch_id="$(stat -c '%d:%i:%u:%a' -- "$scratch")" || exit 2
[[ "$(stat -c '%u:%a' -- "$scratch")" == "$runner_uid:700" ]]
kvm_id="$(stat -Lc "%d:%i:%t:%T" -- /dev/kvm)"
[[ -n "$kvm_id" && "$(realpath -e -- /dev/kvm)" == /dev/kvm && ! -L /dev/kvm ]]
acl="$(timeout --kill-after=5s 10s getfacl --absolute-names /dev/kvm)"
# Accept one exact absolute device header; never restore from a filesystem path.
[[ "$(grep -Fxc '# file: /dev/kvm' <<< "$acl")" == 1 ]]
[[ "$(grep -c '^# file:' <<< "$acl")" == 1 ]]
[[ -c /dev/kvm && ! -L /dev/kvm && "$(realpath -e -- /dev/kvm)" == /dev/kvm && "$(stat -Lc "%d:%i:%t:%T" -- /dev/kvm)" == "$kvm_id" ]]
readonly kvm_id acl runner_temp runner_temp_id runner_uid scratch scratch_id
proc=""
identity=""
owned=false
serial=emulator-5582
name="github_future_catalog_order_${GITHUB_RUN_ID}_${GITHUB_RUN_ATTEMPT}"
proc_identity() {
  test -n "$proc" || return 1
  timeout --kill-after=5s 3s python3 - "$proc" "$runner_uid" <<'PY' 2>/dev/null
import os,sys
p,u=map(int,sys.argv[1:])
path=f"/proc/{p}"
raw=open(path+"/stat","rb").read(8193)
assert len(raw)<=8192 and raw.startswith(str(p).encode()+b" (")
fields=raw[raw.rfind(b")")+2:].split()
assert len(fields)>=20 and int(fields[2])==p and int(fields[3])==p
assert os.stat(path).st_uid==u
print(int(fields[19]))
PY
}
same_process() {
  local observed
  [[ -n "$proc" && -n "$identity" ]] || return 1
  observed="$(proc_identity)" || return 1
  [[ "$observed" == "$identity" ]]
}
# AVD is launched into its own session and process group. The direct child
# start witness pins admission; only positively observed same-session/group,
# same-host-UID members not older than that leader can authorize group signal.
# A replaced/ambiguous observed group is never signalled. Not syscall atomic.
group_state() {
  [[ -n "$proc" && -n "$identity" ]] || return 2
  timeout --kill-after=5s 5s python3 - "$proc" "$identity" "$runner_uid" <<'PY' 2>/dev/null
import os,sys
p,start,uid=map(int,sys.argv[1:])
live=False
members=0
seen=0
for ent in os.scandir("/proc"):
    if not ent.name.isdecimal(): continue
    seen+=1
    if seen>8192: raise SystemExit(2)
    try:
        with open(ent.path+"/stat","rb") as f: raw=f.read(8193)
        if len(raw)>8192 or not raw.startswith(ent.name.encode()+b" ("): raise ValueError()
        fields=raw[raw.rfind(b")")+2:].split()
        if len(fields)<20: raise ValueError()
        pg,sid,when=map(int,(fields[2],fields[3],fields[19]))
        if int(ent.name)==p and when==start and (pg!=p or sid!=p): raise ValueError()
        if pg!=p and sid!=p: continue
        if pg!=p or sid!=p or when<start or (int(ent.name)==p and when!=start): raise ValueError()
        if os.stat(ent.path).st_uid!=uid: raise ValueError()
        members+=1
        if fields[0]!=b"Z": live=True
    except FileNotFoundError:
        continue
print("LIVE" if live else "ZOMBIE" if members else "EMPTY")
PY
}
leader_reapable() {
  [[ -n "$proc" && -n "$identity" ]] || return 2
  timeout --kill-after=5s 3s python3 - "$proc" "$identity" <<'PY' 2>/dev/null
import sys
p,start=map(int,sys.argv[1:])
try:
    with open(f"/proc/{p}/stat","rb") as f: raw=f.read(8193)
except FileNotFoundError:
    raise SystemExit(0)
if len(raw)>8192 or not raw.startswith(str(p).encode()+b" ("): raise SystemExit(2)
fields=raw[raw.rfind(b")")+2:].split()
if len(fields)<20: raise SystemExit(2)
# A different start means the direct child is gone; Bash wait is the original
# child handle. A same-start process can be waited only when actually terminal.
raise SystemExit(0 if int(fields[19])!=start or fields[0] in (b"Z",b"X") else 2)
PY
}
own_scratch() {
  [[ -d "$runner_temp" && ! -L "$runner_temp" &&
     "$(realpath -e -- "$runner_temp")" == "$runner_temp" &&
     "$(stat -c '%d:%i:%u:%a' -- "$runner_temp")" == "$runner_temp_id" &&
     -d "$scratch" && ! -L "$scratch" &&
     "$(realpath -e -- "$scratch")" == "$scratch" &&
     "$(dirname -- "$scratch")" == "$runner_temp" &&
     "$(basename -- "$scratch")" == stove-catalog-order-device.* &&
     "$(stat -c '%d:%i:%u:%a' -- "$scratch")" == "$scratch_id" ]]
}
adb_listing() {
  local out
  out="$(timeout --kill-after=5s 10s "$adb" devices 2>/dev/null | tr -d '\r')" || return 1
  [[ "$(printf '%s\n' "$out" | head -n1)" == 'List of devices attached' ]] || return 1
  printf '%s\n' "$out" | sed '1d;/^[[:space:]]*$/d'
}
listing_empty() {
  local rows
  rows="$(adb_listing)" || return 1
  [[ -z "$rows" ]]
}
ports_free() {
  timeout --kill-after=5s 10s python3 - <<'PY'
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
diagnostic() { printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP_DIAGNOSTIC_%s=%s\n' "$1" "$2"; }
wait_ports_free() {
  timeout --kill-after=5s 90s python3 - <<'PY'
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
        print(f"FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP_DIAGNOSTIC_PORT_{port}_{label}_STATE={states[port]}", flush=True)
        print(f"FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP_DIAGNOSTIC_PORT_{port}_{label}_BIND={'YES' if bound[port] else 'NO'}", flush=True)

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
        print("FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP_DIAGNOSTIC_PORT_WAIT=YES", flush=True)
        raise SystemExit(0)
    if now >= deadline:
        emit("TERMINAL", states, bound)
        print("FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP_DIAGNOSTIC_PORT_WAIT=NO", flush=True)
        raise SystemExit(2)
    time.sleep(min(1, deadline - now))
PY
}
cleanup() {
  status=$?
  trap - EXIT
  trap '' INT TERM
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
      if observed="$(timeout --kill-after=5s 10s "$adb" -s "$serial" emu avd name 2>/dev/null | tr -d '\r')" &&
          [[ "$observed" == "$name"$'\nOK' ]]; then
        if timeout --kill-after=5s 10s "$adb" -s "$serial" emu kill >/dev/null 2>&1; then kill_gate=YES
        else kill_gate=NO; clean=false; fi
      else kill_gate=NO; clean=false; fi
    fi
    if [[ -n "$identity" ]]; then
      group=""
      group_ok=true
      reaped=false
      for _ in {1..10}; do
        group="$(group_state)" || { group=UNKNOWN; group_ok=false; clean=false; break; }
        [[ "$group" == LIVE ]] || break
        sleep 1
      done
      if [[ "$group_ok" == true && "$group" == LIVE ]]; then
        # Recheck exact owned session immediately before a group signal.
        group="$(group_state)" || { group=UNKNOWN; group_ok=false; clean=false; }
        if [[ "$group_ok" == true && "$group" == LIVE ]]; then
          if kill -TERM -- "-$proc" 2>/dev/null; then term_gate=YES
          else term_gate=NO; clean=false; fi
        fi
      fi
      for _ in {1..10}; do
        [[ "$group_ok" == true ]] || break
        group="$(group_state)" || { group=UNKNOWN; group_ok=false; clean=false; break; }
        [[ "$group" == LIVE ]] || break
        sleep 1
      done
      if [[ "$group_ok" == true && "$group" == LIVE ]]; then
        group="$(group_state)" || { group=UNKNOWN; group_ok=false; clean=false; }
        if [[ "$group_ok" == true && "$group" == LIVE ]]; then
          if kill -KILL -- "-$proc" 2>/dev/null; then kill_signal_gate=YES
          else kill_signal_gate=NO; clean=false; fi
        fi
      fi
      for _ in {1..8}; do
        [[ "$group_ok" == true ]] || break
        group="$(group_state)" || { group=UNKNOWN; group_ok=false; clean=false; break; }
        [[ "$group" == LIVE ]] || break
        sleep 1
      done
      if [[ "$group_ok" == true && ( "$group" == EMPTY || "$group" == ZOMBIE ) ]] && leader_reapable; then
        # No live member in the exact observed session/group. Reap direct child.
        # Bash wait only addresses our original child handle, never a foreign PID.
        wait "$proc" 2>/dev/null || true
        reaped=true
        for _ in {1..8}; do
          [[ "$group_ok" == true ]] || break
          group="$(group_state)" || { group=UNKNOWN; group_ok=false; clean=false; break; }
          [[ "$group" == EMPTY ]] && break
          sleep 1
        done
      fi
      if [[ "$group_ok" == true && "$group" == EMPTY && "$reaped" == true ]] && ! same_process; then wait_gate=YES
      else wait_gate=NO; clean=false; fi
    else
      # No process-group identity ever admitted; no broad/best-guess signal.
      wait_gate=NO; clean=false
    fi
    for _ in {1..10}; do
      listing_empty && break
      sleep 1
    done
    if listing_empty; then serial_after_process_gate=YES
    else serial_after_process_gate=NO; clean=false; fi
  fi
  if own_scratch; then scratch_gate=YES; else scratch_gate=NO; clean=false; fi
  if own_kvm; then
    kvm_before_gate=YES
    if timeout --kill-after=5s 10s sudo -n setfacl --restore=- <<< "$acl" >/dev/null 2>&1; then acl_restore_gate=YES
    else acl_restore_gate=NO; clean=false; fi
    if own_kvm; then
      kvm_after_gate=YES
      if after_acl="$(timeout --kill-after=5s 10s getfacl --absolute-names /dev/kvm 2>/dev/null)" && [[ "$after_acl" == "$acl" ]]; then acl_equal_gate=YES
      else acl_equal_gate=NO; clean=false; fi
    else kvm_after_gate=NO; clean=false; fi
  else kvm_before_gate=NO; clean=false; fi
  if listing_empty; then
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
    if ! same_process && [[ -z "$proc" || "$(group_state)" == EMPTY ]] && listing_empty &&
        own_kvm && after_acl="$(timeout --kill-after=5s 10s getfacl --absolute-names /dev/kvm 2>/dev/null)" &&
        [[ "$after_acl" == "$acl" ]]; then
      after_wait_owner_gate=YES
    else after_wait_owner_gate=NO; clean=false; fi
  fi
  if own_scratch; then scratch_recheck_gate=YES; else scratch_recheck_gate=NO; clean=false; fi
  if [[ "$clean" == true ]] && [[ "$scratch_recheck_gate" == YES ]]; then
    if timeout --kill-after=5s 30s rm -rf --one-file-system -- "$scratch" >/dev/null 2>&1; then scratch_remove_gate=YES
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
    echo FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP=passed
  else
    diagnostic CLEANUP NO
    echo FUTURE_CATALOG_ORDER_DEVICE_V4_CLEANUP=HOLD
    status=1
  fi
  if [[ "$status" == 0 && "$clean" == true ]]; then
    diagnostic FINAL_GATE YES
    echo FUTURE_CATALOG_ORDER_DEVICE_V4_FINAL_GATE=passed
  fi
  exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM
own_scratch
own_kvm
timeout --kill-after=5s 10s sudo -n setfacl -m "u:$runner_user:rw" /dev/kvm >/dev/null 2>&1
own_kvm
[[ -r /dev/kvm && -w /dev/kvm ]]
timeout --kill-after=5s 30s "$emulator" -accel-check
echo EMULATOR_ACCEL_CHECK=passed
export ANDROID_USER_HOME="$scratch/user"
export ANDROID_AVD_HOME="$scratch/avd"
mkdir -p "$ANDROID_USER_HOME" "$ANDROID_AVD_HOME"
listing_empty
ports_free
timeout --kill-after=5s 90s avdmanager create avd --name "$name" --package 'system-images;android-34;google_apis;x86_64' <<< no
# Reuse the actual accepted resource-qualified 3072MB path on a standard public runner.
# No larger/paid runner, no alternate or repeated guest admission.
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
if [[ "$CATALOG_ORDER_QA_METHOD" == actualRecipeCatalogRoomOrderAndFixtureEvents ]]; then
  own_scratch && own_kvm || exit 2
  host_memory="$(memory_pair < /proc/meminfo)" || exit 2
  IFS=';' read -r host_total host_available extra <<< "$host_memory"
  [[ "$host_total" =~ ^[1-9][0-9]{0,8}$ && "$host_available" =~ ^[1-9][0-9]{0,8}$ && -z "$extra" ]]
  printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_HOST_MEMORY_KIB=%s;%s\n' "$host_total" "$host_available"
  (( host_available >= 6*1024*1024 )) || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_HOST_MEMORY=HOLD; exit 2; }
  echo FUTURE_CATALOG_ORDER_DEVICE_V4_HOST_MEMORY=PASS
  memory_args=(-memory 3072)
  echo FUTURE_CATALOG_ORDER_DEVICE_V4_AVD_MEMORY_REQUEST_MB=3072
else
  exit 2
fi
setsid "$emulator" -avd "$name" -port 5582 -accel on -no-window -no-snapshot -no-audio -no-boot-anim -gpu swiftshader "${memory_args[@]}" > "$scratch/emulator.log" 2>&1 &
proc=$!
for _ in {1..10}; do
  identity="$(proc_identity)" && [[ "$identity" =~ ^[1-9][0-9]*$ ]] && break
  identity=""
  sleep 0.5
done
[[ -n "$identity" ]] && same_process || exit 2
echo FUTURE_CATALOG_ORDER_DEVICE_V4_OWNED_PROCESS_GROUP=PASS
booted=0
deadline=$((SECONDS + 360))
while (( SECONDS < deadline )); do
  if ! same_process; then echo AVD_PROCESS_EXITED; exit 1; fi
  if ready="$(timeout --kill-after=5s 8s "$adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" &&
      [[ "$ready" == 1 ]] && timeout --kill-after=5s 8s "$adb" -s "$serial" shell pm path android >/dev/null 2>&1; then
    details="$(timeout --kill-after=5s 8s "$adb" -s "$serial" emu avd name | tr -d '\r')"
    [[ "$details" == "$name"$'\nOK' ]]
    owned=true
    booted=1
    break
  fi
  sleep 3
done
[[ "$booted" == 1 ]]
listing="$(adb_listing)" || exit 2
[[ "$listing" == "$serial"$'\t'device ]]
api="$(timeout --kill-after=5s 8s "$adb" -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')" || exit 2
fingerprint="$(timeout --kill-after=5s 8s "$adb" -s "$serial" shell getprop ro.build.fingerprint | tr -d '\r')" || exit 2
hardware="$(timeout --kill-after=5s 8s "$adb" -s "$serial" shell getprop ro.hardware | tr -d '\r')" || exit 2
model="$(timeout --kill-after=5s 8s "$adb" -s "$serial" shell getprop ro.product.model | tr -d '\r')" || exit 2
printf 'QA_ANDROID_API=%s\nQA_ANDROID_HARDWARE=%s\nQA_ANDROID_MODEL=%s\nQA_ANDROID_FINGERPRINT=%s\n' "$api" "$hardware" "$model" "$fingerprint"
[[ "$api" == 34 && "$hardware" == ranchu && "$model" == sdk_gphone64_x86_64 ]]
[[ "$fingerprint" == google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys ]]
echo ANDROID_API34_BOOT=passed

stage() { printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_PREFLIGHT=%s\n' "$1"; }
shell() { timeout --kill-after=5s 20s "$adb" -s "$serial" shell "$@" 2>/dev/null | tr -d '\r'; }
owned_now() {
    local found property
    [[ "$owned" == true ]] && same_process || return 1
    found="$(timeout --kill-after=5s 8s "$adb" -s "$serial" emu avd name | tr -d '\r')" || return 1
    [[ "$found" == "$name"$'\nOK' ]] || return 1
    found="$(timeout --kill-after=5s 10s "$adb" devices | tr -d '\r')" || return 1
    [[ "$(printf '%s\n' "$found" | head -n1)" == 'List of devices attached' ]] || return 1
    [[ "$(printf '%s\n' "$found" | sed '1d;/^[[:space:]]*$/d')" == "$serial"$'\t'device ]] || return 1
    property="$(shell getprop sys.boot_completed)" || return 1
    [[ "$property" == 1 ]] || return 1
    property="$(shell getprop ro.build.version.sdk)" || return 1
    [[ "$property" == 34 ]] || return 1
    property="$(shell getprop ro.hardware)" || return 1
    [[ "$property" == ranchu ]] || return 1
    property="$(shell getprop ro.product.model)" || return 1
    [[ "$property" == sdk_gphone64_x86_64 ]] || return 1
    property="$(shell getprop ro.build.fingerprint)" || return 1
    [[ "$property" == google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys ]] || return 1
    property="$(shell getprop ro.build.type)" || return 1
    [[ "$property" == userdebug ]] || return 1
    same_process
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
echo FUTURE_CATALOG_ORDER_DEVICE_V4_GLOBAL_MOBILE_DATA_READBACK=ZERO
owned_now
offline() {
    local a m w d
    a="$(shell settings get global airplane_mode_on)" || return 1
    m="$(shell settings get global mobile_data)" || return 1
    w="$(shell cmd wifi status)" || return 1
    d="$(shell dumpsys connectivity | sed 's/^[[:space:]]*//')" || return 1
    [[ "$a" == 1 && "$m" == 0 ]] &&
    grep -qi 'Wifi is disabled' <<< "$w" &&
    grep -Fxq 'Active default network: none' <<< "$d"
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
    timeout --kill-after=5s "${limit}s" "$@" 2>/dev/null | tr -d '\r'
}
poll_shell() { bounded_read 20 "$adb" -s "$serial" shell "$@"; }
poll_owned() {
    local found
    test "$owned" = true && test -n "$identity" && test -e "/proc/$proc/stat" || return 2
    same_process || return 2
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
    test "$found" = sdk_gphone64_x86_64 || return 2
    found="$(poll_shell getprop ro.build.fingerprint)" || return 2
    test "$found" = 'google/sdk_gphone64_x86_64/emu64xa:14/UE1A.230829.050/12077443:userdebug/dev-keys' || return 2
    found="$(poll_shell getprop ro.build.type)" || return 2
    test "$found" = userdebug || return 2
    test -e "/proc/$proc/stat" || return 2
    same_process || return 2
}
readiness() {
    local a m w d normalized aok=NO mok=NO wok=NO dok=NO rc
    poll_owned || return 2
    stage OFFLINE_READ_AIRPLANE
    a="$(poll_shell settings get global airplane_mode_on)" || return 2
    if test "$a" = 1; then aok=YES; fi
    printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_AIRPLANE=%s\n' "$aok"
    stage OFFLINE_READ_MOBILE_DATA
    m="$(poll_shell settings get global mobile_data)" || return 2
    if test "$m" = 0; then mok=YES; fi
    printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_MOBILE_DATA=%s\n' "$mok"
    stage OFFLINE_READ_WIFI
    w="$(poll_shell cmd wifi status)" || return 2
    if grep -qi 'Wifi is disabled' <<< "$w"; then wok=YES; else rc=$?; test "$rc" = 1 || return 2; fi
    printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_WIFI=%s\n' "$wok"
    stage OFFLINE_READ_DEFAULT_NETWORK
    d="$(poll_shell dumpsys connectivity)" || return 2
    normalized="$(printf '%s\n' "$d" | sed 's/^[[:space:]]*//')" || return 2
    if grep -Fxq 'Active default network: none' <<< "$normalized"; then dok=YES; else rc=$?; test "$rc" = 1 || return 2; fi
    printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_DEFAULT_NETWORK=%s\n' "$dok"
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
        printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_STABLE_COUNT=%s\n' "$stable"
        if test "$stable" = 2; then break; fi
    else
        rc=$?
        if test "$rc" != 1; then echo FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_READINESS=COMMAND_OR_OWNER_HOLD; exit 2; fi
        stable=0
        echo FUTURE_CATALOG_ORDER_DEVICE_V4_OFFLINE_READINESS=UNREADY
    fi
    test "$SECONDS" -lt "$end" || exit 2
    sleep 1
done
test "$stable" = 2
test "$SECONDS" -lt "$end"
echo FUTURE_CATALOG_ORDER_DEVICE_V4_OWNED_OFFLINE=PASS
if [[ "$CATALOG_ORDER_QA_METHOD" == actualRecipeCatalogRoomOrderAndFixtureEvents ]]; then
  # Read-only margin gate on the same owned offline guest. No retry
  # after shell/fork, owner, offline or parse errors. Await only
  # valid but low MemAvailable and cap the whole readiness period.
  mem_deadline=$((SECONDS + 30))
  end="$mem_deadline" # same bounded_read/readiness functions, new explicit resource deadline
  mem_stable=0
  mem_attempts=0
  while (( SECONDS < mem_deadline && mem_attempts < 5 )); do
    readiness || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_OWNER_OR_OFFLINE=HOLD; exit 2; }
    mem_attempts=$((mem_attempts+1))
    guest_memory_raw="$(poll_shell cat /proc/meminfo)" || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_COMMAND=HOLD; exit 2; }
    guest_memory="$(memory_pair <<< "$guest_memory_raw")" || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_PARSE=HOLD; exit 2; }
    IFS=';' read -r guest_total guest_available extra <<< "$guest_memory"
    [[ "$guest_total" =~ ^[1-9][0-9]{0,8}$ && "$guest_available" =~ ^[1-9][0-9]{0,8}$ && -z "$extra" ]]
    printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_GUEST_MEMORY_KIB=%s;%s;%s\n' "$mem_attempts" "$guest_total" "$guest_available"
    readiness || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_OWNER_OR_OFFLINE=HOLD; exit 2; }
    (( guest_total >= 2500*1024 )) || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_TOTAL=HOLD; exit 2; }
    if (( guest_available >= 512*1024 )); then
      mem_stable=$((mem_stable+1))
      if (( mem_stable == 2 )); then break; fi
    else
      mem_stable=0
    fi
    (( SECONDS < mem_deadline )) || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_DEADLINE=HOLD; exit 2; }
    sleep 2
  done
  (( mem_stable == 2 && SECONDS < mem_deadline )) || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_READY=HOLD; exit 2; }
  echo FUTURE_CATALOG_ORDER_DEVICE_V4_RESOURCE_READY=PASS
fi
# Fresh owned guest display configuration, not product state. Longer test
# idle timeout keeps the fixture's ordinary read window available.
owned_now && offline
shell wm size 900x1600 >/dev/null
owned_now && offline
shell wm density 360 >/dev/null
owned_now && offline
shell settings put system font_scale 1.0 >/dev/null
owned_now && offline
shell settings put system screen_off_timeout 600000 >/dev/null
display_config() {
  local size density font idle
  owned_now && offline || return 1
  size="$(shell wm size)" || return 1
  density="$(shell wm density)" || return 1
  font="$(shell settings get system font_scale)" || return 1
  idle="$(shell settings get system screen_off_timeout)" || return 1
  [[ "$(grep -Fxc 'Override size: 900x1600' <<< "$size")" == 1 &&
     "$(grep -c '^Override size:' <<< "$size")" == 1 &&
     "$(grep -Fxc 'Override density: 360' <<< "$density")" == 1 &&
     "$(grep -c '^Override density:' <<< "$density")" == 1 &&
     "$font" == 1.0 && "$idle" == 600000 ]] || return 1
  owned_now && offline
}
display_config || { echo FUTURE_CATALOG_ORDER_DEVICE_V4_DISPLAY_CONFIG=HOLD; exit 2; }
echo FUTURE_CATALOG_ORDER_DEVICE_V4_DISPLAY_CONFIG=PASS
# Fresh exact original ID with ephemeral debug signer only; no real data, current timer,
# external network, release signer, install/update on user device or publication.
for pkg in cn.levanll.stoveside cn.levanll.stoveside.test cn.levanll.stoveside.debug cn.levanll.stoveside.debug.test cn.levanll.stoveside.next cn.levanll.stoveside.next.test cn.levanll.stoveside.next.debug cn.levanll.stoveside.next.debug.test; do
  printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_ABSENCE_CHECK=%s\n' "$pkg"
  existing="$(timeout --kill-after=5s 12s "$adb" -s "$serial" shell pm list packages -u "$pkg" | tr -d '\r')" || { printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_ABSENCE_COMMAND_HOLD=%s\n' "$pkg"; exit 2; }
  if grep -Fxq "package:$pkg" <<< "$existing"; then echo PACKAGE_ALREADY_PRESENT; exit 1; else
      test "$?" = 1 || exit 2
  fi
  printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_ABSENT=%s\n' "$pkg"
done
app=fixture/app/build/outputs/apk/debug/app-debug.apk
test_apk=fixture/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
app_hash="${CATALOG_ORDER_QA_APP_SHA:?}"
test_hash="${CATALOG_ORDER_QA_TEST_SHA:?}"
app_bytes="${CATALOG_ORDER_QA_APP_BYTES:?}"
test_bytes="${CATALOG_ORDER_QA_TEST_BYTES:?}"
debug_cert="${CATALOG_ORDER_QA_DEBUG_CERT:?}"
[[ "$app_hash" =~ ^[0-9a-f]{64}$ && "$test_hash" =~ ^[0-9a-f]{64}$ &&
   "$app_bytes" =~ ^[1-9][0-9]{0,8}$ && "$test_bytes" =~ ^[1-9][0-9]{0,8}$ &&
   "$debug_cert" =~ ^[0-9a-f]{64}$ && "$debug_cert" != c09306235b252a4176b68fe0a42094710a271bcf5140cfb2feac96c97a4b5e1a ]]
[[ "$app_bytes" -le 67108864 && "$test_bytes" -le 67108864 ]]
readonly app test_apk app_hash test_hash app_bytes test_bytes debug_cert
verify_exact_apk() {
    local file="$1" sha="$2" bytes="$3" actual size after
    [[ "$bytes" =~ ^[1-9][0-9]{0,8}$ && "$bytes" -le 67108864 ]] || return 1
    test -f "$file" && test ! -L "$file" || return 1
    size="$(stat -c%s -- "$file")" || return 1
    test "$size" = "$bytes" || return 1
    actual="$(head -c "$((bytes+1))" -- "$file" | sha256sum)" || return 1
    after="$(stat -c%s -- "$file")" || return 1
    test "${actual%% *}" = "$sha" && test "$after" = "$bytes" &&
        test -f "$file" && test ! -L "$file" || return 1
}
verify_local_pair() {
    verify_exact_apk "$app" "$app_hash" "$app_bytes" &&
    verify_exact_apk "$test_apk" "$test_hash" "$test_bytes"
}
verify_local_pair || exit 2
printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_LOCAL_PINNED_PAIR=%s;%s;%s;%s;%s\n' "$app_hash" "$test_hash" "$app_bytes" "$test_bytes" "$debug_cert"
install_exact() {
    local output matched
    owned_now && offline && verify_local_pair || return 1
    output="$(timeout --kill-after=5s 60s "$adb" -s "$serial" install "$@" | tr -d '\r')" || return 1
    matched="$(grep -Fxc Success <<< "$output")" || return 1
    test "$matched" = 1 || return 1
    owned_now && offline && verify_local_pair || return 1
}
app_uid=""
test_uid=""
# Exact app/test PM identity and canonical regular linked-once installed APK
# metadata. The APK file's owner is not assumed to equal the sandbox UID.
installed_observation() {
    local pkg="$1" bytes="$2" listed count uid_line uid found path canonical metadata
    local file_uid file_gid file_mode dev inode size links extra
    owned_now && offline || return 1
    listed="$(shell pm list packages "$pkg")" || return 1
    count="$(grep -Fxc "package:$pkg" <<< "$listed")" || return 1
    test "$count" = 1 || return 1
    uid_line="$(shell pm list packages -U "$pkg" | awk -v p="package:$pkg" '$1==p {print}')" || return 1
    uid="$(printf '%s\n' "$uid_line" | cut -d: -f3)" || return 1
    [[ "$uid" =~ ^[1-9][0-9]{4,5}$ && "$uid_line" == "package:$pkg uid:$uid" ]] || return 1
    found="$(shell pm path "$pkg")" || return 1
    [[ "$found" =~ ^package:/data/app/[A-Za-z0-9_./~+=-]+/base\.apk$ &&
       "$found" != *'/../'* && "$found" != *'/./'* ]] || return 1
    path="$(printf '%s\n' "$found" | cut -d: -f2)" || return 1
    canonical="$(shell realpath "$path")" || return 1
    [[ "$canonical" == "$path" ]] || return 1
    metadata="$(shell "test -f '$path' && test ! -L '$path' && stat -c '%u:%g:%a:%d:%i:%s:%h' '$path' && test -f '$path' && test ! -L '$path'")" || return 1
    [[ "$metadata" =~ ^[0-9]+:[0-9]+:[0-7]+:[0-9]+:[0-9]+:[0-9]+:[0-9]+$ ]] || return 1
    IFS=: read -r file_uid file_gid file_mode dev inode size links extra <<< "$metadata"
    [[ -z "$extra" && "$size" == "$bytes" && "$links" == 1 && "$inode" != 0 ]] || return 1
    owned_now && offline || return 1
    printf '%s;%s;%s\n' "$uid" "$path" "$metadata"
}
verify_installed() {
    local pkg apk expected bytes before after uid path metadata extra cap host_cap runner listed
    owned_now && offline && verify_local_pair || return 1
    for pkg in cn.levanll.stoveside cn.levanll.stoveside.test; do
        if [[ "$pkg" == cn.levanll.stoveside ]]; then
            apk="$app"; expected="$app_hash"; bytes="$app_bytes"
        else
            apk="$test_apk"; expected="$test_hash"; bytes="$test_bytes"
        fi
        [[ "$bytes" =~ ^[1-9][0-9]{0,8}$ && "$bytes" -le 67108864 ]] || return 1
        before="$(installed_observation "$pkg" "$bytes")" || return 1
        IFS=';' read -r uid path metadata extra <<< "$before"
        [[ -z "$extra" && "$uid" =~ ^[1-9][0-9]{4,5}$ &&
           "$path" =~ ^/data/app/[A-Za-z0-9_./~+=-]+/base\.apk$ &&
           "$path" != *'/../'* && "$path" != *'/./'* && -n "$metadata" ]] || return 1
        if [[ "$pkg" == cn.levanll.stoveside ]]; then
          [[ -z "$app_uid" || "$app_uid" == "$uid" ]] || return 1
          app_uid="$uid"
        else
          [[ -z "$test_uid" || "$test_uid" == "$uid" ]] || return 1
          test_uid="$uid"
        fi
        owned_now && offline && own_scratch && verify_local_pair || return 1
        test ! -e "$scratch/installed.apk" || return 1
        test ! -L "$scratch/installed.apk" || return 1
        cap=$((bytes+1))
        host_cap=$((cap+1))
        # Both guest and host have explicit byte caps; command/capture is bounded.
        # A stat/open race is not syscall-atomic; post-read exact PM and metadata
        # observation is mandatory. No raw installed APK output reaches logs.
        timeout --kill-after=5s 45s "$adb" -s "$serial" exec-out head -c "$cap" "$path" 2>/dev/null |
            head -c "$host_cap" > "$scratch/installed.apk" || return 1
        owned_now && offline && own_scratch && verify_local_pair || return 1
        verify_exact_apk "$scratch/installed.apk" "$expected" "$bytes" || return 1
        cmp -n "$cap" -s -- "$apk" "$scratch/installed.apk" || return 1
        verify_local_pair && verify_exact_apk "$scratch/installed.apk" "$expected" "$bytes" || return 1
        after="$(installed_observation "$pkg" "$bytes")" || return 1
        [[ "$after" == "$before" ]] || return 1
        printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_INSTALLED_SHA256=%s:%s\n' "$pkg" "$expected"
        printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_INSTALLED_BYTES=%s:%s\n' "$pkg" "$bytes"
        own_scratch || return 1
        rm -f -- "$scratch/installed.apk" || return 1
        test ! -e "$scratch/installed.apk" || return 1
        test ! -L "$scratch/installed.apk" || return 1
    done
    for pkg in cn.levanll.stoveside.debug cn.levanll.stoveside.debug.test cn.levanll.stoveside.next cn.levanll.stoveside.next.test cn.levanll.stoveside.next.debug cn.levanll.stoveside.next.debug.test; do
        listed="$(shell pm list packages -u "$pkg")" || return 1
        if grep -Fxq "package:$pkg" <<< "$listed"; then return 1; else
            test "$?" = 1 || return 1
        fi
    done
    [[ -n "$app_uid" && -n "$test_uid" && "$app_uid" != "$test_uid" ]] || return 1
    runner="$(shell pm list instrumentation cn.levanll.stoveside)" || return 1
    [[ "$runner" == "instrumentation:cn.levanll.stoveside.test/androidx.test.runner.AndroidJUnitRunner (target=cn.levanll.stoveside)" ]] || return 1
    owned_now && offline && verify_local_pair || return 1
}
owned_now
offline
install_exact "$app"
install_exact -t "$test_apk"
verify_installed
display_config
owned_now
offline
shell input keyevent KEYCODE_WAKEUP >/dev/null
shell wm dismiss-keyguard >/dev/null
owned_now && offline && display_config
echo FUTURE_CATALOG_ORDER_DEVICE_V4_ADMISSION=passed
case "$CATALOG_ORDER_QA_METHOD" in
  actualRecipeCatalogRoomOrderAndFixtureEvents) ;;
  *) exit 2 ;;
esac
cases=("cn.levanll.stoveside.qa.FutureRecipeCatalogOrderDeviceTest#$CATALOG_ORDER_QA_METHOD")
for test_case in "${cases[@]}"; do
  owned_now
  offline
  verify_local_pair || exit 2
  own_scratch
  IFS='#' read -r test_class method extra <<< "$test_case"
  [[ -n "$test_class" && -n "$method" && -z "$extra" ]]
  echo "FUTURE_CATALOG_ORDER_DEVICE_V4_METHOD_START=$method"
  log="$scratch/$method.log"
  test ! -e "$log" || exit 2
  test ! -L "$log" || exit 2
  set +e
  timeout --kill-after=5s 7m "$adb" -s "$serial" shell am instrument -w -r \
    -e class "$test_class#$method" \
    -e expectedApi 34 -e expectedModel sdk_gphone64_x86_64 -e expectedHardware ranchu \
    -e expectedFingerprint "$fingerprint" -e appBytes "$app_bytes" \
    -e appSha256 "$app_hash" -e testBytes "$test_bytes" -e testSha256 "$test_hash" \
    -e appUid "$app_uid" -e testUid "$test_uid" -e debugCert "$debug_cert" \
    cn.levanll.stoveside.test/androidx.test.runner.AndroidJUnitRunner \
    2>&1 | head -c 65537 > "$log"
  codes=("${PIPESTATUS[@]}")
  set -e
  [[ "$(wc -c < "$log")" -le 65536 ]]
  printf 'FUTURE_CATALOG_ORDER_DEVICE_V4_METHOD_EXIT=%s:%s:%s\n' "$method" "${codes[0]}" "${codes[1]}"
  [[ "${#codes[@]}" == 2 ]]
  python3 - "$log" "$test_class" "$method" "${codes[0]}" "${codes[1]}" <<'PY'
import os, re, sys
from pathlib import Path
file, cls, method, adb_exit, capture_exit = sys.argv[1:]
expected_class="cn.levanll.stoveside.qa.FutureRecipeCatalogOrderDeviceTest"
expected_method="actualRecipeCatalogRoomOrderAndFixtureEvents"
assert cls==expected_class and method==expected_method==os.environ.get("CATALOG_ORDER_QA_METHOD")
expected=["IDENTITY","FRESH_DB","SYNTHETIC_LITERAL_ROWS","ACTUAL_ROOM_RECENT","ANDROID_BOUND_FALLBACK","NORMAL_CONFIG_400DP_100PCT","EN_PREF_SETUP","EN_RECENT","EN_NAME","EN_DUPLICATE_FILTER","EN_LITERAL_SEARCHES","EN_NO_MATCH_CLEAR","EN_RECENT_RETURN","EN_INVARIANTS","ZH_PREF_SETUP","ZH_RECENT","ZH_NAME","ZH_DUPLICATE_FILTER","ZH_LITERAL_SEARCHES","ZH_NO_MATCH_CLEAR","ZH_RECENT_RETURN","ZH_INVARIANTS","TERMINAL_NO_TIMER_EFFECTS","METHOD_COMPLETE"]

class Gate(RuntimeError): pass

def parse(lines, command_exit, stream_exit, emit):
    bundle={}; state="before"; markers=[]; sequence=[]; results=[]
    stack_lines=[]; collecting_stack=False
    result_stream=False
    click_prefix="java.lang.IllegalStateException: CATALOG_CLICK_DIAG_V3:"
    def failure_receipt(code):
        # Fixed status/marker and structural exception type/fixture line only.
        if not emit: return
        if code not in ("-1","-2","-3","-4","-5","ABORT","MALFORMED","PROCESS_EXIT"):
            code="OTHER"
        stack=bundle.get("stack","")
        kind=re.match(r"([A-Za-z_$][A-Za-z0-9_.$]{0,159}(?:Exception|Error|Failure))(?::|$)",stack)
        frame=re.compile(r"^\s*at cn\.levanll\.stoveside\.qa\.FutureRecipeCatalogOrderDeviceTest(?:[.$][A-Za-z0-9_$]+)+\(FutureRecipeCatalogOrderDeviceTest\.kt:([1-9][0-9]{0,4})\)\s*$")
        direct=re.compile(r"^\s*at "+re.escape(expected_class+"."+expected_method)+r"\(FutureRecipeCatalogOrderDeviceTest\.kt:([1-9][0-9]{0,4})\)\s*$")
        f=next((m for line in stack_lines[1:] if (m:=frame.fullmatch(line))),None)
        d=next((m for line in stack_lines[1:] if (m:=direct.fullmatch(line))),None)
        print("FUTURE_CATALOG_ORDER_DEVICE_V4_FAILURE_RECEIPT="+method+":"+code+":"+state+":"+
            (markers[-1] if markers else "NONE")+":"+(kind.group(1) if kind else "UNKNOWN")+":"+
            (f.group(1) if f else "UNKNOWN")+":"+(d.group(1) if d else "UNKNOWN"),flush=True)
    def require(condition, code="MALFORMED"):
        if not condition:
            failure_receipt(code)
            raise Gate(code)
    contradictions=("process crashed","test run failed","instrumentation_failed:",
        "instrumentation_aborted:","failures!!!","skipped","ignored",
        "instrumentation_result: shortmsg=","instrumentation_result: longmsg=")
    required_keys={"class","test","numtests","current","id"}
    for line in lines:
        # Before any routing, including status/result keys and continuations:
        # a contradiction cannot be hidden in an otherwise accepted prefix.
        folded=line.casefold()
        require(not any(token in folded for token in contradictions),"ABORT")
        if "CATALOG_CLICK_DIAG_V3:" in line:
            require(line.startswith("INSTRUMENTATION_STATUS: stack="+click_prefix))
        if line.startswith("INSTRUMENTATION_STATUS: "):
            require(not result_stream and state!="passed")
            key,sep,value=line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
            require(bool(sep and key not in bundle))
            bundle[key]=value
            collecting_stack=key=="stack"
            if collecting_stack: stack_lines=[value]
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            collecting_stack=False
            code=line.removeprefix("INSTRUMENTATION_STATUS_CODE: ")
            require(not result_stream)
            if code=="2":
                require(state=="running" and set(bundle)=={"future_catalog_order"})
                marker=bundle["future_catalog_order"]
                require(len(markers)<len(expected) and marker==expected[len(markers)])
                markers.append(marker); sequence.append("marker:"+marker)
                if emit: print("FUTURE_CATALOG_ORDER_DEVICE_V4_STAGE="+method+":"+marker,flush=True)
            elif code in ("1","0"):
                require(required_keys<=set(bundle)<=required_keys|{"stream"} and
                    (bundle["class"],bundle["test"],bundle["numtests"],bundle["current"],bundle["id"])==
                    (cls,method,"1","1","AndroidJUnitRunner"))
                if code=="1":
                    require(state=="before"); state="running"
                else:
                    require(state=="running" and markers==expected); state="passed"
                sequence.append("status:"+code)
            else:
                require(False,code)
            bundle={}; stack_lines=[]
        elif line.startswith("INSTRUMENTATION_RESULT: "):
            # The only admitted terminal result key is one direct stdout stream,
            # after the exact test end status and before actual OK/result code.
            require(state=="passed" and not bundle and not result_stream and
                line=="INSTRUMENTATION_RESULT: stream=")
            result_stream=True; sequence.append("stream")
        elif line.startswith("INSTRUMENTATION_CODE: "):
            require(result_stream and sequence[-1:]==["ok"] and not results)
            results.append(line.removeprefix("INSTRUMENTATION_CODE: "))
            sequence.append("result:"+results[-1])
        elif line=="OK (1 test)":
            require(result_stream and state=="passed" and sequence[-1:]==["stream"])
            sequence.append("ok")
        elif collecting_stack: stack_lines.append(line)
        elif line.startswith("INSTRUMENTATION_"):
            require(False)
        elif result_stream and results and line.strip():
            require(False)
    require(not bundle and state=="passed" and result_stream and results==["-1"] and
        sequence==["status:1"]+["marker:"+x for x in expected]+["status:0","stream","ok","result:-1"])
    require(lines.count("OK (1 test)")==1)
    require(command_exit=="0" and stream_exit=="0","PROCESS_EXIT")

def catalog_failure_category(lines, command_exit, stream_exit):
    # Separate diagnostic-only evidence decoder. Never used to admit success.
    # The raw input is already strictly UTF-8, NUL-free and <=64 KiB.
    # Only an actual complete selected-test -2 bundle owns a stack; repeated
    # copies in JUnit stream/terminal text cannot supply the category.
    class Refused(Exception): pass
    def insist(condition):
        if not condition: raise Refused()
    identity={"class":cls,"test":method,"numtests":"1","current":"1","id":"AndroidJUnitRunner"}
    prefix="java.lang.IllegalStateException: CATALOG_CLICK_DIAG_V3:"
    token="CATALOG_CLICK_DIAG_V3:"
    bad=("process crashed","test run failed","instrumentation_failed:",
         "instrumentation_aborted:","skipped","ignored",
         "instrumentation_result: shortmsg=","instrumentation_result: longmsg=")
    def category(text):
        insist(text.startswith(prefix))
        match=re.fullmatch(r"(RECENT|NAME):(END_CHAIN|DEPTH_BOUND):([NC]{1,5})",
                           text.removeprefix(prefix))
        insist(match is not None and (match[2]!="DEPTH_BOUND" or len(match[3])==5))
        return ":".join(match.groups())
    # Current exact pinned fixture's direct call sites, not historical V2 lines.
    # Kotlin-generated lambda / default bridge frames may occur between these.
    def exact_fixture_frames(rows, diagnostic):
        frame=re.compile(r"^\s*at "+re.escape(cls)+
                         r"\.(clickNode|exactFrame|waitFrame|await|localeVisit|"+
                         re.escape(method)+r")\(FutureRecipeCatalogOrderDeviceTest\.kt:([1-9][0-9]{0,4})\)\s*$")
        found=[(m[1],int(m[2])) for row in rows if (m:=frame.fullmatch(row))]
        target=463 if diagnostic.startswith("RECENT:") else 464
        insist(found and found[0]==("clickNode",445) and
               found[1:2]==[("exactFrame",target)] and
               found[-2:]==[("localeVisit",552),(method,604)] and
               len(found)==6 and found[2]==("await",79) and
               found[3]==("waitFrame",505))
        insist(rows and frame.fullmatch(rows[0]) is not None)
        return found
    try:
        insist(command_exit=="0" and stream_exit=="0")
        state="before"; bundle={}; field=None; markers=[]; stack=[]; copies=[]
        authority=None; authority_rows=None; duplicate_rows=[]; terminal_failures=0; terminal_counts=0
        terminal_step=0
        duplicate_frames=None
        def finish_copy():
            nonlocal duplicate_frames
            if duplicate_frames is not None:
                exact_fixture_frames(duplicate_frames[1],duplicate_frames[0])
                duplicate_rows.append((duplicate_frames[2],duplicate_frames[1]))
                duplicate_frames=None
        def copy_if_present(text):
            nonlocal duplicate_frames
            if token in text:
                # A complete duplicate is not authoritative; its pinned fixture
                # frames must agree, not merely its diagnostic message.
                finish_copy()
                insist(state=="terminal" or (state=="running" and markers==expected[:5]))
                duplicate_frames=(category(text.strip()),[],state)
                copies.append(duplicate_frames[0])
            elif duplicate_frames is not None:
                if re.match(r"^\s*at ",text):
                    duplicate_frames[1].append(text)
                else:
                    finish_copy()
        for line in lines:
            folded=line.casefold()
            insist(not any(x in folded for x in bad))
            # Inspect summary-shaped tokens before routing *all* lines,
            # including structured field values and arbitrary continuations.
            # A success summary anywhere contradicts the selected -2.
            # Failure/count summaries count only as direct canonical terminal
            # lines, exactly once each; stream copies never count.
            if re.search(r"ok\s*\(",line,re.I):
                raise Refused()
            if re.search(r"failures\s*!+",line,re.I):
                insist(state=="terminal" and line=="FAILURES!!!" and terminal_failures==terminal_counts==0)
                if duplicate_frames is not None:
                    finish_copy()
                insist(terminal_step==4)
                terminal_failures=1
                continue
            if re.search(r"tests\s+run|(?:failures|errors|skips)\s*:",line,re.I):
                insist(state=="terminal" and terminal_failures==1 and terminal_counts==0 and
                       re.fullmatch(r"Tests run: 1, {1,2}Failures: 1",line))
                terminal_counts=1
                continue
            if duplicate_frames is not None and (line.startswith("INSTRUMENTATION_") or line=="FAILURES!!!"):
                finish_copy()
            if line.startswith("INSTRUMENTATION_STATUS: "):
                insist(state in ("before","running"))
                key,sep,value=line.removeprefix("INSTRUMENTATION_STATUS: ").partition("=")
                insist(sep and key in set(identity)|{"future_catalog_order","stack","stream"} and key not in bundle)
                bundle[key]=value; field=key
                if key=="stack":
                    insist(state=="running" and markers==expected[:5])
                    stack=[value]
                elif key=="stream":
                    insist(not value.strip() or token in value)
                    copy_if_present(value)
                else:
                    insist(token not in value)
            elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
                code=line.removeprefix("INSTRUMENTATION_STATUS_CODE: ")
                insist(state in ("before","running"))
                if code=="1":
                    insist(not copies and state=="before" and set(identity)<=set(bundle)<=set(identity)|{"stream"} and
                           all(bundle[k]==v for k,v in identity.items()))
                    state="running"
                elif code=="2":
                    insist(state=="running" and set(bundle)=={"future_catalog_order"} and
                           len(markers)<5 and bundle["future_catalog_order"]==expected[len(markers)])
                    markers.append(bundle["future_catalog_order"])
                elif code=="-2":
                    insist(state=="running" and authority is None and markers==expected[:5] and
                           set(identity)|{"stack"}<=set(bundle)<=set(identity)|{"stack","stream"} and
                           all(bundle[k]==v for k,v in identity.items()))
                    insist(stack and stack[0]==bundle["stack"])
                    authority=category(stack[0])
                    exact_fixture_frames(stack[1:],authority)
                    authority_rows=[row.strip() for row in stack[1:] if re.match(r"^\s*at ",row)]
                    state="failed"
                else: raise Refused()
                bundle={}; field=None; stack=[]
            elif line.startswith("INSTRUMENTATION_RESULT: "):
                insist(state=="failed" and not bundle and line=="INSTRUMENTATION_RESULT: stream=")
                state="terminal"; field=None
            elif line.startswith("INSTRUMENTATION_CODE: "):
                insist(state=="terminal" and terminal_failures==terminal_counts==1 and
                       line=="INSTRUMENTATION_CODE: -1")
                state="done"
            elif line.startswith("INSTRUMENTATION_"):
                raise Refused()
            elif state=="terminal":
                if not line.strip():
                    copy_if_present(line)
                    continue
                insist(terminal_failures==terminal_counts==0)
                if terminal_step==0:
                    insist(re.fullmatch(r"Time: [0-9]+(?:[.,][0-9]+)?",line))
                    terminal_step=1
                elif terminal_step==1:
                    insist(line=="There was 1 failure:")
                    terminal_step=2
                elif terminal_step==2:
                    insist(line=="1) "+method+"("+cls+")")
                    terminal_step=3
                elif terminal_step==3:
                    insist(category(line)==authority)
                    copy_if_present(line); terminal_step=4
                else:
                    insist(duplicate_frames is not None and
                           (re.match(r"^\s*at ",line) or re.fullmatch(r"\s*\.\.\. [0-9]+ (?:trimmed|more)",line)))
                    copy_if_present(line)

            elif field=="stack":
                insist(token not in line)
                insist(not line.strip() or re.match(r"^\s*at ",line) or re.fullmatch(r"\s*\.\.\. [0-9]+ (?:trimmed|more)",line))
                stack.append(line)
            elif field=="stream":
                insist(not line.strip() or token in line or
                       (state=="before" and line==cls+":") or
                       (state=="running" and line=="Error in "+method+"("+cls+"):") or
                       (duplicate_frames is not None and (re.match(r"^\s*at ",line) or
                        re.fullmatch(r"\s*\.\.\. [0-9]+ (?:trimmed|more)",line))))
                copy_if_present(line)
            else:
                insist(not line.strip())
        insist(duplicate_frames is None)
        insist(state=="done" and not bundle and authority is not None and
               all(copy==authority for copy in copies))
        # Runner status stream is the same trace; terminal JUnit may trim a
        # runner-only tail, never the fixture prefix through selected method.
        direct_tail="at "+cls+"."+method+"(FutureRecipeCatalogOrderDeviceTest.kt:604)"
        insist(authority_rows is not None and authority_rows.count(direct_tail)==1)
        for owner, rows in duplicate_rows:
            normalized=[row.strip() for row in rows]
            insist(normalized.count(direct_tail)==1)
            if owner=="running": insist(normalized==authority_rows)
            else: insist(normalized[:normalized.index(direct_tail)+1]==authority_rows[:authority_rows.index(direct_tail)+1])
        return authority
    except Refused:
        return None


def parser_fixtures():
    # Exact in-memory test protocol only; no fabricated actual stage output.
    fields=["INSTRUMENTATION_STATUS: class="+cls,"INSTRUMENTATION_STATUS: test="+method,
        "INSTRUMENTATION_STATUS: numtests=1","INSTRUMENTATION_STATUS: current=1",
        "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner","INSTRUMENTATION_STATUS: stream="]
    good=fields+["INSTRUMENTATION_STATUS_CODE: 1"]
    for marker in expected:
        good+=["INSTRUMENTATION_STATUS: future_catalog_order="+marker,"INSTRUMENTATION_STATUS_CODE: 2"]
    good+=fields+["INSTRUMENTATION_STATUS_CODE: 0","INSTRUMENTATION_RESULT: stream=",
                  "","Time: 1.234","","OK (1 test)","","INSTRUMENTATION_CODE: -1"]
    parse(good,"0","0",False)
    def changed(old,new):
        result=list(good); result[result.index(old)]=new; return result
    # A valid-looking complete sequence with a contradiction anywhere is HOLD.
    negatives=[
        good+["PrOcEsS CrAsHeD"], good[:3]+["TeSt RuN FaIlEd"]+good[3:],
        changed("INSTRUMENTATION_STATUS: stream=","INSTRUMENTATION_STATUS: stream=Process crashed"),
        changed("INSTRUMENTATION_RESULT: stream=","INSTRUMENTATION_RESULT: stream=Test run failed"),
        changed("INSTRUMENTATION_STATUS: id=AndroidJUnitRunner","INSTRUMENTATION_STATUS: id=Other"),
        [x for x in good if x!="INSTRUMENTATION_RESULT: stream="],
        changed("Time: 1.234","INSTRUMENTATION_RESULT: stream="),
        changed("Time: 1.234","INSTRUMENTATION_RESULT: id=AndroidJUnitRunner"),
        changed("INSTRUMENTATION_STATUS: future_catalog_order="+expected[1],"INSTRUMENTATION_STATUS: future_catalog_order="+expected[0]),
        changed("INSTRUMENTATION_STATUS_CODE: 0","INSTRUMENTATION_STATUS_CODE: -3"),
        changed("OK (1 test)","OK (2 tests)"), good[:-1],
        changed("INSTRUMENTATION_CODE: -1","INSTRUMENTATION_CODE: 0"),
    ]
    for transcript in negatives:
        try: parse(transcript,"0","0",False)
        except Gate: continue
        raise RuntimeError("NEGATIVE_PARSER_FIXTURE_ACCEPTED")
    for exits in (("124","0"),("0","1")):
        try: parse(good,*exits,False)
        except Gate: continue
        raise RuntimeError("NONZERO_PARSER_FIXTURE_ACCEPTED")
    # Complete authoritative status plus terminal failure count. Matching
    # duplicates carry exact fixture-frame identity; none can supply authority.
    import itertools
    first_five=fields+["INSTRUMENTATION_STATUS_CODE: 1"]
    for marker in expected[:5]:
        first_five+=["INSTRUMENTATION_STATUS: future_catalog_order="+marker,"INSTRUMENTATION_STATUS_CODE: 2"]
    prefix="java.lang.IllegalStateException: CATALOG_CLICK_DIAG_V3:"
    stack_key="INSTRUMENTATION_STATUS: stack="
    def actual_failure(diag,duplicate=True):
        target="463" if diag.startswith("RECENT:") else "464"
        frames=["\tat "+cls+".clickNode(FutureRecipeCatalogOrderDeviceTest.kt:445)",
                "\tat "+cls+".exactFrame(FutureRecipeCatalogOrderDeviceTest.kt:"+target+")",
                "\tat "+cls+".await(FutureRecipeCatalogOrderDeviceTest.kt:79)",
                "\tat "+cls+".waitFrame(FutureRecipeCatalogOrderDeviceTest.kt:505)",
                "\tat "+cls+".localeVisit(FutureRecipeCatalogOrderDeviceTest.kt:552)",
                "\tat "+cls+"."+method+"(FutureRecipeCatalogOrderDeviceTest.kt:604)"]
        copy=[prefix+diag,*frames] if duplicate else []
        return first_five+fields[:1]+fields[2:5]+[stack_key+prefix+diag,*frames,
            "INSTRUMENTATION_STATUS: stream=",*copy,fields[1],"INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_RESULT: stream=","","Time: 1.234","There was 1 failure:",
            "1) "+method+"("+cls+")",prefix+diag,*frames,"","FAILURES!!!","Tests run: 1,  Failures: 1","","INSTRUMENTATION_CODE: -1"]
    def reject_acceptance(transcript):
        try: parse(transcript,"0","0",False)
        except Gate: return
        raise RuntimeError("DIAGNOSTIC_FAILURE_ACCEPTED")
    def replace_first(seq,old,new):
        seq=list(seq);seq[seq.index(old)]=new;return seq
    for target in ("RECENT","NAME"):
        for end in ("END_CHAIN","DEPTH_BOUND"):
            for length in (range(1,6) if end=="END_CHAIN" else (5,)):
                for mask in itertools.product("NC",repeat=length):
                    diag=target+":"+end+":"+"".join(mask)
                    for duplicate in (False,True):
                        transcript=actual_failure(diag,duplicate)
                        reject_acceptance(transcript)
                        assert catalog_failure_category(transcript,"0","0")==diag
    valid=actual_failure("RECENT:END_CHAIN:NC")
    authoritative=stack_key+prefix+"RECENT:END_CHAIN:NC"
    bad=[
        replace_first(valid,authoritative,stack_key+prefix+"OTHER:END_CHAIN:N"),
        replace_first(valid,authoritative,stack_key+prefix+"RECENT:END_CHAIN:"),
        replace_first(valid,authoritative,stack_key+prefix+"RECENT:END_CHAIN:NNNNNN"),
        replace_first(valid,authoritative,stack_key+prefix+"NAME:DEPTH_BOUND:NC"),
        replace_first(valid,authoritative,stack_key+prefix+"NAME:END_CHAIN:N:EXTRA"),
        replace_first(valid,authoritative,stack_key+prefix+"RECENT:END_CHAIN:X"),
        replace_first(valid,authoritative,"INSTRUMENTATION_STATUS: stream="+prefix+"RECENT:END_CHAIN:NC"),
        valid[:valid.index(authoritative)]+[authoritative]+valid[valid.index(authoritative):],
        replace_first(valid,prefix+"RECENT:END_CHAIN:NC",prefix+"RECENT:END_CHAIN:NN"),
        replace_first(valid,"INSTRUMENTATION_STATUS_CODE: -2","INSTRUMENTATION_STATUS_CODE: -3"),
        replace_first(valid,"INSTRUMENTATION_STATUS: test="+method,"INSTRUMENTATION_STATUS: test=Other"),
        replace_first(valid,"INSTRUMENTATION_STATUS: numtests=1","INSTRUMENTATION_STATUS: numtests=2"),
        replace_first(valid,"INSTRUMENTATION_STATUS: current=1","INSTRUMENTATION_STATUS: current=2"),
        replace_first(valid,"INSTRUMENTATION_STATUS: id=AndroidJUnitRunner","INSTRUMENTATION_STATUS: id=Other"),
        replace_first(valid,"INSTRUMENTATION_STATUS: future_catalog_order="+expected[1],
                      "INSTRUMENTATION_STATUS: future_catalog_order="+expected[0]),
        replace_first(valid,"\tat "+cls+".clickNode(FutureRecipeCatalogOrderDeviceTest.kt:445)",
                      "\tat "+cls+".clickNode(FutureRecipeCatalogOrderDeviceTest.kt:432)"),
        replace_first(valid,"\tat "+cls+".exactFrame(FutureRecipeCatalogOrderDeviceTest.kt:463)",
                      "\tat "+cls+".exactFrame(FutureRecipeCatalogOrderDeviceTest.kt:464)"),
        replace_first(valid,"\tat "+cls+"."+method+"(FutureRecipeCatalogOrderDeviceTest.kt:604)",
                      "\tat "+cls+".other(FutureRecipeCatalogOrderDeviceTest.kt:604)"),
        replace_first(valid,"FAILURES!!!","OK (1 test)"),
        replace_first(valid,"Tests run: 1,  Failures: 1","Tests run: 1,  Failures: 0"),
        replace_first(valid,"INSTRUMENTATION_RESULT: stream=","INSTRUMENTATION_RESULT: shortMsg=Process crashed"),
        valid+["Process crashed"], valid+["ignored"], valid+["skipped"],
        valid[:-1], valid+["INSTRUMENTATION_CODE: -1"], valid+["FAILURES!!!"],
        valid[:valid.index("INSTRUMENTATION_STATUS_CODE: -2")+1],
        valid[:valid.index("INSTRUMENTATION_STATUS_CODE: -2")]+["INSTRUMENTATION_STATUS_CODE: -2"]+valid[valid.index("INSTRUMENTATION_STATUS_CODE: -2"):],
        replace_first(valid,"There was 1 failure:","There were 2 failures:"),
        replace_first(valid,"1) "+method+"("+cls+")","1) wrong("+cls+")"),
    ]
    stream_index=valid.index("INSTRUMENTATION_STATUS: stream=",valid.index(authoritative))
    result_index=valid.index("INSTRUMENTATION_RESULT: stream=")
    for summary in ("OK (1 test)","Tests run: 2, Failures: 0","FAILURES!!!",
                    "oK( 1 test )","Tests   RUN : 2, failures: 0","Failures ! ! !",
                    "prefix OK (1 test) suffix","prefix Tests run: 1, Failures: 1",
                    "prefix FAILURES!!! suffix","Tests run: 1, Failures: 1",
                    "FAILURES: 0","Tests run","failures!!!","prefixOK (1 test)",
                    "prefixFAILURES!!!","prefixTests run: 2, Failures: 0","Errors: 1","Skips: 1"):
        bad.append(valid[:stream_index]+["INSTRUMENTATION_STATUS: stream="+summary]+valid[stream_index+1:])
        bad.append(valid[:stream_index+1]+[summary]+valid[stream_index+1:])
        bad.append(valid[:result_index+1]+[summary]+valid[result_index+1:])
    # A same category but wrong direct fixture frame in either copy is not matching.
    for begin in (stream_index,result_index):
        idx=valid.index("\tat "+cls+".clickNode(FutureRecipeCatalogOrderDeviceTest.kt:445)",begin)
        changed=list(valid); changed[idx]="\tat "+cls+".clickNode(FutureRecipeCatalogOrderDeviceTest.kt:432)"
        bad.append(changed)
        bad.append(valid[:idx]+valid[idx+1:])
    for transcript in bad:
        reject_acceptance(transcript)
        assert catalog_failure_category(transcript,"0","0") is None
    assert catalog_failure_category(good,"0","0") is None
    assert catalog_failure_category(valid,"124","0") is None
    assert catalog_failure_category(valid,"0","1") is None
    print("FUTURE_CATALOG_ORDER_DEVICE_V4_PARSER_FIXTURES=PASS",flush=True)

parser_fixtures()
path=Path(file)
assert path.is_file() and not path.is_symlink() and 0<path.stat().st_size<=65536
with path.open("rb") as f: raw=f.read(65537)
assert len(raw)<=65536 and b"\0" not in raw
lines=raw.decode("utf-8",errors="strict").splitlines()
try: parse(lines,adb_exit,capture_exit,True)
except Gate:
    try:
        diagnostic=catalog_failure_category(lines,adb_exit,capture_exit)
    except Exception:
        diagnostic=None
    if diagnostic is not None:
        print("FUTURE_CATALOG_ORDER_DEVICE_V4_CLICK_DIAGNOSTIC_COMPLETE_BUNDLE="+method+":"+diagnostic,flush=True)
    raise SystemExit("Exact instrumentation acceptance refused")
print("FUTURE_CATALOG_ORDER_DEVICE_V4_RUNNER="+method+":id-AndroidJUnitRunner,status1,status0,current1,numtests1,direct-stream,OK1,code-1,zero-skips")
print("FUTURE_CATALOG_ORDER_DEVICE_V4_METHOD_PASS="+method)

PY
[[ "${codes[0]}" == 0 && "${codes[1]}" == 0 ]]
done
owned_now
offline
verify_installed
owned_now
offline
display_config
echo FUTURE_CATALOG_ORDER_DEVICE_V4_TERMINAL_IDENTITY_OFFLINE=passed
echo "FUTURE_CATALOG_ORDER_DEVICE_V4_ACCEPTANCE=passed (1 exact fresh shard):$CATALOG_ORDER_QA_METHOD"
