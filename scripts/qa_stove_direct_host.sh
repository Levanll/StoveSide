#!/usr/bin/env bash
# Source-only template. Inputs are already staged on an authorized private
# hosted runner; no signing keys, no user data, no network candidate transfer.
set -euo pipefail
[[ $# == 3 && "${GITHUB_RUN_ATTEMPT:-}" == 1 && "${RUNNER_ENVIRONMENT:-}" == github-hosted && "${RUNNER_OS:-}" == Linux ]]
old_apk="$1"; candidate_apk="$2"; fixture_manifest="$3"
for input in "$old_apk" "$candidate_apk" "$fixture_manifest"; do
  test -f "$input" && test ! -L "$input" || exit 1
done
old_apk="$(realpath -e -- "$old_apk")"
candidate_apk="$(realpath -e -- "$candidate_apk")"
fixture_manifest="$(realpath -e -- "$fixture_manifest")"
script_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK is unavailable}}"
aapt="$sdk_root/build-tools/34.0.0/aapt"
analyzer="$sdk_root/cmdline-tools/latest/bin/apkanalyzer"
signer="$sdk_root/build-tools/34.0.0/apksigner"
for tool in "$aapt" "$analyzer" "$signer"; do test -x "$tool"; done
readonly old_apk candidate_apk fixture_manifest script_dir aapt analyzer signer
# Mandatory exact-signature preflight BEFORE SDK installs or any ADB mutation.
python3 "$script_dir/qa_stove_direct_guest.py" --preflight --old-apk "$old_apk" --candidate-apk "$candidate_apk" --fixture "$fixture_manifest" --aapt "$aapt" --analyzer "$analyzer" --signer "$signer"

set -euo pipefail
sdk_root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK is unavailable}}"
sdkmanager=""
for d in "$sdk_root/cmdline-tools/latest/bin" "$sdk_root/cmdline-tools/12.0/bin" "$sdk_root/tools/bin"; do
  if [[ -x "$d/sdkmanager" && -x "$d/avdmanager" ]]; then sdkmanager="$d/sdkmanager"; break; fi
done
if [[ -z "$sdkmanager" ]]; then echo ANDROID_CMDLINE_TOOLS_MISSING; exit 1; fi
export PATH="$(dirname -- "$sdkmanager"):$PATH"
# Public official repository metadata, pinned known stable image.
if timeout 30s curl --max-filesize 4194304 --proto '=https' --proto-redir '=https' -fsSL https://dl.google.com/android/repository/sys-img/android/sys-img2-1.xml | python3 -c 'import sys,xml.etree.ElementTree as E;r=E.fromstring(sys.stdin.buffer.read());p=[n for n in r.iter("remotePackage") if n.attrib.get("path")=="system-images;android-34;default;x86_64"];assert len(p)==1;p=p[0];assert p.findtext("revision/major")=="4";assert p.find("channelRef").attrib["ref"]=="channel-0";assert p.findtext("archives/archive/complete/url")=="x86_64-34_r04.zip" and p.findtext("archives/archive/complete/size")=="720747116" and p.findtext("archives/archive/complete/checksum")=="5f6a249f9bc3b1b4c459b13ce2eb646c9680bed1"' ; then
  echo STOVE_DIRECT_UPGRADE_REPOSITORY_REV4=PASS
else
  echo STOVE_DIRECT_UPGRADE_REPOSITORY_REV4=HOLD
  exit 2
fi
if timeout 8m "$sdkmanager" --sdk_root="$sdk_root" --install emulator platform-tools 'system-images;android-34;default;x86_64' </dev/null; then
  echo STOVE_DIRECT_UPGRADE_SDKMANAGER_EXIT=0
else
  rc=$?
  printf 'STOVE_DIRECT_UPGRADE_SDKMANAGER_EXIT=%s\n' "$rc"
  exit "$rc"
