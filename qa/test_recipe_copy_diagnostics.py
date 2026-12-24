"""Synthetic fixed diagnostic grammar tests; no Android, database or external access."""
import unittest
from recipe_copy_diagnostics import DiagnosticRejected, validate_primary

SEL = "V1|ACTUAL|NORMAL|EN|OPEN_SECOND|LAYOUT|CARD|U|NONE|NONE|OPERATION_FAILED|EXPECTED_1|NONE"
LAY = "V1|ACTUAL|NORMAL|EN|OPEN_SECOND|CARD|U|NONE|PREDICATE|P|P|1|P|P|N|N|N|N|F|P|P"
FG = "V2|COMPONENT|COMPACT|EN|COOPERATIVE_CANCEL|INITIAL_COMPONENT|READER|NONE|NONE|READINESS_TIMEOUT|NONE|NONE|NONE"
S="NEXT_UI_SELECTOR_FAIL"
L="NEXT_UI_LAYOUT_FAIL"
F="NEXT_COPY_DRAFT_FOREGROUND"

def replace(payload, i, value):
    parts=payload.split("|")
    parts[i]=value
    return "|".join(parts)

class RecipeCopyDiagnosticsTest(unittest.TestCase):
    def good(self,tag,payload,method="ACTUAL",profile="NORMAL"):
        self.assertEqual(validate_primary([(tag,payload)],method,profile,False),(tag,payload))

    def bad(self,tag,payload,method="ACTUAL",profile="NORMAL"):
        with self.assertRaises(DiagnosticRejected):
            validate_primary([(tag,payload)],method,profile,False)

    def test_primary_cardinality_and_no_success_with_diagnostic(self):
        self.assertIsNone(validate_primary([],"ACTUAL","NORMAL",True))
        self.assertIsNone(validate_primary([],"ACTUAL","NORMAL",False))
        for events, passed in [([(S,SEL)],True),([(S,SEL),(L,LAY)],False),([(F,FG),(F,FG)],False)]:
            with self.assertRaises(DiagnosticRejected):
                validate_primary(events,"ACTUAL","NORMAL",passed)

    def test_original_selector_examples_and_bad_cardinality(self):
        self.good(S,SEL)
        for n in ["0","2","2147483647"]:
            self.good(S,replace(replace(SEL,10,"COUNT_MISMATCH"),12,n))
        for n in ["1","00","2147483648","-1","NONE","2.0"]:
            self.bad(S,replace(replace(SEL,10,"COUNT_MISMATCH"),12,n))
        self.bad(S,replace(SEL,12,"0"))

    def test_selector_wait_timeout_and_align_constraints(self):
        wait="V1|ACTUAL|NORMAL|EN|OPEN_SECOND|WAIT|READER|U|NONE|NONE|TIMEOUT|EXPECTED_1|0"
        self.good(S,wait)
        self.good(S,replace(wait,12,"NONE"))
        self.bad(S,replace(wait,12,"2"))
        self.bad(S,replace(replace(wait,10,"COUNT_MISMATCH"),12,"0"))
        alignment="V1|ACTUAL|NORMAL|EN|COPY_FIRST|ALIGN_RECHECK|STEP_NOTE|M|3|4|COUNT_MISMATCH|EXPECTED_1|2"
        self.good(S,alignment)
        self.bad(S,replace(alignment,9,"5"))
        self.bad(S,replace(alignment,4,"COPY_SECOND"))

    def test_layout_action_absence_false_and_result_cardinality(self):
        base=LAY.split("|")[:8]
        for reason,available,returned,n in [
            ("ACTION_ABSENT","F","NA","NONE"),("ACTION_THROW","NA","NA","NONE"),
            ("ACTION_THROW","P","P","1"),("ACTION_FALSE","P","F","0"),("RESULT_COUNT","P","P","2"),
        ]:
            self.good(L,"|".join(base+[reason,available,returned,n]+["NA"]*9))
        self.bad(L,"|".join(base+["ACTION_ABSENT","F","P","1"]+["NA"]*9))
        self.bad(L,"|".join(base+["RESULT_COUNT","P","P","1"]+["NA"]*9))
        self.bad(L,"|".join(base+["ACTION_FALSE","P","P","0"]+["NA"]*9))

    def test_layout_predicates_shape_and_dimensions_informational(self):
        self.good(L,LAY)
        self.good(L,replace(replace(LAY,14,"Y"),16,"Y"))
        # Shape-only or width-only differences cannot manufacture an old predicate failure.
        all_prior_pass=replace(LAY,18,"P")
        self.bad(L,replace(all_prior_pass,20,"F"))
        self.bad(L,replace(all_prior_pass,14,"Y"))
        self.bad(L,replace(LAY,12,"NA"))
        self.bad(L,replace(LAY,19,"NA"))

    def test_layout_no_lines_and_prefix_evaluation(self):
        no_lines=LAY.split("|")
        no_lines[13]="F"
        no_lines[17]=no_lines[18]="NA"
        self.good(L,"|".join(no_lines))
        self.bad(L,replace("|".join(no_lines),18,"F"))
        partial=LAY.split("|")[:8]+["RESULT_EVALUATION","P","P","1","P","P","Y","NA","NA","NA","NA","NA","NA"]
        self.good(L,"|".join(partial))
        self.bad(L,replace("|".join(partial),16,"Y"))

    def test_foreground_null_foreign_and_root_counts(self):
        self.good(F,FG,"COMPONENT","COMPACT")
        foreign=FG.split("|")
        foreign[9]="OWNER_MISMATCH";foreign[10]="CONTROLLER"
        self.good(F,"|".join(foreign),"COMPONENT","COMPACT")
        self.bad(F,replace("|".join(foreign),10,"TARGET"),"COMPONENT","COMPACT")
        duplicate=FG.split("|")
        duplicate[9]="ROOT_TAG_AMBIGUOUS";duplicate[10]="TARGET";duplicate[11]="2"
        self.good(F,"|".join(duplicate),"COMPONENT","COMPACT")
        self.bad(F,replace("|".join(duplicate),11,"1"),"COMPONENT","COMPACT")

    def test_foreground_compose_count_and_phase_point(self):
        actual=FG.split("|")
        actual[9]="COMPOSE_AMBIGUOUS";actual[10]="TARGET";actual[11]="1";actual[12]="2"
        self.good(F,"|".join(actual),"COMPONENT","COMPACT")
        self.bad(F,replace("|".join(actual),12,"1"),"COMPONENT","COMPACT")
        self.bad(F,replace(FG,5,"DIALOG_REMOUNT"),"COMPONENT","COMPACT")
        self.bad(F,replace(FG,3,"ZH"),"COMPONENT","COMPACT")
        main="V2|ACTUAL|NORMAL|EN|OPEN_SECOND|INITIAL_MAIN|NONE|NONE|NONE|OWNER_MISMATCH|NONE|NONE|NONE"
        self.good(F,main)
        self.bad(F,replace(main,8,"0"))
        self.bad(F,replace(main,5,"ALIGN"))

    def test_injected_raw_text_and_wrong_lane_rejected(self):
        for tag,payload in [(S,SEL),(L,LAY),(F,FG)]:
            m,p=("COMPONENT","COMPACT") if tag==F else ("ACTUAL","NORMAL")
            for injected in [payload+"|SECRET",payload+"\n",replace(payload,4,"ACTIVITY_123"),replace(payload,6,"999999999")]:
                self.bad(tag,injected,m,p)
        self.bad(L,replace(LAY,2,"COMPACT"))
        with self.assertRaises(DiagnosticRejected):
            validate_primary([("UNKNOWN",SEL)],"ACTUAL","NORMAL",False)

if __name__=="__main__":
    unittest.main()
