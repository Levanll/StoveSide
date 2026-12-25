import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from full_copy_b2b_controlled_normal_gate import INST_METHODS, EXPECTED, instrumentation_report, instrumentation_main, read_markers, marker_sequence, marker_main, shell_categories, shell_main, controlled_marker_sequence, controlled_markers_main, controlled_shell_main, read_probes, probe_delta, probe_complete, probes_main

class FullCopyB2BControlledNormalGateTest(unittest.TestCase):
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

    def test_instrumentation_exact_positive_for_diagnostic(self):
        for cls, methods in INST_METHODS.items():
            for method in methods:
                r = instrumentation_report(self.instrument_lines(cls, method), cls, method)
                self.assertIsNone(r["error"])
                self.assertEqual(r["status_codes"], ("1", "0"))
                self.assertFalse(r["excess"])
                self.assertEqual(r["failure_kind"], "NONE")
                self.assertIsNone(r["fixture_line"])

    def test_instrumentation_malformed_reserved_prefix_never_hidden_in_success(self):
        cls = "cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method = "actualNormalProfileOnly"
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
        cls = "cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method = "actualNormalProfileOnly"
        valid = self.instrument_lines(cls, method)
        bad = valid[:3] + ["INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: PRIVATE",
            "    at cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest.actualNormalProfileOnly(CoordinatedExportPrePickerUiTest.kt:321)"] + valid[3:]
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
        cls = "cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method = "actualNormalProfileOnly"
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
        cls = "cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method = "actualNormalProfileOnly"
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
        cls="cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method="actualNormalProfileOnly"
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
        cls="cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method="actualNormalProfileOnly"
        valid=self.instrument_lines(cls,method)
        result=valid.index("INSTRUMENTATION_RESULT: stream=")
        for position in (0,3,6,8,result,result+1,len(valid)-2):
            for injected in ("java.lang.AssertionError: PRIVATE","    at cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest.actualNormalProfileOnly(CoordinatedExportPrePickerUiTest.kt:321)",
                             "arbitrary continuation","failures!!!","FAILURES!!! ","onError: anything"):
                r=instrumentation_report(valid[:position]+[injected]+valid[position:],cls,method)
                self.assertIsNotNone(r["error"])
                self.assertIsNone(r["fixture_line"])
        # Even a plausible class continuation is only legal once while start
        # stream key is active; cannot be replayed during pass or summary.
        self.assertIsNotNone(instrumentation_report(valid[:6]+[cls+":"]+valid[6:],cls,method)["error"])

    def test_instrumentation_exact_stream_boundary_and_time_summary(self):
        cls="cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method="actualNormalProfileOnly"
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
        cls = "cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest"
        method = "actualNormalProfileOnly"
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
                " at cn.levanll.stoveside.ui.CoordinatedExportPrePickerUiTest.actualNormalProfileOnly(CoordinatedExportPrePickerUiTest.kt:321)"] + valid[3:]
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



    def sample_rows(self):
        markers=["BEFORE_EMPTY_DENIED","PERMISSION_LAUNCH_DENIED_ONCE",
                 "ACTIVITY_WIDTH_BELOW_360","ACTIVITY_FONT_ONE","APP_WIDTH_AT_LEAST_360",
                 "APP_FONT_ONE","ACTIVITY_ORIGINAL_PROFILE_FALSE","AFTER_EMPTY_DENIED"]
        return [(tag,"100",marker) for (tag,_),marker in zip(EXPECTED,markers)]

    def test_profile_exact_observation_and_consistency(self):
        rows=self.sample_rows()
        self.assertTrue(marker_sequence([],rows))
        for width in ("UNDEFINED_OR_INVALID","BELOW_360","AT_LEAST_360"):
            for font in ("ONE","TWO","OTHER_POSITIVE","INVALID"):
                for permission in ("PERMISSION_LAUNCH_DENIED_ONCE","PERMISSION_LAUNCH_NO_DIALOG_DENIED"):
                    candidate=list(rows)
                    candidate[1]=(rows[1][0],"100",permission)
                    candidate[2]=(rows[2][0],"100","ACTIVITY_WIDTH_"+width)
                    candidate[3]=(rows[3][0],"100","ACTIVITY_FONT_"+font)
                    truth=width=="AT_LEAST_360" and font=="ONE"
                    candidate[6]=(rows[6][0],"100","ACTIVITY_ORIGINAL_PROFILE_"+("TRUE" if truth else "FALSE"))
                    self.assertTrue(marker_sequence([],candidate))
                    candidate[6]=(rows[6][0],"100","ACTIVITY_ORIGINAL_PROFILE_"+("FALSE" if truth else "TRUE"))
                    self.assertFalse(marker_sequence([],candidate))

    def test_profile_missing_duplicate_wrong_tag_order_pid_or_contradiction(self):
        rows=self.sample_rows()
        for bad in (rows[:-1],rows+[rows[-1]],rows[:3]+[rows[2]]+rows[4:],
                    [rows[1],rows[0]]+rows[2:],rows[:3]+[(rows[3][0],"101",rows[3][2])]+rows[4:],
                    rows[:1]+[(rows[0][0],"100",rows[1][2])]+rows[2:],
                    rows[:5]+[(rows[5][0],"100","APP_FONT_PRIVATE")]+rows[6:]):
            self.assertFalse(marker_sequence([],bad))
        self.assertFalse(marker_sequence([rows[0]],rows))

    def test_profile_marker_cli_fixed_output_and_malformed_refusal(self):
        rows=self.sample_rows()
        with tempfile.TemporaryDirectory() as td:
            b,a=Path(td)/"before",Path(td)/"after"
            b.write_bytes(b"")
            a.write_text("".join("I/"+tag+"( "+pid+"): "+value+"\n" for tag,pid,value in rows),encoding="ascii")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(marker_main([str(b),str(a)]),0)
            self.assertEqual(out.getvalue(),"".join("NEXT_B2B_NORMAL_PROFILE_OBSERVED="+value+"\n" for _,_,value in rows))
            for raw in (b"PRIVATE\xff\n",b"PRIVATE\n",b"I/NEXT_B2B_PROFILE_DIAG(0): AFTER_EMPTY_DENIED\n",
                        b"I/NEXT_B2B_PROFILE_DIAG(2147483648): AFTER_EMPTY_DENIED\n",
                        b"I/NEXT_B2B_PROFILE_DIAG(1): AFTER_EMPTY_DENIED",b"X"*8193):
                a.write_bytes(raw)
                self.assertIsNone(read_markers(a))
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(marker_main([str(b),str(a)]),1)
                self.assertEqual(out.getvalue(),"QA_NORMAL_PROFILE_MARKER_INVALID\n")

    def test_shell_width_proxy_and_global_width_independent(self):
        s=["Physical size: 720x1440"]
        d=["Physical density: 320"]
        self.assertEqual(shell_categories(s,d,["null"],["config: en-rUS-sw320dp-w320dp-h640dp-v34","abi: x86_64"]),
            ("SHELL_WM_SOURCE_PHYSICAL","SHELL_WIDTH_PROXY_AT_LEAST_360","SHELL_FONT_NULL_TEXT","GLOBAL_WIDTH_BELOW_360"))
        self.assertEqual(shell_categories(["Physical size: 720x1440","Override size: 719x1440"],d,["2.0"],["config: en-w360dp-v34"]),
            ("SHELL_WM_SOURCE_OVERRIDE_PRESENT","SHELL_WIDTH_PROXY_BELOW_360","SHELL_FONT_TWO","GLOBAL_WIDTH_AT_LEAST_360"))
        self.assertEqual(shell_categories(s,["Physical density: 320","Override density: 321"],["1.00"],["config: en-sw360dp-v34"]),
            ("SHELL_WM_SOURCE_OVERRIDE_PRESENT","SHELL_WIDTH_PROXY_BELOW_360","SHELL_FONT_ONE","GLOBAL_WIDTH_UNKNOWN"))

    def test_shell_rejects_malformed_or_ambiguous_and_font_categories(self):
        s=["Physical size: 720x1440"]; d=["Physical density: 320"]; f=["1"]; c=["config: en-w360dp-v34"]
        for value,kind in (("1.25","OTHER_POSITIVE"),("0","INVALID"),("nan","INVALID"),("1e0","INVALID")):
            self.assertEqual(shell_categories(s,d,[value],c)[2],"SHELL_FONT_"+kind)
        for raw in ((["Physical size: 0x1440"],d,f,c),(s,["Physical density: 0"],f,c),
                    (s,d,["1","2"],c),(s,d,f,["config: en-w360dp-w320dp-v34"]),
                    (s,d,f,["config: en-w0dp-v34"]),(s,d,f,c+c),(None,d,f,c)):
            self.assertIsNone(shell_categories(*raw))

    def test_shell_cli_bounded_no_raw_output(self):
        with tempfile.TemporaryDirectory() as td:
            files=[Path(td)/str(i) for i in range(4)]
            for p,value in zip(files,["Physical size: 720x1440","Physical density: 320","1.0","config: en-w360dp-v34"]):
                p.write_text(value+"\n",encoding="ascii")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(shell_main([str(p) for p in files]),0)
            self.assertEqual(out.getvalue().splitlines(),["NEXT_B2B_NORMAL_SHELL_OBSERVED=SHELL_WM_SOURCE_PHYSICAL",
                "NEXT_B2B_NORMAL_SHELL_OBSERVED=SHELL_WIDTH_PROXY_AT_LEAST_360","NEXT_B2B_NORMAL_SHELL_OBSERVED=SHELL_FONT_ONE",
                "NEXT_B2B_NORMAL_SHELL_OBSERVED=GLOBAL_WIDTH_AT_LEAST_360"])
            for raw in (b"PRIVATE\xff\n",b"PRIVATE\x00\n",b"X"*4097,b"NO NEWLINE"):
                files[0].write_bytes(raw)
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(shell_main([str(p) for p in files]),1)
                self.assertEqual(out.getvalue(),"QA_NORMAL_PROFILE_SHELL_INVALID\n")

    def test_controlled_actual_marker_requires_positive_activity_and_app(self):
        rows=self.sample_rows()
        self.assertFalse(controlled_marker_sequence([],rows))
        rows[2]=(rows[2][0],"100","ACTIVITY_WIDTH_AT_LEAST_360")
        rows[6]=(rows[6][0],"100","ACTIVITY_ORIGINAL_PROFILE_TRUE")
        self.assertTrue(controlled_marker_sequence([],rows))
        for index,marker in ((3,"ACTIVITY_FONT_TWO"),(4,"APP_WIDTH_BELOW_360"),
                             (5,"APP_FONT_INVALID"),(6,"ACTIVITY_ORIGINAL_PROFILE_FALSE")):
            bad=list(rows);bad[index]=(bad[index][0],"100",marker)
            self.assertFalse(controlled_marker_sequence([],bad))
        self.assertFalse(controlled_marker_sequence([],rows[:-1]))
        self.assertFalse(controlled_marker_sequence([],rows[:2]+[(rows[2][0],"101",rows[2][2])]+rows[3:]))
        with tempfile.TemporaryDirectory() as td:
            b,a=Path(td)/"before",Path(td)/"after"
            b.write_bytes(b"")
            a.write_text("".join("I/"+tag+"( "+pid+"): "+value+"\n" for tag,pid,value in rows),encoding="ascii")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(controlled_markers_main([str(b),str(a)]),0)
            self.assertEqual(out.getvalue(),"".join("NEXT_B2B_CONTROLLED_NORMAL_OBSERVED="+value+"\n" for _,_,value in rows))

    def test_controlled_shell_exact_override_and_global_gate(self):
        with tempfile.TemporaryDirectory() as td:
            files=[Path(td)/str(i) for i in range(4)]
            good=["Physical size: 720x1440\nOverride size: 800x1600",
                  "Physical density: 240\nOverride density: 320","null","config: en-w400dp-v34"]
            def invoke(values):
                for p,value in zip(files,values):
                    p.write_text(value+"\n",encoding="ascii")
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    rc=controlled_shell_main([str(p) for p in files])
                return rc,out.getvalue()
            rc,out=invoke(good)
            self.assertEqual(rc,0)
            self.assertIn("NEXT_B2B_CONTROLLED_NORMAL_SHELL_OBSERVED=SHELL_FONT_NULL_TEXT",out)
            for index,bad in ((0,"Physical size: 720x1440\nOverride size: 801x1600"),
                              (1,"Physical density: 240\nOverride density: 300"),
                              (2,"2.0"),(3,"config: en-w359dp-v34"),(3,"config: en-sw400dp-v34")):
                values=list(good);values[index]=bad
                self.assertEqual(invoke(values),(1,"QA_CONTROLLED_NORMAL_SHELL_INVALID\n"))

    def test_exact_two_probe_sequences_all_raw_nullable_classes(self):
        for raw in ("ABSENT","ONE","ONE_DOT_ZERO","ONE_DOT_ZERO_ZERO"):
            first=[("101","PROFILE_BASELINE_"+raw+"_BITS_ONE")]
            last=first+[("102","PROFILE_FINAL_"+raw+"_BITS_ONE")]
            self.assertTrue(probe_delta([],first,"BASELINE",raw))
            self.assertTrue(probe_delta(first,last,"FINAL",raw))
            self.assertTrue(probe_complete(last,raw))
            self.assertFalse(probe_complete(last,"OTHER"))
            self.assertFalse(probe_delta(first,last,"CANONICAL",raw))
            self.assertFalse(probe_delta(first,last,"EFFECTIVE",raw))

    def test_probe_missing_extra_changed_prefix_wrong_raw_or_phase(self):
        first=[("101","PROFILE_BASELINE_ABSENT_BITS_ONE")]
        last=first+[("102","PROFILE_FINAL_ABSENT_BITS_ONE")]
        self.assertFalse(probe_delta([],last,"BASELINE","ABSENT"))
        self.assertFalse(probe_delta([],last,"FINAL","ABSENT"))
        self.assertFalse(probe_delta(first,[("999",first[0][1]),last[1]],"FINAL","ABSENT"))
        for bad in (last[:-1],last+[last[-1]],list(reversed(last)),
                    first+[("102","PROFILE_FINAL_ONE_DOT_ZERO_BITS_ONE")],
                    first+[("102","PROFILE_CANONICAL_ONE_DOT_ZERO_BITS_ONE")],
                    first+[("102","PROFILE_FINAL_ABSENT_BITS_TWO")]):
            self.assertFalse(probe_complete(bad,"ABSENT"))
            self.assertFalse(probe_delta(first,bad,"FINAL","ABSENT"))

    def test_probe_cli_fixed_and_malformed_no_raw(self):
        with tempfile.TemporaryDirectory() as td:
            a,b,c=[Path(td)/x for x in ("a","b","c")]
            a.write_bytes(b"")
            b.write_bytes(b"I/NEXT_B2B_PROFILE( 101): PROFILE_BASELINE_ABSENT_BITS_ONE\n")
            c.write_bytes(b.read_bytes()+b"I/NEXT_B2B_PROFILE( 102): PROFILE_FINAL_ABSENT_BITS_ONE\n")
            for args,expected in (([str(a),str(b),"BASELINE","ABSENT"],"NEXT_B2B_CONTROLLED_NORMAL_PROBE_PASS=BASELINE\n"),
                    ([str(b),str(c),"FINAL","ABSENT"],"NEXT_B2B_CONTROLLED_NORMAL_PROBE_PASS=FINAL\n"),
                    (["complete",str(c),"ABSENT"],"QA_CONTROLLED_NORMAL_TWO_PROBE_SEQUENCE=passed\n")):
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(probes_main(args),0)
                self.assertEqual(out.getvalue(),expected)
            for raw in (b"PRIVATE\xff\n",b"I/NEXT_B2B_PROFILE( 0): PRIVATE\n",b"X"*8193,
                        b"I/NEXT_B2B_PROFILE( 101): PROFILE_FINAL_ABSENT_BITS_ONE"):
                c.write_bytes(raw)
                self.assertIsNone(read_probes(c))
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(probes_main(["complete",str(c),"ABSENT"]),1)
                self.assertEqual(out.getvalue(),"QA_CONTROLLED_NORMAL_PROBE_INVALID\n")

if __name__=="__main__":
    unittest.main()
