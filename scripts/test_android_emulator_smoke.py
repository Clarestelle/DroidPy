import unittest
import xml.etree.ElementTree as ET

from scripts.android_emulator_smoke import find_matching_bounds, parse_bounds


class AndroidEmulatorSmokeUiTests(unittest.TestCase):
    def test_parse_bounds_rejects_malformed_values(self):
        self.assertEqual(parse_bounds("[10,20][110,70]"), (10, 20, 110, 70))
        self.assertIsNone(parse_bounds("[10,20,110,70]"))
        self.assertIsNone(parse_bounds(""))

    def test_find_matching_bounds_uses_clickable_ancestor(self):
        root = ET.fromstring(
            '<hierarchy><node clickable="true" bounds="[10,20][210,90]">'
            '<node text="設定" bounds="[30,30][90,70]" /></node></hierarchy>'
        )
        self.assertEqual(
            find_matching_bounds(root, text="設定"),
            (10, 20, 210, 90),
        )

    def test_find_matching_bounds_can_target_text_field_without_clickable_parent(self):
        root = ET.fromstring(
            '<hierarchy><node class="android.widget.EditText" focusable="true" '
            'hint="套件名稱或關鍵字" bounds="[10,100][310,160]" /></hierarchy>'
        )
        self.assertEqual(
            find_matching_bounds(root, hint="套件名稱或關鍵字", clickable=False),
            (10, 100, 310, 160),
        )

    def test_find_matching_bounds_filters_controls_above_field(self):
        root = ET.fromstring(
            '<hierarchy>'
            '<node clickable="true" text="安裝" bounds="[10,100][100,150]" />'
            '<node clickable="true" text="安裝" bounds="[10,200][100,250]" />'
            '</hierarchy>'
        )
        self.assertEqual(
            find_matching_bounds(root, text="安裝", after_y=180),
            (10, 200, 100, 250),
        )


if __name__ == "__main__":
    unittest.main()
