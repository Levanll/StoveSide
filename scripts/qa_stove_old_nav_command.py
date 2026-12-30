"""Bounded private command observation; only acquired child and its original group."""
from pathlib import Path
import os,re,selectors,signal,subprocess,time

class CommandHold(Exception): pass
class CleanupHold(BaseException): pass
_uncertain=False

def uncertain():
    return _uncertain

def sticky():
    global _uncertain
    _uncertain=True
    raise CleanupHold("COMMAND_CLEANUP_UNCONFIRMED") from None

def check(ok,label):
    if not ok:raise CommandHold(label)

def proc_record(pid):
    check(type(pid) is int and pid>0,"COMMAND_PID")
    with (Path("/proc")/str(pid)/"stat").open("rb") as f:
        raw=f.read(8193)
    check(len(raw)<=8192,"COMMAND_PROC_BOUND")
    prefix,sep,rest=raw.rpartition(b") ")
    fields=rest.split()
    check(sep and prefix.startswith(str(pid).encode()+b" (") and len(fields)>=20
         and all(re.fullmatch(rb"[0-9]+",fields[i]) for i in (2,3,19)),
         "COMMAND_PROC_SHAPE")
    return fields[0],int(fields[2]),int(fields[3]),int(fields[19])

def leader_witness(pid,expected=None):
    state,pgid,sid,start=proc_record(pid)
    check(pgid==sid==pid and os.getpgid(pid)==pid and os.getsid(pid)==pid
         and start>0 and (expected is None or expected==start),"COMMAND_LEADER_IDENTITY")
    # A zombie is still the exact unreaped leader and retains its PID/group identity.
    return start

def terminal_unreaped(pid):
    info=os.waitid(os.P_PID,pid,os.WEXITED|os.WNOHANG|os.WNOWAIT)
    check(info is None or info.si_pid==pid,"COMMAND_WAIT_IDENTITY")
    return info is not None

def live_session_members(pid,start):
    leader_witness(pid,start)
    found=[]
    count=0
    with os.scandir("/proc") as scan:
        for item in scan:
            if not re.fullmatch("[1-9][0-9]*",item.name): continue
            count+=1
            check(count<=8192,"COMMAND_PROC_SCAN_BOUND")
            other=int(item.name)
            if other==pid: continue
            try: state,pgid,sid,_=proc_record(other)
            except (FileNotFoundError,ProcessLookupError): continue
            if sid==pid and state not in (b"Z",b"X"): found.append((other,pgid))
    leader_witness(pid,start)
    return found

def close_known(receipt):
    failed=False
    for key in ("selector","stdout","stderr"):
        resource=receipt.get(key)
        if resource is not None and key not in receipt["close_attempted"]:
            receipt["close_attempted"].add(key)
            try:resource.close()
            except BaseException:failed=True
    return not failed

def acquire(argv,seconds,cap,errcap,session,stdin=None):
    if not (type(cap) is int and 0<cap<=64*1024*1024+1 and type(errcap) is int and 0<errcap<=64*1024*1024+1 and seconds>0 and type(session) is bool):
        raise CommandHold("COMMAND_BOUND")
    receipt={"complete":False,"close_attempted":set()}
    try:
        result=_acquire(receipt,argv,seconds,cap,errcap,session,stdin)
        if not receipt["complete"]:sticky()
        return result
    except BaseException as exc:
        if isinstance(exc,CommandHold) and receipt["complete"] and not uncertain():
            raise
        # Any interruption escaping an incomplete cleanup is sticky. Do not
        # retry process actions; attempt only known not-yet-attempted closes.
        global _uncertain
        _uncertain=True
        try:close_known(receipt)
        except BaseException:pass
        sticky()

