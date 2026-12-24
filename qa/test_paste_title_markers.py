"""Synthetic fixed marker grammar tests. No Android, database or external I/O."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path
from paste_title_markers import (
    CASES, CLEANUP, FINAL, TAG, FAIL, CLEANFAIL, Rejected, evaluate, main,
    INST_METHODS, instrumentation_report, instrumentation_main,
    POINTERFAIL, pointer_main,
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

class PasteTitleMarkerParserTest(unittest.TestCase):
    def good(self, events, passed=False, profile="NORMAL", locale="EN"):
        return evaluate([], events, profile, locale, passed)

    def bad(self, events, passed=False, profile="NORMAL", locale="EN", before=None):
        with self.assertRaises(Rejected):
            evaluate([] if before is None else before, events, profile, locale, passed)

    def test_exact_success_for_all_four_independent_lanes(self):
        for profile in ("NORMAL", "COMPACT"):
            for locale in ("EN", "ZH"):
                self.assertEqual(self.good(success(), True, profile, locale),
                    {"accepted": True, "primary": None, "cleanup_failures": (),
                     "case_marker_count": 8, "cleanup_marker_count": 3})

    def test_failed_method_even_with_all_success_markers_is_never_accepted(self):
        r = self.good(success())
        self.assertFalse(r["accepted"])
        self.assertEqual(r["case_marker_count"], 8)
        self.assertEqual(r["cleanup_marker_count"], 3)

    def test_primary_must_match_exact_current_case_and_lane(self):
        first = [positive(CASES[0])]
        good = primary("DIFFERENT", "CTA_PAIR", "LAYOUT_WIDTH")
        r = self.good(first + [good] + cleanup())
        self.assertEqual(r["primary"], "V1|NORMAL|EN|DIFFERENT|CTA_PAIR|LAYOUT_WIDTH")
        for bad in (
            primary("BLANK"), primary("EQUAL"), primary("START", "NAV", "ROOT"),
            primary("DIFFERENT", "LAST_LINE", "LINE_VISIBILITY"),
            primary("DIFFERENT", "CTA_PAIR", "LAYOUT_WIDTH", "COMPACT"),
            primary("DIFFERENT", "CTA_PAIR", "LAYOUT_WIDTH", locale="ZH"),
            primary("DIFFERENT", "INITIAL", "STATE"),
            primary("DIFFERENT", "UNKNOWN", "DATABASE"),
            primary("DIFFERENT", "CTA_PAIR", "RAW_NAME"),
        ):
            self.bad(first + [bad] + cleanup())
        self.bad(first + [good] + cleanup(), True)

    def test_long_reset_prefix_and_final_failure_are_distinct(self):
        before_long_complete = [positive(x) for x in CASES[:5]]
        self.assertEqual(self.good(before_long_complete +
            [primary("LONG", "LAST_LINE", "LAYOUT_FINAL")] + cleanup())["case_marker_count"], 5)
        self.bad(before_long_complete + [primary("INVALIDATE", "INPUT", "STATE")])
        all_cases = [positive(x) for x in CASES]
        self.assertEqual(self.good(all_cases + [primary("FINAL")] + cleanup())["case_marker_count"], 8)
        self.bad(all_cases + [primary("FINAL", "CTA_PAIR", "GEOMETRY")])

    def test_cleanup_failure_requires_exact_next_stage_and_no_final_acceptance(self):
        cases = [positive(x) for x in CASES]
        events = cases + [line(CLEANFAIL, "LANGUAGE"), positive("HOST_CLOSED"),
                          line(CLEANFAIL, "DATABASE_OR_SERVICE")]
        r = self.good(events)
        self.assertEqual(r["cleanup_failures"], ("LANGUAGE", "DATABASE_OR_SERVICE"))
        self.assertEqual(r["cleanup_marker_count"], 3)
        self.bad(events + [positive(FINAL)])
        self.bad(cases + [line(CLEANFAIL, "HOST")])
        self.bad(cases + [positive("HOST_CLOSED")])
        self.bad(cases + [line(CLEANFAIL, "LANGUAGE"), line(CLEANFAIL, "LANGUAGE")])
        self.bad(cases + [line(CLEANFAIL, "LANGUAGE")], True)

    def test_partial_primary_with_cleanup_and_no_positive_case_after_failure(self):
        error = primary("START", "NAV", "ROOT")
        r = self.good([error, positive("LANG_RESTORED")])
        self.assertFalse(r["accepted"])
        self.assertEqual(r["cleanup_marker_count"], 1)
        self.bad([error, positive(CASES[0])])
        self.bad([error, error])
        self.bad([positive("LANG_RESTORED")])
        self.bad([error, positive("FINAL_DB_UNCHANGED")])

    def test_order_duplicates_extra_and_missing_events_rejected(self):
        events = success()
        for corrupt in (events[1:], [events[0]] + events, events[:4] + events[5:],
                        events[:4] + [events[5], events[4]] + events[6:],
                        events[:-1], events + [positive(FINAL)]):
            self.bad(corrupt, True)
        self.bad(events[:5] + [positive(CASES[4])])
        self.bad(events[:-2] + [positive(FINAL)], False)

    def test_raw_text_wrong_pid_history_and_wrong_tag_fail_closed(self):
        events = success()
        for bad in (
            line(TAG, "SECRET pasted title"), line("OTHER", CASES[0]),
            line(TAG, CASES[0], 0), line(TAG, CASES[0], 2147483648),
            line(TAG, "A" * 300), line(TAG, CASES[0] + "\n"),
            line(TAG, CASES[0] + "|RAW"),
        ):
            self.bad([bad])
        self.bad(events[:1] + [line(TAG, CASES[1], 43)])
        self.bad(events, True, before=[positive(CASES[0])])
        self.bad(events, True, profile="MISSING")
        self.bad(events, True, locale="XX")
        self.bad([positive(CASES[0])] * 17)

    def test_empty_failed_method_is_diagnostic_only_not_success(self):
        self.assertFalse(self.good([])["accepted"])
        self.bad([], True)

    def test_cli_exact_fixed_output_and_file_limits(self):
        with tempfile.TemporaryDirectory() as td:
            before, after = Path(td) / "before", Path(td) / "after"
            before.write_text("--------- beginning of main\n", encoding="ascii")
            after.write_text("\n".join(success()) + "\n", encoding="ascii")
            args = [str(before), str(after), "COMPACT", "ZH", "0"]
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main(args), 0)
            expected = ["NEXT_PASTE_TITLE_ACTUAL_MARKER=ZH:COMPACT:" + x
                        for x in CASES + tuple(v[0] for v in CLEANUP) + (FINAL,)]
            self.assertEqual(out.getvalue().splitlines(), expected + ["NEXT_PASTE_TITLE_UI_ACCEPTANCE=ZH:COMPACT"])
            args[-1] = "1"
            after.write_text(primary("START", "NAV", "ROOT", "COMPACT", "ZH") + "\n", encoding="ascii")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(main(args), 1)
            self.assertEqual(out.getvalue().splitlines(), [
                "QA_PASTE_TITLE_PRIMARY_FAILURE=V1|COMPACT|ZH|START|NAV|ROOT",
                "QA_PASTE_TITLE_FAILURE_PREFIX_COUNT=0:0",
                "QA_PASTE_TITLE_METHOD_NOT_ACCEPTED",
            ])
            for data in (b"A" * 65537, b"A\r\n", b"\xff\n", b"A"):
                after.write_bytes(data)
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    self.assertEqual(main(args), 1)
                self.assertEqual(out.getvalue(), "QA_PASTE_TITLE_MARKER_INVALID\n")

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
        cls = "cn.levanll.stoveside.ui.PasteTitleDispositionUiTest"
        method = "englishPasteTitleDispositionInActualEditor"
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
        cls = "cn.levanll.stoveside.ui.PasteTitleDispositionUiTest"
        method = "chinesePasteTitleDispositionInActualEditor"
        valid = self.instrument_lines(cls, method)
        bad = valid[:3] + ["INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: PRIVATE",
            "    at foo(PasteTitleDispositionUiTest.kt:321)"] + valid[3:]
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
        cls = "cn.levanll.stoveside.ui.PasteTitleDispositionUiTest"
        method = "englishPasteTitleDispositionInActualEditor"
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
        cls = "cn.levanll.stoveside.ui.PasteTitleDispositionUiTest"
        method = "englishPasteTitleDispositionInActualEditor"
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
                " at foo(PasteTitleDispositionUiTest.kt:321)"] + valid[3:]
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

    def pointer_events(self, payload=None):
        if payload is None:
            payload = "V1|NORMAL|ZH|BLANK|PREVIEW|PREVIEW|Y|MIN_HEIGHT|FALSE|P|P|P|P|P|P|P|F|NA|NA|NA"
        return [line(POINTERFAIL, payload), primary("BLANK", "PREVIEW", "POINTER", locale="ZH")] + cleanup()

    def pointer_good(self, events, passed=False):
        return evaluate([], events, "NORMAL", "ZH", passed, pointer_diagnostic=True)

    def pointer_bad(self, events, passed=False):
        with self.assertRaises(Rejected):
            self.pointer_good(events, passed)

    def test_pointer_exact_first_failure_vector_preserves_failed_predicate(self):
        events = self.pointer_events()
        r = self.pointer_good(events)
        self.assertFalse(r["accepted"])
        self.assertEqual(r["pointer"],
            "V1|NORMAL|ZH|BLANK|PREVIEW|PREVIEW|Y|MIN_HEIGHT|FALSE|P|P|P|P|P|P|P|F|NA|NA|NA")
        self.assertEqual(r["primary"], "V1|NORMAL|ZH|BLANK|PREVIEW|POINTER")
        self.assertEqual(r["case_marker_count"], 0)
        self.assertEqual(r["cleanup_marker_count"], 3)
        self.pointer_bad(events, True)
        self.bad(events, profile="NORMAL", locale="ZH")  # Not a normal acceptance parser lane.

    def test_pointer_optional_min48_and_thrown_operation_have_exact_na_prefix(self):
        start = "V1|NORMAL|ZH|START|NAV|TAB_RECIPES|N|OCCLUSION_CLEAR|FALSE|P|P|P|P|P|P|NA|NA|P|P|F"
        event = [line(POINTERFAIL, start), primary("START", "NAV", "POINTER", locale="ZH")] + cleanup()
        self.assertEqual(self.pointer_good(event)["pointer"], start)
        thrown = "V1|NORMAL|ZH|BLANK|PREVIEW|PREVIEW|Y|NODE_FETCH|THREW|P|P|F|NA|NA|NA|NA|NA|NA|NA|NA"
        self.assertEqual(self.pointer_good(self.pointer_events(thrown))["pointer"], thrown)
        self.pointer_bad(self.pointer_events(thrown.replace("|NODE_FETCH|THREW|", "|NODE_FETCH|FALSE|")))
        self.pointer_bad([line(POINTERFAIL, start.replace("|NA|NA|P|P|F", "|P|NA|P|P|F")),
                          event[1]] + cleanup())

    def test_pointer_malformed_vector_role_phase_lane_or_reason_cannot_be_credited(self):
        valid = "V1|NORMAL|ZH|BLANK|PREVIEW|PREVIEW|Y|MIN_HEIGHT|FALSE|P|P|P|P|P|P|P|F|NA|NA|NA"
        for bad in (
            valid.replace("|P|P|P|P|P|P|P|F", "|P|NA|P|P|P|P|P|F"),
            valid.replace("|F|NA|NA|NA", "|F|P|NA|NA"),
            valid.replace("|F|NA|NA|NA", "|P|NA|NA|NA"),
            valid.replace("|PREVIEW|Y|", "|NEW|Y|"),
            valid.replace("|PREVIEW|Y|", "|PREVIEW|N|"),
            valid.replace("|MIN_HEIGHT|FALSE|", "|MIN_HEIGHT|UNKNOWN|"),
            valid.replace("|NORMAL|ZH|", "|COMPACT|ZH|"),
            valid.replace("|NORMAL|ZH|", "|NORMAL|EN|"),
            valid.replace("|BLANK|", "|EQUAL|"),
            valid + "|RAW",
            valid.replace("|PREVIEW|Y|", "|PRIVATE_LABEL|Y|"),
        ):
            self.pointer_bad(self.pointer_events(bad))
        with self.assertRaises(Rejected):
            evaluate([], success(), "COMPACT", "ZH", True, pointer_diagnostic=True)
        with self.assertRaises(Rejected):
            evaluate([], success(), "NORMAL", "EN", True, pointer_diagnostic=True)

    def test_pointer_detail_requires_matching_immediate_primary_and_no_duplicates(self):
        events = self.pointer_events()
        detail, original = events[:2]
        for bad in (
            [detail], [detail] + cleanup(),
            [detail, primary("BLANK", "PREVIEW", "ROOT", locale="ZH")] + cleanup(),
            [detail, primary("BLANK", "APPLY", "POINTER", locale="ZH")] + cleanup(),
            [detail, detail, original] + cleanup(),
            [original, detail] + cleanup(),
            [original] + cleanup(),
            [detail, positive(CASES[0]), original] + cleanup(),
        ):
            self.pointer_bad(bad)
        # A different checkpoint is a valid generic failure, not invented pointer evidence.
        other = self.pointer_good([primary("BLANK", "RULE", "ROOT", locale="ZH")] + cleanup())
        self.assertIsNone(other["pointer"])
        self.assertFalse(other["accepted"])

    def test_pointer_cli_never_emits_feature_acceptance_even_with_full_sequence(self):
        with tempfile.TemporaryDirectory() as td:
            before, after = Path(td) / "before", Path(td) / "after"
            before.write_text("--------- beginning of main\n", encoding="ascii")
            args = [str(before), str(after), "NORMAL", "ZH", "1"]
            after.write_text("\n".join(self.pointer_events()) + "\n", encoding="ascii")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(pointer_main(args), 1)
            self.assertEqual(out.getvalue().splitlines(), [
                "QA_PASTE_TITLE_POINTER_DIAGNOSTIC_ONLY=V1|NORMAL|ZH|BLANK|PREVIEW|PREVIEW|Y|MIN_HEIGHT|FALSE|P|P|P|P|P|P|P|F|NA|NA|NA",
                "QA_PASTE_TITLE_PRIMARY_FAILURE=V1|NORMAL|ZH|BLANK|PREVIEW|POINTER",
                "QA_PASTE_TITLE_FAILURE_PREFIX_COUNT=0:3",
                "QA_PASTE_TITLE_METHOD_NOT_ACCEPTED",
            ])
            args[-1] = "0"
            after.write_text("\n".join(success()) + "\n", encoding="ascii")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(pointer_main(args), 0)
            self.assertEqual(out.getvalue(), "QA_PASTE_TITLE_POINTER_DIAGNOSTIC_ONLY=FULL_SEQUENCE_NO_POINTER_FAILURE\n")
            self.assertNotIn("UI_ACCEPTANCE", out.getvalue())

if __name__ == "__main__":
    unittest.main()
