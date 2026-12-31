"""One documented anonymous GitHub core-capacity admission. No retry or credentials."""
import http.client
import json
import math
import os
import re
import ssl
import sys
import time

NOT_BEFORE = 1798692660  # 2026-12-31T04:51:00Z; V2 HTTP403_ZERO_REMAINING at 03:48:35Z
# V2 transport makes four groups of five unauthenticated GETs:
# initial diagnostic anonymous(), before/after NEW, final anonymous().
UNCHANGED_ANON_REQUESTS = 20
MIN_REMAINING = UNCHANGED_ANON_REQUESTS + 5
LIMIT = 60
BODY_CAP = 65536

class Hold(Exception):
    pass

def need(ok,label):
    if not ok:
        raise Hold(label)

def header_map(rows):
    need(type(rows) is list and len(rows)<=128,"HEADERS")
    out={}
    for key,value in rows:
        need(type(key) is str and type(value) is str and
             re.fullmatch(r"[A-Za-z0-9!#$%&'*+.^_\x60|~-]{1,128}",key) is not None and
             len(value)<=8192 and all(c=="\t" or 32<=ord(c)<=126 for c in value),"HEADERS")
        out.setdefault(key.lower(),[]).append(value)
    return out

def single(headers,name,required=True):
    values=headers.get(name,[])
    if not required and not values:
        return None
    need(len(values)==1,"HEADER_COUNT")
    return values[0]

def number(raw):
    need(type(raw) is str and re.fullmatch(r"(?:0|[1-9][0-9]{0,10})",raw) is not None,"HEADER_NUMBER")
    return int(raw)

def validate_core(limit,used,remaining,reset,now):
    need(all(type(x) is int for x in (limit,used,remaining,reset)),"CORE_TYPE")
    need(limit==LIMIT and 0<=used<=limit and 0<=remaining<=limit and used+remaining==limit,"CORE_WINDOW")
    # The documented window is one hour. A past/unknown/unreasonable
    # reset is not evidence of normal service. Allow a small clock margin.
    need(now<reset<=now+3660,"CORE_RESET")
    need(remaining>=MIN_REMAINING,"CORE_CAPACITY")

def json_object(raw):
    def pairs(seq):
        result={}
        for key,value in seq:
            need(key not in result,"JSON_DUPLICATE")
            result[key]=value
        return result
    def bad(_):
        raise Hold("JSON_NUMBER")
    try:
        value=json.loads(raw.decode("utf-8"),object_pairs_hook=pairs,parse_constant=bad)
    except (UnicodeDecodeError,json.JSONDecodeError):
        raise Hold("JSON_SYNTAX") from None
    need(type(value) is dict,"JSON_OBJECT")
    return value

def validate(status,rows,raw,now):
    need(type(now) is int and now>=NOT_BEFORE,"BEFORE_RECOVERY_WINDOW")
    need(type(status) is int,"HTTP_STATUS")
    if status in (403,429):
        raise Hold("HTTP_RATE_LIMIT")
    need(status==200,"HTTP_STATUS")
    headers=header_map(rows)
    need("retry-after" not in headers,"RETRY_AFTER")
    need(single(headers,"x-ratelimit-resource")=="core","RATE_RESOURCE")
    limit=number(single(headers,"x-ratelimit-limit"))
    used=number(single(headers,"x-ratelimit-used"))
    remaining=number(single(headers,"x-ratelimit-remaining"))
    reset=number(single(headers,"x-ratelimit-reset"))
    validate_core(limit,used,remaining,reset,now)
    content_type=single(headers,"content-type").lower()
    need(content_type in ("application/json","application/json; charset=utf-8",
                          "application/vnd.github+json","application/vnd.github+json; charset=utf-8"),"BODY_TYPE")
    encoding=single(headers,"content-encoding",False)
    need(encoding is None or encoding.lower()=="identity","BODY_ENCODING")
    need(type(raw) is bytes and 0<len(raw)<=BODY_CAP,"BODY_BOUND")
    length=single(headers,"content-length",False)
    need(length is None or number(length)==len(raw),"BODY_LENGTH")
    obj=json_object(raw)
    resources=obj.get("resources")
    need(type(resources) is dict and type(resources.get("core")) is dict,"CORE_OBJECT")
    core=resources["core"]
    validate_core(core.get("limit"),core.get("used"),core.get("remaining"),core.get("reset"),now)
    # GitHub documents headers as authoritative; region/window metadata
    # may differ. Do not depend on equality of exact remaining counts.
    # Both independent bounded observations must have sufficient capacity.
    return remaining,reset,core["remaining"]

