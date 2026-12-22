"""Regression tests for the Prosopo Procaptcha classifier.

The markup shape is taken from the official Prosopo demo and was also
observed in the CPython real-response capture workflow run #37.
These unit-test strings are not real-response manifest samples.
"""
import unittest

import droidpy_crawler_monitor as monitor


PROSOPO_SDK = (
    '<script src="https://js.prosopo.io/js/procaptcha.bundle.js" '
    'async defer></script>'
)
PROSOPO_MOUNT = (
    '<div class="procaptcha" data-sitekey="YOUR_SITE_KEY"></div>'
)


def assess(body):
    """Use the production classifier without making any network request."""
    confidence, signals, _ = monitor._assess_challenge_body(
        {"content-type": "text/html; charset=utf-8"},
        body.encode("utf-8"),
        host="demo.prosopo.io",
        status=200,
    )
    return confidence, signals, monitor._challenge_classification(
        confidence, signals
    )


class ProsopoProcaptchaRegressionTests(unittest.TestCase):
    def test_official_demo_sdk_and_mount_are_widget_presence(self):
        confidence, signals, classification = assess(
            PROSOPO_SDK + "<form>" + PROSOPO_MOUNT + "</form>"
        )

        self.assertIn("sdk:prosopo.procaptcha", signals)
        self.assertIn("widget:prosopo.procaptcha", signals)
        self.assertEqual(classification, "widget_present")
        self.assertLess(confidence, 80)

    def test_sdk_without_mount_is_vendor_attribution_only(self):
        confidence, signals, classification = assess(PROSOPO_SDK)

        self.assertIn("sdk:prosopo.procaptcha", signals)
        self.assertNotIn("widget:prosopo.procaptcha", signals)
        self.assertEqual(classification, "vendor_attribution")
        self.assertLess(confidence, 80)

    def test_mount_without_sdk_is_not_prosopo_widget_evidence(self):
        confidence, signals, classification = assess(PROSOPO_MOUNT)

        self.assertNotIn("sdk:prosopo.procaptcha", signals)
        self.assertNotIn("widget:prosopo.procaptcha", signals)
        self.assertEqual(classification, "no_signal")
        self.assertEqual(confidence, 0)


if __name__ == "__main__":
    unittest.main()