fi
image="$sdk_root/system-images/android-34/default/x86_64"
# Official r04 archive embedded source.properties is literally revision2;
# installed SDK package-manager generated package.xml must be rev4.
# Require both independent identities, not an either-revision fallback.
python3 - "$image" <<'PY'
import hashlib, pathlib, stat, sys, xml.etree.ElementTree as E
stage="IMAGE_DIRECTORY"
def receipt(name): print("STOVE_DIRECT_UPGRADE_"+name+"=PASS",flush=True)
def need(ok):
    if not ok: raise ValueError("image gate")
def file(name,cap=None):
    p=image/name
    st=p.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_size>0 and p.resolve().parent==image.resolve())
    if cap is None:return None
    need(st.st_size<=cap)
    with p.open("rb") as f:b=f.read(cap+1)
    need(len(b)==st.st_size and len(b)<=cap)
    return b
def local(tag):return tag.rsplit("}",1)[-1]
def direct(e,name):
    found=[x for x in e if local(x.tag)==name]
    need(len(found)==1)
    return found[0]
try:
    image=pathlib.Path(sys.argv[1])
    need(stat.S_ISDIR(image.lstat().st_mode) and image.name=="x86_64" and image.parent.name=="default")
    receipt(stage)
    stage="SOURCE_PROPERTIES_FILE"
    props=file("source.properties",4096)
    receipt(stage)
    stage="PACKAGE_XML_FILE"
    package=file("package.xml",65536)
    receipt(stage)
    stage="SYSTEM_IMG_FILE"
    file("system.img")
    receipt(stage)
    stage="EMBEDDED_PROPERTIES"
    # Independently observed official zip central entry, exact SHA256.
    need(len(props)==319 and hashlib.sha256(props).hexdigest()=="6190262d3fc559151f9bb28977c4e69166e60ad6f10935b03d7296fc36af5d65")
    values={}
    for line in props.decode("ascii").splitlines():
        k,sep,v=line.partition("=")
        need(sep=="=" and k not in values)
        values[k]=v
    need(values=={"Pkg.Desc":"Android SDK System Image","Pkg.UserSrc":"false","Pkg.Revision":"2",
         "Pkg.Dependencies":"emulator#29.1.11","AndroidVersion.ApiLevel":"34",
         "AndroidVersion.ExtensionLevel":"7","AndroidVersion.IsBaseSdk":"true",
         "SystemImage.Abi":"x86_64","SystemImage.GpuSupport":"true",
         "SystemImage.TagId":"default","SystemImage.TagDisplay":"Default Android System Image"})
    receipt(stage)
    stage="SDK_PACKAGE_XML"
    root=E.fromstring(package)
    p=direct(root,"localPackage")
    need(p.attrib.get("path")=="system-images;android-34;default;x86_64")
    revision=direct(p,"revision")
    need(direct(revision,"major").text=="4")
    rest=[(local(x.tag),x.text) for x in revision if local(x.tag)!="major"]
    need(len({k for k,v in rest})==len(rest) and all(k in ("minor","micro") and v=="0" for k,v in rest))
    receipt(stage)
except Exception:
    print("STOVE_DIRECT_UPGRADE_"+stage+"=HOLD",flush=True)
    sys.exit(2)
PY
echo STOVE_DIRECT_UPGRADE_OFFICIAL_IMAGE_PIN=PASS