def request_once():
    # Direct fixed HTTPS host/path, standard TLS, no Authorization,
    # cookies, token, proxy, redirect, alternate endpoint or retry.
    conn=http.client.HTTPSConnection("api.github.com",443,timeout=15,context=ssl.create_default_context())
    try:
        conn.request("GET","/rate_limit",headers={
            "Accept":"application/vnd.github+json",
            "X-GitHub-Api-Version":"2022-11-28",
            "User-Agent":"stove-direct-signed-qa",
            "Accept-Encoding":"identity",
            "Cache-Control":"no-cache",
        })
        with conn.getresponse() as r:
            rows=r.getheaders()
            # No error body is needed; any non-200 is terminal.
            raw=r.read(BODY_CAP+1) if r.status==200 else b""
            return r.status,rows,raw
    finally:
        conn.close()

def observed_hold_reset(rows,now):
    # Safe fixed metadata only. Do not read or display a denied response body,
    # invent a reset, or turn this observation into an admission or retry.
    try:
        headers=header_map(rows)
        if single(headers,"x-ratelimit-resource")!="core":return None
        limit=number(single(headers,"x-ratelimit-limit"))
        used=number(single(headers,"x-ratelimit-used"))
        remaining=number(single(headers,"x-ratelimit-remaining"))
        reset=number(single(headers,"x-ratelimit-reset"))
        if limit==LIMIT and 0<=remaining<MIN_REMAINING and 0<=used<=LIMIT and used+remaining==LIMIT and now<reset<=now+3660:
            return reset
    except Exception:
        pass
    return None

def check(fetch=request_once,clock=time.time,monotonic=time.monotonic):
    before=clock()
    need(type(before) in (int,float) and math.isfinite(before) and before>=NOT_BEFORE,"BEFORE_RECOVERY_WINDOW")
    elapsed=monotonic()
    status,rows,raw=fetch()  # exactly one request; never retry
    after=clock();duration=monotonic()-elapsed
    need(type(after) in (int,float) and math.isfinite(after) and after>=before and
         math.isfinite(duration) and 0<=duration<=30 and after-before<=35,"CLOCK_OR_DEADLINE")
    try:
        return validate(status,rows,raw,int(after))
    except Hold:
        if status in (200,403,429):
            reset=observed_hold_reset(rows,int(after))
            if reset is not None:
                print("STOVE_RATE_RECOVERY_HOLD_HEADER_RESET_EPOCH="+str(reset),flush=True)
        raise

