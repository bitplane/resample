"""Tests for tools/translations.py. Run: python3 -I -m unittest discover -s tools -p 'test_*.py'"""
import json
import shutil
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

sys.path.insert(0, str(Path(__file__).parent))
import translations as t  # noqa: E402


class EscapingTest(unittest.TestCase):
    def test_round_trip(self):
        for s in ["plain", "it's \"quoted\"", "two\nlines", "back\\slash", "@at start", "?query", "100% sure"]:
            self.assertEqual(s, t.unescape(t.escape(s)))

    def test_leading_at_and_question_are_escaped(self):
        self.assertEqual("\\@home", t.escape("@home"))
        self.assertEqual("\\?", t.escape("?"))


class ValidationTest(unittest.TestCase):
    e = {"kind": "string", "value": "Saved %1$s in %2$d s", "note": ""}

    def test_placeholders_must_match(self):
        self.assertEqual([], t.problems("de-DE", "x", self.e, "%1$s gespeichert, %2$d s")[0])
        self.assertTrue(t.problems("de-DE", "x", self.e, "%1$s gespeichert")[0])
        self.assertTrue(t.problems("de-DE", "x", self.e, "%1$d gespeichert, %2$d s")[0])

    def test_plurals_need_other_and_warn_on_missing_forms(self):
        p = {"kind": "plurals", "value": {"one": "%1$d channel", "other": "%1$d channels"}, "note": ""}
        errors, warnings = t.problems("ru-RU", "n", p, {"one": "%1$d канал", "other": "%1$d канала"})
        self.assertEqual([], errors)
        self.assertTrue(any("few" in w for w in warnings))
        self.assertTrue(t.problems("ru-RU", "n", p, {"one": "%1$d канал"})[0])

    def test_keywords_are_a_list(self):
        k = {"kind": "string-array", "value": ["echo", "room"], "note": ""}
        self.assertEqual([], t.problems("de-DE", "k", k, ["hall", "raum", "kirche"])[0])
        self.assertTrue(t.problems("de-DE", "k", k, [])[0])


class EnglishTest(unittest.TestCase):
    def test_every_string_has_a_note_and_the_app_name_isnt_translated(self):
        eng = t.english()
        self.assertNotIn("app_name", eng)
        self.assertEqual([], [k for k, v in eng.items() if not v["note"]])


class GenerateTest(unittest.TestCase):
    def test_only_current_translations_are_generated(self):
        eng = t.english()
        tmp = Path(tempfile.mkdtemp())
        try:
            data = {"code": "de-DE", "strings": {
                "fx_reverb": {"en": t.digest(eng["fx_reverb"]["value"]), "value": "Hall"},
                "fx_echo": {"en": "stale0000000000", "value": "Echo (alt)"},
            }}
            old_dir, old_locales = t.DIR, t.load_locales
            t.DIR = tmp
            (tmp / "de-DE.json").write_text(json.dumps(data))
            t.load_locales = lambda: [{"code": "de-DE", "name": "German", "android": ["de"]}]
            try:
                t.cmd_generate([str(tmp / "out")])
            finally:
                t.DIR, t.load_locales = old_dir, old_locales
            root = ET.parse(tmp / "out/values-de/strings.xml").getroot()
            names = [e.get("name") for e in root]
            self.assertEqual(["fx_reverb"], names)
        finally:
            shutil.rmtree(tmp)


if __name__ == "__main__":
    unittest.main()