set -euo pipefail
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
name="github_stove_direct_upgrade_${GITHUB_RUN_ID}_${GITHUB_RUN_ATTEMPT}"
proc_identity() {
  awk '{print $22}' "/proc/$proc/stat" 2>/dev/null
}
same_process() {
  [[ -n "$proc" && -n "$identity" && "$(proc_identity)" == "$identity" ]]
}
own_scratch() {
  [[ -d "$scratch" && ! -L "$scratch" &&
     "$(realpath -e -- "$scratch")" == "$scratch" &&
     "$(dirname -- "$scratch")" == "$runner_temp" &&
     "$(basename -- "$scratch")" == stove-original-room.* &&
     "$(stat -c "%d:%i" -- "$scratch")" == "$scratch_id" ]]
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
    echo STOVE_DIRECT_UPGRADE_CLEANUP=passed
  else
    diagnostic CLEANUP NO
    echo STOVE_DIRECT_UPGRADE_CLEANUP=HOLD
    status=1
  fi
  if [[ "$status" == 0 && "$clean" == true ]]; then
    diagnostic FINAL_GATE YES
    echo STOVE_DIRECT_UPGRADE_FINAL_GATE=passed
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
echo STOVE_DIRECT_UPGRADE_STAGE=ADB_PREEXISTING_EMPTY
preexisting="$(timeout 15s "$adb" devices | tr -d '\r')" || exit 2
[[ "$preexisting" == "List of devices attached" ]]
echo STOVE_DIRECT_UPGRADE_ADB_PREEXISTING_EMPTY=PASS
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
  printf 'STOVE_DIRECT_UPGRADE_HOST_MEMORY_KIB=%s;%s\n' "$host_total" "$host_available"
  (( host_available >= 6*1024*1024 )) || { echo STOVE_DIRECT_UPGRADE_SAF_HOST_MEMORY=HOLD; exit 2; }
  echo STOVE_DIRECT_UPGRADE_SAF_HOST_MEMORY=PASS
  memory_args=(-memory 3072)
  echo STOVE_DIRECT_UPGRADE_AVD_MEMORY_REQUEST_MB=3072
else
  echo STOVE_DIRECT_UPGRADE_AVD_MEMORY_REQUEST_MB=UNCHANGED_DEFAULT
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
echo STOVE_DIRECT_UPGRADE_STAGE=ADB_EXACT_OWNED_SERIAL
admitted_devices="$(timeout 15s "$adb" devices | tr -d '\r')" || exit 2
[[ "$admitted_devices" == "List of devices attached"$'\n'"$serial"$'\t'device ]]
echo STOVE_DIRECT_UPGRADE_ADB_EXACT_OWNED_SERIAL=PASS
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
  echo STOVE_DIRECT_UPGRADE_EXACT_AOSP_BOOT=COMMAND_HOLD
  exit 2
fi
if [[ "$api" != 34 || "$hardware" != ranchu || "$model" != "$expected_model" ||
      "$fingerprint" != "$expected_fingerprint" || "$system_fingerprint" != "$expected_fingerprint" ||
      "$build_type" != userdebug || "$abi" != x86_64 ]]; then
  echo STOVE_DIRECT_UPGRADE_EXACT_AOSP_BOOT=IDENTITY_HOLD
  exit 2
fi
readonly model fingerprint hardware api system_fingerprint build_type abi
printf 'QA_ANDROID_API=%s\nQA_ANDROID_HARDWARE=%s\nQA_ANDROID_MODEL=%s\nQA_ANDROID_FINGERPRINT=%s\n' "$api" "$hardware" "$model" "$fingerprint"
echo STOVE_DIRECT_UPGRADE_EXACT_AOSP_BOOT=PASS
echo ANDROID_API34_BOOT=passed

stage() { printf 'STOVE_DIRECT_UPGRADE_PREFLIGHT=%s\n' "$1"; }
shell() { timeout 20s "$adb" -s "$serial" shell "$@" 2>/dev/null | tr -d '\r'; }
owned_now() {
    local found
    [[ "$owned" == true ]] && same_process || return 1
    found="$(timeout 8s "$adb" -s "$serial" emu avd name | tr -d '\r')" || return 1
    [[ "$found" == "$name"$'\nOK' ]] || return 1
    found="$(timeout 10s "$adb" devices | tr -d '\r')" || return 1
    [[ "$(printf '%s\n' "$found" | head -n1)" == 'List of devices attached' ]] || return 1
    [[ "$(printf '%s\n' "$found" | sed '1d;/^[[:space:]]*$/d')" == "$serial"$'\t'device ]] || return 1
    [[ "$(shell getprop sys.boot_completed)" == 1 && "$(shell getprop ro.build.version.sdk)" == 34 ]] || return 1
    [[ "$(shell getprop ro.hardware)" == ranchu && "$(shell getprop ro.product.model)" == "$model" ]] || return 1
    [[ "$(shell getprop ro.build.fingerprint)" == "$fingerprint" ]] || return 1
    [[ "$(shell getprop ro.system.build.fingerprint)" == "$system_fingerprint" && "$(shell getprop ro.build.type)" == userdebug && "$(shell getprop ro.product.cpu.abi)" == x86_64 ]] || return 1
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
echo STOVE_DIRECT_UPGRADE_GLOBAL_MOBILE_DATA_READBACK=ZERO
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
    printf 'STOVE_DIRECT_UPGRADE_OFFLINE_AIRPLANE=%s\n' "$aok"
    stage OFFLINE_READ_MOBILE_DATA
    m="$(poll_shell settings get global mobile_data)" || return 2
    if test "$m" = 0; then mok=YES; fi
    printf 'STOVE_DIRECT_UPGRADE_OFFLINE_MOBILE_DATA=%s\n' "$mok"
    stage OFFLINE_READ_WIFI
    w="$(poll_shell cmd wifi status)" || return 2
    if grep -qi 'Wifi is disabled' <<< "$w"; then wok=YES; else rc=$?; test "$rc" = 1 || return 2; fi
    printf 'STOVE_DIRECT_UPGRADE_OFFLINE_WIFI=%s\n' "$wok"
    stage OFFLINE_READ_DEFAULT_NETWORK
    d="$(poll_shell dumpsys connectivity)" || return 2
    normalized="$(printf '%s\n' "$d" | sed 's/^[[:space:]]*//')" || return 2
    if grep -Fxq 'Active default network: none' <<< "$normalized"; then dok=YES; else rc=$?; test "$rc" = 1 || return 2; fi
    printf 'STOVE_DIRECT_UPGRADE_OFFLINE_DEFAULT_NETWORK=%s\n' "$dok"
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
        printf 'STOVE_DIRECT_UPGRADE_OFFLINE_STABLE_COUNT=%s\n' "$stable"
        if test "$stable" = 2; then break; fi
    else
        rc=$?
        if test "$rc" != 1; then echo STOVE_DIRECT_UPGRADE_OFFLINE_READINESS=COMMAND_OR_OWNER_HOLD; exit 2; fi
        stable=0
        echo STOVE_DIRECT_UPGRADE_OFFLINE_READINESS=UNREADY
    fi
    test "$SECONDS" -lt "$end" || exit 2
    sleep 1
done
test "$stable" = 2
test "$SECONDS" -lt "$end"
echo STOVE_DIRECT_UPGRADE_OWNED_OFFLINE=PASS
if true; then
  # Read-only margin gate on the same owned offline guest. No retry
  # after shell/fork, owner, offline or parse errors. Await only
  # valid but low MemAvailable and cap the whole readiness period.
  mem_deadline=$((SECONDS + 30))
  end="$mem_deadline" # same bounded_read/readiness functions, new explicit resource deadline
  mem_stable=0
  mem_attempts=0
  while (( SECONDS < mem_deadline && mem_attempts < 5 )); do
    readiness || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_OWNER_OR_OFFLINE=HOLD; exit 2; }
    mem_attempts=$((mem_attempts+1))
    guest_memory_raw="$(poll_shell cat /proc/meminfo)" || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_COMMAND=HOLD; exit 2; }
    guest_memory="$(memory_pair <<< "$guest_memory_raw")" || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_PARSE=HOLD; exit 2; }
    IFS=';' read -r guest_total guest_available extra <<< "$guest_memory"
    [[ "$guest_total" =~ ^[1-9][0-9]{0,8}$ && "$guest_available" =~ ^[1-9][0-9]{0,8}$ && -z "$extra" ]]
    printf 'STOVE_DIRECT_UPGRADE_GUEST_MEMORY_KIB=%s;%s;%s\n' "$mem_attempts" "$guest_total" "$guest_available"
    readiness || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_OWNER_OR_OFFLINE=HOLD; exit 2; }
    (( guest_total >= 2500*1024 )) || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_TOTAL=HOLD; exit 2; }
    if (( guest_available >= 512*1024 )); then
      mem_stable=$((mem_stable+1))
      if (( mem_stable == 2 )); then break; fi
    else
      mem_stable=0
    fi
    (( SECONDS < mem_deadline )) || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_DEADLINE=HOLD; exit 2; }
    sleep 2
  done
  (( mem_stable == 2 && SECONDS < mem_deadline )) || { echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_READY=HOLD; exit 2; }
  echo STOVE_DIRECT_UPGRADE_SAF_RESOURCE_READY=PASS
