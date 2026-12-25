import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from full_copy_b2b_compact_stage_diagnostic import (
    CLS,METHOD,STAGES,authoritative_stage,marker_prefix,observation,main,
)
from full_copy_b2b_phasea_gate import expected_markers,instrumentation_report

class CompactStageDiagnosticTest(unittest.TestCase):
    def start(self):
        return ["INSTRUMENTATION_STATUS: class="+CLS,"INSTRUMENTATION_STATUS: current=1",
            "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner","INSTRUMENTATION_STATUS: numtests=1",
            "INSTRUMENTATION_STATUS: stream=",CLS+":","INSTRUMENTATION_STATUS: test="+METHOD,
            "INSTRUMENTATION_STATUS_CODE: 1"]

    def failure(self,stage="FULL_READY_CANCEL"):
        header="java.lang.AssertionError: B2B_PHASE_A_"+stage
        frame="    at "+CLS+".stage(CoordinatedExportPrePickerUiTest.kt:516)"
        caller="    at "+CLS+".exercise(CoordinatedExportPrePickerUiTest.kt:597)"
        trace=[header,frame,caller]
        return self.start()+[
            "INSTRUMENTATION_STATUS: class="+CLS,"INSTRUMENTATION_STATUS: current=1",
            "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner","INSTRUMENTATION_STATUS: numtests=1",
            "INSTRUMENTATION_STATUS: stack="+header,frame,caller,
            "INSTRUMENTATION_STATUS: stream=","Error in "+METHOD+"("+CLS+"):",*trace,
            "INSTRUMENTATION_STATUS: test="+METHOD,"INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_RESULT: stream=","","Time: 12.3","There was 1 failure:",
            "1) "+METHOD+"("+CLS+")",header,frame,"    ... 12 trimmed","",
            "FAILURES!!!","Tests run: 1, Failures: 1","","INSTRUMENTATION_CODE: -1",""]

    def rows(self,stage=None,permission=False):
        rows=[("101",sorted(x)[0]) for x in expected_markers(METHOD)]
        if stage is None:
            return rows
        index=rows.index(("101","STAGE_"+stage))
        return rows[:index+1+int(permission)]

    def success(self):
        return self.start()+["INSTRUMENTATION_STATUS: class="+CLS,"INSTRUMENTATION_STATUS: current=1",
            "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner","INSTRUMENTATION_STATUS: numtests=1",
            "INSTRUMENTATION_STATUS: stream=.","INSTRUMENTATION_STATUS: test="+METHOD,
            "INSTRUMENTATION_STATUS_CODE: 0","INSTRUMENTATION_RESULT: stream=","","Time: 12.3","",
            "OK (1 test)","","INSTRUMENTATION_CODE: -1",""]

    def test_exact_three_failure_representations_each_stage(self):
        for stage in STAGES:
            lines=self.failure(stage)
            self.assertEqual(authoritative_stage(lines),stage)
            self.assertEqual(observation(lines,[],self.rows(stage),("0","0")),"STAGE_"+stage)
            if stage in ("FULL_RECREATE","TEMPLATE_RECREATE"):
                rows=self.rows(stage,True)
                self.assertEqual(observation(lines,[],rows,("0","0")),"STAGE_"+stage)
                alternative=rows[:-1]+[(rows[-1][0], next(m for m in expected_markers(METHOD)[len(rows)-1] if m!=rows[-1][1]))]
                self.assertEqual(observation(lines,[],alternative,("0","0")),"STAGE_"+stage)
            # Official summary may contain only the exact header and first frame.
            minimal=[x for x in lines if x!="    ... 12 trimmed"]
            self.assertEqual(authoritative_stage(minimal),stage)
            self.assertIsNotNone(instrumentation_report(lines,CLS,METHOD)["error"])

    def test_conflicting_or_missing_active_status_stream(self):
        valid=self.failure()
        header="java.lang.AssertionError: B2B_PHASE_A_FULL_READY_CANCEL"
        pos=valid.index(header)
        for bad in (valid[:pos]+[header.replace("FULL_READY_CANCEL","FULL_LEAVE")]+valid[pos+1:],
                    valid[:pos]+valid[pos+1:],
                    valid[:pos]+[header,header]+valid[pos+1:],
                    valid[:pos-1]+["Error in actualSeededEn("+CLS+"):"]+valid[pos:]):
            self.assertIsNone(authoritative_stage(bad))

    def test_conflicting_or_malformed_final_summary(self):
        valid=self.failure()
        pos=valid.index("There was 1 failure:")
        final_header=valid.index("1) "+METHOD+"("+CLS+")")+1
        for bad in (valid[:pos]+["There were 2 failures:"]+valid[pos+1:],
                    valid[:pos]+[valid[pos]]+valid[pos:],
                    valid[:final_header]+[valid[final_header].replace("FULL_READY_CANCEL","FULL_LEAVE")]+valid[final_header+1:],
                    valid[:final_header+1]+[valid[final_header+1].replace(":516",":517")]+valid[final_header+2:],
                    valid[:-2]+["INSTRUMENTATION_CODE: 0",""],
                    [x.replace("FAILURES!!!","FAILURES!!! ") for x in valid],
                    [x.replace("Tests run: 1, Failures: 1","Tests run: 1, Failures: 0") for x in valid],
                    valid+["OK (1 test)"]):
            self.assertIsNone(authoritative_stage(bad))

    def test_wrong_active_identity_reserved_status_and_stack(self):
        valid=self.failure()
        pos=valid.index("INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: B2B_PHASE_A_FULL_READY_CANCEL")
        for bad in (valid[:pos]+["INSTRUMENTATION_STATUS: bogus=1"]+valid[pos:],
                    valid[:pos]+["INSTRUMENTATION_STATUS: STACK="]+valid[pos:],
                    valid[:pos]+["INSTRUMENTATION_STATUS_CODE:-2"]+valid[pos:],
                    valid[:pos+1]+[valid[pos+1].replace(".stage(",".other(")]+valid[pos+2:],
                    valid[:pos+1]+["    at "+CLS+".stage(CoordinatedExportPrePickerUiTest.kt:516)"]+valid[pos+1:],
                    valid[:pos+2]+["Caused by: private synthetic exception"]+valid[pos+2:],
                    [x.replace("INSTRUMENTATION_STATUS: test="+METHOD,"INSTRUMENTATION_STATUS: test=other") for x in valid],
                    valid[:pos]+["INSTRUMENTATION_RESULT: stream="]+valid[pos:]):
            self.assertIsNone(authoritative_stage(bad))

    def test_marker_prefix_exact_last_stage_and_pid(self):
        rows=self.rows("FULL_LEAVE")
        self.assertTrue(marker_prefix([],rows,"FULL_LEAVE"))
        for bad in (rows[:-1],rows+[("101","STAGE_TEMPLATE_LEAVE")],rows+[rows[-1]],
                    rows[:1]+[("102",rows[1][1])]+rows[2:],
                    rows[:1]+[rows[2],rows[1]]+rows[3:],
                    rows+[("101","SEEDED_UI_UNCHANGED")]):
            self.assertFalse(marker_prefix([],bad,"FULL_LEAVE"))
        self.assertFalse(marker_prefix([rows[0]],rows,"FULL_LEAVE"))
        last=self.rows("TEMPLATE_RECREATE",True)
        self.assertEqual(len(last),9)
        self.assertTrue(marker_prefix([],last,"TEMPLATE_RECREATE"))
        complete=self.rows()
        self.assertEqual(len(complete),10)
        self.assertFalse(marker_prefix([],complete,"TEMPLATE_RECREATE"))
        self.assertFalse(marker_prefix([],complete+[complete[-1]],"TEMPLATE_RECREATE"))

    def test_no_repro_requires_original_strict_success_and_full_markers(self):
        self.assertEqual(observation(self.success(),[],self.rows(),("0","0")),"INCONCLUSIVE_NO_REPRO")
        self.assertEqual(observation(self.success(),[],self.rows()[:-1],("0","0")),"UNCLASSIFIED")
        self.assertEqual(observation(self.success()+["PRIVATE"],[],self.rows(),("0","0")),"UNCLASSIFIED")

    def test_timeout_truncated_or_unknown_not_classified(self):
        lines=self.failure()
        rows=self.rows("FULL_READY_CANCEL")
        for codes in (("124","0"),("0","141"),("1","0"),("0","1"),("0","0","0")):
            self.assertEqual(observation(lines,[],rows,codes),"UNCLASSIFIED")
        for bad in (None,lines[:-5],lines+["OTHER"],lines+[""]*513):
            self.assertEqual(observation(bad,[],rows,("0","0")),"UNCLASSIFIED")

    def test_cli_only_fixed_enum_and_no_raw(self):
        with tempfile.TemporaryDirectory() as td:
            d=Path(td); f=d/"instrument"; b=d/"before"; a=d/"after"
            f.write_text("\n".join(self.failure()),encoding="utf-8")
            b.write_text("",encoding="ascii")
            a.write_text("".join("I/NEXT_B2B_PHASE_A( "+pid+"): "+value+"\n" for pid,value in self.rows("FULL_READY_CANCEL")),encoding="ascii")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main([str(f),str(b),str(a),"0","0"]),0)
            self.assertEqual(out.getvalue(),"STAGE_FULL_READY_CANCEL\n")
            f.write_bytes(b"PRIVATE\xff\n")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main([str(f),str(b),str(a),"0","0"]),1)
            self.assertEqual(out.getvalue(),"UNCLASSIFIED\n")

if __name__=="__main__":
    unittest.main()
