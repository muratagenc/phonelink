"""Checks on the phone app's look settings (v4.0: theme, color, font and text size, all in Settings).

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

    def test_settings_hold_theme_color_font_and_size(self):
        text = SRC.read_text(encoding="utf-8")
        a = text.index("private void settings()")
        body = text[a:text.index("// ------------------------------------------------------------------ messages", a)]
        for key in ('putInt("theme"', 'putInt("accent"', 'putInt("font"', 'putInt("text_size"'):
            self.assertIn(key, body)
        self.assertNotIn("fontPicker", text)                 # the Aa button is gone (v4)
        self.assertNotIn('setText("Aa")', text)

    def test_no_hard_coded_screen_colors_outside_the_palette(self):
        text = SRC.read_text(encoding="utf-8")
        a, b = text.index("private void palette()"), text.index("private AlertDialog.Builder dialog()")
        rest = text[:a] + text[b:]
        for c in ("Color.BLACK", "Color.WHITE", "Color.DKGRAY", "Color.GRAY", "Color.rgb("):
            self.assertNotIn(c, rest)

    def test_theme_and_accent_lists_match(self):
        self.assertEqual(len(_array("THEME_NAMES")), 3)
        self.assertEqual(len(_array("ACCENT_NAMES")), 5)


if __name__ == "__main__":
    unittest.main()
