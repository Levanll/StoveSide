import tempfile
import unittest
from pathlib import Path
import draft_row_stage_diagnostic as d

D="ROW_STAGE_DIAG"
O="NEXT_DRAFT_ROW_IDENTITY"
P="123"
M=d.METHOD
C=d.CLS

def status(code, stream, stack=None, method=M):
    rows=["INSTRUMENTATION_STATUS: "+k+"="+v for k,v in (
        ("class",C),("test",method),("current","1"),("numtests","1"),("id","AndroidJUnitRunner"))]
    if stack is not None:
        rows+=["INSTRUMENTATION_STATUS: stack="+stack[0],*stack[1:]]
    rows+=["INSTRUMENTATION_STATUS: stream="+stream[0],*stream[1:],"INSTRUMENTATION_STATUS_CODE: "+code]
    return rows

def fail(method=M, phase=d.PHASES[0], locator="ADMISSION"):
    trace=["java.lang.AssertionError: PHASE_"+phase+"_LOCATOR_"+locator,"    at "+C+".exercise(DraftRowIdentityUiTest.kt:1234)"]
    return status("1",["",C+":"],method=method)+status("-2",["","Error in "+method+"("+C+"):",*trace],trace,method)+[
        "INSTRUMENTATION_RESULT: stream=","Time: 3.5","There was 1 failure:","1) "+method+"("+C+")",*trace,"FAILURES!!!","Tests run: 1, Failures: 1","INSTRUMENTATION_CODE: -1"]

def success():
    return status("1",["",C+":"])+status("0",["."])+["INSTRUMENTATION_RESULT: stream=","Time: 3.5","OK (1 test)","INSTRUMENTATION_CODE: -1"]

def rows(failure=None, permission=True):
    out=[]
    for phase in d.PHASES:
        if failure is not None and d.PHASES.index(phase)>d.PHASES.index(failure) and phase!="DATABASE_UNCHANGED":
            continue
        if phase=="DATABASE_UNCHANGED":
            out.append((D,P,"SCENARIO_CLOSE_OK"))
        out.append((D,P,"ENTER_"+phase))
        if phase==d.PHASES[0] and permission:
            out.append((O,P,"PERMISSION_LAUNCH_DENIED_ONCE"))
        if phase==failure:
            out.append((D,P,"FAIL_"+phase+"_LOCATOR_ADMISSION"))
        else:
            out.extend([(O,P,phase),(D,P,"PASS_"+phase)])
    out.append((D,P,"FLAGS_RESTORED"))
    if failure is None:
        out.append((O,P,"UI_FINISHED_NO_APPLY_SAVE_COOK"))
    return out

