"""Checks on the phone app's font and text size picker (v3.2, "Aa" button in MainActivity.java).

The app is built without Gradle, so there is no Android test runner here: these tests read the Java source and
check the picker's lists stay consistent (a mismatch would crash the app or save a wrong size).
"""
import re
import unittest
from pathlib import Path

SRC = (Path(__file__).resolve().parent.parent / "android/app/src/main/java/com/murat/phonelink/MainActivity.java")


def _array(name):
    text = SRC.read_text(encoding="utf-8")
    m = re.search(r"static final \w+\[\] " + name + r"\s*=\s*\{(.*?)\};", text, re.S)
    assert m, name + " not found in MainActivity.java"
    return [x.strip().strip('"') for x in m.group(1).split(",") if x.strip()]


class FontPickerTest(unittest.TestCase):
    def test_fonts_offer_sans_serif_and_mono(self):
        names, fams = _array("FONT_NAMES"), _array("FONT_FAMILIES")
        self.assertEqual(len(names), len(fams))
        for want, fam in (("Sans", "sans-serif"), ("Serif", "serif"), ("Monospace", "monospace")):
            self.assertIn(want, names)
            self.assertEqual(fams[names.index(want)], fam)

    def test_sizes_go_from_small_to_extra_large(self):
        names, sizes = _array("SIZE_NAMES"), [int(s) for s in _array("SIZES")]
        self.assertEqual(len(names), len(sizes))
        self.assertEqual(names[0], "Small")
        self.assertIn("Extra large", names)
        self.assertEqual(sizes, sorted(sizes))
        self.assertEqual(len(set(sizes)), len(sizes))

    def test_default_size_is_in_the_list(self):
        text = SRC.read_text(encoding="utf-8")
        default = int(re.search(r'getInt\("text_size",\s*(\d+)\)', text).group(1))
        self.assertIn(default, [int(s) for s in _array("SIZES")])

    def test_aa_button_opens_the_picker(self):
        text = SRC.read_text(encoding="utf-8")
        self.assertIn("fontPicker()", text)
        self.assertIn('putInt("font"', text)
        self.assertIn('putInt("text_size"', text)


if __name__ == "__main__":
    unittest.main()