def _acquire(receipt,argv,seconds,cap,errcap,session,stdin=None):
    child=None;selector=None;known=[];reaped=False;witness=None
    try:
        child=subprocess.Popen(argv,stdout=subprocess.PIPE,stderr=subprocess.PIPE,
                               start_new_session=session,stdin=stdin)
        # Acquire both handles independently before any other fallible setup.
        for field in ("stdout","stderr"):
            try:
                receipt[field]=getattr(child,field)
                known.append(receipt[field])
            except BaseException:known.append(None)
        if any(x is None for x in known):sticky()
        if session:
            try:witness=leader_witness(child.pid)
            except BaseException:sticky()
        deadline=time.monotonic()+seconds
        selector=selectors.DefaultSelector()
        receipt["selector"]=selector
        buffers={known[0]:bytearray(),known[1]:bytearray()}
        limits={known[0]:cap,known[1]:errcap}
        for stream in known:
            os.set_blocking(stream.fileno(),False)
            selector.register(stream,selectors.EVENT_READ)
        while selector.get_map():
            left=deadline-time.monotonic()
            if left<=0:raise CommandHold("COMMAND_TIMEOUT")
            for key,_ in selector.select(min(left,.2)):
                stream=key.fileobj
                try:part=os.read(stream.fileno(),min(65536,limits[stream]-len(buffers[stream])+1))
                except BlockingIOError:continue
                if not part:selector.unregister(stream);continue
                if len(buffers[stream])+len(part)>limits[stream]:raise CommandHold("COMMAND_OUTPUT_LIMIT")
                buffers[stream].extend(part)
        if session:
            while not terminal_unreaped(child.pid):
                if time.monotonic()>=deadline:raise CommandHold("COMMAND_TIMEOUT")
                time.sleep(.02)
            # The direct exact leader is still unreaped. Never accept success
            # or reap on an observed live residual session.
            try:residual=live_session_members(child.pid,witness)
            except BaseException:sticky()
            if residual:raise CommandHold("COMMAND_RESIDUAL_SESSION")
        left=deadline-time.monotonic()
        if left<=0:raise CommandHold("COMMAND_TIMEOUT")
        try:rc=child.wait(timeout=left)
        except subprocess.TimeoutExpired:raise CommandHold("COMMAND_TIMEOUT") from None
        reaped=True
        return rc,bytes(buffers[known[0]]),bytes(buffers[known[1]])
    finally:
        failed=False
        # A failed or interrupted acquisition without an exact returned child
        # cannot authorize a guessed signal or clean receipt.
        if child is None:sticky()
        if len(known)!=2:
            failed=True
            for field in ("stdout","stderr")[len(known):]:
                try:
                    receipt[field]=getattr(child,field)
                    known.append(receipt[field])
                except BaseException:known.append(None)
        if not reaped:
            try:
                if session:
                    if witness is None:raise CleanupHold("COMMAND_OWNER")
                    leader_witness(child.pid,witness)
                    # Only the previously witnessed original owned group,
                    # never a different group or numeric residual member.
                    try:os.killpg(child.pid,signal.SIGKILL)
                    except ProcessLookupError:pass
                    end=time.monotonic()+5
                    while True:
                        if time.monotonic()>=end:raise CleanupHold("COMMAND_RESIDUAL")
                        if terminal_unreaped(child.pid) and not live_session_members(child.pid,witness):break
                        time.sleep(.05)
                    leader_witness(child.pid,witness)
                    remaining=end-time.monotonic()
                    if remaining<=0:raise CleanupHold("COMMAND_RESIDUAL")
                    child.wait(timeout=remaining)
                else:
                    child.kill()
                    child.wait(timeout=5)
                reaped=True
            except BaseException:failed=True
        if not close_known(receipt):failed=True
        if not reaped or failed or uncertain():sticky()
        receipt["complete"]=True

def sticky_exit(emit):
    # Caller already unwound mandatory cleanup. A failed stdout flush must
    # not invoke an interpreter shutdown flush or change sticky exit3 to120.
    try:emit()
    except BaseException:pass
    os._exit(3)
