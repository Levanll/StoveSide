import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from draft_row_runtime_gate import INST_METHODS, expected_markers, instrumentation_report, instrumentation_main, read_markers, marker_sequence, marker_main

class DraftRowRuntimeGateTest(unittest.TestCase):
    def instrument_lines(self, cls, method):
        # Canonical Android raw stream: two singleton bundles, multiline result
        # stream, one exact JUnit summary, one final Activity.RESULT_OK code.
        def bundle(code):
            return [
                "INSTRUMENTATION_STATUS: class=" + cls,
                "INSTRUMENTATION_STATUS: current=1",
                "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
                "INSTRUMENTATION_STATUS: numtests=1",
                "INSTRUMENTATION_STATUS: stream=" + ("" if code=="1" else "."),
            ] + ([cls + ":"] if code=="1" else []) + [
                "INSTRUMENTATION_STATUS: test=" + method,
                "INSTRUMENTATION_STATUS_CODE: " + code,
            ]
        return bundle("1") + bundle("0") + [
            "INSTRUMENTATION_RESULT: stream=", "", "Time: 1.234", "",
            "OK (1 test)", "", "INSTRUMENTATION_CODE: -1", "",
        ]

    def test_instrumentation_exact_positive_for_exact_preview_method(self):
        for cls, methods in INST_METHODS.items():
            for method in methods:
                r = instrumentation_report(self.instrument_lines(cls, method), cls, method)
                self.assertIsNone(r["error"])
                self.assertEqual(r["status_codes"], ("1", "0"))
                self.assertFalse(r["excess"])
                self.assertEqual(r["failure_kind"], "NONE")
                self.assertIsNone(r["fixture_line"])

    def test_instrumentation_malformed_reserved_prefix_never_hidden_in_success(self):
        cls = "cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method = "actualDraftRowsNormalEn"
        valid = self.instrument_lines(cls, method)
        for malformed in (
            "INSTRUMENTATION_STATUS_CODE:-2",
            "INSTRUMENTATION_STATUS_CODE:  -2",
            "INSTRUMENTATION_STATUS_CODE : -2",
            " INSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS:stack=private synthetic label",
            "INSTRUMENTATION_STATUS : stack=private synthetic label",
            "INSTRUMENTATION_RESULT:shortMsg=private synthetic label",
            "INSTRUMENTATION_CODE:-2",
            "INSTRUMENTATION_CODE : -2",
            "INSTRUMENTATION_CODE: -1 ",
            "INSTRUMENTATION_STATUS_CODE",
            "INSTRUMENTATION_STATUS_EXTRA: anything",
            "INSTRUMENTATION-CODE: -2",
            "instrumentation_status_code: -2",
            "\u200bINSTRUMENTATION_STATUS_CODE: -2",
            "INSTRUMENTATION_STATUS: key without equals",
        ):
            # Inject into the first status bundle; all genuine nominal pass
            # markers remain present, so a parser that ignores this line fails.
            r = instrumentation_report(valid[:3] + [malformed] + valid[3:], cls, method)
            self.assertIsNotNone(r["error"], malformed)
        self.assertEqual(instrumentation_report(valid[:3] +
            ["INSTRUMENTATION_STATUS_CODE:-2"] + valid[3:], cls, method)["status_codes"],
            ("OTHER", "1", "0"))

    def test_instrumentation_exact_stack_never_accepted_with_success_codes(self):
        cls = "cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method = "actualDraftRowsNormalEn"
        valid = self.instrument_lines(cls, method)
        bad = valid[:3] + ["INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: PRIVATE",
            "    at cn.levanll.stoveside.ui.DraftRowIdentityUiTest.actualDraftRowsNormalEn(DraftRowIdentityUiTest.kt:321)"] + valid[3:]
        r = instrumentation_report(bad, cls, method)
        self.assertEqual(r["error"], "QA_INSTRUMENTATION_STACK_PRESENT")
        self.assertEqual(r["failure_kind"], "ASSERTION")
        self.assertEqual(r["fixture_line"], "321")
        self.assertEqual(r["status_codes"], ("1", "0"))
        self.assertIsNotNone(instrumentation_report(valid[:3] +
            ["INSTRUMENTATION_STATUS: STACK="] + valid[3:], cls, method)["error"])
        self.assertIsNotNone(instrumentation_report(valid[:16] +
            ["INSTRUMENTATION_RESULT: stack=private"] + valid[16:], cls, method)["error"])

    def test_instrumentation_status_result_order_and_singleton_identity_fail_closed(self):
        cls = "cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method = "actualDraftRowsNormalEn"
        valid = self.instrument_lines(cls, method)
        self.assertIsNotNone(instrumentation_report(valid, cls, "other")["error"])
        self.assertIsNotNone(instrumentation_report(valid, cls, "actualUnknownComponentMethod")["error"])
        for bad in (
            valid[:7] + ["INSTRUMENTATION_STATUS_CODE: -2"] + valid[7:],
            valid[:7] + ["INSTRUMENTATION_STATUS_CODE: 0"] + valid[8:],
            valid[:7] + ["INSTRUMENTATION_STATUS_CODE: 2"] + valid[8:],
            valid[:1] + [valid[0]] + valid[1:],
            valid[:1] + ["INSTRUMENTATION_RESULT: stream="] + valid[1:],
            valid[:16] + [valid[0]] + valid[16:],
            valid[:16] + ["INSTRUMENTATION_RESULT: shortMsg=abort"] + valid[16:],
            valid[:16] + ["INSTRUMENTATION_RESULT: longMsg=abort"] + valid[16:],
            valid[:16] + ["INSTRUMENTATION_RESULT: stream="] + valid[16:],
            valid[:-2] + ["INSTRUMENTATION_CODE: 0", ""],
            valid + ["INSTRUMENTATION_STATUS_CODE: -2"],
            valid + ["INSTRUMENTATION_CODE: -1"],
            valid[:-2],
        ):
            self.assertIsNotNone(instrumentation_report(bad, cls, method)["error"])
        wrong_identity = [x.replace("current=1", "current=2") for x in valid]
        self.assertIsNotNone(instrumentation_report(wrong_identity, cls, method)["error"])

    def test_instrumentation_contradictory_failure_skip_and_ok_summaries_fail_closed(self):
        cls = "cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method = "actualDraftRowsNormalEn"
        valid = self.instrument_lines(cls, method)
        for bad in (
            "OK (0 tests)", "OK (2 tests)", "OK (1 test)", "OK (1 test) ",
            "Tests run: 1, Failures: 1", "FAILURES!!!", "There was 1 failure:",
            "There were 2 errors:", "Test run failed", "Skipped 1 test", "Ignored 1 test",
            "INSTRUMENTATION_RESULT: stream=OK (0 tests)",
            "INSTRUMENTATION_RESULT: stream=FAILURE",
            "INSTRUMENTATION_STATUS: stream=ERROR",
        ):
            r = instrumentation_report(valid[:-2] + [bad] + valid[-2:], cls, method)
            self.assertIsNotNone(r["error"], bad)
        early_summary = valid[:3] + ["OK (1 test)"] + valid[3:]
        self.assertIsNotNone(instrumentation_report(early_summary, cls, method)["error"])

    def test_instrumentation_unknown_case_aliased_status_result_keys_refuse(self):
        cls="cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method="actualDraftRowsNormalEn"
        valid=self.instrument_lines(cls,method)
        result=valid.index("INSTRUMENTATION_RESULT: stream=")
        for injected in ("INSTRUMENTATION_STATUS: failures=1","INSTRUMENTATION_STATUS: bogus=1",
                         "INSTRUMENTATION_STATUS: ID=AndroidJUnitRunner","INSTRUMENTATION_STATUS: Stream=",
                         "INSTRUMENTATION_STATUS: CLASS="+cls):
            self.assertIsNotNone(instrumentation_report(valid[:3]+[injected]+valid[3:],cls,method)["error"])
        for injected in ("INSTRUMENTATION_RESULT: failures=1","INSTRUMENTATION_RESULT: bogus=1",
                         "INSTRUMENTATION_RESULT: Stream=","INSTRUMENTATION_RESULT: stream=FAILURE",
                         "INSTRUMENTATION_RESULT: stream=anything"):
            self.assertIsNotNone(instrumentation_report(valid[:result]+[injected]+valid[result:],cls,method)["error"])
        for k,v in (("id=AndroidJUnitRunner","id=OTHER"),("numtests=1","numtests=2"),
                    ("current=1","current=2")):
            changed=[x.replace(k,v) for x in valid]
            self.assertIsNotNone(instrumentation_report(changed,cls,method)["error"])

    def test_instrumentation_ordinary_nonstream_text_or_stack_never_passes(self):
        cls="cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method="actualDraftRowsNormalEn"
        valid=self.instrument_lines(cls,method)
        result=valid.index("INSTRUMENTATION_RESULT: stream=")
        for position in (0,3,6,8,result,result+1,len(valid)-2):
            for injected in ("java.lang.AssertionError: PRIVATE","    at cn.levanll.stoveside.ui.DraftRowIdentityUiTest.actualDraftRowsNormalEn(DraftRowIdentityUiTest.kt:321)",
                             "arbitrary continuation","failures!!!","FAILURES!!! ","onError: anything"):
                r=instrumentation_report(valid[:position]+[injected]+valid[position:],cls,method)
                self.assertIsNotNone(r["error"])
                self.assertIsNone(r["fixture_line"])
        # Even a plausible class continuation is only legal once while start
        # stream key is active; cannot be replayed during pass or summary.
        self.assertIsNotNone(instrumentation_report(valid[:6]+[cls+":"]+valid[6:],cls,method)["error"])

    def test_instrumentation_exact_stream_boundary_and_time_summary(self):
        cls="cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method="actualDraftRowsNormalEn"
        valid=self.instrument_lines(cls,method)
        variants=[
            [x for x in valid if x!=cls+":"],
            [x.replace("INSTRUMENTATION_STATUS: stream=.","INSTRUMENTATION_STATUS: stream=arbitrary") for x in valid],
            [x.replace("Time: 1.234","Time: PRIVATE") for x in valid],
            [x for x in valid if x!="Time: 1.234"],
            valid[:-2]+["Time: 1.234"]+valid[-2:],
            valid[:-2]+[" "] + valid[-2:],
            valid+[" "],
        ]
        for altered in variants:
            self.assertIsNotNone(instrumentation_report(altered,cls,method)["error"])

    def test_instrumentation_cli_fixed_output_invalid_utf8_no_raw_stack(self):
        cls = "cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        method = "actualDraftRowsNormalEn"
        valid = self.instrument_lines(cls, method)
        with tempfile.TemporaryDirectory() as td:
            file = Path(td) / "instrument"
            args = [str(file), cls, method]
            for newline in ("\n", "\r\n"):
                file.write_bytes(newline.join(valid).encode("utf-8"))
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(instrumentation_main(args), 0)
                self.assertEqual(out.getvalue().splitlines(), [
                    "QA_INSTRUMENTATION_STATUS_CODES=1,0",
                    "QA_INSTRUMENTATION_FAILURE_KIND=NONE",
                ])
            bad = valid[:3] + ["INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: PRIVATE",
                " at cn.levanll.stoveside.ui.DraftRowIdentityUiTest.actualDraftRowsNormalEn(DraftRowIdentityUiTest.kt:321)"] + valid[3:]
            file.write_bytes("\n".join(bad).encode("utf-8"))
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(instrumentation_main(args), 1)
            self.assertEqual(out.getvalue().splitlines(), [
                "QA_INSTRUMENTATION_STATUS_CODES=1,0",
                "QA_INSTRUMENTATION_FAILURE_KIND=ASSERTION",
                "QA_INSTRUMENTATION_FIXTURE_LINE=321",
                "QA_INSTRUMENTATION_STACK_PRESENT",
            ])
            for raw in (b"PRIVATE \xff\n", b"A\x00\n", b"A\rB\n", b"A", b"A" * 1048577):
                file.write_bytes(raw)
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(instrumentation_main(args), 1)
                self.assertEqual(out.getvalue(), "QA_INSTRUMENTATION_UNREADABLE\n")



    def test_exact_preview_sequence_and_permission_variants(self):
        for methods in INST_METHODS.values():
            for method in methods:
                for variant in (0,1):
                    values=[sorted(options)[min(variant,len(options)-1)] for options in expected_markers(method)]
                    rows=[("100",value) for value in values]
                    self.assertTrue(marker_sequence([],rows,method))
                    with tempfile.TemporaryDirectory() as td:
                        before,after=Path(td)/"before",Path(td)/"after"
                        before.write_text("",encoding="ascii")
                        after.write_text("".join("I/NEXT_DRAFT_ROW_IDENTITY( 100): "+v+"\n" for v in values),encoding="ascii")
                        out=io.StringIO()
                        with contextlib.redirect_stdout(out):
                            self.assertEqual(marker_main([str(before),str(after),method]),0)
                        self.assertEqual(out.getvalue(),"".join("NEXT_DRAFT_ROW_IDENTITY_MARKER_PASS="+v+"\n" for v in values))

    def test_preview_sequence_missing_extra_duplicate_reordered_pid_or_wrong_method(self):
        method="actualDraftRowsNormalEn"
        rows=[("100",sorted(options)[0]) for options in expected_markers(method)]
        for bad in (rows[:-1], rows+[rows[-1]], rows[:2]+[rows[1]]+rows[3:],
                    [rows[1],rows[0]]+rows[2:], rows[:4]+[("101",rows[4][1])]+rows[5:],
                    rows[:6]+[("100","PERMISSION_LAUNCH_DENIED_ONCE")]+rows[7:],
                    rows[:-1]+[("100","UNKNOWN")]):
            self.assertFalse(marker_sequence([],bad,method))
        self.assertFalse(marker_sequence([rows[0]],rows,method))
        self.assertFalse(marker_sequence([],rows,"actualEmptyEn"))
        self.assertFalse(marker_sequence([],rows,"unknown"))

    def test_preview_marker_malformed_untrusted_content_no_raw_output(self):
        with tempfile.TemporaryDirectory() as td:
            b,a=Path(td)/"before",Path(td)/"after"
            b.write_bytes(b"")
            for raw in (b"PRIVATE\xff\n",b"PRIVATE\n",b"I/NEXT_DRAFT_ROW_IDENTITY(0): UI_FINISHED_NO_APPLY_SAVE_COOK\n",
                        b"I/NEXT_DRAFT_ROW_IDENTITY(2147483648): UI_FINISHED_NO_APPLY_SAVE_COOK\n",
                        b"I/NEXT_DRAFT_ROW_IDENTITY(1): UI_FINISHED_NO_APPLY_SAVE_COOK",b"X"*16385):
                a.write_bytes(raw)
                self.assertIsNone(read_markers(a))
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(marker_main([str(b),str(a),"actualEmptyEn"]),1)
                self.assertEqual(out.getvalue(),"QA_DRAFT_ROW_MARKER_INVALID\n")

    def test_cross_lane_identity_refuses_other_actual_method(self):
        cls="cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        normal="actualDraftRowsNormalEn"
        compact="actualDraftRowsCompactZh"
        self.assertIsNotNone(instrumentation_report(self.instrument_lines(cls,normal),cls,compact)["error"])
        self.assertIsNotNone(instrumentation_report(self.instrument_lines(cls,compact),cls,normal)["error"])

    def test_fixed_fixture_stage_diagnostic_never_contributes_to_acceptance(self):
        cls="cn.levanll.stoveside.ui.DraftRowIdentityUiTest"
        for method in ("actualDraftRowsNormalEn","actualDraftRowsCompactZh"):
            valid=self.instrument_lines(cls,method)
            msg="java.lang.AssertionError: PHASE_BC_FIELD_ISOLATION_LOCATOR_MINUTES_WARNING"
            frame="    at cn.levanll.stoveside.ui.DraftRowIdentityUiTest.exercise(DraftRowIdentityUiTest.kt:321)"
            trace=[msg,frame]
            start=valid[:8]
            failed=[
                "INSTRUMENTATION_STATUS: class="+cls,
                "INSTRUMENTATION_STATUS: current=1",
                "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
                "INSTRUMENTATION_STATUS: numtests=1",
                "INSTRUMENTATION_STATUS: stack="+msg,
                frame,
                "INSTRUMENTATION_STATUS: stream=",
                "Error in "+method+"("+cls+"):",
                *trace,
                "INSTRUMENTATION_STATUS: test="+method,
                "INSTRUMENTATION_STATUS_CODE: -2",
            ]
            final=["INSTRUMENTATION_RESULT: stream=", "", "Time: 1.234", "",
                   "There was 1 failure:","1) "+method+"("+cls+")",*trace,"",
                   "FAILURES!!!","Tests run: 1, Failures: 1","INSTRUMENTATION_CODE: -1",""]
            raw=start+failed+final
            report=instrumentation_report(raw,cls,method)
            self.assertIsNotNone(report["error"])
            self.assertEqual(report["phase_locator"],("BC_FIELD_ISOLATION","MINUTES_WARNING"))
            self.assertEqual(report["status_codes"],("1","-2"))
            # No wrong START identity/grammar can contribute to attribution,
            # even if the later exact failure bundle and summary are present.
            wrong_start=[
                [start[0].replace(cls,cls+"Other"),*start[1:]],
                [x.replace("test="+method,"test=other") for x in start],
                start[:1]+[start[0]]+start[1:],
                [x.replace("id=AndroidJUnitRunner","id=Other") for x in start],
                [x.replace(cls+":","PRIVATE") if x==cls+":" else x for x in start],
                start[:4]+["INSTRUMENTATION_STATUS: stream="+cls+":"]+start[6:],
                start[:-1]+["INSTRUMENTATION_STATUS_CODE:  1"],
            ]
            wrong_failed=[
                [failed[0].replace(cls,cls+"Other"),*failed[1:]],
                [x.replace("test="+method,"test=other") for x in failed],
                failed[:2]+[failed[1]]+failed[2:],
                failed[:5]+[failed[4]]+failed[5:],
                [x.replace("INSTRUMENTATION_STATUS: stack=","INSTRUMENTATION_STATUS : stack=") for x in failed],
                [x.replace("LOCATOR_MINUTES_WARNING","LOCATOR_PRIVATE") for x in failed],
                failed[:6]+["PRIVATE"]+failed[6:],
                [x for x in failed if x!=frame],
                [x.replace("Error in "+method,"Error in other") for x in failed],
                failed[:6]+["INSTRUMENTATION_STATUS: stream=Error in "+method+"("+cls+"):"]+failed[8:],
                failed[:8]+["PRIVATE"]+failed[8:],
                failed[:7]+["INSTRUMENTATION_STATUS: stream="]+failed[7:],
                failed[:-1]+["INSTRUMENTATION_STATUS_CODE: 0"],
            ]
            wrong_final=[
                final[:-2],
                [x.replace("Failures: 1","Failures: 2") for x in final],
                [x.replace("LOCATOR_MINUTES_WARNING","LOCATOR_ROW_TITLE") for x in final],
                [x.replace(".kt:321)",".kt:322)") for x in final],
                final+["INSTRUMENTATION_RESULT: stream="],
            ]
            variants=[s+failed+final for s in wrong_start]+[start+f+final for f in wrong_failed]+[
                start+failed+f for f in wrong_final
            ]
            for case in variants:
                r=instrumentation_report(case,cls,method)
                self.assertIsNotNone(r["error"])
                self.assertIsNone(r["phase_locator"])
            with tempfile.TemporaryDirectory() as td:
                path=Path(td)/"instrument"
                path.write_text("\n".join(raw),encoding="utf-8")
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(instrumentation_main([str(path),cls,method]),1)
                self.assertEqual(out.getvalue().splitlines(),[
                    "QA_INSTRUMENTATION_STATUS_CODES=1,-2",
                    "QA_INSTRUMENTATION_FAILURE_KIND=ASSERTION",
                    "QA_INSTRUMENTATION_FIXTURE_LINE=321",
                    "QA_DRAFT_ROW_FIXTURE_STAGE=BC_FIELD_ISOLATION:MINUTES_WARNING",
                    "QA_INSTRUMENTATION_STACK_PRESENT",
                ])

if __name__=="__main__":
    unittest.main()
