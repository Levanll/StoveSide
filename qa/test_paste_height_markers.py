"""Synthetic fixed marker grammar tests. No Android, database or external I/O."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from paste_height_markers import (
    CASES, CLEANUP, FINAL, TAG, FAIL, CLEANFAIL, Rejected, evaluate, main,
    INST_METHODS, instrumentation_report, instrumentation_main,
    POINTERFAIL, COUNTFAIL, WIDTHDIAG, WIDTH_PREFIX, WIDTH_NO_REPRO, width_main,
)

def line(tag, payload, pid=42):
    return f"I/{tag}( {pid}): {payload}"

def positive(payload):
    return line(TAG, payload)

def success():
    return [positive(x) for x in CASES + tuple(v[0] for v in CLEANUP) + (FINAL,)]

def primary(phase, point="DATABASE", gate="DATABASE", profile="NORMAL", locale="EN"):
    return line(FAIL, f"V1|{profile}|{locale}|{phase}|{point}|{gate}")

def cleanup():
    return [positive(x[0]) for x in CLEANUP]

class PasteHeightMarkerParserTest(unittest.TestCase):
    def good(self, events, passed=False, profile="NORMAL", locale="EN"):
        return evaluate([], events, profile, locale, passed)

    def bad(self, events, passed=False, profile="NORMAL", locale="EN", before=None):
        with self.assertRaises(Rejected):
            evaluate([] if before is None else before, events, profile, locale, passed)

    def test_four_independent_successes(self):
        for profile in ("NORMAL", "COMPACT"):
            for locale in ("EN", "ZH"):
                self.assertEqual(self.good(success(), True, profile, locale),
                    {"accepted": True, "primary": None, "cleanup_failures": (),
                     "case_marker_count": 7, "cleanup_marker_count": 3, "pointer": None, "count_detail": None})
        self.assertFalse(self.good(success())["accepted"])

    def test_exact_prefix_phase(self):
        events = [positive(CASES[0])]
        self.assertEqual(self.good(events + [primary("USE", "PREVIEW", "ROOT")] + cleanup())["case_marker_count"], 1)
        for b in (primary("START","NAV","ROOT"), primary("REPLACE","PREVIEW","ROOT"),
                  primary("USE","DATABASE","STATE"), primary("USE","PREVIEW","RAW"),
                  primary("USE","PREVIEW","ROOT",locale="ZH")):
            self.bad(events + [b])
        self.bad(events + [primary("USE","PREVIEW","ROOT")], True)

    def test_cleanup_order_and_no_false_acceptance(self):
        e = [positive(x) for x in CASES]
        self.assertEqual(self.good(e + [line(CLEANFAIL,"LANGUAGE"),positive("HOST_CLOSED"),
            line(CLEANFAIL,"DATABASE_OR_SERVICE")])["cleanup_failures"], ("LANGUAGE","DATABASE_OR_SERVICE"))
        self.bad(e + [line(CLEANFAIL,"HOST")])
        self.bad(e + [line(CLEANFAIL,"LANGUAGE"),line(CLEANFAIL,"LANGUAGE")])
        self.bad(e + [line(CLEANFAIL,"LANGUAGE")] + cleanup() + [positive(FINAL)])
        self.bad(e + [primary("FINAL","CTA_PAIR","STATE")])

    def test_failure_prefix_and_no_case_after(self):
        e = primary("START","NAV","ROOT")
        self.assertFalse(self.good([e]+cleanup())["accepted"])
        for b in ([e,e], [e,positive(CASES[0])], [positive("LANG_RESTORED")],
                  [e,positive("FINAL_DB_UNCHANGED")]):
            self.bad(b)
        self.assertFalse(self.good([])["accepted"])
        self.bad([], True)

    def test_order_pid_raw_and_missing_events(self):
        e=success()
        for b in (e[1:], e[:-1], [e[0]]+e, e+[positive(FINAL)],
                  [line(TAG,"RAW TEXT")], [line(TAG,CASES[0],0)],
                  [line(TAG,CASES[0],2147483648)], [e[0],line(TAG,CASES[1],43)],
                  [line(TAG,CASES[0]+"|RAW")], [line("OTHER",CASES[0])]):
            self.bad(b, True)
        self.bad(e, True,before=[e[0]])

    def test_pointer_exact_vector(self):
        prefix = [positive(CASES[0])]
        detail = "V1|NORMAL|EN|USE|PREVIEW|PREVIEW|Y|MIN_HEIGHT|FALSE|P|P|P|P|P|P|P|F|NA|NA|NA"
        error = primary("USE","PREVIEW","POINTER")
        r=self.good(prefix+[line(POINTERFAIL,detail),error]+cleanup())
        self.assertEqual(r["pointer"],detail)
        self.assertFalse(r["accepted"])
        for b in (detail.replace("|Y|","|N|"), detail.replace("|F|NA|NA|NA","|P|NA|NA|NA"),
                  detail.replace("|FALSE|","|UNKNOWN|"),detail.replace("|NORMAL|EN|","|COMPACT|ZH|"),
                  detail.replace("|USE|PREVIEW|PREVIEW|","|USE|PREVIEW|NEW|"),detail+"|RAW"):
            self.bad(prefix+[line(POINTERFAIL,b),error])
        for b in ([error], [line(POINTERFAIL,detail)], [line(POINTERFAIL,detail),error,error],
                  [line(POINTERFAIL,detail),primary("USE","PREVIEW","ROOT")]):
            self.bad(prefix+b)
        self.bad(prefix+[line(POINTERFAIL,detail),error]+cleanup(), True)

    def test_pointer_optional_size_checks(self):
        detail = "V1|NORMAL|EN|START|NAV|TAB_RECIPES|N|OCCLUSION_CLEAR|FALSE|P|P|P|P|P|P|NA|NA|P|P|F"
        error=primary("START","NAV","POINTER")
        self.assertEqual(self.good([line(POINTERFAIL,detail),error])["pointer"],detail)
        self.bad([line(POINTERFAIL,detail.replace("|NA|NA|P|P|F","|P|NA|P|P|F")),error])

    def test_cli_exact_fixed_output_and_invalid_bytes(self):
        with tempfile.TemporaryDirectory() as td:
            before, after = Path(td)/"before", Path(td)/"after"
            before.write_text("--------- beginning of main\n",encoding="ascii")
            after.write_text("\n".join(success())+"\n",encoding="ascii")
            args=[str(before),str(after),"COMPACT","ZH","0"]
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main(args),0)
            self.assertEqual(out.getvalue().splitlines()[-1],"NEXT_PASTE_HEIGHT_UI_ACCEPTANCE=ZH:COMPACT")
            for raw in (b"A"*65537,b"PRIVATE \xff\n",b"A\r\n",b"A"):
                after.write_bytes(raw)
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(main(args),1)
                self.assertEqual(out.getvalue(),"QA_PASTE_HEIGHT_MARKER_INVALID\n")

    def test_count_zero_one_many_at_exact_failed_stage(self):
        examples = [
            ([], "START","NAV","TAB_RECIPES","ONE","ZERO"),
            ([], "START","NAV","NEW","RECEIPT_ABSENT","ONE"),
            ([], "START","NAV","EDITOR_TITLE","RECEIPT_MAX","MANY"),
            ([], "USE","SHEET","SHEET","SHEET_TIMEOUT","ZERO"),
            ([], "USE","SHEET","SHEET","RAW_TAG_MAX","MANY"),
            ([], "USE","SHEET","APPLY","ABSENT","ONE"),
            ([positive(CASES[0])],"USE","PREVIEW","PREVIEW","BUTTON_LABEL","MANY"),
            ([positive(x) for x in CASES[:2]],"USE","APPLY","SHEET","AWAIT_ABSENT_TIMEOUT","ONE"),
        ]
        for prefix, phase, point, role, stage, cardinality in examples:
            for profile in ("NORMAL","COMPACT"):
                for locale in ("EN","ZH"):
                    payload=f"V1|{profile}|{locale}|{phase}|{point}|{role}|{stage}|{cardinality}"
                    events=prefix+[line(COUNTFAIL,payload),primary(phase,point,"COUNT",profile,locale)]+cleanup()
                    r=self.good(events,False,profile,locale)
                    self.assertEqual(r["count_detail"],payload)
                    self.assertFalse(r["accepted"])
                    self.bad(events,True,profile,locale)

    def test_count_malformed_contradictory_stage_role_lane_fail_closed(self):
        good="V1|NORMAL|EN|USE|SHEET|SHEET|SHEET_MAX|MANY"
        error=primary("USE","SHEET","COUNT")
        for bad in (good.replace("|MANY","|ZERO"),good.replace("|MANY","|ONE"),
                    good.replace("|SHEET_MAX|","|RECEIPT_MAX|"),
                    good.replace("|SHEET|SHEET_MAX|","|PREVIEW|SHEET_MAX|"),
                    good.replace("|NORMAL|EN|","|COMPACT|ZH|"),good.replace("|USE|","|REPLACE|"),
                    good.replace("|SHEET_MAX|","|UNKNOWN|"),good.replace("|MANY","|3"),good+"|RAW",
                    good.replace("|SHEET|SHEET_MAX|","|RAW_LABEL|SHEET_MAX|")):
            self.bad([line(COUNTFAIL,bad),error])
        detail=line(COUNTFAIL,good)
        for events in ([detail], [detail]+cleanup(), [detail,detail,error],
                       [detail,primary("USE","SHEET","ROOT")],
                       [detail,primary("USE","DISH","COUNT")],
                       [error,detail], [detail,positive(CASES[0]),error],
                       [detail,line(POINTERFAIL,"RAW"),error]):
            self.bad(events)

    def test_count_cli_fixed_without_raw_observations(self):
        with tempfile.TemporaryDirectory() as d:
            before,after=Path(d)/"before",Path(d)/"after"
            before.write_text("",encoding="ascii")
            payload="V1|NORMAL|EN|START|NAV|TAB_RECIPES|ONE|ZERO"
            after.write_text("\n".join([line(COUNTFAIL,payload),primary("START","NAV","COUNT")]+cleanup())+"\n",encoding="ascii")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main([str(before),str(after),"NORMAL","EN","1"]),1)
            self.assertEqual(out.getvalue().splitlines(),[
                "QA_PASTE_HEIGHT_COUNT_FAILURE="+payload,
                "QA_PASTE_HEIGHT_PRIMARY_FAILURE=V1|NORMAL|EN|START|NAV|COUNT",
                "QA_PASTE_HEIGHT_FAILURE_PREFIX_COUNT=0:3","QA_PASTE_HEIGHT_METHOD_NOT_ACCEPTED"])
            after.write_text(line(COUNTFAIL,payload+"|PRIVATE") + "\n",encoding="ascii")
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main([str(before),str(after),"NORMAL","EN","1"]),1)
            self.assertEqual(out.getvalue(),"QA_PASTE_HEIGHT_MARKER_INVALID\n")

    def width_events(self, suffix="OBSERVED|EQ|LT|BOUNDED|GT|EQ|IN_RESULT"):
        payload=WIDTH_PREFIX+"|LAYOUT_WIDTH|TRUE|"+suffix
        return [line(WIDTHDIAG,payload),primary("USE","DISABLED_PREVIEW","LAYOUT_WIDTH")]+cleanup()

    def width_good(self, events):
        return evaluate([],events,"NORMAL","EN",False,width_diagnostic=True)

    def width_bad(self, events, passed=False, profile="NORMAL", locale="EN"):
        with self.assertRaises(Rejected):
            evaluate([],events,profile,locale,passed,width_diagnostic=True)

    def test_width_exact_relation_diagnostic_not_feature_pass(self):
        events=self.width_events()
        r=self.width_good(events)
        self.assertEqual(r["width_interpretation"],"SEMANTIC_RECONSTRUCTION_CONSISTENT")
        self.assertEqual(r["primary"],"V1|NORMAL|EN|USE|DISABLED_PREVIEW|LAYOUT_WIDTH")
        self.assertEqual((r["case_marker_count"],r["cleanup_marker_count"]),(0,3))
        self.assertFalse(r["accepted"])
        self.width_bad(events,True)
        self.width_bad(events,profile="COMPACT")
        self.width_bad(events,locale="ZH")
        self.bad(events) # normal parser does not admit diagnostic tag
        self.width_bad(success(),False)
        self.width_bad(success(),True)

    def test_width_unknown_and_read_error_are_not_reconstruction_claim(self):
        for suffix in ("READ_ERROR|NA|NA|UNKNOWN|NA|NA|UNKNOWN",
                       "OBSERVED|UNKNOWN|UNKNOWN|UNBOUNDED|NA|NA|UNKNOWN",
                       "OBSERVED|EQ|LT|BOUNDED|GT|GT|IN_RESULT",
                       "OBSERVED|EQ|LT|BOUNDED|GT|EQ|OUTSIDE_RESULT",
                       "OBSERVED|LT|LT|BOUNDED|GT|EQ|IN_RESULT"):
            self.assertEqual(self.width_good(self.width_events(suffix))["width_interpretation"],"UNRESOLVED")

    def test_width_invalid_relation_raw_and_inconsistent_bounds_fail_closed(self):
        for suffix in ("OBSERVED|EQ|GT|BOUNDED|GT|EQ|IN_RESULT",
                       "OBSERVED|EQ|LT|BOUNDED|EQ|EQ|IN_RESULT",
                       "OBSERVED|EQ|LT|BOUNDED|LT|LT|IN_RESULT",
                       "OBSERVED|EQ|LT|BOUNDED|NA|EQ|IN_RESULT",
                       "OBSERVED|EQ|LT|UNBOUNDED|GT|NA|IN_RESULT",
                       "OBSERVED|320|LT|BOUNDED|GT|EQ|IN_RESULT",
                       "READ_ERROR|EQ|NA|UNKNOWN|NA|NA|UNKNOWN",
                       "OBSERVED|EQ|LT|BOUNDED|GT|EQ|RAW_PIXELS",
                       "OBSERVED|EQ|LT|BOUNDED|GT|EQ|IN_RESULT|PRIVATE"):
            self.width_bad(self.width_events(suffix))

    def test_width_requires_exact_lane_stage_primary_pid_and_no_competing_detail(self):
        events=self.width_events()
        detail,error=events[:2]
        for bad in ([detail], [error]+cleanup(), [detail,error,detail]+cleanup(),
                    [detail,primary("USE","DISABLED_PREVIEW","ROOT")]+cleanup(),
                    [detail.replace("|PREVIEW|LAYOUT_WIDTH","|APPLY|LAYOUT_WIDTH"),error]+cleanup(),
                    [detail.replace("|USE|","|REPLACE|"),error]+cleanup(),
                    [detail.replace("|NORMAL|EN|","|COMPACT|ZH|"),error]+cleanup(),
                    [detail.replace("|TRUE|","|FALSE|"),error]+cleanup(),
                    [detail,error.replace("( 42)","( 43)")]+cleanup(),
                    [detail,line(POINTERFAIL,"PRIVATE"),error]+cleanup(),
                    [detail,line(COUNTFAIL,"PRIVATE"),error]+cleanup()):
            self.width_bad(bad)
        r=self.width_good([primary("USE","DISABLED_PREVIEW","LAYOUT_HEIGHT")]+cleanup())
        self.assertIsNone(r["width_detail"])
        self.assertFalse(r["accepted"])

    def test_width_no_repro_stops_without_case_or_primary(self):
        detail=line(WIDTHDIAG,WIDTH_NO_REPRO)
        events=[detail]+cleanup()
        r=self.width_good(events)
        self.assertEqual(r["width_interpretation"],"NO_REPRO")
        self.assertEqual((r["case_marker_count"],r["cleanup_marker_count"]),(0,3))
        self.assertIsNone(r["primary"])
        self.assertFalse(r["accepted"])
        for bad in ([detail,detail]+cleanup(),
                    [detail,primary("USE","DISABLED_PREVIEW","LAYOUT_WIDTH")]+cleanup(),
                    [detail,positive(CASES[0])]+cleanup(),events+[positive(FINAL)],
                    [detail,positive("HOST_CLOSED")]):
            self.width_bad(bad)
        self.width_bad(events,True)
        self.bad(events)

    def test_width_cli_fixed_evidence_requires_cleanup_and_never_acceptance(self):
        with tempfile.TemporaryDirectory() as d:
            before,after=Path(d)/"before",Path(d)/"after"
            before.write_text("",encoding="ascii")
            args=[str(before),str(after),"NORMAL","EN","1"]
            for events,expected in (
                (self.width_events(),"SEMANTIC_RECONSTRUCTION_CONSISTENT"),
                ([line(WIDTHDIAG,WIDTH_NO_REPRO)]+cleanup(),"NO_REPRO"),
                (self.width_events()[:-1],"INCOMPLETE_CLEANUP"),
                (self.width_events()[:-3]+[line(CLEANFAIL,"LANGUAGE"),positive("HOST_CLOSED"),positive("FINAL_DB_UNCHANGED")],"INCOMPLETE_CLEANUP")):
                after.write_text("\n".join(events)+"\n",encoding="ascii")
                out=io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(width_main(args),1)
                self.assertIn("QA_PASTE_HEIGHT_WIDTH_INTERPRETATION="+expected+"\n",out.getvalue())
                self.assertNotIn("UI_ACCEPTANCE",out.getvalue())
            after.write_text("\n".join(self.width_events())+"\n",encoding="ascii")
            args[-1]="0"
            out=io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(width_main(args),1)
            self.assertEqual(out.getvalue(),"QA_PASTE_HEIGHT_WIDTH_DIAGNOSTIC_INVALID\n")

    def instrument_lines(self, cls, method):
        # Canonical Android raw stream: two singleton bundles, multiline result
        # stream, one exact JUnit summary, one final Activity.RESULT_OK code.
        def bundle(code):
            return [
                "INSTRUMENTATION_STATUS: class=" + cls,
                "INSTRUMENTATION_STATUS: current=1",
                "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
                "INSTRUMENTATION_STATUS: numtests=1",
                "INSTRUMENTATION_STATUS: stream=",
                (cls + ":") if code == "1" else ".",
                "INSTRUMENTATION_STATUS: test=" + method,
                "INSTRUMENTATION_STATUS_CODE: " + code,
            ]
        return bundle("1") + bundle("0") + [
            "INSTRUMENTATION_RESULT: stream=", "", "Time: 1.234", "",
            "OK (1 test)", "", "INSTRUMENTATION_CODE: -1", "",
        ]

    def test_instrumentation_exact_positive_for_all_three_methods(self):
        for cls, methods in INST_METHODS.items():
            for method in methods:
                r = instrumentation_report(self.instrument_lines(cls, method), cls, method)
                self.assertIsNone(r["error"])
                self.assertEqual(r["status_codes"], ("1", "0"))
                self.assertFalse(r["excess"])
                self.assertEqual(r["failure_kind"], "NONE")
                self.assertIsNone(r["fixture_line"])

    def test_instrumentation_malformed_reserved_prefix_never_hidden_in_success(self):
        cls = "cn.levanll.stoveside.ui.PasteActionHeightUiTest"
        method = "englishPasteActionHeightInActualEditor"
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
        cls = "cn.levanll.stoveside.ui.PasteActionHeightUiTest"
        method = "chinesePasteActionHeightInActualEditor"
        valid = self.instrument_lines(cls, method)
        bad = valid[:3] + ["INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: PRIVATE",
            "    at foo(PasteActionHeightUiTest.kt:321)"] + valid[3:]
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
        cls = "cn.levanll.stoveside.ui.CookingAwakeConfigurationProbeTest"
        method = "readActualConfiguration"
        valid = self.instrument_lines(cls, method)
        self.assertIsNotNone(instrumentation_report(valid, cls, "other")["error"])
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
        cls = "cn.levanll.stoveside.ui.PasteActionHeightUiTest"
        method = "englishPasteActionHeightInActualEditor"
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

    def test_instrumentation_cli_fixed_output_invalid_utf8_no_raw_stack(self):
        cls = "cn.levanll.stoveside.ui.PasteActionHeightUiTest"
        method = "englishPasteActionHeightInActualEditor"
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
                " at foo(PasteActionHeightUiTest.kt:321)"] + valid[3:]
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


if __name__ == "__main__":
    unittest.main()