def self_test():
    now=NOT_BEFORE+60
    def model(remaining=40,reset=now+300,body_remaining=None,body_reset=None,status=200):
        if body_remaining is None:body_remaining=remaining
        if body_reset is None:body_reset=reset
        obj={"resources":{"core":{"limit":60,"used":60-body_remaining,"remaining":body_remaining,"reset":body_reset}}}
        raw=json.dumps(obj,separators=(",",":")).encode()
        rows=[("X-RateLimit-Limit","60"),("X-RateLimit-Used",str(60-remaining)),
              ("X-RateLimit-Remaining",str(remaining)),("X-RateLimit-Reset",str(reset)),
              ("X-RateLimit-Resource","core"),("Content-Type","application/json; charset=utf-8"),
              ("Content-Length",str(len(raw)))]
        return status,rows,raw
    def reject(args,label):
        try:validate(*args,now)
        except Hold as e:need(str(e)==label,"SELF_TEST_LABEL");return
        raise AssertionError("SELF_TEST_ACCEPTED")
    need(validate(*model(),now)==(40,now+300,40),"SELF_TEST")
    need(validate(*model(remaining=25,body_remaining=26,body_reset=now+301),now)==(25,now+300,26),"SELF_TEST")
    for r in (0,19,20,24):
        reject(model(remaining=r),"CORE_CAPACITY")
        reject(model(body_remaining=r),"CORE_CAPACITY")
    for reset in (now-1,now,now+3661):
        reject(model(reset=reset),"CORE_RESET")
        reject(model(body_reset=reset),"CORE_RESET")
    for status in (403,429):reject(model(status=status),"HTTP_RATE_LIMIT")
    for status in (301,302,404,500):reject(model(status=status),"HTTP_STATUS")
    status,headers,raw=model()
    need(observed_hold_reset(model(remaining=0)[1],now)==now+300,"SELF_TEST")
    need(observed_hold_reset(model(remaining=0,reset=now)[1],now) is None,"SELF_TEST")
    need(observed_hold_reset(headers,now) is None,"SELF_TEST")
    reject((status,headers+[("X-RateLimit-Remaining","40")],raw),"HEADER_COUNT")
    reject((status,[x for x in headers if x[0]!="X-RateLimit-Resource"],raw),"HEADER_COUNT")
    reject((status,[(k,"search" if k=="X-RateLimit-Resource" else v) for k,v in headers],raw),"RATE_RESOURCE")
    reject((status,[(k,"5000" if k=="X-RateLimit-Limit" else v) for k,v in headers],raw),"CORE_WINDOW")
    reject((status,[(k,"040" if k=="X-RateLimit-Remaining" else v) for k,v in headers],raw),"HEADER_NUMBER")
    reject((status,headers+[("Retry-After","60")],raw),"RETRY_AFTER")
    reject((status,headers+[("Content-Encoding","gzip")],raw),"BODY_ENCODING")
    reject((status,headers,b""),"BODY_BOUND")
    no_length=[x for x in headers if x[0]!="Content-Length"]
    reject((status,no_length,b'{"resources":{"core":{"limit":60,"limit":60}}}'),"JSON_DUPLICATE")
    reject((status,no_length,b'{"resources":{"core":{"limit":true,"used":20,"remaining":40,"reset":'+str(now+300).encode()+b'}}}'),"CORE_TYPE")
    reject((status,no_length,b'{"resources":{"core":{"limit":60,"used":20,"remaining":41,"reset":'+str(now+300).encode()+b'}}}'),"CORE_WINDOW")
    calls=[]
    def fetch():
        calls.append(1);return model(status=403)
    try:check(fetch,clock=lambda:NOT_BEFORE-1,monotonic=lambda:0)
    except Hold as e:need(str(e)=="BEFORE_RECOVERY_WINDOW" and not calls,"SELF_TEST")
    else:raise AssertionError("SELF_TEST_EARLY")
    try:check(fetch,clock=lambda:now,monotonic=lambda:0)
    except Hold as e:need(str(e)=="HTTP_RATE_LIMIT" and calls==[1],"SELF_TEST")
    else:raise AssertionError("SELF_TEST_RETRY")
    calls.clear()
    def positive():
        calls.append(1);return model()
    need(check(positive,clock=lambda:now,monotonic=lambda:0)==(40,now+300,40) and calls==[1],"SELF_TEST")
    print("STOVE_RATE_RECOVERY_SOURCE_SELF_TEST=PASS",flush=True)

def main(argv):
    if argv==["self-test"]:
        self_test();return 0
    if argv!=["check"]:
        return 2
    try:
        need(os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted" and
             os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and "QA_READ_TOKEN" not in os.environ,"HOST_ADMISSION")
        remaining,reset,body_remaining=check()
        print("STOVE_RATE_RECOVERY_HEADER_CORE_REMAINING="+str(remaining),flush=True)
        print("STOVE_RATE_RECOVERY_HEADER_RESET_EPOCH="+str(reset),flush=True)
        print("STOVE_RATE_RECOVERY_BODY_CORE_REMAINING="+str(body_remaining),flush=True)
        print("STOVE_RATE_RECOVERY_ADMISSION=PASS",flush=True)
        return 0
    except BaseException as e:
        label=str(e) if isinstance(e,Hold) and re.fullmatch(r"[A-Z0-9_]{1,80}",str(e)) else "UNCONFIRMED"
        print("STOVE_RATE_RECOVERY_HOLD="+label,flush=True)
        return 2

if __name__=="__main__":
    raise SystemExit(main(sys.argv[1:]))
