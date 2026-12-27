import unittest
import xml.etree.ElementTree as ET
from copy_prefs_contract import parse_preferences, classify_listing, fixed_command

class CopyPreferencesContractTest(unittest.TestCase):
    def test_exact_defaults_and_typed_language_alarm_mode(self):
        self.assertEqual(parse_preferences(b'<?xml version="1.0" encoding="utf-8" standalone="yes" ?><map />'),{})
        self.assertEqual(parse_preferences(b"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map><string name='lang'>zh</string><string name='alarm_mode'>vibrate</string></map>"),
                         {"lang":("string","zh"),"alarm_mode":("string","vibrate")})

    def test_malformed_duplicate_unknown_types_values_rejected(self):
        bad=(
            b"<map><string name='lang'>en</string><string name='lang'>zh</string></map>",
            b"<map><string name='unknown'>en</string></map>",
            b"<map><boolean name='lang' value='true'/></map>",
            b"<map><string name='lang'>EN</string></map>",
            b"<map><string name='alarm_mode'>none</string></map>",
            b"<map attr='x'/>",b"<map><string name='lang' other='x'>en</string></map>",
            b"<map><string name='lang'><x/>en</string></map>",
            b"<map><string name='lang'>en</string>extra</map>",
            b"<map><string name='lang'>en</string></map><map/>",
            b"<!DOCTYPE map><map/>",b"<map><string name='lang'>&#101;n</string></map>",
            b"<map><!-- hidden --></map>",b"<map><?unknown instruction?></map>",
            b"\xff",b"",b" "*4097,
        )
        for raw in bad:
            with self.assertRaises((ValueError,UnicodeError,ET.ParseError)):
                parse_preferences(raw)

    def test_declaration_exact_keywords_and_no_namespace_declarations(self):
        self.assertEqual(parse_preferences(b"<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><map/>"),{})
        bad=(
            b"<?xml VERSION='1.0' ENCODING='utf-8' ?><map/>",
            b"<?xml version='1.0' ENCODING='utf-8' ?><map/>",
            b"<?xml version='1.0' encoding='utf-8' STANDALONE='yes' ?><map/>",
            b"<?xml version='1.0' encoding='utf-8' standalone='YES' ?><map/>",
            b"<map xmlns=''><string name='lang'>en</string></map>",
            b"<map xmlns:x='urn:fake'/>",
            b"<map><string xmlns='' name='lang'>en</string></map>",
            b"<map><string xmlns:x='urn:fake' name='lang'>en</string></map>",
        )
        for raw in bad:
            with self.assertRaises((ValueError,UnicodeError,ET.ParseError)):
                parse_preferences(raw)

    def test_listing_absence_exact_and_busy_backup(self):
        self.assertEqual(classify_listing(b"PREF_ABSENT\n"),"ABSENT")
        self.assertEqual(classify_listing(b"PREF_DIR\n"),"EMPTY_DIR")
        self.assertEqual(classify_listing(b"PREF_DIR\nstoveside_prefs.xml\n"),"READY")
        self.assertEqual(classify_listing(b"PREF_DIR\nstoveside_prefs.xml.bak\n"),"BUSY")
        self.assertEqual(classify_listing(b"PREF_DIR\nstoveside_prefs.xml\nstoveside_prefs.xml.bak\n"),"BUSY")
        for raw in (b"PREF_DIR\nother.xml\n",b"PREF_DIR\nstoveside_prefs.xml\nstoveside_prefs.xml\n",
                    b"PREF_ABSENT\nother\n",b"PREF_DIR\n../secret\n",b"PREF_DIR\r\n",b"PREF_DIR\n\n"):
            with self.assertRaises(ValueError):classify_listing(raw)

    def test_fixed_path_commands_no_backup_read_or_untrusted_inputs(self):
        for bad in (True,0,-1,"10000; cat other",2147483648):
            with self.assertRaises(ValueError):fixed_command(bad,"read")
        with self.assertRaises(ValueError):fixed_command(10000,"cat other")
        for kind in ("listing","stat","read"):
            cmd=fixed_command(10000,kind)
            self.assertIn('test "$(id -u)" = 10000',cmd)
            self.assertIn("test ! -L shared_prefs",cmd)
            self.assertIn("test ! -L shared_prefs/stoveside_prefs.xml",cmd)
            self.assertIn("test ! -L shared_prefs/stoveside_prefs.xml.bak",cmd)
            self.assertNotIn("head -c 4097 shared_prefs/stoveside_prefs.xml.bak",cmd)
        self.assertTrue(fixed_command(10000,"read").endswith(" && head -c 4097 shared_prefs/stoveside_prefs.xml"))
        self.assertTrue(fixed_command(10000,"stat").endswith(" && stat -c %s shared_prefs/stoveside_prefs.xml"))

if __name__=="__main__":unittest.main()
