"""Synthetic integration tests for exact marker order/PID/primary diagnostics; no device."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from recipe_copy_runtime_markers import MARKERS, MarkerRejected, main, parse_delta, read_history

SEL="V1|ACTUAL|NORMAL|EN|OPEN_SECOND|LAYOUT|CARD|U|NONE|NONE|OPERATION_FAILED|EXPECTED_1|NONE"
LAY="V1|ACTUAL|NORMAL|EN|OPEN_SECOND|CARD|U|NONE|PREDICATE|P|P|1|P|P|N|N|N|N|F|P|P"
FG="V2|COMPONENT|NORMAL|EN|COOPERATIVE_CANCEL|INITIAL_COMPONENT|READER|NONE|NONE|READINESS_TIMEOUT|NONE|NONE|NONE"

def event(tag,payload,pid="101"):
    return f"I/{tag}( {pid}): {payload}"

def markers(method,pid="101"):
    return [event("NEXT_COPY_DRAFT",value,pid) for value in MARKERS[method]]

def cleanup(method="ACTUAL",pid="101"):
    return [event("NEXT_COPY_DRAFT",x,pid) for x in MARKERS[method] if x in {"LANG_RESTORED","HOST_CLOSED"}]

class RecipeCopyRuntimeMarkersTest(unittest.TestCase):
    def test_both_exact_normal_success_sequences(self):
        for method in ("ACTUAL","COMPONENT"):
            result=parse_delta([],markers(method),method,"NORMAL",True)
            self.assertTrue(result.passed)
            self.assertEqual(result.markers,MARKERS[method])
            self.assertIsNone(result.diagnostic)

    def test_failure_diagnostics_never_accept(self):
        for method,tag,payload in [
            ("ACTUAL","NEXT_UI_SELECTOR_FAIL",SEL),
            ("ACTUAL","NEXT_UI_LAYOUT_FAIL",LAY),
            ("COMPONENT","NEXT_COPY_DRAFT_FOREGROUND",FG),
        ]:
            evidence=[event(tag,payload)]+cleanup(method)
            result=parse_delta([],evidence,method,"NORMAL",False)
            self.assertFalse(result.passed)
            self.assertEqual(result.diagnostic,(tag,payload))
            with self.assertRaises(MarkerRejected):
                parse_delta([],evidence,method,"NORMAL",True)

    def test_failed_method_with_all_markers_or_no_markers_is_failure(self):
        for method in ("ACTUAL","COMPONENT"):
            for evidence in (markers(method),[],cleanup(method)):
                result=parse_delta([],evidence,method,"NORMAL",False)
                self.assertFalse(result.passed)
                self.assertIsNone(result.diagnostic)

    def test_pid_exact_and_marker_order(self):
        evidence=markers("ACTUAL")
        for bad in [evidence[:1]+markers("ACTUAL","102")[1:],
                    evidence[:2]+evidence[:1]+evidence[2:],
                    evidence[:-1],evidence+evidence[-1:]]:
            with self.assertRaises(MarkerRejected):
                parse_delta([],bad,"ACTUAL","NORMAL",True)
        with self.assertRaises(MarkerRejected):
            parse_delta([],[event("NEXT_UI_LAYOUT_FAIL",LAY)]+cleanup(pid="102"),"ACTUAL","NORMAL",False)

    def test_primary_after_cleanup_duplicate_and_positive_after_rejected(self):
        first=event("NEXT_UI_LAYOUT_FAIL",LAY)
        for bad in [cleanup()+[first],
                    [first,event("NEXT_UI_SELECTOR_FAIL",SEL)]+cleanup(),
                    [first]+markers("ACTUAL")[:1]+cleanup()]:
            with self.assertRaises(MarkerRejected):
                parse_delta([],bad,"ACTUAL","NORMAL",False)

    def test_bad_lane_injected_payload_unknown_and_history_rejected(self):
        for bad in [[event("NEXT_UI_LAYOUT_FAIL",LAY.replace("|NORMAL|","|COMPACT|"))],
                    [event("NEXT_UI_LAYOUT_FAIL",LAY+"|RAW_SECRET")],
                    [event("NEXT_COPY_DRAFT","RAW_SECRET")],
                    [event("OTHER_TAG","RAW_SECRET")],
                    [event("NEXT_UI_LAYOUT_FAIL",LAY,pid="021")],
                    [event("NEXT_UI_LAYOUT_FAIL",LAY,pid="2147483648")]]:
            with self.assertRaises(MarkerRejected):
                parse_delta([],bad,"ACTUAL","NORMAL",False)
        with self.assertRaises(MarkerRejected):
            parse_delta(markers("ACTUAL")[:1],markers("ACTUAL"),"ACTUAL","NORMAL",True)
        with self.assertRaises(MarkerRejected):
            parse_delta([],markers("ACTUAL"),"ACTUAL","COMPACT",True)

    def test_cli_success_and_failure_outputs_exact_fixed(self):
        with tempfile.TemporaryDirectory() as folder:
            before=Path(folder)/"before"
            after=Path(folder)/"after"
            before.write_text("--------- beginning of main\n",encoding="utf-8")
            after.write_text("\n".join(markers("ACTUAL"))+"\n",encoding="utf-8")
            stream=io.StringIO()
            with contextlib.redirect_stdout(stream):
                self.assertEqual(main([str(before),str(after),"ACTUAL","NORMAL","0"]),0)
            expected=["NEXT_RECIPE_COPY_STAGE_B_ACTUAL_MARKER=ACTUAL:"+m for m in MARKERS["ACTUAL"]]
            self.assertEqual(stream.getvalue().splitlines(),expected+["NEXT_RECIPE_COPY_STAGE_B_UI_ACCEPTANCE=ACTUAL:NORMAL"])
            after.write_text(event("NEXT_UI_LAYOUT_FAIL",LAY)+"\n"+"\n".join(cleanup())+"\n",encoding="utf-8")
            stream=io.StringIO()
            with contextlib.redirect_stdout(stream):
                self.assertEqual(main([str(before),str(after),"ACTUAL","NORMAL","1"]),1)
            self.assertEqual(stream.getvalue().splitlines(),[
                "QA_UI_PRIMARY_FAILURE=NEXT_UI_LAYOUT_FAIL:"+LAY,
                "QA_UI_FAILURE_MARKER_COUNT=2","QA_UI_METHOD_NOT_ACCEPTED"])

    def test_cli_malformed_raw_and_oversized_file_never_exposed(self):
        with tempfile.TemporaryDirectory() as folder:
            before=Path(folder)/"before";after=Path(folder)/"after"
            before.write_text("",encoding="utf-8")
            for raw in [b"RAW_SECRET\n",b"\xff",b"x"*65537]:
                after.write_bytes(raw)
                stream=io.StringIO()
                with contextlib.redirect_stdout(stream):
                    with self.assertRaises(MarkerRejected) as failure:
                        main([str(before),str(after),"ACTUAL","NORMAL","1"])
                self.assertEqual(stream.getvalue(),"")
                self.assertNotIn("RAW_SECRET",str(failure.exception))
            after.write_text("--------- beginning of main\n",encoding="utf-8")
            self.assertEqual(read_history(after),[])
            with self.assertRaises(MarkerRejected):
                main([str(before),str(after),"ACTUAL","NORMAL","01"])

if __name__=="__main__":
    unittest.main()