class DiagnosticTests(unittest.TestCase):
    def classify(self,r,inst=None,**kwargs):
        opts={"shell_zero":True,"verified_cleanup":True}
        opts.update(kwargs)
        if inst is None:
            candidates=[msg for tag,_,msg in r if tag==D and msg.startswith("FAIL_")]
            if candidates:
                phase,_,locator=candidates[0][5:].partition("_LOCATOR_")
                inst=fail(phase=phase,locator=locator)
            else:
                inst=fail()
        return d.classify([],r,inst,**opts)
    def test_first_before_permission(self):
        p=d.PHASES[0]
        self.assertEqual(self.classify(rows(p,False)),("DIAGNOSTIC_FAILURE",p,"ADMISSION"))
    def test_first_after_permission_both_variants(self):
        p=d.PHASES[0]
        r=rows(p)
        self.assertEqual(self.classify(r),("DIAGNOSTIC_FAILURE",p,"ADMISSION"))
        r[1]=(O,P,"PERMISSION_LAUNCH_NO_DIALOG_DENIED")
        self.assertEqual(self.classify(r),("DIAGNOSTIC_FAILURE",p,"ADMISSION"))
    def test_each_mid_late_and_database_only(self):
        for p in d.PHASES[1:]:
            with self.subTest(p=p):
                self.assertEqual(self.classify(rows(p)),("DIAGNOSTIC_FAILURE",p,"ADMISSION"))
    def test_no_repro_is_never_acceptance(self):
        self.assertEqual(self.classify(rows(),success()),d.NO_REPRO)
        self.assertEqual(self.classify(rows()),d.UNKNOWN)
        self.assertEqual(self.classify(rows(d.PHASES[2]),success()),d.UNKNOWN)
    def test_stale_before_shell_and_cleanup(self):
        r=rows(d.PHASES[0])
        self.assertEqual(d.classify(r,r,fail(),shell_zero=True,verified_cleanup=True),d.UNKNOWN)
        self.assertEqual(self.classify(r,shell_zero=False),d.UNKNOWN)
        self.assertEqual(self.classify(r,verified_cleanup=False),d.UNKNOWN)
    def test_missing_duplicate_reorder(self):
        r=rows(d.PHASES[3])
        for candidate in [r[1:],r[:-1],r[:2]+[r[1]]+r[2:],r[:2]+[r[3],r[2]]+r[4:]]:
            self.assertEqual(self.classify(candidate),d.UNKNOWN)
    def test_cross_pid(self):
        r=rows(d.PHASES[2])
        for i in range(len(r)):
            candidate=r.copy()
            tag,_,msg=candidate[i]
            candidate[i]=(tag,"124",msg)
            self.assertEqual(self.classify(candidate),d.UNKNOWN)
    def test_unknown_locator_or_phase(self):
        r=rows(d.PHASES[0])
        for marker in ["FAIL_PROFILE_ACTIVITY_REAL_LOCATOR_UNKNOWN","FAIL_UNKNOWN_LOCATOR_ADMISSION"]:
            copy=r.copy()
            copy[2]=(D,P,marker)
            self.assertEqual(self.classify(copy),d.UNKNOWN)
    def test_later_ui_or_double_fail(self):
        r=rows(d.PHASES[0])
        extra=[(D,P,"ENTER_RECIPES_EMPTY"),(D,P,"FAIL_RECIPES_EMPTY_LOCATOR_ADMISSION")]
        close=r.index((D,P,"SCENARIO_CLOSE_OK"))
        self.assertEqual(self.classify(r[:close]+extra+r[close:]),d.UNKNOWN)
        only_db_fail=r[:close+2]+[(D,P,"FAIL_DATABASE_UNCHANGED_LOCATOR_DB"),(D,P,"FLAGS_RESTORED")]
        self.assertEqual(self.classify(only_db_fail),d.UNKNOWN)
    def test_permission_and_original_prefix(self):
        r=rows(d.PHASES[3],False)
        self.assertEqual(self.classify(r),d.UNKNOWN)
        r=rows(d.PHASES[3])
        r[2]=(O,P,"RECIPES_EMPTY")
        self.assertEqual(self.classify(r),d.UNKNOWN)
    def test_final_ui_marker_must_not_follow_failure(self):
        self.assertEqual(self.classify(rows(d.PHASES[0])+[(O,P,"UI_FINISHED_NO_APPLY_SAVE_COOK")]),d.UNKNOWN)
    def test_wrong_method_and_inline_start(self):
        r=rows(d.PHASES[0])
        self.assertEqual(self.classify(r,fail("actualDraftRowsCompactZh")),d.UNKNOWN)
        f=fail()
        i=f.index("INSTRUMENTATION_STATUS: stream=")
        f[i:i+2]=["INSTRUMENTATION_STATUS: stream="+C+":"]
        self.assertEqual(self.classify(r,f),d.UNKNOWN)
    def test_malformed_terminal_and_stream(self):
        r=rows(d.PHASES[0])
        f=fail()
        for candidate in [f[:-1],f+["INSTRUMENTATION_CODE: -1"],f[:1]+[f[0]]+f[1:],
                          [x.replace("Tests run: 1, Failures: 1","Tests run: 1, Skipped: 1") for x in f],
                          [x.replace("Error in ","Error elsewhere ") for x in f],
                          [x.replace("CODE: -2","CODE: -3") for x in f]]:
            self.assertEqual(self.classify(r,candidate),d.UNKNOWN)
    def test_stack_repetition_exact_and_no_phase_inference(self):
        r=rows(d.PHASES[2])
        f=fail(phase=d.PHASES[2])
        self.assertEqual(self.classify(r,f),("DIAGNOSTIC_FAILURE",d.PHASES[2],"ADMISSION"))
        f[-4]=f[-4].replace("1234","4321")
        self.assertEqual(self.classify(r,f),d.UNKNOWN)
        self.assertEqual(self.classify(r,fail(phase="DATABASE_UNCHANGED",locator="DB")),d.UNKNOWN)
        self.assertEqual(self.classify(r,fail(phase=d.PHASES[2],locator="DB")),d.UNKNOWN)
    def test_generic_terminal_override_cannot_attribute(self):
        phase=d.PHASES[2]
        r=rows(phase)
        expected="java.lang.AssertionError: PHASE_"+phase+"_LOCATOR_ADMISSION"
        for override in ("java.lang.AssertionError","java.lang.IllegalStateException",
                         "java.lang.AssertionError: PHASE_UNKNOWN_LOCATOR_ADMISSION",
                         "java.lang.AssertionError: PHASE_"+phase+"_LOCATOR_UNKNOWN"):
            f=[x.replace(expected,override) for x in fail(phase=phase)]
            self.assertEqual(self.classify(r,f),d.UNKNOWN)
    def test_outer_cleanup_missing_duplicate_or_reordered_refuses(self):
        for phase in (d.PHASES[0],d.PHASES[-1],None):
            r=rows(phase)
            inst=success() if phase is None else fail(phase=phase)
            for marker in ("SCENARIO_CLOSE_OK","FLAGS_RESTORED"):
                i=r.index((D,P,marker))
                for candidate in (r[:i]+r[i+1:], r[:i]+[r[i]]+r[i:],
                                  r[:i]+r[i+1:i+2]+[r[i]]+r[i+2:] if i+1<len(r) else r[:i-1]+[r[i],r[i-1]]):
                    self.assertEqual(self.classify(candidate,inst),d.UNKNOWN)
    def test_read_only_fixed_bounded_log_rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp)/"log"
            p.write_text("".join("I/"+tag+"( "+pid+"): "+msg+"\n" for tag,pid,msg in rows(d.PHASES[0])))
            self.assertEqual(d.read_rows(p),rows(d.PHASES[0]))
            for raw in [b"X\n",b"I/ROW_STAGE_DIAG( 123): XYZ\xff\n",b"X"*32769,b"I/ROW_STAGE_DIAG( 123): ENTER_RECIPES_EMPTY"]:
                p.write_bytes(raw)
                self.assertIsNone(d.read_rows(p))
            link=Path(tmp)/"link"
            link.symlink_to(p)
            self.assertIsNone(d.read_rows(link))
