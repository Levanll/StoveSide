"""Synthetic fixed calibration diagnostic parser tests. No Android or pixel/text data."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from recipe_text_calibration_markers import (
    EXPECTED, MARKER, OBSERVATION, FAILURE, CalibrationRejected, main, parse_delta, read_history
)

def line(tag,payload,pid="101"):
    return f"I/{tag}( {pid}): {payload}"

def observation(method,kind,n,bad=False):
    flags=["P"]*n
    if bad:
        flags[-1]="F"
    return "|".join(["V1",method,kind]+flags)

def complete(method,pid="101"):
    return [line(tag,observation(method,payload,n) if tag==OBSERVATION else payload,pid)
            for tag,payload,n in EXPECTED[method]]

def failure(method,point,pid="101"):
    return line(FAILURE,f"V1|{method}|NORMAL|{point}",pid)

def cleanup(pid="101"):
    return [line(MARKER,x,pid) for x in ("LANG_RESTORED","HOST_CLOSED")]

class CalibrationMarkerParserTest(unittest.TestCase):
    def test_exact_success_both_methods(self):
        for method in ("ACTUAL","REFERENCE"):
            r=parse_delta([],complete(method),method,"NORMAL",True)
            self.assertTrue(r.passed)
            self.assertEqual(len(r.events),len(EXPECTED[method]))
            self.assertIsNone(r.primary)
            self.assertEqual(r.cleanup_failures,0)

    def test_semantic_relation_failure_typed_vector_only(self):
        evidence=[line(OBSERVATION,observation("ACTUAL","ORIGINAL",9,True)),
                  failure("ACTUAL","RELATION")]+cleanup()
        r=parse_delta([],evidence,"ACTUAL","NORMAL",False)
        self.assertFalse(r.passed)
        self.assertEqual(r.primary,"RELATION")
        with self.assertRaises(CalibrationRejected):
            parse_delta([],evidence,"ACTUAL","NORMAL",True)
        with self.assertRaises(CalibrationRejected):
            parse_delta([],evidence[:1]+[failure("ACTUAL","CAPTURE")]+cleanup(),"ACTUAL","NORMAL",False)

    def test_reference_pixel_failure_never_accepted(self):
        prefix=complete("REFERENCE")[:5]
        evidence=prefix+[line(OBSERVATION,observation("REFERENCE","PAINT",6,True)),
                         failure("REFERENCE","PIXEL_COMPARE")]+cleanup()
        r=parse_delta([],evidence,"REFERENCE","NORMAL",False)
        self.assertFalse(r.passed)
        self.assertEqual(r.primary,"PIXEL_COMPARE")
        with self.assertRaises(CalibrationRejected):
            parse_delta([],evidence+[line(MARKER,"REFERENCE_NO_DATABASE")],"REFERENCE","NORMAL",False)

    def test_failed_singleton_even_complete_events_is_no_pass(self):
        for method in ("ACTUAL","REFERENCE"):
            for events in (complete(method),[],cleanup()):
                r=parse_delta([],events,method,"NORMAL",False)
                self.assertFalse(r.passed)

    def test_primary_cleanup_failures_and_postcleanup_database(self):
        events=[failure("REFERENCE","HOST"),failure("REFERENCE","CLEANUP"),line(MARKER,"HOST_CLOSED"),failure("REFERENCE","CLEANUP")]
        r=parse_delta([],events,"REFERENCE","NORMAL",False)
        self.assertEqual(r.primary,"HOST")
        self.assertEqual(r.cleanup_failures,2)
        events=complete("ACTUAL")[:-1]+[failure("ACTUAL","DATABASE")]
        self.assertEqual(parse_delta([],events,"ACTUAL","NORMAL",False).primary,"DATABASE")
        with self.assertRaises(CalibrationRejected):
            parse_delta([],cleanup()+[failure("ACTUAL","DATABASE")],"ACTUAL","NORMAL",False)
        with self.assertRaises(CalibrationRejected):
            parse_delta([], [failure("ACTUAL","GUARD"),failure("ACTUAL","HOST")],"ACTUAL","NORMAL",False)

    def test_bad_order_pid_and_extra_marker_rejected(self):
        valid=complete("REFERENCE")
        for bad in [valid[:1]+complete("REFERENCE","102")[1:],valid[:2]+valid[:1]+valid[2:],valid[:-1],
                    valid+[valid[-1]],valid[:1]+[line(OBSERVATION,observation("REFERENCE","FIXED",9))]+valid[1:]]:
            with self.assertRaises(CalibrationRejected):
                parse_delta([],bad,"REFERENCE","NORMAL",True)
        with self.assertRaises(CalibrationRejected):
            parse_delta([], [failure("ACTUAL","HOST"),line(MARKER,"ACTUAL_SEMANTIC_RECONSTRUCTION")],"ACTUAL","NORMAL",False)

    def test_raw_payload_method_profile_invalid_enum_rejected(self):
        for bad in [[line(OBSERVATION,observation("ACTUAL","ORIGINAL",9)+"|RAW_SECRET")],
                    [line(OBSERVATION,observation("ACTUAL","ORIGINAL",9).replace("|P","|123",1))],
                    [line(FAILURE,"V1|ACTUAL|NORMAL|RAW_SECRET")],
                    [failure("REFERENCE","TAB")],
                    [line("OTHER","RAW_SECRET")],
                    [line(MARKER,"ACTUAL_SEMANTIC_RECONSTRUCTION",pid="021")]]:
            method="REFERENCE" if "REFERENCE" in bad[0] else "ACTUAL"
            with self.assertRaises(CalibrationRejected):
                parse_delta([],bad,method,"NORMAL",False)
        with self.assertRaises(CalibrationRejected):
            parse_delta([],complete("ACTUAL"),"ACTUAL","COMPACT",True)
        with self.assertRaises(CalibrationRejected):
            parse_delta(complete("ACTUAL")[:1],complete("ACTUAL"),"ACTUAL","NORMAL",True)

    def test_cli_exact_diagnostic_output_and_no_raw_on_reject(self):
        with tempfile.TemporaryDirectory() as folder:
            before=Path(folder)/"before";after=Path(folder)/"after"
            before.write_text("--------- beginning of main\n",encoding="utf-8")
            after.write_text("\n".join(complete("ACTUAL"))+"\n",encoding="utf-8")
            stream=io.StringIO()
            with contextlib.redirect_stdout(stream):
                self.assertEqual(main([str(before),str(after),"ACTUAL","NORMAL","0"]),0)
            self.assertEqual(stream.getvalue().splitlines()[-1],"QA_CALIBRATION_DIAGNOSTIC_ONLY_ACCEPTANCE=ACTUAL:NORMAL")
            evidence=[line(OBSERVATION,observation("ACTUAL","ORIGINAL",9,True)),failure("ACTUAL","RELATION")]+cleanup()
            after.write_text("\n".join(evidence)+"\n",encoding="utf-8")
            stream=io.StringIO()
            with contextlib.redirect_stdout(stream):
                self.assertEqual(main([str(before),str(after),"ACTUAL","NORMAL","1"]),1)
            self.assertEqual(stream.getvalue().splitlines(),[
                "QA_CAL_FAILED_OBSERVATION="+observation("ACTUAL","ORIGINAL",9,True),
                "QA_CAL_PRIMARY_FAILURE=RELATION","QA_CAL_CLEANUP_FAILURE_COUNT=0","QA_CAL_FAILURE_EVENT_COUNT=3","QA_CAL_METHOD_NOT_ACCEPTED"])
            for bad in (b"RAW_SECRET\n",b"\xff",b"x"*65537):
                after.write_bytes(bad)
                stream=io.StringIO()
                with contextlib.redirect_stdout(stream):
                    with self.assertRaises(CalibrationRejected) as exc:
                        main([str(before),str(after),"ACTUAL","NORMAL","1"])
                self.assertEqual(stream.getvalue(),"")
                self.assertNotIn("RAW_SECRET",str(exc.exception))
            self.assertEqual(read_history(before),[])
            with self.assertRaises(CalibrationRejected):
                main([str(before),str(after),"ACTUAL","NORMAL","01"])

if __name__=="__main__":
    unittest.main()