fi
# Only public original old APK; never debug, Next or candidate.
for pkg in cn.levanll.stoveside cn.levanll.stoveside.test cn.levanll.stoveside.debug cn.levanll.stoveside.debug.test cn.levanll.stoveside.next cn.levanll.stoveside.next.test cn.levanll.stoveside.next.debug cn.levanll.stoveside.next.debug.test; do
  printf 'STOVE_DIRECT_UPGRADE_ABSENCE_CHECK=%s\n' "$pkg"
  existing="$(timeout 12s "$adb" -s "$serial" shell pm list packages -u "$pkg" | tr -d '\r')" || { printf 'STOVE_DIRECT_UPGRADE_ABSENCE_COMMAND_HOLD=%s\n' "$pkg"; exit 2; }
  if grep -Fxq "package:$pkg" <<< "$existing"; then echo PACKAGE_ALREADY_PRESENT; exit 1; else
      test "$?" = 1 || exit 2
  fi
  printf 'STOVE_DIRECT_UPGRADE_ABSENT=%s\n' "$pkg"
done
owned_now && offline || exit 1
[[ "$(shell am get-current-user)" == 0 && "$(shell id -u)" == 2000 ]]
# Root capability is proved in the no-app guest first. The adbd restart
# never authorizes a different serial or AVD. No remount/guest writes.
stage NO_APP_ROOT_REQUEST
root_response="$(timeout 15s "$adb" -s "$serial" root | tr -d '\r')" || exit 2
[[ "$root_response" == "restarting adbd as root" ]]
echo STOVE_DIRECT_UPGRADE_NO_APP_ROOT_REQUEST=PASS
stage NO_APP_ROOT_READMISSION
timeout 25s "$adb" -s "$serial" wait-for-device
owned_now && offline && [[ "$(shell id -u)" == 0 ]] || exit 1
echo STOVE_DIRECT_UPGRADE_NO_APP_ROOT_READMISSION=PASS
stage NO_APP_UNROOT_REQUEST
unroot_response="$(timeout 15s "$adb" -s "$serial" unroot | tr -d '\r')" || exit 2
[[ "$unroot_response" == "restarting adbd as non root" ]]
echo STOVE_DIRECT_UPGRADE_NO_APP_UNROOT_REQUEST=PASS
stage NO_APP_UNROOT_READMISSION
timeout 25s "$adb" -s "$serial" wait-for-device
owned_now && offline && [[ "$(shell id -u)" == 2000 ]] || exit 1
echo STOVE_DIRECT_UPGRADE_NO_APP_ROOT_OFFLINE=PASS

# No app install in wrapper. Direct helper owns single install and single install-r.
owned_now && offline || exit 1
shell input keyevent KEYCODE_WAKEUP >/dev/null
shell wm dismiss-keyguard >/dev/null
owned_now && offline || exit 1
stage DIRECT_SIGNED_UPGRADE
timeout 18m python3 "$script_dir/qa_stove_direct_guest.py" --adb "$adb" --serial "$serial" --avd "$name" --pid "$proc" --pid-start "$identity" --fingerprint "$fingerprint" --scratch "$scratch" --old-apk "$old_apk" --candidate-apk "$candidate_apk" --fixture "$fixture_manifest" --aapt "$aapt" --analyzer "$analyzer" --signer "$signer"
owned_now && offline && [[ "$(shell id -u)" == 2000 ]] || exit 1
echo STOVE_DIRECT_UPGRADE_TERMINAL=PASS
