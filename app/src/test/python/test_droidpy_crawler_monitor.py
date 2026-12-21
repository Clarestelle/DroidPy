import asyncio
import json
import threading
import http.client
import io
import re
import sys
import textwrap
import types
import unittest
from email.message import Message
from unittest import mock
import urllib.request
import urllib.response
from pathlib import Path
from types import SimpleNamespace

import droidpy_crawler_monitor as monitor


def response(status=200, url="https://example.test/data", headers=None, body=b"", history=None):
    return SimpleNamespace(
        status_code=status,
        url=url,
        headers=headers or {},
        content=body,
        encoding="utf-8",
        history=history or [],
    )


class CrawlerResponseClassifierTests(unittest.TestCase):
    def test_challenge_marker_after_64kb_is_detected_within_scan_limit(self):
        body = b"x" * (70 * 1024) + "请完成验证".encode("utf-8") + b"y" * 32
        result = monitor._classify(response(status=403, body=body))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)

    def test_challenge_marker_in_large_body_tail_is_detected(self):
        body = (
            b"x" * (512 * 1024)
            + "请完成验证".encode("utf-8")
            + b"y" * 128
        )
        result = monitor._classify(response(status=403, body=body))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)

    def test_challenge_marker_in_large_body_middle_is_detected(self):
        body = (
            b"h" * monitor._CHALLENGE_BODY_HEAD_LIMIT
            + b"m" * (128 * 1024)
            + "请完成验证".encode("utf-8")
            + b"m" * (128 * 1024)
            + b"t" * monitor._CHALLENGE_BODY_TAIL_LIMIT
        )
        result = monitor._classify(response(status=403, body=body))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_urllib_bounded_peek_detects_late_marker_and_replays_full_body(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        body = b"x" * (70 * 1024) + "请完成验证".encode("utf-8") + b"tail" * 100
        response_obj = urllib.response.addinfourl(
            io.BytesIO(body), headers, "https://example.test/"
        )
        response_obj.code = 403
        response_obj.url = "https://example.test/"
        decision = monitor._urllib_response_decision(response_obj)
        self.assertIn("人機驗證", decision)
        self.assertEqual(response_obj.read(), body)

    def test_urllib_read1_replays_peeked_prefix_and_scans_stream(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        marker = "请完成验证".encode("utf-8")
        body = (
            b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT + 16 * 1024)
            + marker
            + b"B" * 64
        )
        response_obj = urllib.response.addinfourl(
            io.BytesIO(body), headers, "https://example.test/read1"
        )
        response_obj.code = 200
        response_obj.url = "https://example.test/read1"
        self.assertTrue(callable(response_obj.read1))
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._urllib_response_decision(response_obj))
            received = bytearray()
            while True:
                chunk = response_obj.read1(4096)
                if not chunk:
                    break
                received.extend(chunk)
            self.assertEqual(bytes(received), body)

        self.assertTrue(any(
            call.args and call.args[0] == "stream_challenge_body_detected"
            for call in diagnostic.call_args_list
        ))
        summaries = [
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_body_scan_summary"
        ]
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0]["bytes_scanned"], len(body))

    def test_urllib_readinto1_replays_peeked_prefix_and_scans_stream(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        marker = "请完成验证".encode("utf-8")
        body = (
            b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT + 16 * 1024)
            + marker
            + b"B" * 64
        )
        response_obj = urllib.response.addinfourl(
            io.BytesIO(body), headers, "https://example.test/readinto1"
        )
        response_obj.code = 200
        response_obj.url = "https://example.test/readinto1"
        self.assertTrue(callable(response_obj.readinto1))
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._urllib_response_decision(response_obj))
            received = bytearray()
            buffer = bytearray(4096)
            while True:
                count = response_obj.readinto1(buffer)
                if not count:
                    break
                received.extend(buffer[:count])
            self.assertEqual(bytes(received), body)

        self.assertTrue(any(
            call.args and call.args[0] == "stream_challenge_body_detected"
            for call in diagnostic.call_args_list
        ))
        summaries = [
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_body_scan_summary"
        ]
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0]["bytes_scanned"], len(body))

    def test_urllib_stream_scans_middle_and_prefix_boundary_without_consuming_body(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        marker = "请完成验证".encode("utf-8")
        body = (
            b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT - 9)
            + marker
            + b"B" * (220 * 1024)
            + marker
            + b"C" * (80 * 1024)
        )
        response_obj = urllib.response.addinfourl(
            io.BytesIO(body), headers, "https://example.test/stream"
        )
        response_obj.code = 200
        response_obj.url = "https://example.test/stream"
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._urllib_response_decision(response_obj))
            received = bytearray()
            while True:
                chunk = response_obj.read(4096)
                if not chunk:
                    break
                received.extend(chunk)
            self.assertEqual(bytes(received), body)

        detected = [
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_challenge_body_detected"
        ]
        self.assertTrue(detected)
        self.assertTrue(any(
            item["adapter"] == "urllib"
            and item["challenge_confidence"] >= 80
            and "body:explicit" in item["challenge_signals"]
            for item in detected
        ))
        summaries = [
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_body_scan_summary"
        ]
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0]["adapter"], "urllib")
        self.assertEqual(summaries[0]["bytes_scanned"], len(body))
        self.assertGreaterEqual(summaries[0]["windows_scanned"], 2)

    def test_urllib_stream_readinto_scans_body_and_preserves_bytes(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        body = (
            b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT + 32 * 1024)
            + "请完成验证".encode("utf-8")
            + b"B" * 32
        )
        response_obj = urllib.response.addinfourl(
            io.BytesIO(body), headers, "https://example.test/readinto"
        )
        response_obj.code = 200
        response_obj.url = "https://example.test/readinto"
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._urllib_response_decision(response_obj))
            received = bytearray(len(body))
            count = response_obj.readinto(received)
            self.assertEqual(count, len(body))
            self.assertEqual(bytes(received), body)
            self.assertEqual(response_obj.readinto(bytearray(1)), 0)

        self.assertTrue(any(
            call.args and call.args[0] == "stream_challenge_body_detected"
            for call in diagnostic.call_args_list
        ))
        summaries = [
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_body_scan_summary"
        ]
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0]["bytes_scanned"], len(body))

    def test_prosopo_procaptcha_sdk_and_dom_mount_identify_widget(self):
        body = (
            b'<script src="https://js.prosopo.io/js/procaptcha.bundle.js" async defer></script>'
            b'<div class="procaptcha" data-sitekey="public-test-sitekey"></div>'
        )
        result = monitor._classify(response(status=200, body=body))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 45)
        self.assertIn("sdk:prosopo.procaptcha", monitor._LOCAL.challenge_signals)
        self.assertIn("widget:prosopo.procaptcha", monitor._LOCAL.challenge_signals)
        self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("prosopo",))

    def test_prosopo_sdk_without_mount_is_attribution_only(self):
        body = b'<script src="https://js.prosopo.io/js/procaptcha.bundle.js"></script>'
        self.assertIsNone(monitor._classify(response(status=200, body=body)))
        self.assertEqual(monitor._LOCAL.challenge_classification, "vendor_attribution")
        self.assertIn("sdk:prosopo.procaptcha", monitor._LOCAL.challenge_signals)
        self.assertNotIn("widget:prosopo.procaptcha", monitor._LOCAL.challenge_signals)
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)

    def test_prosopo_comment_or_prose_does_not_create_widget_presence(self):
        cases = (
            b'<script src="https://js.prosopo.io/js/procaptcha.bundle.js"></script>'
            b'<!-- <div class="procaptcha"></div> -->',
            b'<p>Use the procaptcha class with the Prosopo integration.</p>',
        )
        for body in cases:
            with self.subTest(body=body):
                self.assertIsNone(monitor._classify(response(status=200, body=body)))
                self.assertNotIn("widget:prosopo.procaptcha", monitor._LOCAL.challenge_signals)
                self.assertNotEqual(monitor._LOCAL.challenge_classification, "actual_challenge")

    def test_akamai_product_description_is_not_a_block_challenge(self):
        body = (
            b'<meta name="description" content="Learn more about Akamai Bot Manager, '
            b'which is designed to take actions on bot activity at the edge server.">'
        )
        self.assertIsNone(monitor._classify(response(status=200, body=body)))
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertNotEqual(monitor._LOCAL.challenge_classification, "actual_challenge")
        self.assertNotIn("body:akamai.bot-manager", monitor._LOCAL.challenge_signals)

    def test_human_docs_captcha_testing_header_is_not_a_block_challenge(self):
        body = (
            b'<p>After the challenge is rendered, add an '
            b'x-px-captcha-testing: &lt;captcha-bypass-token&gt; header to the request.</p>'
        )
        self.assertIsNone(monitor._classify(response(status=200, body=body)))
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertNotEqual(monitor._LOCAL.challenge_classification, "actual_challenge")
        self.assertNotIn("body:perimeterx.challenge", monitor._LOCAL.challenge_signals)

    def test_kasada_sdk_fingerprint_is_attribution_only(self):
        result = monitor._classify(response(
            status=200,
            headers={"X-KPSDK-CT": "opaque"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("kasada",))
        self.assertEqual(monitor._LOCAL.challenge_signals, ("header:kasada.x-kpsdk",))

    def test_imperva_header_fingerprint_alone_is_attribution_only(self):
        result = monitor._classify(response(
            status=200,
            headers={"X-IInfo": "opaque"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("imperva",))

    def test_vendor_attribution_headers_are_case_insensitive_and_bounded(self):
        positive_cases = (
            (
                "kasada_mixed_case_header_name",
                {"x-KpSdK-Ct": "opaque"},
                "kasada",
                "header:kasada.x-kpsdk",
            ),
            (
                "imperva_mixed_case_iinfo_header",
                {"x-iInFo": "opaque"},
                "imperva",
                "header:imperva.incapsula",
            ),
            (
                "imperva_x_cdn_value_with_case_and_outer_whitespace",
                {"X-CDN": "  ImPeRvA  "},
                "imperva",
                "header:imperva.incapsula",
            ),
        )
        for name, headers, vendor, signal in positive_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=200,
                    headers=headers,
                    body=b"<html>ordinary content</html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, (vendor,))
                self.assertEqual(monitor._LOCAL.challenge_signals, (signal,))

        negative_cases = (
            ("kasada_prefix_without_separator", {"X-KPSDK": "opaque"}),
            ("imperva_name_as_substring", {"X-CDN": "not-imperva"}),
        )
        for name, headers in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=200,
                    headers=headers,
                    body=b"<html>ordinary content</html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_kasada_body_fingerprints_alone_are_attribution_only(self):
        cases = (
            ("kpsdk_marker", b"<html><script>var kpsdk = true;</script></html>"),
            ("ips_js_marker", b'<html><script src="/ips.js"></script></html>'),
        )
        for name, body in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=200,
                    body=body,
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)
                self.assertEqual(monitor._LOCAL.challenge_signals, ("body:kasada.kpsdk",))
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("kasada",))

    def test_incidental_ips_js_substring_is_not_kasada_fingerprint(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html><script src='/assets/tips.js'></script>"
                b"<p>notkpsdkmarker</p></html>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
        self.assertEqual(monitor._LOCAL.challenge_signals, ())
        self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_google_recaptcha_enterprise_sdk_is_attribution_only(self):
        cases = (
            b'<script src="https://www.google.com/recaptcha/enterprise.js?render=public-test-key"></script>'
            b'<script>grecaptcha.enterprise.ready(function () {});</script>',
            b'<script src="https://www.recaptcha.net/recaptcha/enterprise.js?render=public-test-key"></script>',
            b'<script>window.grecaptcha.enterprise.execute("public-test-key", {action: "test"});</script>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)
                self.assertIn(
                    "sdk:google.recaptcha_enterprise",
                    monitor._LOCAL.challenge_signals,
                )
                self.assertIn("google", monitor._LOCAL.challenge_vendors)

    def test_google_recaptcha_enterprise_rejects_lookalike_domains_and_plain_text(self):
        cases = (
            b'<script src="https://google.com.example.invalid/recaptcha/enterprise.js"></script>',
            b'<script src="https://recaptcha.enterprise.example.invalid/enterprise.js"></script>',
            b'<p>Google reCAPTCHA Enterprise is supported by this website.</p>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertNotIn(
                    "widget:google.recaptcha_enterprise",
                    monitor._LOCAL.challenge_signals,
                )

    def test_google_recaptcha_dom_markers_are_widget_presence_only(self):
        cases = (
            b'<div class="g-recaptcha" data-sitekey="public-test-key"></div>',
            b'<input type="hidden" name="g-recaptcha-response">',
            b'<div id="g-recaptcha"></div>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("google",))
                self.assertIn("widget:google.recaptcha", monitor._LOCAL.challenge_signals)
                self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")

    def test_google_recaptcha_enterprise_widget_requires_dom_marker(self):
        body = (
            b'<script src="https://www.google.com/recaptcha/enterprise.js"></script>'
            b'<div class="g-recaptcha" data-sitekey="public-test-key"></div>'
        )
        result = monitor._classify(response(status=200, body=body))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 45)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("google",))
        self.assertIn(
            "sdk:google.recaptcha_enterprise",
            monitor._LOCAL.challenge_signals,
        )
        self.assertIn(
            "widget:google.recaptcha_enterprise",
            monitor._LOCAL.challenge_signals,
        )
        self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")

    def test_google_recaptcha_sdk_and_widget_classification_stays_distinct(self):
        cases = (
            (
                "ordinary_sdk_and_widget",
                b'<script src="https://www.google.com/recaptcha/api.js"></script>'
                b'<div class="g-recaptcha" data-sitekey="public-key"></div>',
                "sdk:google.recaptcha",
                "widget:google.recaptcha",
            ),
            (
                "commented_enterprise_sdk_does_not_relabel_ordinary_widget",
                b'<!-- <script src="https://www.google.com/recaptcha/enterprise.js"></script> -->'
                b'<div class="g-recaptcha" data-sitekey="public-key"></div>',
                None,
                "widget:google.recaptcha",
            ),
            (
                "commented_enterprise_api_does_not_relabel_ordinary_widget",
                b'<!-- <script>grecaptcha.enterprise.execute("public-key");</script> -->'
                b'<div class="g-recaptcha" data-sitekey="public-key"></div>',
                None,
                "widget:google.recaptcha",
            ),
        )
        for name, body, expected_sdk, expected_widget in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")
                self.assertIn(expected_widget, monitor._LOCAL.challenge_signals)
                if expected_sdk:
                    self.assertIn(expected_sdk, monitor._LOCAL.challenge_signals)
                else:
                    self.assertNotIn(
                        "sdk:google.recaptcha_enterprise",
                        monitor._LOCAL.challenge_signals,
                    )
                self.assertNotIn(
                    "widget:google.recaptcha_enterprise",
                    monitor._LOCAL.challenge_signals,
                )
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("google",))
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)

    def test_google_recaptcha_sdk_or_api_names_in_prose_are_not_widgets(self):
        cases = (
            b'<p>Google reCAPTCHA uses google.com/recaptcha/api.js.</p>',
            b'<p>The grecaptcha.enterprise.execute API can be called by an app.</p>',
            b'<p>Use the g-recaptcha-response field in your integration.</p>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")

    def test_turnstile_sdk_and_recaptcha_widget_do_not_trigger_handoff(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b'<script src="https://challenges.cloudflare.com/turnstile/v0/api.js"></script>'
                b'<div class="g-recaptcha"></div>'
            ),
        ))
        self.assertIsNone(result)
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(
            set(monitor._LOCAL.challenge_vendors),
            {"cloudflare", "google"},
        )
        self.assertIn("sdk:cloudflare.turnstile", monitor._LOCAL.challenge_signals)
        self.assertNotIn("widget:cloudflare.turnstile", monitor._LOCAL.challenge_signals)
        self.assertIn("widget:google.recaptcha", monitor._LOCAL.challenge_signals)

    def test_turnstile_dom_markers_are_widget_presence_only(self):
        cases = (
            b'<div class="cf-turnstile" data-sitekey="public-test-key"></div>',
            b'<div class=cf-turnstile></div>',
            b'<input name=cf-turnstile-response>',
            b'<input type="hidden" name="cf-turnstile-response">',
            b'<div id="cf-turnstile"></div>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("cloudflare",))
                self.assertIn("widget:cloudflare.turnstile", monitor._LOCAL.challenge_signals)
                self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")

    def test_turnstile_widget_markers_require_real_matching_elements(self):
        cases = (
            b'<script class="cf-turnstile"></script>',
            b'<span class="cf-turnstile"></span>',
            b'<meta class="cf-turnstile">',
            b'<p>name="cf-turnstile-response"</p>',
            b'<!-- <div class="cf-turnstile"></div> -->',
            b'<!-- <input name="cf-turnstile-response"> -->',
        )
        for body in cases:
            with self.subTest(body=body):
                self.assertIsNone(monitor._classify(response(status=200, body=body)))
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertNotIn("cloudflare", monitor._LOCAL.challenge_vendors)

    def test_turnstile_names_in_article_prose_are_not_widget_presence(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<article><h1>Integration guide</h1>"
                b"<p>The cf-turnstile class and cf-turnstile-response field "
                b"are used in the example integration.</p></article>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ())
        self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")

    def test_challenge_evidence_classes_separate_challenge_widget_vendor_and_weak_copy(self):
        cases = (
            ("no_signal", 0, (), "no_signal"),
            ("generic_copy", 45, ("body:generic",), "generic_weak_signal"),
            ("vendor_only", 35, ("header:kasada.x-kpsdk",), "vendor_attribution"),
            ("widget_only", 35, ("widget:cloudflare.turnstile",), "widget_present"),
            (
                "widget_and_vendor",
                45,
                ("widget:cloudflare.turnstile", "header:kasada.x-kpsdk"),
                "widget_present",
            ),
            (
                "explicit_challenge",
                90,
                ("body:explicit", "widget:cloudflare.turnstile"),
                "actual_challenge",
            ),
        )
        for name, confidence, signals, expected in cases:
            with self.subTest(name=name):
                self.assertEqual(
                    monitor._challenge_classification(confidence, signals),
                    expected,
                )

    def test_classify_reports_evidence_class_for_real_response_shapes(self):
        cases = (
            (
                "vendor_attribution_only",
                response(
                    status=200,
                    headers={"X-KPSDK-CT": "opaque"},
                    body=b"<html><p>Ordinary account content</p></html>",
                ),
                "vendor_attribution",
                None,
                35,
            ),
            (
                "turnstile_sdk_attribution_only",
                response(
                    status=200,
                    body=(
                        b'<html><script src="https://challenges.cloudflare.com/'
                        b'turnstile/v0/api.js"></script><main>Product content</main></html>'
                    ),
                ),
                "vendor_attribution",
                None,
                35,
            ),
            (
                "explicit_live_challenge",
                response(
                    status=403,
                    body=(
                        b"<html><main>Verify you are human - "
                        b"challenge-platform</main></html>"
                    ),
                ),
                "actual_challenge",
                "網站出現人機驗證或安全挑戰",
                90,
            ),
            (
                "generic_explanatory_copy",
                response(
                    status=200,
                    body=(
                        "本文介紹人機驗證與訪問驗證的用途及常見情境。"
                    ).encode("utf-8"),
                ),
                "generic_weak_signal",
                None,
                35,
            ),
        )
        for name, response_obj, expected_classification, expected_result, confidence in cases:
            with self.subTest(name=name):
                result = monitor._classify(response_obj)
                self.assertEqual(
                    monitor._LOCAL.challenge_classification,
                    expected_classification,
                )
                self.assertEqual(result, expected_result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, confidence)
                self.assertEqual(
                    monitor._LOCAL.challenge_classification == "actual_challenge",
                    result is not None,
                )

    def test_explanatory_context_suppresses_only_the_nearby_marker(self):
        explained_only = (
            "<section>Documentation integration guide. "
            "For example: Verify you are human.</section>"
        ).encode("utf-8")
        result = monitor._classify(response(status=200, body=explained_only))
        self.assertIsNone(result)
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

        mixed_page = (
            "<section>Documentation integration guide. "
            "For example: Verify you are human.</section>"
            + (" ordinary article content" * 40)
            + "<main>Verify you are human - challenge-platform</main>"
        ).encode("utf-8")
        result = monitor._classify(response(status=200, body=mixed_page))
        self.assertEqual(result, "網站出現人機驗證或安全挑戰")
        self.assertEqual(monitor._LOCAL.challenge_classification, "actual_challenge")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_explanatory_context_suppresses_vendor_and_generic_markers_per_occurrence(self):
        explained_vendor = (
            b"<section>Documentation integration guide. "
            b"For example: cf-chl-test</section>"
        )
        result = monitor._classify(response(status=200, body=explained_vendor))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_signals, ())
        self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")

        explained_generic = (
            b"<section>Documentation integration guide. "
            b"For example: checking your browser</section>"
        )
        result = monitor._classify(response(status=200, body=explained_generic))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_signals, ())
        self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")

        mixed_page = (
            explained_vendor
            + b" ordinary article content " * 40
            + b"<main>cf-chl-live challenge-platform</main>"
        )
        result = monitor._classify(response(status=200, body=mixed_page))
        self.assertEqual(result, "網站出現人機驗證或安全挑戰")
        self.assertEqual(monitor._LOCAL.challenge_classification, "actual_challenge")
        self.assertIn("body:cloudflare.challenge", monitor._LOCAL.challenge_signals)
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_explanatory_context_does_not_hide_live_f5_rejection_elsewhere(self):
        body = (
            b"<article>Developer guide. For example: the requested URL was rejected.</article>"
            + b" ordinary content " * 40
            + b"<main>The requested URL was rejected. Your support ID is 12345.</main>"
        )
        result = monitor._classify(response(status=200, body=body))
        self.assertEqual(result, "網站出現人機驗證或安全挑戰")
        self.assertIn("body:f5.asm-rejection", monitor._LOCAL.challenge_signals)

    def test_challenge_and_weak_evidence_remain_distinct_across_http_statuses(self):
        explicit_body = (
            b"<html><main>Verify you are human - "
            b"challenge-platform</main></html>"
        )
        weak_body = b"<html><main>Verify you are human</main></html>"

        for status in (200, 403, 404, 429, 503):
            with self.subTest(status=status, evidence="explicit"):
                result = monitor._classify(response(
                    status=status,
                    body=explicit_body,
                ))
                self.assertEqual(
                    monitor._LOCAL.challenge_classification,
                    "actual_challenge",
                )
                self.assertEqual(
                    result,
                    "網站出現人機驗證或安全挑戰",
                )
                self.assertGreaterEqual(monitor._LOCAL.challenge_confidence, 80)
                self.assertEqual(
                    monitor._LOCAL.classification_reason,
                    "challenge_marker",
                )

            with self.subTest(status=status, evidence="generic_weak"):
                result = monitor._classify(response(
                    status=status,
                    body=weak_body,
                ))
                self.assertIsNone(result)
                self.assertEqual(
                    monitor._LOCAL.challenge_classification,
                    "generic_weak_signal",
                )
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)

    def test_http_status_alone_never_creates_challenge_evidence_class(self):
        for status in (200, 403, 429):
            with self.subTest(status=status):
                result = monitor._classify(response(status=status))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")

    def test_turnstile_sdk_plus_forbidden_status_stays_vendor_attribution(self):
        result = monitor._classify(response(
            status=403,
            body=b'<script src="https://challenges.cloudflare.com/turnstile/v0/api.js"></script>',
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_classification, "vendor_attribution")
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertIn("cloudflare", monitor._LOCAL.challenge_vendors)

    def test_mainland_china_captcha_provider_sdks_are_attribution_only(self):
        cases = (
            (
                "tencent_new_and_legacy_web_sdks",
                (
                    b'<script src="https://turing.captcha.qcloud.com/TJCaptcha.js"></script>'
                    b'<script src="https://ca.turing.captcha.qcloud.com/TJNCaptcha-global.js"></script>'
                    b'<script>new TencentCaptcha(appId, callback, {})</script>'
                ),
                "tencent",
                "sdk:tencent.captcha",
            ),
            (
                "aliyun_captcha_v2_and_legacy_awsc",
                (
                    b'<script src="https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"></script>'
                    b'<script>window.AliyunCaptchaConfig = {region: "cn"};</script>'
                    b'<script>window.initAliyunCaptcha({});</script>'
                    b'<script src="https://g.alicdn.com/AWSC/AWSC/awsc.js"></script>'
                ),
                "aliyun",
                "sdk:aliyun.captcha",
            ),
            (
                "dingxiang_web_sdk",
                (
                    b'<script id="dx-captcha-script" '
                    b'src="https://cdn.dingxiang-inc.com/ctu-group/captcha-ui/v5/index.js"></script>'
                    b'<div id="captcha-container"></div>'
                ),
                "dingxiang",
                "sdk:dingxiang.captcha",
            ),
            (
                "netease_yidun_web_sdk",
                (
                    b'<script src="https://cstaticdun.126.net/load.min.js"></script>'
                    b'<script>initNECaptcha({captchaId: "demo-id"});</script>'
                ),
                "netease",
                "sdk:netease.yidun",
            ),
            (
                "shumei_official_web_sdk_and_regional_cdns",
                (
                    b'<script src="https://castatic.fengkongcloud.cn/pr/v1.0.4/smcp.min.js"></script>'
                    b'<script src="https://castatic-xjp.fengkongcloud.cn/pr/v1.0.4/smcp.min.js"></script>'
                    b'<script src="https://castatic-fjny.fengkongcloud.cn/pr/v1.0.4/smcp.min.js"></script>'
                    b'<script>initSMCaptcha({organization: "demo"});</script>'
                ),
                "shumei",
                "sdk:shumei.captcha",
            ),
        )
        for name, body, vendor, signal in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=403,
                    body=b"<html>" + body + b"<p>ordinary page content</p></html>",
                ))
                self.assertIsNone(result)
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)
                self.assertEqual(monitor._LOCAL.challenge_vendors, (vendor,))
                self.assertIn(signal, monitor._LOCAL.challenge_signals)

    def test_china_captcha_mount_targets_are_not_misreported_as_widgets(self):
        cases = (
            (
                "tencent_reserved_mount_target",
                b'<div id="tcaptcha"></div>',
                "tencent",
                "container:tencent.captcha",
                35,
            ),
            (
                "tencent_unquoted_mount_target",
                b'<div class="captcha" id=tcaptcha></div>',
                "tencent",
                "container:tencent.captcha",
                35,
            ),
            (
                "aliyun_reserved_mount_target",
                b'<div id="captcha-element"></div>',
                "aliyun",
                "container:aliyun.captcha",
                35,
            ),
            (
                "aliyun_unquoted_mount_target",
                b'<div data-role="captcha" id = captcha-element ></div>',
                "aliyun",
                "container:aliyun.captcha",
                35,
            ),
            (
                "tencent_sdk_and_mount_target",
                (
                    b'<script src="https://turing.captcha.qcloud.com/TJCaptcha.js"></script>'
                    b'<div id="tcaptcha"></div>'
                ),
                "tencent",
                "container:tencent.captcha",
                45,
            ),
            (
                "aliyun_sdk_and_mount_target",
                (
                    b'<script src="https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"></script>'
                    b'<div id="captcha-element"></div>'
                ),
                "aliyun",
                "container:aliyun.captcha",
                45,
            ),
        )
        for name, body, vendor, signal, expected_confidence in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(
                    monitor._LOCAL.challenge_confidence, expected_confidence
                )
                self.assertEqual(
                    monitor._LOCAL.challenge_classification,
                    "integration_container",
                )
                self.assertEqual(monitor._LOCAL.challenge_vendors, (vendor,))
                self.assertIn(signal, monitor._LOCAL.challenge_signals)
                self.assertNotEqual(
                    monitor._LOCAL.challenge_classification, "widget_present"
                )
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)

    def test_rendered_widget_takes_priority_over_provider_mount_container(self):
        body = (
            b'<div id="tcaptcha"></div>'
            b'<div class="cf-turnstile" data-sitekey="public-test-key"></div>'
        )
        result = monitor._classify(response(status=200, body=body))

        self.assertIsNone(result)
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertIn("container:tencent.captcha", monitor._LOCAL.challenge_signals)
        self.assertIn("widget:cloudflare.turnstile", monitor._LOCAL.challenge_signals)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("cloudflare", "tencent"))
        self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")

    def test_provider_mount_container_alone_does_not_promote_unrelated_page(self):
        body = (
            b'<main><h1>Account overview</h1><p>Welcome back.</p></main>'
            b'<div id="captcha-element"></div>'
            b'<footer>Terms and privacy</footer>'
        )
        result = monitor._classify(response(status=200, body=body))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_signals, ("container:aliyun.captcha",))
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("aliyun",))
        self.assertEqual(monitor._LOCAL.challenge_classification, "integration_container")

    def test_china_captcha_mount_target_names_in_prose_are_ignored(self):
        cases = (
            b"<p>Use the tcaptcha div as a mount target in your integration.</p>",
            b"<p>The captcha-element node is reserved for Aliyun CAPTCHA.</p>",
            b"<code>&lt;div id='tcaptcha'&gt;</code>",
            b"<code>&lt;div id='captcha-element'&gt;</code>",
            b'<div data-id="tcaptcha"></div>',
            b'<div aria-id="tcaptcha"></div>',
            b'<div data-id="captcha-element"></div>',
            b'<div aria-id="captcha-element"></div>',
            b'<span id="tcaptcha"></span>',
            b'<span id="captcha-element"></span>',
            b'<div id="tcaptcha-extra"></div>',
            b'<div id="prefix-tcaptcha"></div>',
            b'<div id="captcha-element-extra"></div>',
            b'<div id="prefix-captcha-element"></div>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_mainland_china_captcha_sdks_reject_unrelated_hosts_and_prose(self):
        negative_cases = (
            (
                "tencent_sdk_on_unrelated_host",
                b'<script src="https://unrelated.example/TJCaptcha.js"></script>',
            ),
            (
                "tencent_lookalike_host",
                b'<script src="https://turing.captcha.qcloud.com.example.test/TJCaptcha.js"></script>',
            ),
            (
                "aliyun_sdk_on_unrelated_host",
                b'<script src="https://unrelated.example/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"></script>',
            ),
            (
                "aliyun_lookalike_host",
                b'<script src="https://o.alicdn.com.example.test/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"></script>',
            ),
            (
                "dingxiang_sdk_on_unrelated_host",
                b'<script src="https://unrelated.example/ctu-group/captcha-ui/v5/index.js"></script>',
            ),
            (
                "dingxiang_wrong_resource_path",
                b'<script src="https://cdn.dingxiang-inc.com/assets/captcha-ui.js"></script>',
            ),
            (
                "netease_sdk_on_unrelated_host",
                b'<script src="https://unrelated.example/load.min.js"></script>',
            ),
            (
                "netease_lookalike_host",
                b'<script src="https://cstaticdun.126.net.example.test/load.min.js"></script>',
            ),
            (
                "netease_api_name_in_ordinary_prose",
                b"<p>Documentation mentions initNECaptcha as an example API.</p>",
            ),
            (
                "tencent_constructor_name_in_ordinary_prose",
                b"<p>Documentation example: TencentCaptcha(appId, callback, options).</p>",
            ),
            (
                "aliyun_initializer_name_in_ordinary_prose",
                b"<p>Use initAliyunCaptcha after configuring the page.</p>",
            ),
            (
                "dingxiang_sdk_url_in_ordinary_prose",
                b"<p>See https://cdn.dingxiang-inc.com/ctu-group/captcha-ui/v5/index.js.</p>",
            ),
            (
                "dingxiang_script_id_as_plain_text",
                b"<p>The dx-captcha-script element is used by the integration.</p>",
            ),
            (
                "provider_names_in_ordinary_prose",
                b"<p>Tencent Cloud, Alibaba Cloud, Dingxiang, and NetEase CAPTCHA services.</p>",
            ),
        )
        for name, body in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_china_provider_inline_api_markers_do_not_cross_script_boundaries(self):
        cases = (
            (
                "tencent",
                b'<script>/* provider bootstrap without API */</script>'
                b'<p>new TencentCaptcha(appId, callback, {})</p>',
            ),
            (
                "aliyun",
                b'<script>/* provider bootstrap without API */</script>'
                b'<p>window.initAliyunCaptcha({});</p>',
            ),
            (
                "baidu_afd",
                b'<script>/* provider bootstrap without API */</script>'
                b'<p>BiocFacade.createCaptcha({});</p>',
            ),
            (
                "baidu_waf_nox",
                b'<script>/* provider bootstrap without API */</script>'
                b'<p>window.__noximd = {};</p>',
            ),
        )
        for name, body in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_commented_china_provider_sdk_examples_are_ignored(self):
        cases = (
            (
                "tencent_sdk_url_and_api",
                b'<!-- <script src="https://turing.captcha.qcloud.com/TJCaptcha.js"></script>'
                b'<script>new TencentCaptcha(appId, callback, {})</script> -->',
            ),
            (
                "aliyun_sdk_url_and_api",
                b'<!-- <script src="https://o.alicdn.com/captcha-frontend/aliyunCaptcha/AliyunCaptcha.js"></script>'
                b'<script>window.initAliyunCaptcha({});</script> -->',
            ),
            (
                "dingxiang_sdk_tag",
                b'<!-- <script id="dx-captcha-script" src="https://cdn.dingxiang-inc.com/ctu-group/captcha-ui/v5/index.js"></script> -->',
            ),
            (
                "netease_sdk_tag",
                b'<!-- <script src="https://cstaticdun.126.net/load.min.js"></script> -->',
            ),
            (
                "shumei_sdk_tag",
                b'<!-- <script src="https://castatic.fengkongcloud.cn/pr/v1.0.4/smcp.min.js"></script> -->',
            ),
            (
                "baidu_afd_sdk_url_and_api",
                b'<!-- <script src="https://sec-captcha-cloud.baidu.com/captcha.js"></script>'
                b'<script>BiocFacade.createCaptcha({});</script> -->',
            ),
            (
                "baidu_waf_nox_sdk_url_and_api",
                b'<!-- <script src="https://sec-captcha-waf.cdn.bcebos.com/static/wb/app_nox_challenge.js"></script>'
                b'<script>window.__noximd = {};</script> -->',
            ),
            (
                "baidu_waf_tox_sdk_url",
                b'<!-- <script src="https://sec-captcha-waf.cdn.bcebos.com/static/wb/1.0/tox_20241230.js"></script> -->',
            ),
        )
        for name, body in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_shumei_sdk_markers_on_unrelated_hosts_are_ignored(self):
        cases = (
            b'<script src="https://example.test/pr/v1.0.4/smcp.min.js"></script>',
            b'<script src="https://castatic.fengkongcloud.cn/assets/smcp.min.js"></script>',
            b'<p>Shumei CAPTCHA documentation mentions initSMCaptcha.</p>',
            b'<p>https://castatic.fengkongcloud.cn/pr/v1/smcp.min.js</p>',
            b'<div>castatic.fengkongcloud.cn/pr/v1/smcp.min.js</div>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertNotIn("shumei", monitor._LOCAL.challenge_vendors)
                self.assertNotIn(
                    "sdk:shumei.captcha",
                    monitor._LOCAL.challenge_signals,
                )

    def test_baidu_waf_sdk_fingerprints_are_attribution_only_and_bounded(self):
        positive_cases = (
            (
                "official_nox_script_path",
                b'<script src="https://sec-captcha-waf.cdn.bcebos.com/static/wb/app_nox_challenge.js"></script>',
            ),
            (
                "documented_nox_runtime_marker_case_insensitive",
                b"<script>window.__noxImd = {};</script>",
            ),
        )
        for name, body in positive_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=403,
                    body=b"<html>" + body + b"<p>ordinary content</p></html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("baidu",))
                self.assertEqual(
                    monitor._LOCAL.challenge_signals,
                    ("sdk:baidu.waf_nox",),
                )

        negative_cases = (
            (
                "wrong_host",
                b'<script src="https://unrelated.example/static/wb/app_nox_challenge.js"></script>',
            ),
            (
                "wrong_script_path",
                b'<script src="https://sec-captcha-waf.cdn.bcebos.com/assets/app_nox_challenge.js"></script>',
            ),
            (
                "nox_token_in_unrelated_prose",
                b"<p>Example token nox_challenge.js is not a WAF script.</p>",
            ),
            (
                "vendor_host_and_script_path_on_separate_elements",
                b"<p>sec-captcha-waf.cdn.bcebos.com</p>"
                b'<script src="https://unrelated.example/static/wb/app_nox_challenge.js"></script>',
            ),
            (
                "nox_runtime_marker_in_plain_prose",
                b"<p>window.__noximd is mentioned in this documentation.</p>",
            ),
        )
        for name, body in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_baidu_waf_tox_sdk_fingerprint_is_attribution_only_and_bounded(self):
        positive_cases = (
            (
                "official_tox_script_path",
                b'<script src="https://sec-captcha-waf.cdn.bcebos.com/static/wb/1.0/tox_20241230.js"></script>',
            ),
            (
                "tox_script_with_query_suffix",
                b'<script src="https://sec-captcha-waf.cdn.bcebos.com/static/wb/1.0/tox_bundle.js?v=1"></script>',
            ),
        )
        for name, body in positive_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=403,
                    body=b"<html>" + body + b"<p>ordinary content</p></html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("baidu",))
                self.assertEqual(
                    monitor._LOCAL.challenge_signals,
                    ("sdk:baidu.waf_tox",),
                )

        negative_cases = (
            (
                "wrong_host",
                b'<script src="https://unrelated.example/static/wb/1.0/tox_20241230.js"></script>',
            ),
            (
                "wrong_script_path",
                b'<script src="https://sec-captcha-waf.cdn.bcebos.com/assets/tox_20241230.js"></script>',
            ),
            (
                "tox_token_in_unrelated_prose",
                b"<p>Documentation mentions tox_20241230.js and dynamic signatures.</p>",
            ),
            (
                "vendor_host_and_script_path_on_separate_elements",
                b"<p>sec-captcha-waf.cdn.bcebos.com</p>"
                b'<script src="https://unrelated.example/static/wb/1.0/tox_20241230.js"></script>',
            ),
        )
        for name, body in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_baidu_afd_captcha_sdk_fingerprint_is_attribution_only_and_bounded(self):
        positive_cases = (
            (
                "documented_bioc_facade_api",
                b'<script>window.BiocFacade.createCaptcha({ak: "demo"});</script>',
            ),
            (
                "primary_resource_host",
                b'<script src="https://sec-captcha-cloud.baidu.com/static/BiocFacade.js"></script>',
            ),
            (
                "backup_resource_host",
                b'<script src="https://sec-captcha-cloud-1.baidu.com/static/BiocFacade.js"></script>',
            ),
        )
        for name, body in positive_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=403,
                    body=b"<html>" + body + b"<p>ordinary content</p></html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("baidu",))
                self.assertEqual(
                    monitor._LOCAL.challenge_signals,
                    ("sdk:baidu.afd_captcha",),
                )

        negative_cases = (
            (
                "unrelated_host_with_similar_script_name",
                b'<script src="https://unrelated.example/static/BiocFacade.js"></script>',
            ),
            (
                "unrelated_baidu_host",
                b'<script src="https://captcha.baidu.com/static/BiocFacade.js"></script>',
            ),
            (
                "facade_name_without_captcha_api",
                b"<script>window.BiocFacade = {};</script>",
            ),
            (
                "captcha_resource_host_in_plain_prose",
                b"<p>sec-captcha-cloud.baidu.com/static/BiocFacade.js</p>",
            ),
            (
                "captcha_api_name_in_plain_prose",
                b"<p>BiocFacade.createCaptcha({});</p>",
            ),
        )
        for name, body in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_mainland_china_captcha_vendor_names_in_prose_are_not_fingerprints(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html>Documentation about Tencent Cloud verification, "
                b"Alibaba Cloud verification, Dingxiang security services, "
                b"and NetEase security verification, and Shumei CAPTCHA.</html>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertEqual(monitor._LOCAL.challenge_signals, ())
        self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_f5_asm_rejection_page_requires_support_id(self):
        result = monitor._classify(response(
            status=403,
            body=(
                b"<html>The requested URL was rejected. "
                b"Please consult with your administrator. "
                b"Your support ID is: 123456789</html>"
            ),
        ))
        self.assertEqual(result, "網站出現人機驗證或安全挑戰")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertIn("f5", monitor._LOCAL.challenge_vendors)
        self.assertIn("body:f5.asm-rejection", monitor._LOCAL.challenge_signals)

        benign = monitor._classify(response(
            status=200,
            body=b"Our documentation explains how an administrator can reject a URL.",
        ))
        self.assertIsNone(benign)
        self.assertNotIn("f5", monitor._LOCAL.challenge_vendors)

        unrelated_support_id = (
            b"<section>Documentation example: Your support ID is 12345.</section>"
            + b" ordinary content " * 30
            + b"<main>The requested URL was rejected.</main>"
        )
        result = monitor._classify(response(status=200, body=unrelated_support_id))
        self.assertIsNone(result)
        self.assertNotIn("body:f5.asm-rejection", monitor._LOCAL.challenge_signals)

    def test_f5_shape_bot_defense_requires_both_tags_on_same_script_resource(self):
        positive = (
            b'<script src="https://cdn.example.test/custom/app.js?matcher"></script>'
            b'<script src="https://cdn.example.test/custom/app.js?single"></script>'
        )
        result = monitor._classify(response(status=200, body=positive))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("f5",))
        self.assertIn(
            "widget:f5.shape_bot_defense",
            monitor._LOCAL.challenge_signals,
        )

    def test_f5_shape_single_tags_or_different_resources_are_ignored(self):
        negative_cases = (
            b'<script src="https://cdn.example.test/custom/app.js?matcher"></script>',
            b'<script src="https://cdn.example.test/custom/app.js?single"></script>',
            b'<script src="https://cdn.example.test/a.js?matcher"></script>'
            b'<script src="https://cdn.example.test/b.js?single"></script>',
            b'<script src="https://one.example.test/app.js?matcher"></script>'
            b'<script src="https://two.example.test/app.js?single"></script>',
            b'<p>F5 Bot Defense uses matcher and single query parameters.</p>',
            b'<script src="https://cdn.example.test/app.js?other=matcher"></script>'
            b'<script src="https://cdn.example.test/app.js?other=single"></script>',
        )
        for body in negative_cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertNotIn("f5", monitor._LOCAL.challenge_vendors)
                self.assertNotIn(
                    "widget:f5.shape_bot_defense",
                    monitor._LOCAL.challenge_signals,
                )

    def test_hcaptcha_and_geetest_widgets_are_attribution_only(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b'<script src="https://js.hcaptcha.com/1/api.js"></script>'
                b'<div class="h-captcha" data-sitekey="public-test-key"></div>'
                b'<script src="https://static.geetest.com/static/js/gt.js"></script>'
                b'<input name="geetest_challenge">'
            ),
        ))
        self.assertIsNone(result)
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(
            set(monitor._LOCAL.challenge_vendors),
            {"geetest", "hcaptcha"},
        )
        self.assertIn("widget:hcaptcha.challenge", monitor._LOCAL.challenge_signals)
        self.assertIn("widget:geetest.challenge", monitor._LOCAL.challenge_signals)

    def test_hcaptcha_sdk_without_widget_is_vendor_attribution_only(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b'<script src="https://js.hcaptcha.com/1/api.js"></script>'
                b'<main><h1>Account overview</h1><p>Welcome back.</p></main>'
            ),
        ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(
            monitor._LOCAL.challenge_classification,
            "vendor_attribution",
        )
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("hcaptcha",))
        self.assertIn("sdk:hcaptcha.api", monitor._LOCAL.challenge_signals)
        self.assertNotIn(
            "widget:hcaptcha.challenge",
            monitor._LOCAL.challenge_signals,
        )

    def test_hcaptcha_dom_marker_is_widget_presence_not_actual_challenge(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b'<div class="h-captcha" data-sitekey="public-test-key"></div>'
                b'<div class=h-captcha></div>'
                b'<input name=h-captcha-response>'
            ),
        ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(
            monitor._LOCAL.challenge_classification,
            "widget_present",
        )
        self.assertIn(
            "widget:hcaptcha.challenge",
            monitor._LOCAL.challenge_signals,
        )
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_hcaptcha_widget_markers_require_real_matching_elements(self):
        cases = (
            b'<script class="h-captcha"></script>',
            b'<span class="h-captcha"></span>',
            b'<meta class="h-captcha">',
            b'<p>name="h-captcha-response"</p>',
            b'<!-- <div class="h-captcha"></div> -->',
            b'<!-- <input name="h-captcha-response"> -->',
        )
        for body in cases:
            with self.subTest(body=body):
                self.assertIsNone(monitor._classify(response(status=200, body=body)))
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertNotIn("hcaptcha", monitor._LOCAL.challenge_vendors)

    def test_hcaptcha_name_in_article_prose_is_not_widget_presence(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html><article><h1>Choosing a verification provider</h1>"
                b"<p>This article compares h-captcha with other verification "
                b"services and explains when a site may use it.</p></article></html>"
            ),
        ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
        self.assertNotIn("hcaptcha", monitor._LOCAL.challenge_vendors)
        self.assertNotIn(
            "widget:hcaptcha.challenge",
            monitor._LOCAL.challenge_signals,
        )

    def test_geetest_v3_v4_and_backup_sdk_fingerprints_are_attribution_only(self):
        cases = (
            b'<script src="https://static.geetest.com/static/js/gt.0.5.0.js"></script>'
            b'<script>initGeetest({});</script>',
            b'<script src="https://static.geetest.com/v4/gt4.js"></script>'
            b'<script>initGeetest4({});</script>',
            b'<script src="https://gcaptcha4.geevisit.com/static/gt.js"></script>',
            b'<script src="https://gcaptcha4.gsensebot.com/static/gt.js"></script>',
            b'<script src="https://static.geevisit.com/gt/loader.js"></script>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=403, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("geetest",))
                self.assertIn(
                    "sdk:geetest.api",
                    monitor._LOCAL.challenge_signals,
                )
                self.assertNotIn(
                    "widget:geetest.challenge",
                    monitor._LOCAL.challenge_signals,
                )
                self.assertEqual(
                    monitor._challenge_classification(
                        monitor._LOCAL.challenge_confidence,
                        monitor._LOCAL.challenge_signals,
                    ),
                    "vendor_attribution",
                )

    def test_geetest_sdk_requires_exact_script_src_host(self):
        negative_cases = (
            b'<script src="https://static.geetest.com.example.test/static/js/gt.js"></script>',
            b'<script src="https://example.test/static.geetest.com/static/js/gt.js"></script>',
            b'<p>Documentation: static.geetest.com/static/js/gt.js</p>',
            b'<p>GeeTest uses gcaptcha4.geevisit.com for some integrations.</p>',
            b'<script src="https://gcaptcha4.geevisit.com.example.test/static/gt.js"></script>',
            b'<script src="https://example.test/gt/loader.js?from=static.geevisit.com"></script>',
        )
        for body in negative_cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertNotIn("geetest", monitor._LOCAL.challenge_vendors)
                self.assertNotIn("sdk:geetest.api", monitor._LOCAL.challenge_signals)

    def test_geetest_rendered_dom_markers_are_widget_presence_only(self):
        cases = (
            b'<div class="geetest_holder"></div>',
            b'<input type="hidden" name="geetest_challenge">',
            b'<input type="hidden" id="geetest_validate">',
            b'<input name="geetest_seccode">',
            b'<input name=geetest_challenge>',
            b'<div class=geetest_holder></div>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("geetest",))
                self.assertIn(
                    "widget:geetest.challenge",
                    monitor._LOCAL.challenge_signals,
                )
                self.assertEqual(
                    monitor._challenge_classification(
                        monitor._LOCAL.challenge_confidence,
                        monitor._LOCAL.challenge_signals,
                    ),
                    "widget_present",
                )

    def test_geetest_widget_markers_require_real_matching_elements(self):
        cases = (
            b'<script name="geetest_challenge"></script>',
            b'<p id="geetest_validate"></p>',
            b'<span class="geetest_holder"></span>',
            b'<meta class="geetest_holder">',
            b'<p>name="geetest_seccode"</p>',
            b'<!-- <input name="geetest_challenge"> -->',
            b'<!-- <div class="geetest_holder"></div> -->',
        )
        for body in cases:
            with self.subTest(body=body):
                self.assertIsNone(monitor._classify(response(status=200, body=body)))
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertNotIn("geetest", monitor._LOCAL.challenge_vendors)

    def test_geetest_field_names_in_article_prose_are_not_widget_presence(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<main><h1>Integration notes</h1>"
                b"<p>The geetest_challenge and geetest_validate fields "
                b"are returned by the example API.</p></main>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ())
        self.assertEqual(
            monitor._challenge_classification(
                monitor._LOCAL.challenge_confidence,
                monitor._LOCAL.challenge_signals,
            ),
            "no_signal",
        )

    def test_geetest_versioned_script_names_on_unrelated_hosts_are_ignored(self):
        cases = (
            b'<script src="https://example.com/static/js/gt.0.5.0.js"></script>',
            b'<script src="https://static.example.com/v4/gt4.js"></script>',
            b'<p>Documentation mentions initGeetest4 as an example.</p>',
            b'<script src="https://example.com/gt.0.5.0.js"></script>',
        )
        for body in cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertNotIn("geetest", monitor._LOCAL.challenge_vendors)
                self.assertNotIn(
                    "widget:geetest.challenge",
                    monitor._LOCAL.challenge_signals,
                )

    def test_combined_weak_vendor_and_widget_signals_never_trigger_handoff(self):
        result = monitor._classify(response(
            status=403,
            headers={
                "X-KPSDK-CT": "opaque",
                "X-IInfo": "opaque",
            },
            body=(
                b"<html>Security check "
                b"<script src='https://challenges.cloudflare.com/turnstile/v0/api.js'></script>"
                b"<div class='g-recaptcha'></div>"
                b"<script src='/kpsdk/ips.js'></script></html>"
            ),
        ))

        self.assertIsNone(result)
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 65)
        self.assertEqual(
            set(monitor._LOCAL.challenge_vendors),
            {"cloudflare", "google", "imperva", "kasada"},
        )
        self.assertIn("body:generic", monitor._LOCAL.challenge_signals)
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_explicit_vendor_body_markers_include_vendor_attribution(self):
        cases = (
            ("cf-chl- challenge", "cloudflare", "body:cloudflare.challenge", True),
            ("cf-mitigated challenge", "cloudflare", "body:cloudflare.challenge", True),
            ("cf-browser-verification", "cloudflare", "body:cloudflare.challenge", True),
            ("cf_chl_ challenge", "cloudflare", "body:cloudflare.challenge", True),
            # Product/docs fingerprints are attribution only, never a block by themselves.
            ("Akamai Bot Manager", "akamai", "body:akamai.bot-manager", False),
            ("px-captcha", "perimeterx", "body:perimeterx.challenge", False),
            ("PerimeterX challenge", "perimeterx", "body:perimeterx.challenge", False),
            ("DataDome captcha", "datadome", "body:datadome.captcha", True),
        )
        for body, vendor, signal, is_challenge in cases:
            with self.subTest(vendor=vendor):
                result = monitor._classify(response(
                    status=403,
                    body=("<html>" + body + "</html>").encode("utf-8"),
                ))
                self.assertIn(vendor, monitor._LOCAL.challenge_vendors)
                self.assertIn(signal, monitor._LOCAL.challenge_signals)
                if is_challenge:
                    self.assertIn("人機驗證", result)
                    self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
                    self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)
                else:
                    self.assertIsNone(result)
                    self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                    self.assertEqual(monitor._LOCAL.challenge_classification, "vendor_attribution")
                    self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_simplified_chinese_challenge_phrases_are_classified_conservatively(self):
        strong_phrases = (
            "请完成验证",
            "请完成人机验证",
            "请确认您是真人",
            "请先验证您不是机器人",
        )
        for phrase in strong_phrases:
            with self.subTest(phrase=phrase):
                result = monitor._classify(response(
                    status=403,
                    body=("<html>" + phrase + "</html>").encode("utf-8"),
                ))
                self.assertIsNotNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
                self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

        weak_phrases = (
            "安全检查",
            "安全验证",
            "人机验证",
            "访问验证",
        )
        for phrase in weak_phrases:
            with self.subTest(phrase=phrase):
                result = monitor._classify(response(
                    status=200,
                    body=("<html>" + phrase + "</html>").encode("utf-8"),
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertIn("body:generic", monitor._LOCAL.challenge_signals)
                self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_walmart_hold_prompt_requires_exact_walmart_host_and_full_phrase(self):
        prompt = (
            b"<html>Robot or human? "
            b"Activate and hold the button to confirm that you're human.</html>"
        )
        cases = (
            ("www_walmart", "https://www.walmart.com/reviews/product/1", prompt, True),
            ("walmart_subdomain", "https://reviews.walmart.com/product/1", prompt, True),
            ("walmart_suffix_lookalike", "https://walmart.com.example.test/product/1", prompt, False),
            ("unrelated_host", "https://example.test/product/1", prompt, False),
            (
                "walmart_missing_press_and_hold_phrase",
                "https://www.walmart.com/product/1",
                b"<html>Robot or human?</html>",
                False,
            ),
        )
        for name, url, body, expected_challenge in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=200,
                    url=url,
                    body=body,
                ))
                self.assertEqual(result is not None, expected_challenge)
                if expected_challenge:
                    self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
                    self.assertIn(
                        "body:walmart.human-challenge",
                        monitor._LOCAL.challenge_signals,
                    )
                    self.assertEqual(monitor._LOCAL.challenge_vendors, ("walmart",))
                else:
                    self.assertLess(monitor._LOCAL.challenge_confidence, 80)
                    self.assertNotIn(
                        "body:walmart.human-challenge",
                        monitor._LOCAL.challenge_signals,
                    )

        split_evidence = (
            b"<section>Documentation: Robot or human?</section>"
            + b" ordinary article content " * 30
            + b"<main>Activate and hold the button to confirm that you're human.</main>"
        )
        result = monitor._classify(response(
            status=200,
            url="https://www.walmart.com/product/1",
            body=split_evidence,
        ))
        self.assertIsNone(result)
        self.assertNotIn("body:walmart.human-challenge", monitor._LOCAL.challenge_signals)

    def test_early_classification_returns_clear_previous_challenge_evidence(self):
        cases = (
            (
                "invalid_host",
                response(status=200, url="", body=b"ordinary"),
                None,
            ),
            (
                "proxy_auth",
                response(status=407, body=b"Proxy Authentication Required"),
                None,
            ),
            (
                "origin_auth",
                response(status=401, body=b"Unauthorized"),
                None,
            ),
            (
                "login_redirect",
                response(
                    status=200,
                    url="https://example.test/account/login",
                    body=b'<form><input type="password"></form>',
                ),
                "https://example.test/account/profile",
            ),
        )
        for label, next_response, request_url in cases:
            with self.subTest(label=label):
                challenge = monitor._classify(response(
                    status=403,
                    body=b"<html>Verify you are human - challenge-platform</html>",
                ))
                self.assertIn("人機驗證", challenge)
                self.assertGreater(monitor._LOCAL.challenge_confidence, 0)

                monitor._classify(next_response, request_url=request_url)

                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_concurrent_classifications_keep_thread_local_challenge_evidence_isolated(self):
        barrier = threading.Barrier(2)
        results = {}

        def classify(name, item):
            monitor._classify(item)
            barrier.wait(timeout=3)
            results[name] = (
                monitor._LOCAL.challenge_confidence,
                monitor._LOCAL.challenge_signal_count,
                monitor._LOCAL.challenge_signals,
                monitor._LOCAL.challenge_vendors,
            )

        challenge_thread = threading.Thread(
            target=classify,
            args=(
                "challenge",
                response(
                    status=403,
                    body=b"<html>Verify you are human - challenge-platform</html>",
                ),
            ),
        )
        ordinary_thread = threading.Thread(
            target=classify,
            args=("ordinary", response(status=200, body=b"<html>ordinary content</html>")),
        )
        challenge_thread.start()
        ordinary_thread.start()
        challenge_thread.join(timeout=5)
        ordinary_thread.join(timeout=5)

        self.assertFalse(challenge_thread.is_alive(), "Challenge thread did not finish")
        self.assertFalse(ordinary_thread.is_alive(), "Ordinary thread did not finish")
        self.assertEqual(results["challenge"][0], 90)
        self.assertGreater(results["challenge"][1], 0)
        self.assertIn("body:explicit", results["challenge"][2])
        self.assertEqual(results["ordinary"], (0, 0, (), ()))

    def test_auth_and_login_priority_overrides_conflicting_challenge_markers(self):
        cases = (
            (
                "origin_auth",
                response(
                    status=401,
                    headers={"cf-mitigated": "challenge"},
                    body="请完成验证".encode("utf-8"),
                ),
                None,
                "http_401",
                "login",
            ),
            (
                "proxy_auth",
                response(
                    status=407,
                    headers={"cf-mitigated": "challenge"},
                    body="请完成验证".encode("utf-8"),
                ),
                None,
                "http_407_proxy_authentication_required",
                None,
            ),
            (
                "login_redirect",
                response(
                    status=200,
                    url="https://example.test/account/login",
                    headers={"cf-mitigated": "challenge"},
                    body="请完成验证".encode("utf-8"),
                ),
                "https://example.test/account/profile",
                "login_path",
                "login",
            ),
        )

        for name, item, request_url, expected_reason, expected_result in cases:
            with self.subTest(name=name):
                result = monitor._classify(item, request_url=request_url)
                if expected_result == "login":
                    self.assertIsNotNone(result)
                else:
                    self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.classification_reason, expected_reason)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_login_redirect_is_classified_without_challenge_handoff(self):
        login_page = response(
            status=200,
            url="https://example.test/account/login",
            body=b'<html><form><input type="password"></form></html>',
        )
        result = monitor._classify(
            login_page,
            request_url="https://example.test/account/profile",
        )
        self.assertIn("登入頁", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "login_path")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)

    def test_plain_rate_limit_is_not_promoted_to_browser_challenge(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=429,
                headers={"Retry-After": "30"},
                body=b"<html>Too many requests. Please try again later.</html>",
            ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "http_429_rate_limited")
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        diagnostic.assert_called_once_with(
            "rate_limit_observed",
            host="example.test",
            status=429,
            reason="http_429_rate_limited",
            retry_after_seconds=30,
        )

    def test_plain_forbidden_is_observed_without_browser_handoff(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=403,
                body=b"<html>Access denied. You do not have permission.</html>",
            ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "http_403_access_denied")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        diagnostic.assert_called_once_with(
            "access_denied_observed",
            host="example.test",
            status=403,
            reason="http_403_access_denied",
        )

    def test_http_401_is_observed_as_login_required(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(status=401, body=b""))

        self.assertIn("重新登入", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "http_401")
        diagnostic.assert_called_once_with(
            "login_required_observed",
            host="example.test",
            status=401,
            reason="http_401",
        )
    def test_blocked_path_with_weak_vendor_fingerprint_stays_blocked(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=200,
                url="https://example.test/blocked",
                headers={"X-KPSDK-CT": "opaque"},
                body=b"<html>Security check</html>",
            ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "blocked_path")
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("kasada",))
        diagnostic.assert_called_once_with(
            "access_denied_observed",
            host="example.test",
            status=200,
            reason="blocked_path",
        )

    def test_imperva_explicit_block_marker_is_high_confidence(self):
        result = monitor._classify(response(
            status=403,
            body=b"<html>Incapsula incident ID: 12345</html>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("imperva",))

    def test_vendor_specific_waf_headers_are_classified_conservatively(self):
        cases = (
            (
                "aws_waf_captcha",
                403,
                {"X-Amzn-WAF-Action": "CAPTCHA"},
                100,
                ("aws_waf",),
                "header:aws_waf.x-amzn-waf-action",
                True,
            ),
            (
                "datadome_challenge",
                403,
                {"X-DataDomeResponse": "403"},
                100,
                ("datadome",),
                "header:datadome.x-datadomeresponse",
                True,
            ),
            (
                "cloudflare_challenge_http_200",
                200,
                {"cf-mitigated": "challenge"},
                100,
                ("cloudflare",),
                "header:cloudflare.cf-mitigated",
                True,
            ),
            (
                "aws_waf_challenge_http_200",
                200,
                {"X-Amzn-WAF-Action": "challenge"},
                100,
                ("aws_waf",),
                "header:aws_waf.x-amzn-waf-action",
                True,
            ),
            (
                "datadome_challenge_http_200",
                200,
                {"X-DataDomeResponse": "403"},
                100,
                ("datadome",),
                "header:datadome.x-datadomeresponse",
                True,
            ),
            (
                "imperva_attribution_only",
                403,
                {"X-CDN": "Imperva"},
                35,
                ("imperva",),
                "header:imperva.incapsula",
                False,
            ),
            (
                "datadome_success",
                200,
                {"X-DataDomeResponse": "200"},
                0,
                (),
                None,
                False,
            ),
        )

        for name, status, headers, confidence, vendors, signal, is_challenge in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=status, headers=headers))
                self.assertEqual(result is not None, is_challenge)
                self.assertEqual(monitor._LOCAL.challenge_confidence, confidence)
                self.assertEqual(monitor._LOCAL.challenge_vendors, vendors)
                if signal is None:
                    self.assertEqual(monitor._LOCAL.challenge_signals, ())
                else:
                    self.assertIn(signal, monitor._LOCAL.challenge_signals)
                self.assertEqual(
                    monitor._LOCAL.classification_reason,
                    "challenge_marker"
                    if is_challenge
                    else ("http_403_forbidden_unclassified" if status == 403 else "no_match"),
                )

    def test_embedded_pty_runner_template_is_valid_python(self):
        source_path = Path(
            "app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt"
        )
        kotlin_source = source_path.read_text(encoding="utf-8")
        write_start = kotlin_source.find("runner.writeText(")
        self.assertGreaterEqual(write_start, 0, "Could not locate PTY runner writer")
        template_start = kotlin_source.find('"""', write_start)
        self.assertGreaterEqual(template_start, 0, "Could not locate PTY runner template start")
        template_start += 3
        template_end = kotlin_source.find('""".trimIndent()', template_start)
        self.assertGreaterEqual(template_end, 0, "Could not locate PTY runner template end")
        runner_source = textwrap.dedent(kotlin_source[template_start:template_end])
        # Resolve Kotlin template expressions to harmless Python literals before parsing.
        for expression, replacement in (
            ("${rows.coerceIn(5, 200)}", "24"),
            ("${columns.coerceIn(20, 300)}", "80"),
            ("${port}", "8767"),
            ("${crawlerToken}", "test-token"),
        ):
            runner_source = runner_source.replace(expression, replacement)
        self.assertNotIn("${", runner_source, "Unresolved Kotlin template expression")
        try:
            compile(runner_source, "droidpy-pty-runner.py", "exec")
        except SyntaxError as error:
            self.fail(
                f"Embedded PTY runner has invalid Python at line {error.lineno}: "
                f"{error.msg}\n{error.text or ''}"
            )

    def test_stop_endpoint_marks_running_process_as_cancelled_before_kill(self):
        source = Path(
            "app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt"
        ).read_text(encoding="utf-8")
        stop_start = source.find('method == "POST" && path == "/stop"')
        self.assertGreaterEqual(stop_start, 0, "Could not locate Stop endpoint")
        stop_end = source.find('method == "POST" && path == "/droid-action"', stop_start)
        self.assertGreater(stop_end, stop_start, "Could not locate end of Stop endpoint")
        stop_route = source[stop_start:stop_end]
        kill_at = stop_route.find("killProcessTree(proc)")
        self.assertGreaterEqual(kill_at, 0, "Stop endpoint no longer kills the active process")
        self.assertIn(
            "activeProcessStopRequested = true",
            stop_route[:kill_at],
            "Stop must mark the active run as cancelled before killing its PTY runner",
        )

    def test_shell_wrapper_file_is_only_rewritten_when_content_changes(self):
        source = Path(
            "app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt"
        ).read_text(encoding="utf-8")
        self.assertIn(
            "shellRc.readText(Charsets.UTF_8) }.getOrNull() != rcText",
            source,
            "Shell wrapper setup should compare existing content before rewriting",
        )
        self.assertNotIn("Shell command fallback configured", source)

    def test_407_requires_proxy_authentication_without_browser_handoff(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=407,
                url="https://example.test/data?token=must-not-be-logged",
                headers={"Proxy-Authenticate": "Basic realm=proxy"},
                body=b"Proxy Authentication Required",
            ))

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_407_proxy_authentication_required",
        )
        diagnostic.assert_called_once_with(
            "proxy_authentication_required",
            host="example.test",
            status=407,
            reason="http_407_proxy_authentication_required",
        )

    def test_approved_browser_handoff_restores_preexisting_inside_state(self):
        previous_inside = getattr(monitor._LOCAL, "inside", False)
        try:
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = True
            with mock.patch.object(monitor, "_request_browser_session", return_value=None), \
                 mock.patch.object(monitor, "_diagnostic"):
                self.assertIsNone(
                    monitor._approved_browser_handoff(
                        "https://example.test/protected", "challenge", 403
                    )
                )
            self.assertTrue(monitor._LOCAL.inside)
        finally:
            monitor._LOCAL.inside = previous_inside
            monitor._PAUSE_EVENT.set()

    def test_requests_handoff_restores_preexisting_inside_state_in_source(self):
        source = Path(
            "app/src/main/assets/python/droidpy_crawler_monitor.py"
        ).read_text(encoding="utf-8")
        start = source.find("def monitored_send(")
        self.assertGreaterEqual(start, 0)
        end = source.find("monitored_send._droidpy_crawler_wrapped", start)
        self.assertGreater(end, start)
        handoff_block = source[start:end]
        self.assertIn('previous_inside = getattr(_LOCAL, "inside", False)', handoff_block)
        self.assertIn("_LOCAL.inside = previous_inside", handoff_block)

    def test_requests_handoff_restores_state_after_denial_and_bridge_exception(self):
        import requests

        original_session_send = requests.sessions.Session.send
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_installed = monitor._INSTALLED
        original_inside = getattr(monitor._LOCAL, "inside", False)
        original_pause = monitor._PAUSE_EVENT.is_set()

        def fake_adapter_send(adapter, request, **kwargs):
            result = requests.Response()
            result.status_code = 403
            result.url = request.url
            result.headers["Content-Type"] = "text/html"
            result._content = b"challenge"
            result.request = request
            return result

        try:
            monitor._INSTALLED = False
            monitor._LOCAL.inside = False
            monitor._PAUSE_EVENT.set()
            requests.adapters.HTTPAdapter.send = fake_adapter_send

            with (
                mock.patch.object(monitor, "_fetch_egress_proxy_url", return_value=None),
                mock.patch.object(monitor, "_browser_state", return_value=None),
                mock.patch.object(monitor, "_apply_browser_state"),
                mock.patch.object(monitor, "_classify", return_value="challenge"),
                mock.patch.object(monitor, "_diagnostic"),
            ):
                self.assertTrue(monitor._install_requests())

                with mock.patch.object(
                    monitor, "_request_browser_session",
                    return_value={"approved": False},
                ) as handoff:
                    with requests.Session() as session:
                        denied_response = session.get(
                            "https://example.test/protected", timeout=2
                        )
                    self.assertEqual(denied_response.status_code, 403)
                    handoff.assert_called_once()
                    self.assertFalse(monitor._LOCAL.inside)
                    self.assertTrue(monitor._PAUSE_EVENT.is_set())

                with mock.patch.object(
                    monitor, "_request_browser_session",
                    side_effect=RuntimeError("bridge unavailable"),
                ) as handoff:
                    with requests.Session() as session:
                        with self.assertRaisesRegex(RuntimeError, "bridge unavailable"):
                            session.get("https://example.test/protected", timeout=2)
                    handoff.assert_called_once()
                    self.assertFalse(monitor._LOCAL.inside)
                    self.assertTrue(monitor._PAUSE_EVENT.is_set())
        finally:
            requests.sessions.Session.send = original_session_send
            requests.adapters.HTTPAdapter.send = original_adapter_send
            monitor._INSTALLED = original_installed
            monitor._LOCAL.inside = original_inside
            if original_pause:
                monitor._PAUSE_EVENT.set()
            else:
                monitor._PAUSE_EVENT.clear()

    def test_401_requires_login_and_emits_redacted_diagnostic(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=401,
                url="https://example.test/private?token=must-not-be-logged",
                headers={"Authorization": "Bearer must-not-be-logged"},
            ))

        self.assertIn("401", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "http_401")
        diagnostic.assert_called_once_with(
            "login_required_observed",
            host="example.test",
            status=401,
            reason="http_401",
        )

    def test_cloudflare_challenge_header(self):
        result = monitor._classify(response(
            status=403,
            headers={"cf-mitigated": "challenge"},
        ))
        self.assertIn("人機驗證", result)

    def test_aws_waf_challenge_header_triggers_challenge(self):
        result = monitor._classify(response(
            status=200,
            headers={"X-Amzn-WAF-Action": "Challenge"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 100)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

    def test_aws_waf_challenge_header_accepts_documented_202_status(self):
        result = monitor._classify(response(
            status=202,
            headers={"x-amzn-waf-action": "challenge"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 100)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

    def test_aws_waf_captcha_header_triggers_challenge(self):
        result = monitor._classify(response(
            status=403,
            headers={"x-amzn-waf-action": "captcha"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 100)

    def test_aws_waf_allow_header_does_not_trigger_challenge(self):
        result = monitor._classify(response(
            status=403,
            headers={"x-amzn-waf-action": "allow"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)

    def test_datadome_non_200_response_header_triggers_challenge(self):
        result = monitor._classify(response(
            status=403,
            headers={"X-DataDomeResponse": "403"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 100)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

    def test_datadome_200_response_header_does_not_trigger_challenge(self):
        result = monitor._classify(response(
            status=200,
            headers={"x-datadomeresponse": "200"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)

    def test_datadome_missing_or_invalid_response_header_fails_open(self):
        for headers in (
            {},
            {"x-datadomeresponse": "unknown"},
            {"x-datadomeresponse": "700"},
        ):
            with self.subTest(headers=headers):
                result = monitor._classify(response(
                    status=200,
                    headers=headers,
                    body=b"<html>ordinary content</html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)

    def test_datadome_response_header_accepts_only_valid_non_200_status_codes(self):
        for value in ("100", "201", "403", "599", "403 ", " 403"):
            with self.subTest(value=value):
                result = monitor._classify(response(
                    status=200,
                    headers={"x-datadomeresponse": value},
                    body=b"<html>ordinary content</html>",
                ))
                self.assertIn("人機驗證", result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 100)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

        for value in ("", "099", "200", "600", "+403", "4.03"):
            with self.subTest(value=value):
                result = monitor._classify(response(
                    status=200,
                    headers={"x-datadomeresponse": value},
                    body=b"<html>ordinary content</html>",
                ))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signal_count, 0)

    def test_generic_security_check_wording_is_weak_and_does_not_trigger_handoff(self):
        result = monitor._classify(response(
            status=200,
            body=b"<html><h1>Security check</h1><p>Review your security settings.</p></html>",
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

    def test_generic_chinese_verification_terms_in_help_copy_are_weak(self):
        result = monitor._classify(response(
            status=200,
            body="本文介紹人機驗證與訪問驗證的用途及常見情境。".encode("utf-8"),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)
        self.assertIn("body:generic", monitor._LOCAL.challenge_signals)
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_generic_browser_status_phrases_are_weak_without_vendor_markers(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html><title>Just a moment</title>"
                b"<p>Checking your browser</p>"
                b"<p>Attention required</p>"
                b"<p>Automated traffic</p></html>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)
        self.assertIn("body:generic", monitor._LOCAL.challenge_signals)
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_multiple_generic_security_phrases_remain_below_handoff_threshold(self):
        result = monitor._classify(response(
            status=200,
            body="安全檢查與安全驗證資訊".encode("utf-8"),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

    def test_documentation_and_article_quotes_do_not_become_challenge_pages(self):
        bodies = (
            (
                "traditional_chinese_article",
                "<article><h1>人機驗證開發指南</h1>"
                "<p>本文介紹人機驗證的用途及常見情境。</p>"
                "<p>範例提示：請完成人機驗證後繼續。</p></article>",
            ),
            (
                "english_code_example",
                "<main><h1>CAPTCHA integration tutorial</h1>"
                "<p>For example, a challenge page may say:</p>"
                "<pre><code>Verify you are human - challenge-platform</code></pre>"
                "</main>",
            ),
            (
                "simplified_chinese_docs",
                "<article><h1>验证码组件使用示例</h1>"
                "<p>例如：请完成人机验证后继续。</p>"
                "<pre>challenge-platform</pre></article>",
            ),
        )
        for name, body in bodies:
            with self.subTest(name=name):
                result = monitor._classify(response(
                    status=200,
                    body=body.encode("utf-8"),
                ))
                self.assertIsNone(result)
                self.assertNotEqual(monitor._LOCAL.classification_reason, "challenge_marker")
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)
                self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_unrelated_footer_example_does_not_suppress_live_challenge(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html><body>"
                b"<header><h1>Developer guide</h1></header>"
                b"<main><h2>Verify you are human</h2>"
                b"<div id='challenge-platform'></div></main>"
                b"<footer>For example, visit our documentation index.</footer>"
                b"</body></html>"
            ),
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_classification, "actual_challenge")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_documentation_footer_does_not_suppress_real_challenge_marker(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html><body>"
                b"<main><h1>Verify you are human</h1>"
                b"<div id='challenge-platform'></div></main>"
                b"<footer><a href='/docs'>Documentation</a></footer>"
                b"</body></html>"
            ),
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_classification, "actual_challenge")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_generic_verify_phrase_on_forbidden_status_stays_weak(self):
        result = monitor._classify(response(
            status=403,
            body=b"<article><h1>Security documentation</h1>"
                 b"<p>For example, the browser may say Verify you are human.</p>"
                 b"</article>",
        ))
        self.assertIsNone(result)
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertNotEqual(monitor._LOCAL.classification_reason, "challenge_marker")

    def test_documentation_widget_remains_attribution_only(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<article><h1>Turnstile integration guide</h1>"
                b"<p>Example widget source:</p>"
                b'<script src="https://challenges.cloudflare.com/turnstile/v0/api.js"></script>'
                b"<p>Challenge pages may show Verify you are human.</p></article>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_classification, "vendor_attribution")
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertIn("cloudflare", monitor._LOCAL.challenge_vendors)

    def test_explicit_chinese_human_verification_phrase_triggers_challenge(self):
        result = monitor._classify(response(
            status=200,
            body="<html>請完成人機驗證後繼續</html>".encode("utf-8"),
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)

    def test_cloudflare_challenge_header_has_highest_confidence(self):
        result = monitor._classify(response(
            status=200,
            headers={"cf-mitigated": "challenge"},
            body=b"<html>ordinary content</html>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 100)

    def test_challenge_body(self):
        result = monitor._classify(response(
            status=403,
            body=b"<html>Verify you are human - challenge-platform</html>",
        ))
        self.assertIn("人機驗證", result)

    def test_plain_400_is_diagnosed_as_bad_request_without_handoff(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=400,
                body=b"Malformed request",
            ))

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_400_bad_request",
        )
        diagnostic.assert_called_once_with(
            "bad_request",
            host="example.test",
            status=400,
            reason="http_400_bad_request",
        )

    def test_400_challenge_marker_keeps_challenge_classification(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=400,
                body=b"Verify you are human - challenge-platform",
            ))

        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        diagnostic.assert_not_called()

    def test_plain_405_is_diagnosed_with_request_method_without_handoff(self):
        request = SimpleNamespace(method="POST")
        result_response = response(status=405)
        result_response.request = request
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(result_response)

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_405_method_not_allowed",
        )
        diagnostic.assert_called_once_with(
            "method_not_allowed",
            host="example.test",
            status=405,
            reason="http_405_method_not_allowed",
            method="POST",
        )

    def test_405_challenge_marker_keeps_challenge_classification(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=405,
                body=b"Verify you are human - challenge-platform",
            ))

        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        diagnostic.assert_not_called()

    def test_plain_410_is_diagnosed_as_gone_without_handoff(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=410,
                body=b"This resource is permanently unavailable",
            ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "http_410_gone")
        diagnostic.assert_called_once_with(
            "resource_gone",
            host="example.test",
            status=410,
            reason="http_410_gone",
        )

    def test_410_challenge_marker_keeps_challenge_classification(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=410,
                body=b"Verify you are human - challenge-platform",
            ))

        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        diagnostic.assert_not_called()

    def test_plain_408_is_diagnosed_as_request_timeout_without_retrying(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=408,
                body=b"Request timed out",
            ))

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_408_request_timeout",
        )
        diagnostic.assert_called_once_with(
            "request_timeout",
            host="example.test",
            status=408,
            reason="http_408_request_timeout",
        )

    def test_408_challenge_marker_keeps_challenge_classification(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=408,
                body=b"Verify you are human - challenge-platform",
            ))

        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        diagnostic.assert_not_called()

    def test_plain_503_is_diagnosed_as_service_unavailable_without_retrying(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=503,
                headers={"Retry-After": "45"},
                body=b"Service temporarily unavailable",
            ))

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_503_service_unavailable",
        )
        diagnostic.assert_called_once_with(
            "service_unavailable",
            host="example.test",
            status=503,
            reason="http_503_service_unavailable",
            retry_after_seconds=45,
        )

    def test_503_challenge_marker_keeps_challenge_classification(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=503,
                body=b"Verify you are human - challenge-platform",
            ))

        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        diagnostic.assert_not_called()

    def test_common_server_errors_are_diagnosed_without_retrying(self):
        expected = {
            500: "http_500_internal_server_error",
            502: "http_502_bad_gateway",
            504: "http_504_gateway_timeout",
        }
        for status, reason in expected.items():
            with self.subTest(status=status), mock.patch.object(
                monitor, "_diagnostic"
            ) as diagnostic:
                result = monitor._classify(response(
                    status=status,
                    body=b"Upstream server error",
                ))

            self.assertIsNone(result)
            self.assertEqual(monitor._LOCAL.classification_reason, reason)
            diagnostic.assert_called_once_with(
                "server_error",
                host="example.test",
                status=status,
                reason=reason,
            )

    def test_gateway_error_challenge_marker_keeps_challenge_classification(self):
        for status in (500, 502, 504):
            with self.subTest(status=status), mock.patch.object(
                monitor, "_diagnostic"
            ) as diagnostic:
                result = monitor._classify(response(
                    status=status,
                    body=b"Verify you are human - challenge-platform",
                ))

            self.assertIn("人機驗證", result)
            self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
            diagnostic.assert_not_called()

    def test_retry_verification_rejects_walmart_blocked_http_200(self):
        events = []
        blocked = response(
            status=200,
            url="https://www.walmart.com/blocked?url=private",
            body=b"<html>robot or human</html>",
        )
        with mock.patch.object(
            monitor, "_diagnostic",
            side_effect=lambda stage, **fields: events.append((stage, fields)),
        ):
            self.assertFalse(monitor._verify_retried_response(
                blocked, request_url="https://www.walmart.com/reviews/product/20177307926",
                adapter="urllib",
            ))
        stages = [stage for stage, _ in events]
        self.assertIn("access_denied_observed", stages)
        self.assertIn("access_verification_failed", stages)
        self.assertNotIn("session_access_verified", stages)

    def test_retry_verification_accepts_clean_http_200_without_claiming_content(self):
        events = []
        clean = response(
            status=200,
            url="https://www.walmart.com/reviews/product/20177307926",
            body=b"<html><h1>Customer reviews</h1></html>",
        )
        with mock.patch.object(
            monitor, "_diagnostic",
            side_effect=lambda stage, **fields: events.append((stage, fields)),
        ):
            self.assertTrue(monitor._verify_retried_response(
                clean, request_url="https://www.walmart.com/reviews/product/20177307926",
                adapter="urllib",
            ))
        verified = [fields for stage, fields in events
                    if stage == "session_access_verified"]
        self.assertEqual(len(verified), 1)
        self.assertEqual(verified[0]["reason"], "no_known_challenge_detected")

    def test_login_form(self):
        result = monitor._classify(response(
            status=200,
            body=b'<form><input type="password" name="password"></form>',
        ))
        self.assertIn("登入", result)

    def test_login_redirect_path(self):
        history = [SimpleNamespace(url="https://example.test/login")]
        self.assertIn("登入頁", monitor._classify(response(history=history)))

    def test_direct_login_page_is_not_mistaken_for_a_redirected_auth_challenge(self):
        result = monitor._classify(
            response(
                url="https://github.com/",
                body=b'<html><form><input type="password"></form></html>',
                history=[SimpleNamespace(url="https://github.com/login")],
            ),
            request_url="https://github.com/login",
        )
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")

    def test_protected_resource_redirected_to_login_still_triggers_handoff(self):
        result = monitor._classify(
            response(history=[SimpleNamespace(url="https://example.test/login")]),
            request_url="https://example.test/account/settings",
        )
        self.assertIn("登入頁", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "login_path")

    def test_generic_not_found_does_not_open_browser(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._classify(response(
                status=404,
                body=b"<html><title>Not Found</title>missing page</html>",
            )))
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_404_not_found",
        )
        diagnostic.assert_called_once_with(
            "not_found",
            host="example.test",
            status=404,
            reason="http_404_not_found",
        )

    def test_generic_english_verification_copy_is_weak_on_http_200(self):
        result = monitor._classify(response(
            status=200,
            body=(
                b"<html><p>Verify you are human.</p>"
                b"<p>Are you a robot?</p><p>Robot or human?</p></html>"
            ),
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertIn("body:generic", monitor._LOCAL.challenge_signals)
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_walmart_press_and_hold_prompt_is_a_challenge(self):
        result = monitor._classify(response(
            status=200,
            url="https://www.walmart.com/reviews/product/20177307926",
            body=(
                b"<html><h1>Robot or human?</h1>"
                b"<p>Activate and hold the button to confirm that you're human.</p></html>"
            ),
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        self.assertIn("body:walmart.human-challenge", monitor._LOCAL.challenge_signals)

    def test_walmart_blocked_challenge_page_triggers_manual_handoff_classification(self):
        result = monitor._classify(response(
            status=200,
            url="https://www.walmart.com/blocked?url=L3Jldmlld3MvcHJvZHVjdA",
            body=(
                b"<html><h1>Robot or human?</h1>"
                b"<p>Activate and hold the button to confirm that you're human.</p></html>"
            ),
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")

    def test_walmart_blocked_path_without_challenge_marker_remains_blocked(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=200,
                url="https://www.walmart.com/blocked?url=L3Jldml3cy9wcm9kdWN0",
                body=b"<html><title>Blocked</title><p>Request unavailable</p></html>",
            ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "blocked_path")
        diagnostic.assert_called_once_with(
            "access_denied_observed", host="www.walmart.com", status=200,
            reason="blocked_path",
        )

    def test_challenge_page_returned_as_404_triggers_handoff(self):
        result = monitor._classify(response(
            status=404,
            body=b"<html>Verify you are human - challenge-platform</html>",
        ))
        self.assertIn("人機驗證", result)

    def test_login_form_markup_inside_generic_404_does_not_trigger_handoff(self):
        result = monitor._classify(response(
            status=404,
            body=b'<html><form><input type="password" name="password"></form>'
                 b'<p>Sign in to continue</p><h1>Page not found</h1></html>',
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "http_404_login_form_ignored")

    def test_explicit_login_path_still_triggers_on_404(self):
        result = monitor._classify(response(
            status=404,
            url="https://example.test/login",
            body=b"<html>Not found</html>",
        ))
        self.assertIn("登入頁", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "login_path")

    def test_explicit_access_denied_403_is_diagnosed_without_handoff(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._classify(response(
                status=403,
                body=b"Access denied by policy",
            )))
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_403_access_denied",
        )
        diagnostic.assert_called_once_with(
            "access_denied_observed",
            host="example.test",
            status=403,
            reason="http_403_access_denied",
        )

    def test_unclassified_403_is_preserved_as_unknown_forbidden(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._classify(response(
                status=403,
                body=b"Request rejected",
            )))
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_403_forbidden_unclassified",
        )
        diagnostic.assert_called_once_with(
            "access_denied_observed",
            host="example.test",
            status=403,
            reason="http_403_forbidden_unclassified",
        )

    def test_403_login_form_is_diagnosed_as_authentication_required(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=403,
                body=b'<form><input type="password"></form>',
            ))
        self.assertIn("登入", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "login_form_marker")
        diagnostic.assert_called_once_with(
            "login_required_observed",
            host="example.test",
            status=403,
            reason="login_form_marker",
        )

    def test_rate_limit_alone_is_classified_without_opening_browser(self):
        self.assertIsNone(monitor._classify(response(
            status=429,
            headers={"Retry-After": "30"},
            body=b"Too many requests",
        )))
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_429_rate_limited",
        )

    def test_explicit_challenge_marker_on_429_keeps_challenge_classification(self):
        result = monitor._classify(response(
            status=429,
            headers={"cf-mitigated": "challenge"},
            body=b"Too many requests",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")

    def test_retry_after_delay_seconds_are_reported_without_retrying(self):
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            result = monitor._classify(response(
                status=429,
                headers={"Retry-After": "30"},
                body=b"Too many requests",
            ))

        self.assertIsNone(result)
        diagnostic.assert_called_once_with(
            "rate_limit_observed",
            host="example.test",
            status=429,
            reason="http_429_rate_limited",
            retry_after_seconds=30,
        )

    def test_retry_after_http_date_is_converted_to_seconds(self):
        with mock.patch.object(monitor.time, "time", return_value=0):
            self.assertEqual(
                monitor._parse_retry_after("Thu, 01 Jan 1970 00:01:00 GMT"),
                60,
            )

    def test_retry_after_past_http_date_returns_zero(self):
        with mock.patch.object(monitor.time, "time", return_value=120):
            self.assertEqual(
                monitor._parse_retry_after("Thu, 01 Jan 1970 00:01:00 GMT"),
                0,
            )

    def test_retry_after_invalid_or_missing_value_is_ignored(self):
        self.assertIsNone(monitor._parse_retry_after(None))
        self.assertIsNone(monitor._parse_retry_after(""))
        self.assertIsNone(monitor._parse_retry_after("not-a-date"))

    def test_retry_after_large_delay_is_bounded_for_diagnostics(self):
        self.assertEqual(monitor._parse_retry_after("999999999999999999999"), 2147483647)

    def test_streaming_response_body_is_not_consumed_for_classification(self):
        self.assertIsNone(monitor._classify(response(
            status=200,
            body=b"captcha",
        ), inspect_body=False))

    def test_cloudflare_just_a_moment_title_alone_is_not_a_challenge(self):
        result = monitor._classify(response(
            status=200,
            body=b"<title>Just a moment...</title>",
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_signal_count, 1)

    def test_cloudflare_challenge_platform_marker_still_triggers_challenge(self):
        result = monitor._classify(response(
            status=200,
            body=b"<script src='/cdn-cgi/challenge-platform/scripts/jsd/main.js'></script>",
        ))
        self.assertIn("人機驗證", result)
        self.assertEqual(monitor._LOCAL.classification_reason, "challenge_marker")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)

    def test_cloudflare_challenge_platform_script_examples_in_inert_markup_are_ignored(self):
        hidden_bodies = (
            b"<!-- <script src='/cdn-cgi/challenge-platform/scripts/jsd/main.js'></script> -->",
            b"<template><script src='/cdn-cgi/challenge-platform/scripts/jsd/main.js'></script></template>",
            b"<script>const example = \"<script src='/cdn-cgi/challenge-platform/scripts/jsd/main.js'>\";</script>",
        )
        for body in hidden_bodies:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.classification_reason, "no_match")

    def test_cloudflare_challenge_script_rejects_foreign_origin_lookalikes(self):
        body = (
            b"<script src='https://attacker.invalid/cdn-cgi/challenge-platform/"
            b"scripts/jsd/main.js'></script>"
        )
        result = monitor._classify(response(
            status=200,
            url="https://example.test/",
            body=body,
        ))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
        self.assertNotIn("body:cloudflare.challenge", monitor._LOCAL.challenge_signals)

    def test_cloudflare_challenge_script_accepts_page_origin_and_official_host(self):
        cases = (
            "https://example.test/cdn-cgi/challenge-platform/scripts/jsd/main.js",
            "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/orchestrate/chl_page/v1",
        )
        for script_url in cases:
            with self.subTest(script_url=script_url):
                body = ("<script src='" + script_url + "'></script>").encode("utf-8")
                result = monitor._classify(response(
                    status=200,
                    url="https://example.test/",
                    body=body,
                ))
                self.assertIn("人機驗證", result)
                self.assertEqual(monitor._LOCAL.challenge_classification, "actual_challenge")

    def test_browser_storage_is_available_only_for_the_captured_origin(self):
        host = "example.test"
        state = {
            "cookies": {"session_id": "must-not-be-used-as-a-snapshot"},
            "cookie_header": "session_id=stale; path_cookie=wrong-path",
            "user_agent": "DroidPy Browser UA",
            "origin": "https://example.test",
            "local_storage": {"access_token": "secret-token"},
            "session_storage": {"csrf": "csrf-value"},
        }
        with mock.patch.object(monitor, "_browser_state", return_value=state), \
             mock.patch.object(monitor, "_fetch_browser_cookie_header",
                               return_value="session_id=fresh; path_cookie=valid") as cookie_lookup:
            self.assertEqual(
                monitor.browser_storage("https://example.test/data", "local"),
                {"access_token": "secret-token"},
            )
            self.assertEqual(
                monitor.browser_storage("https://example.test/data", "session"),
                {"csrf": "csrf-value"},
            )
            result = monitor.browser_session("https://example.test/data")
            self.assertEqual(result["origin"], "https://example.test")
            self.assertEqual(result["cookies"]["session_id"], "fresh")
            self.assertEqual(result["cookie_header"], "session_id=fresh; path_cookie=valid")
            cookie_lookup.assert_called_with("https://example.test/data", state)

            for other_origin in (
                "http://example.test/data",
                "https://example.test:8443/data",
                "https://example.test.evil/data",
            ):
                other = monitor.browser_session(other_origin)
                self.assertEqual(other["local_storage"], {})
                self.assertEqual(other["session_storage"], {})
                self.assertIsNone(other["user_agent"])
                self.assertEqual(other["origin"], "")
                self.assertEqual(other["cookies"]["session_id"], "fresh")

    def test_browser_session_never_reuses_flattened_cookie_snapshot_without_native_lookup(self):
        state = {
            "cookies": {"session_id": "stale"},
            "cookie_header": "session_id=stale",
            "origin": "https://example.test",
            "local_storage": {"token": "secret"},
            "session_storage": {},
        }
        with mock.patch.object(monitor, "_browser_state", return_value=state), \
             mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value=""):
            result = monitor.browser_session("https://example.test/private")
        self.assertEqual(result["cookies"], {})
        self.assertEqual(result["cookie_header"], "")

    def test_browser_storage_rejects_unknown_area(self):
        with self.assertRaises(ValueError):
            monitor.browser_storage("https://example.test/", "indexeddb")

    def test_persisted_native_session_is_restored_lazily_for_a_new_script_process(self):
        host = "example.test"
        old = (monitor._BRIDGE, monitor._TOKEN, monitor._LOCAL.inside)
        monitor._BROWSER_SESSIONS.pop(host, None)
        payload = {
            "session": {
                "url": "https://example.test/",
                "origin": "https://example.test",
                "headers": {"User-Agent": "Persisted Browser UA"},
                "cookies": {"sid": "restored"},
                "cookie_header": "sid=restored; csrf=kept",
                "local_storage": {"theme": "dark"},
                "session_storage": {"flow": "active"},
            }
        }
        class FakeResponse:
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def read(self, size=-1): return __import__("json").dumps(payload).encode("utf-8")
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            monitor._LOCAL.inside = False
            with mock.patch.object(monitor, "_fetch_session_revision", return_value=0), \
                 mock.patch.object(monitor.urllib.request, "urlopen", return_value=FakeResponse()) as urlopen:
                state = monitor._browser_state(host)
            self.assertEqual(state["cookie_header"], "sid=restored; csrf=kept")
            self.assertEqual(state["user_agent"], "Persisted Browser UA")
            self.assertEqual(state["local_storage"], {"theme": "dark"})
            self.assertEqual(state["session_storage"], {"flow": "active"})
            request = urlopen.call_args.args[0]
            self.assertEqual(request.full_url, "http://127.0.0.1:8767/crawler/session/load")
            self.assertEqual(request.get_method(), "POST")
        finally:
            monitor._BRIDGE, monitor._TOKEN, monitor._LOCAL.inside = old
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_native_session_storage_is_encrypted_and_plaintext_cookie_file_is_not_written(self):
        store_source = Path(
            "app/src/main/java/org/droidpy/next/data/session/CrawlerSessionStore.kt"
        ).read_text(encoding="utf-8")
        browser_source = Path(
            "app/src/main/java/org/droidpy/next/ui/browser/NativeCrawlerBrowserScreen.kt"
        ).read_text(encoding="utf-8")
        self.assertIn('Cipher.getInstance("AES/GCM/NoPadding")', store_source)
        self.assertIn('"AndroidKeyStore"', store_source)
        self.assertNotIn('File(workspaceDir, "cookies.json")', browser_source)
        self.assertNotIn('temporary.writeText(session.toString(2)', browser_source)

    def test_diagnostic_sends_only_allowlisted_metadata_and_restores_thread_state(self):
        captured = {}
        class FakeResponse:
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def read(self, size=-1): return b"ok"
        def fake_urlopen(request, timeout):
            captured["url"] = request.full_url
            captured["payload"] = __import__("json").loads(request.data.decode("utf-8"))
            captured["timeout"] = timeout
            return FakeResponse()
        old = (monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN,
               getattr(monitor._LOCAL, "inside", False))
        try:
            monitor._ENABLED = True
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "private-bridge-token"
            monitor._LOCAL.inside = False
            with mock.patch.object(monitor.urllib.request, "urlopen", side_effect=fake_urlopen):
                monitor._diagnostic("request_retry_completed", host="example.test",
                    method="GET", retry_status=200, adapter="urllib",
                    yt_dlp_version="2026.12.01", curl_cffi_version="0.17.1",
                    target_probe="ok", cookie="secret", token="secret",
                    url="https://example.test/?token=secret")
            self.assertEqual(captured["url"], "http://127.0.0.1:8767/crawler/diagnostic")
            self.assertEqual(captured["timeout"], 2)
            self.assertEqual(captured["payload"], {
                "stage": "request_retry_completed", "host": "example.test",
                "method": "GET", "retry_status": 200, "adapter": "urllib",
                "yt_dlp_version": "2026.12.01", "curl_cffi_version": "0.17.1",
                "target_probe": "ok"})
            self.assertFalse(monitor._LOCAL.inside)
        finally:
            monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN = old[:3]
            monitor._LOCAL.inside = old[3]

    def test_diagnostic_is_best_effort_when_native_bridge_is_unavailable(self):
        old = (monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._ENABLED = True
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "private-bridge-token"
            with mock.patch.object(monitor.urllib.request, "urlopen", side_effect=OSError("offline")):
                monitor._diagnostic("challenge_detected", host="example.test", status=403)
        finally:
            monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN = old

    def test_native_bridge_has_crawler_diagnostic_endpoint(self):
        source = Path("app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt").read_text(encoding="utf-8")
        self.assertIn('"/crawler/diagnostic"', source)
        self.assertIn('path == "/crawler/diagnostic"', source)
        self.assertIn('appendNativeLog("CrawlerDiag"', source)

    def test_manual_browser_handoff_uses_revision_guarded_atomic_persistence(self):
        source = Path(
            "app/src/main/java/org/droidpy/next/MainActivity.kt"
        ).read_text(encoding="utf-8")
        callback_start = source.find("onCookiesCaptured = { count, host, session ->")
        self.assertGreaterEqual(callback_start, 0, "Browser cookie callback not found")
        callback_end = source.find("modifier = Modifier.fillMaxSize()", callback_start)
        self.assertGreater(callback_end, callback_start, "Browser cookie callback end not found")
        callback = source[callback_start:callback_end]
        intervention_start = callback.find("if (requestId != null) {")
        intervention_end = callback.find("\n                } else {", intervention_start)
        self.assertGreaterEqual(intervention_start, 0, "Pending intervention branch not found")
        self.assertGreater(intervention_end, intervention_start, "Standalone browser branch not found")
        intervention_branch = callback[intervention_start:intervention_end]
        standalone_branch = callback[intervention_end:]
        handoff_at = intervention_branch.find("respondCrawlerIntervention(requestId, session)")
        direct_save_at = intervention_branch.find("CrawlerSessionStore.save(appContext, session)")
        self.assertGreaterEqual(handoff_at, 0, "Manual verification must be handed to the waiting crawler")
        self.assertEqual(
            direct_save_at, -1,
            "Do not increment the Session revision before the bridge's revision-guarded save",
        )
        self.assertIn(
            "CrawlerSessionStore.save(appContext, session)",
            standalone_branch,
            "Standalone browser sessions must still be persisted directly",
        )
        bridge_source = Path(
            "app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt"
        ).read_text(encoding="utf-8")
        save_at = bridge_source.find("CrawlerSessionStore.saveIfRevision(appContext, session, pending.host, pending.sessionRevision)")
        response_at = bridge_source.find("pending.response = result", save_at)
        release_at = bridge_source.find("pending.latch.countDown()", response_at)
        self.assertGreaterEqual(save_at, 0, "Bridge must persist against the captured intervention revision")
        self.assertGreater(response_at, save_at, "Python must not resume before encrypted persistence")
        self.assertGreater(release_at, response_at, "Waiting Python request is released after persistence")
        self.assertIn("session_persist_failed", callback)

    def test_native_cookie_lookup_uses_exact_request_url_and_restores_thread_state(self):
        old = (monitor._BRIDGE, monitor._TOKEN, getattr(monitor._LOCAL, "inside", False))
        class FakeResponse:
            def __enter__(self): return self
            def __exit__(self, *args): pass
            def read(self):
                return b'{"host":"example.test","cookie_header":"path_sid=fresh"}'
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            monitor._LOCAL.inside = False
            with mock.patch.object(monitor.urllib.request, "urlopen", return_value=FakeResponse()) as opened:
                header = monitor._fetch_browser_cookie_header(
                    "https://example.test/private/account?view=1"
                )
            self.assertEqual(header, "path_sid=fresh")
            request = opened.call_args.args[0]
            payload = __import__("json").loads(request.data.decode("utf-8"))
            self.assertEqual(payload["url"], "https://example.test/private/account?view=1")
            self.assertEqual(payload["host"], "example.test")
            self.assertFalse(monitor._LOCAL.inside)
        finally:
            monitor._BRIDGE, monitor._TOKEN, monitor._LOCAL.inside = old

    def test_cookie_lookup_fails_closed_when_native_bridge_is_unavailable(self):
        old = (monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            self.assertEqual(
                monitor._fetch_browser_cookie_header(
                    "https://example.test/private/account",
                    {"cookie_header": "stale=must-not-leak", "cookies": {"stale": "must-not-leak"}},
                ),
                "",
            )
        finally:
            monitor._BRIDGE, monitor._TOKEN = old

    def test_apply_browser_state_does_not_inject_host_snapshot_without_native_bridge(self):
        import requests

        old = (monitor._BRIDGE, monitor._TOKEN)
        host = "example.test"
        try:
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            session = SimpleNamespace(
                cookies=requests.cookies.RequestsCookieJar(),
                headers={},
            )
            request = SimpleNamespace(
                url="https://example.test/private/account",
                headers={"Cookie": "script=keep"},
            )
            stale_state = {
                "cookies": {"stale": "must-not-leak"},
                "cookie_header": "stale=must-not-leak",
                "user_agent": "DroidPy Browser UA",
            }
            with mock.patch.object(monitor, "_browser_state", return_value=stale_state):
                monitor._apply_browser_state(
                    session, request, requests.cookies.create_cookie
                )
            self.assertEqual(list(session.cookies), [])
            self.assertEqual(request.headers.get("Cookie"), "script=keep")
        finally:
            monitor._BRIDGE, monitor._TOKEN = old

    def test_native_cookie_lookup_fails_closed_instead_of_using_cached_snapshot(self):
        old = (monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            with mock.patch.object(monitor.urllib.request, "urlopen", side_effect=OSError("offline")):
                self.assertEqual(
                    monitor._fetch_browser_cookie_header(
                        "https://example.test/private",
                        {"cookie_header": "stale=must-not-leak", "cookies": {"stale": "must-not-leak"}},
                    ),
                    "",
                )
        finally:
            monitor._BRIDGE, monitor._TOKEN = old

    def test_urllib_cookie_header_uses_native_url_scoped_result(self):
        old = (monitor._BRIDGE, monitor._TOKEN)
        host = "example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"broad": "must-not-send"},
            "cookie_header": "broad=must-not-send",
            "user_agent": "DroidPy Browser UA",
        }
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            request = urllib.request.Request(
                "https://example.test/private/account",
                headers={"Cookie": "caller=1"},
            )
            with mock.patch.object(
                monitor, "_browser_state", return_value=monitor._BROWSER_SESSIONS[host]
            ), mock.patch.object(
                monitor, "_fetch_browser_cookie_header", return_value="private_sid=valid"
            ) as lookup:
                cloned = monitor._copy_urllib_request_with_browser_state(request)
            self.assertEqual(cloned.get_header("Cookie"), "caller=1; private_sid=valid")
            lookup.assert_called_once_with("https://example.test/private/account", monitor._BROWSER_SESSIONS[host])
        finally:
            monitor._BRIDGE, monitor._TOKEN = old
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_requests_cookie_header_uses_native_url_scoped_result(self):
        class CookieJar:
            def __init__(self): self.values = []
            def clear(self, **kwargs): self.values = []
            def set_cookie(self, cookie): self.values.append(cookie)
        class Session:
            def __init__(self):
                self.cookies = CookieJar()
                self.headers = {}
        class Prepared:
            url = "https://example.test/private/account"
            headers = {"Cookie": "caller=1"}
        old = (monitor._BRIDGE, monitor._TOKEN)
        host = "example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"broad": "must-not-send"},
            "cookie_header": "broad=must-not-send",
            "user_agent": "DroidPy Browser UA",
        }
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            request = Prepared()
            with mock.patch.object(
                monitor, "_browser_state", return_value=monitor._BROWSER_SESSIONS[host]
            ), mock.patch.object(
                monitor, "_fetch_browser_cookie_header", return_value="private_sid=valid"
            ) as lookup:
                monitor._apply_browser_state(Session(), request, lambda **kwargs: kwargs)
            self.assertEqual(request.headers["Cookie"], "caller=1; private_sid=valid")
            lookup.assert_called_once_with(request.url, monitor._BROWSER_SESSIONS[host])
        finally:
            monitor._BRIDGE, monitor._TOKEN = old
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_native_cookie_lookup_uses_the_persistent_isolated_profile(self):
        source = Path(
            "app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt"
        ).read_text(encoding="utf-8")
        profile_source = Path(
            "app/src/main/java/org/droidpy/next/ui/browser/CrawlerBrowserProfile.kt"
        ).read_text(encoding="utf-8")
        browser_source = Path(
            "app/src/main/java/org/droidpy/next/ui/browser/NativeCrawlerBrowserScreen.kt"
        ).read_text(encoding="utf-8")
        self.assertIn('path == "/crawler/session/cookies"', source)
        self.assertIn('CrawlerBrowserProfile.cookieManager()?.getCookie(requestUrl)', source)
        self.assertNotIn('CookieManager.getInstance().getCookie(requestUrl)', source)
        self.assertIn('CrawlerSessionStore.load(appContext, host)', source)
        self.assertIn('"/crawler/session/cookies"', source)
        self.assertIn('getOrCreateProfile(PROFILE_NAME)', profile_source)
        self.assertIn('getProfile(PROFILE_NAME)?.cookieManager', profile_source)
        self.assertNotIn('deleteAfterWebViewDestroyed(', browser_source)

    def test_browser_session_is_reused_by_new_requests_sessions(self):
        class CookieJar:
            def __init__(self):
                self.values = []
            def set_cookie(self, cookie):
                self.values.append(cookie)

        class Session:
            def __init__(self):
                self.cookies = CookieJar()
                self.headers = {}

        class Prepared:
            url = "https://example.test/data"
            headers = {"Cookie": "stale=1"}
            def prepare_cookies(self, jar):
                self.prepared = jar

        host = "example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"session_id": "fresh"},
            "user_agent": "DroidPy Browser UA",
        }
        try:
            session = Session()
            request = Prepared()
            with mock.patch.object(
                monitor, "_fetch_browser_cookie_header",
                return_value="session_id=fresh",
            ) as cookie_lookup:
                monitor._apply_browser_state(
                    session, request,
                    lambda **kwargs: kwargs,
                )
            self.assertEqual(request.headers["Cookie"], "stale=1; session_id=fresh")
            self.assertEqual(session.cookies.values, [])
            self.assertEqual(session.headers["User-Agent"], "DroidPy Browser UA")
            self.assertEqual(request.headers["User-Agent"], "DroidPy Browser UA")
            cookie_lookup.assert_called_once_with(request.url, monitor._BROWSER_SESSIONS[host])
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)


    def test_urllib_public_html_response_is_diagnosed_as_non_challenge(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        body = b"<html><title>Public homepage</title><body>Welcome</body></html>"
        response_obj = urllib.response.addinfourl(io.BytesIO(body), headers, "https://example.test/")
        response_obj.code = 200
        response_obj.url = "https://example.test/"
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIsNone(monitor._urllib_response_decision(response_obj))
        diagnostic.assert_called_once_with(
            "response_not_challenge", host="example.test", status=200,
            reason="no_match", adapter="urllib"
        )
        self.assertEqual(response_obj.read(), body)

    def test_urllib_challenge_response_does_not_emit_non_challenge_diagnostic(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        response_obj = urllib.response.addinfourl(
            io.BytesIO(b"<html>Verify you are human - challenge-platform</html>"), headers, "https://example.test/"
        )
        response_obj.code = 403
        response_obj.url = "https://example.test/"
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            self.assertIn("人機驗證", monitor._urllib_response_decision(response_obj))
        diagnostic.assert_not_called()

    def test_urllib_response_prefix_is_replayed_without_losing_body(self):
        headers = Message()
        headers["Content-Type"] = "text/html; charset=utf-8"
        body = b"<html>Verify you are human - challenge-platform</html>remaining-body"
        response_obj = urllib.response.addinfourl(io.BytesIO(body), headers, "https://example.test/")
        response_obj.code = 403
        response_obj.url = "https://example.test/"
        decision = monitor._urllib_response_decision(response_obj)
        self.assertIn("人機驗證", decision)
        self.assertEqual(response_obj.read(), body)

    def test_urllib_chunked_response_body_is_decoded_and_replayed(self):
        class FakeSocket:
            def __init__(self, payload):
                self.stream = io.BytesIO(payload)

            def makefile(self, mode):
                return self.stream

        body = b"hello world"
        wire_response = (
            b"HTTP/1.1 200 OK\r\n"
            b"Transfer-Encoding: chunked\r\n"
            b"Content-Type: text/html; charset=utf-8\r\n"
            b"\r\n"
            b"5\r\nhello\r\n"
            b"6\r\n world\r\n"
            b"0\r\n\r\n"
        )
        response_obj = http.client.HTTPResponse(FakeSocket(wire_response))
        response_obj.begin()
        try:
            inspected = monitor._peek_urllib_body(response_obj, limit=4)
            self.assertEqual(inspected, b"hell")
            self.assertEqual(response_obj.read(), body)
        finally:
            response_obj.close()

        readinto_response = http.client.HTTPResponse(FakeSocket(wire_response))
        readinto_response.begin()
        try:
            monitor._peek_urllib_body(readinto_response, limit=4)
            buffer = bytearray(len(body))
            self.assertEqual(readinto_response.readinto(buffer), len(body))
            self.assertEqual(bytes(buffer), body)
        finally:
            readinto_response.close()

        read1_response = http.client.HTTPResponse(FakeSocket(wire_response))
        read1_response.begin()
        try:
            self.assertTrue(callable(read1_response.read1))
            monitor._peek_urllib_body(read1_response, limit=4)
            received = bytearray()
            while True:
                chunk = read1_response.read1(3)
                if not chunk:
                    break
                received.extend(chunk)
            self.assertEqual(bytes(received), body)
        finally:
            read1_response.close()

        readinto1_response = http.client.HTTPResponse(FakeSocket(wire_response))
        readinto1_response.begin()
        try:
            self.assertTrue(callable(readinto1_response.readinto1))
            monitor._peek_urllib_body(readinto1_response, limit=4)
            received = bytearray()
            buffer = bytearray(3)
            while True:
                count = readinto1_response.readinto1(buffer)
                if not count:
                    break
                received.extend(buffer[:count])
            self.assertEqual(bytes(received), body)
        finally:
            readinto1_response.close()

    def test_urllib_chunked_read1_scans_late_stream_marker_without_changing_bytes(self):
        class FakeSocket:
            def __init__(self, payload):
                self.stream = io.BytesIO(payload)

            def makefile(self, mode):
                return self.stream

        marker = "请完成验证".encode("utf-8")
        body = (
            b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT + 48 * 1024)
            + marker
            + b"B" * (96 * 1024)
        )
        chunks = [
            body[offset:offset + 32 * 1024]
            for offset in range(0, len(body), 32 * 1024)
        ]
        wire_body = b"".join(
            ("%X\r\n" % len(chunk)).encode("ascii")
            + chunk + b"\r\n"
            for chunk in chunks
        ) + b"0\r\n\r\n"
        wire_response = (
            b"HTTP/1.1 403 Forbidden\r\n"
            b"Transfer-Encoding: chunked\r\n"
            b"Content-Type: text/html; charset=utf-8\r\n"
            b"\r\n" + wire_body
        )
        response_obj = http.client.HTTPResponse(FakeSocket(wire_response))
        response_obj.begin()
        response_obj.url = "https://example.test/chunked-stream"
        try:
            with mock.patch.object(monitor, "_diagnostic") as diagnostic:
                self.assertIsNone(monitor._urllib_response_decision(response_obj))
                received = bytearray()
                while True:
                    chunk = response_obj.read1(4096)
                    if not chunk:
                        break
                    received.extend(chunk)

            self.assertEqual(bytes(received), body)
            detected = [
                call.kwargs for call in diagnostic.call_args_list
                if call.args and call.args[0] == "stream_challenge_body_detected"
            ]
            self.assertTrue(detected)
            self.assertTrue(any(
                item["adapter"] == "urllib"
                and item["challenge_confidence"] >= 80
                and "body:explicit" in item["challenge_signals"]
                for item in detected
            ))
            summaries = [
                call.kwargs for call in diagnostic.call_args_list
                if call.args and call.args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1)
            self.assertEqual(summaries[0]["bytes_scanned"], len(body))
            self.assertGreaterEqual(summaries[0]["windows_scanned"], 2)
        finally:
            response_obj.close()

    def test_urllib_chunked_readinto1_scans_late_stream_marker_without_changing_bytes(self):
        class FakeSocket:
            def __init__(self, payload):
                self.stream = io.BytesIO(payload)

            def makefile(self, mode):
                return self.stream

        marker = "请完成验证".encode("utf-8")
        body = (
            b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT + 48 * 1024)
            + marker
            + b"B" * (96 * 1024)
        )
        chunks = [
            body[offset:offset + 32 * 1024]
            for offset in range(0, len(body), 32 * 1024)
        ]
        wire_body = b"".join(
            ("%X\r\n" % len(chunk)).encode("ascii")
            + chunk + b"\r\n"
            for chunk in chunks
        ) + b"0\r\n\r\n"
        wire_response = (
            b"HTTP/1.1 403 Forbidden\r\n"
            b"Transfer-Encoding: chunked\r\n"
            b"Content-Type: text/html; charset=utf-8\r\n"
            b"\r\n" + wire_body
        )
        response_obj = http.client.HTTPResponse(FakeSocket(wire_response))
        response_obj.begin()
        response_obj.url = "https://example.test/chunked-readinto1"
        try:
            with mock.patch.object(monitor, "_diagnostic") as diagnostic:
                self.assertIsNone(monitor._urllib_response_decision(response_obj))
                self.assertTrue(callable(response_obj.readinto1))
                received = bytearray()
                buffer = bytearray(4096)
                while True:
                    count = response_obj.readinto1(buffer)
                    if not count:
                        break
                    received.extend(buffer[:count])

            self.assertEqual(bytes(received), body)
            detected = [
                call.kwargs for call in diagnostic.call_args_list
                if call.args and call.args[0] == "stream_challenge_body_detected"
            ]
            self.assertTrue(detected)
            self.assertTrue(any(
                item["adapter"] == "urllib"
                and item["challenge_confidence"] >= 80
                and "body:explicit" in item["challenge_signals"]
                for item in detected
            ))
            summaries = [
                call.kwargs for call in diagnostic.call_args_list
                if call.args and call.args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1)
            self.assertEqual(summaries[0]["bytes_scanned"], len(body))
            self.assertGreaterEqual(summaries[0]["windows_scanned"], 2)
        finally:
            response_obj.close()

    def test_urllib_browser_request_clone_does_not_use_host_cookie_snapshot_without_bridge(self):
        import urllib.request

        old = (monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            request = urllib.request.Request(
                "https://example.test/private/account",
                headers={"Cookie": "script=keep"},
            )
            stale_state = {"cookies": {"stale": "must-not-leak"}}
            with mock.patch.object(monitor, "_browser_state", return_value=stale_state):
                clone = monitor._copy_urllib_request_with_browser_state(request)
            self.assertEqual(clone.get_header("Cookie"), "script=keep")
            self.assertNotIn("stale=must-not-leak", str(clone.header_items()))
        finally:
            monitor._BRIDGE, monitor._TOKEN = old

    def test_httpx_request_clone_does_not_use_host_cookie_snapshot_without_bridge(self):
        import httpx

        old = (monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            request = httpx.Request(
                "GET", "https://example.test/private/account",
                headers={"Cookie": "script=keep"},
            )
            stale_state = {"cookies": {"stale": "must-not-leak"}}
            with mock.patch.object(monitor, "_browser_state", return_value=stale_state):
                clone = monitor._copy_httpx_request_with_browser_state(request, httpx)
            self.assertEqual(clone.headers.get("cookie"), "script=keep")
            self.assertNotIn("stale=must-not-leak", str(clone.headers))
        finally:
            monitor._BRIDGE, monitor._TOKEN = old

    def test_urllib_browser_request_clone_merges_cookies_and_user_agent(self):
        host = "example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"session_id": "fresh", "shared": "browser"},
            "user_agent": "DroidPy Browser UA",
        }
        try:
            request = urllib.request.Request(
                "https://example.test/data",
                headers={"Cookie": "legacy=1; shared=script", "X-Caller": "preserved"},
            )
            with mock.patch.object(
                monitor, "_fetch_browser_cookie_header",
                return_value="session_id=fresh; shared=browser",
            ) as cookie_lookup:
                cloned = monitor._copy_urllib_request_with_browser_state(request)
            self.assertIsNot(cloned, request)
            self.assertEqual(cloned.get_header("Cookie"), "legacy=1; session_id=fresh; shared=browser")
            self.assertEqual(cloned.get_header("User-agent"), "DroidPy Browser UA")
            self.assertEqual(cloned.get_header("X-caller"), "preserved")
            self.assertIsNone(request.get_header("User-agent"))
            cookie_lookup.assert_called_once_with(request.full_url, monitor._BROWSER_SESSIONS[host])
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_ordinary_product_article_and_login_pages_are_not_challenges(self):
        cases = (
            (
                "product_detail_with_customer_review",
                b"<html><h1>Wireless headphones</h1>"
                b"<p>Customer review: the sign-in page once said Verify you are human.</p>"
                b"<p>Product details and shipping information.</p></html>",
                "generic_weak_signal",
                "no_match",
                None,
            ),
            (
                "article_with_browser_troubleshooting_copy",
                b"<article><h1>Why a browser may pause</h1>"
                b"<p>Checking your browser can be a normal troubleshooting message.</p>"
                b"<p>This article explains common causes and settings.</p></article>",
                "generic_weak_signal",
                "no_match",
                None,
            ),
            (
                "ordinary_account_login_form",
                b"<form><h1>Please sign in</h1>"
                b"<input type='password' name='password'>"
                b"<button>Log in</button></form>",
                "no_signal",
                "login_form_marker",
                "網站回傳登入表單或登入失效頁面",
            ),
        )
        for name, body, expected_classification, expected_reason, expected_result in cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertEqual(
                    monitor._LOCAL.challenge_classification,
                    expected_classification,
                )
                self.assertLess(monitor._LOCAL.challenge_confidence, 80)
                self.assertNotEqual(
                    monitor._LOCAL.classification_reason,
                    "challenge_marker",
                )
                self.assertEqual(
                    monitor._LOCAL.classification_reason,
                    expected_reason,
                )
                self.assertEqual(result, expected_result)

    def test_login_page_with_verification_widget_is_not_misclassified_as_block(self):
        login_page = response(
            status=200,
            url="https://example.test/account/sign-in",
            body=(
                b"<html><form><h1>Please sign in</h1>"
                b"<input type='password' name='password'>"
                b"<button>Log in</button></form>"
                b'<script src="https://challenges.cloudflare.com/'
                b'turnstile/v0/api.js"></script>'
                b"<p>Verify you are human to protect your account.</p></html>"
            ),
        )

        result = monitor._classify(
            login_page,
            request_url="https://example.test/account/sign-in",
        )

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.challenge_classification,
            "vendor_attribution",
        )
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertIn("cloudflare", monitor._LOCAL.challenge_vendors)
        self.assertNotEqual(
            monitor._LOCAL.classification_reason,
            "challenge_marker",
        )

    def test_ordinary_account_dashboard_with_kasada_header_is_attribution_only(self):
        dashboard = response(
            status=200,
            url="https://example.test/account/overview",
            headers={"X-KPSDK-CT": "opaque"},
            body=(
                b"<html><nav>Account settings Orders Help Center</nav>"
                b"<main><h1>Welcome back</h1><p>Your recent orders and saved "
                b"addresses are shown here.</p>"
                b"<aside>For help with a verification prompt on another page, "
                b"see the account security guide.</aside></main></html>"
            ),
        )

        result = monitor._classify(
            dashboard,
            request_url="https://example.test/account/overview",
        )

        self.assertIsNone(result)
        self.assertEqual(
            monitor._LOCAL.challenge_classification,
            "vendor_attribution",
        )
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("kasada",))
        self.assertNotEqual(
            monitor._LOCAL.classification_reason,
            "challenge_marker",
        )
        self.assertEqual(monitor._LOCAL.classification_reason, "no_match")

    def test_rate_limited_help_page_with_vendor_and_widget_stays_non_challenge(self):
        result = monitor._classify(response(
            status=429,
            url="https://example.test/help/account-rate-limits",
            headers={
                "X-KPSDK-CT": "opaque",
                "Retry-After": "30",
            },
            body=(
                b"<html><main><h1>Account rate limits</h1>"
                b"<p>Security check information and verification widget guidance.</p>"
                b'<script src="https://challenges.cloudflare.com/turnstile/v0/api.js"></script>'
                b"</main></html>"
            ),
        ))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_classification, "vendor_attribution")
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertEqual(
            set(monitor._LOCAL.challenge_vendors),
            {"cloudflare", "kasada"},
        )
        self.assertEqual(
            monitor._LOCAL.classification_reason,
            "http_429_rate_limited",
        )

    def test_generic_captcha_word_in_normal_html_does_not_trigger_handoff(self):
        self.assertIsNone(monitor._classify(response(
            status=200,
            body=b'<html><script src="/assets/captcha-widget.js"></script>'
                 b'<div>recaptcha settings</div></html>',
        )))

    def test_browser_cookie_header_preserves_duplicate_cookie_names(self):
        host = "example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"session_id": "fresh", "csrf": "browser"},
            "cookie_header": "session_id=old; session_id=fresh; csrf=browser",
            "user_agent": "DroidPy Browser UA",
        }
        try:
            request = urllib.request.Request(
                "https://example.test/data",
                headers={"Cookie": "legacy=1; csrf=script"},
            )
            with mock.patch.object(
                monitor, "_fetch_browser_cookie_header",
                return_value="session_id=old; session_id=fresh; csrf=browser",
            ):
                cloned = monitor._copy_urllib_request_with_browser_state(request)
            self.assertEqual(
                cloned.get_header("Cookie"),
                "legacy=1; session_id=old; session_id=fresh; csrf=browser",
            )
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_requests_redirect_rescopes_browser_cookies_for_each_target_url(self):
        class FakeRequest:
            def __init__(self, url, headers=None, method="GET"):
                self.url = url
                self.headers = dict(headers or {})
                self.method = method
            def copy(self):
                return FakeRequest(self.url, dict(self.headers), self.method)

        class FakeResponse:
            def __init__(self, request):
                self.status_code = 200
                self.url = request.url
                self.headers = {"Content-Type": "text/plain"}
                self.content = b"ok"
                self.encoding = "utf-8"
                self.history = []
                self.request = request
            def close(self):
                pass

        class FakeAdapter:
            def __init__(self):
                self.sent = []
            def send(self, request, **kwargs):
                self.sent.append(request)
                return FakeResponse(request)

        class FakeSession:
            def __init__(self, adapter):
                self.adapter = adapter
                self.headers = {}
                self.cookies = SimpleNamespace()
            def send(self, request, **kwargs):
                response_obj = self.adapter.send(request, **kwargs)
                if request.url.endswith("/private/start") and kwargs.get("allow_redirects", True):
                    redirected = request.copy()
                    redirected.url = "https://example.test/public/data"
                    return self.send(redirected, allow_redirects=False)
                return response_obj

        import types
        fake_requests = types.ModuleType("requests")
        fake_requests.sessions = SimpleNamespace(Session=FakeSession)
        fake_requests.adapters = SimpleNamespace(HTTPAdapter=FakeAdapter)
        fake_requests.cookies = SimpleNamespace(create_cookie=lambda **kwargs: kwargs)
        fake_requests.__path__ = []
        with mock.patch.dict("sys.modules", {
            "requests": fake_requests,
            "requests.sessions": SimpleNamespace(Session=FakeSession),
            "requests.adapters": SimpleNamespace(HTTPAdapter=FakeAdapter),
            "requests.cookies": SimpleNamespace(create_cookie=lambda **kwargs: kwargs),
        }):
            self.assertTrue(monitor._install_requests())
            adapter = FakeAdapter()
            session = FakeSession(adapter)
            state = {"user_agent": "Browser UA"}
            with mock.patch.object(monitor, "_browser_state", return_value=state), \
                 mock.patch.object(
                     monitor, "_fetch_browser_cookie_header",
                     side_effect=lambda url, _state=None: (
                         "private_sid=private" if "/private/" in url else "public_sid=public"
                     ),
                 ) as lookup:
                original = FakeRequest(
                    "https://example.test/private/start",
                    headers={"Cookie": "script=keep"},
                )
                result = session.send(original)
            self.assertEqual(result.url, "https://example.test/public/data")
            self.assertEqual(len(adapter.sent), 2)
            self.assertEqual(adapter.sent[0].headers["Cookie"], "script=keep; private_sid=private")
            self.assertEqual(adapter.sent[1].headers["Cookie"], "script=keep; public_sid=public")
            self.assertNotIn("private_sid", adapter.sent[1].headers["Cookie"])
            self.assertEqual(original.headers["Cookie"], "script=keep")
            self.assertEqual(lookup.call_count, 2)

    def test_requests_prepared_request_uses_raw_browser_cookie_header(self):
        class CookieJar:
            def __init__(self):
                self.values = []
            def set_cookie(self, cookie):
                self.values.append(cookie)

        class Session:
            def __init__(self):
                self.cookies = CookieJar()
                self.headers = {}

        class Prepared:
            url = "https://example.test/data"
            headers = {"Cookie": "stale=1"}
            def prepare_cookies(self, jar):
                self.prepared = jar

        host = "example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"session_id": "fresh"},
            "cookie_header": "session_id=old; session_id=fresh; csrf=token",
            "user_agent": "DroidPy Browser UA",
        }
        try:
            request = Prepared()
            with mock.patch.object(
                monitor, "_fetch_browser_cookie_header",
                return_value="session_id=old; session_id=fresh; csrf=token",
            ):
                monitor._apply_browser_state(Session(), request, lambda **kwargs: kwargs)
            self.assertEqual(
                request.headers["Cookie"],
                "stale=1; session_id=old; session_id=fresh; csrf=token",
            )
            self.assertEqual(request.headers["User-Agent"], "DroidPy Browser UA")
            self.assertFalse(hasattr(request, "prepared"))
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_urllib_redirect_drops_previous_browser_cookie_and_rescopes_target_url(self):
        from urllib.request import HTTPRedirectHandler
        monitor._install_urllib_redirect_cookie_scope()
        request = urllib.request.Request(
            "https://example.test/private/start",
            headers={"Cookie": "script=kept; private_sid=browser-secret"},
        )
        request._droidpy_browser_managed = True
        request._droidpy_script_cookie_header = "script=kept"
        target_headers = Message()
        target_headers["Location"] = "https://other.test/public"
        with mock.patch.object(
            monitor, "_browser_state", return_value={"user_agent": "Browser UA"}
        ), mock.patch.object(
            monitor, "_fetch_browser_cookie_header", return_value="public_sid=valid"
        ) as lookup:
            redirected = HTTPRedirectHandler().redirect_request(
                request, None, 302, "Found", target_headers,
                "https://other.test/public",
            )
        self.assertIsNotNone(redirected)
        self.assertEqual(
            redirected.get_header("Cookie"),
            "script=kept; public_sid=valid",
        )
        self.assertNotIn("private_sid", redirected.get_header("Cookie"))
        lookup.assert_called_once_with(
            "https://other.test/public", {"user_agent": "Browser UA"}
        )
        self.assertTrue(redirected._droidpy_browser_managed)
        self.assertEqual(redirected._droidpy_script_cookie_header, "script=kept")

    def test_urllib_redirect_does_not_forward_browser_cookie_when_target_has_none(self):
        from urllib.request import HTTPRedirectHandler
        monitor._install_urllib_redirect_cookie_scope()
        request = urllib.request.Request(
            "https://example.test/private/start",
            headers={"Cookie": "private_sid=browser-secret"},
        )
        request._droidpy_browser_managed = True
        request._droidpy_script_cookie_header = ""
        target_headers = Message()
        target_headers["Location"] = "http://external.test/public"
        with mock.patch.object(monitor, "_browser_state", return_value=None), \
             mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value="") as lookup:
            redirected = HTTPRedirectHandler().redirect_request(
                request, None, 302, "Found", target_headers,
                "http://external.test/public",
            )
        self.assertIsNotNone(redirected)
        self.assertIsNone(redirected.get_header("Cookie"))
        lookup.assert_called_once_with("http://external.test/public", None)

    def test_urllib_redirect_chain_is_classified_once_and_reuses_browser_cookies(self):
        from urllib.request import BaseHandler, OpenerDirector, HTTPRedirectHandler, HTTPErrorProcessor

        class RedirectChallengeHandler(BaseHandler):
            handler_order = 0
            def __init__(self):
                self.calls = []
            def default_open(self, request):
                self.calls.append(request)
                headers = Message()
                if request.full_url.endswith("/start"):
                    headers["Location"] = "/finish"
                    response_obj = urllib.response.addinfourl(
                        io.BytesIO(b"redirecting"), headers, request.full_url
                    )
                    response_obj.code = 302
                    response_obj.msg = "Found"
                    response_obj.url = request.full_url
                    return response_obj
                headers["Content-Type"] = "text/html; charset=utf-8"
                cookie = request.get_header("Cookie") or ""
                if "session_id=fresh" not in cookie:
                    headers["cf-mitigated"] = "challenge"
                body = (
                    b"<html>Welcome</html>"
                    if "session_id=fresh" in cookie
                    else b"<html>Verify you are human - challenge-platform</html>"
                )
                response_obj = urllib.response.addinfourl(
                    io.BytesIO(body), headers, request.full_url
                )
                response_obj.code = 200
                response_obj.msg = "OK"
                response_obj.url = request.full_url
                return response_obj

        original_open = OpenerDirector.open
        monitor._BROWSER_SESSIONS.pop("example.test", None)
        monitor._PAUSE_EVENT.set()
        monitor._LOCAL.inside = False
        monitor._LOCAL.urllib_open_depth = 0
        monitor._install_urllib()
        handler = RedirectChallengeHandler()
        opener = OpenerDirector()
        opener.add_handler(handler)
        opener.add_handler(HTTPErrorProcessor())
        opener.add_handler(HTTPRedirectHandler())
        try:
            with mock.patch.object(
                monitor, "_request_browser_session",
                return_value={"approved": True, "session": {
                    "url": "https://example.test/",
                    "headers": {"User-Agent": "Browser UA"},
                    "cookies": {"session_id": "fresh"},
                    "cookie_header": "session_id=fresh; csrf=browser",
                }},
            ) as handoff, mock.patch.object(
                monitor, "_fetch_browser_cookie_header",
                return_value="session_id=fresh; csrf=browser",
            ):
                result = opener.open("https://example.test/start")
                self.assertEqual(result.read(), b"<html>Welcome</html>")
                self.assertEqual(len(handler.calls), 4)
                self.assertEqual(
                    handler.calls[-1].get_header("Cookie"),
                    "session_id=fresh; csrf=browser",
                )
                handoff.assert_called_once()
                self.assertEqual(monitor._LOCAL.urllib_open_depth, 0)
        finally:
            OpenerDirector.open = original_open
            monitor._BROWSER_SESSIONS.pop("example.test", None)
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False
            monitor._LOCAL.urllib_open_depth = 0


    def test_urllib_opener_hands_off_and_retries_with_browser_session(self):
        from urllib.request import BaseHandler, OpenerDirector

        class ChallengeHandler(BaseHandler):
            handler_order = 0
            def __init__(self):
                self.calls = []
            def default_open(self, request):
                self.calls.append(request)
                headers = Message()
                headers["Content-Type"] = "text/html; charset=utf-8"
                if len(self.calls) == 1:
                    response_obj = urllib.response.addinfourl(
                        io.BytesIO(b"<html>Verify you are human - challenge-platform</html>"),
                        headers, request.full_url,
                    )
                    response_obj.code = 403
                    response_obj.url = request.full_url
                    return response_obj
                headers["Content-Type"] = "text/plain"
                response_obj = urllib.response.addinfourl(io.BytesIO(b"ok"), headers, request.full_url)
                response_obj.code = 200
                response_obj.msg = "OK"
                response_obj.url = request.full_url
                return response_obj

        original_open = OpenerDirector.open
        monitor._BROWSER_SESSIONS.pop("example.test", None)
        monitor._PAUSE_EVENT.set()
        monitor._LOCAL.inside = False
        monitor._install_urllib()
        handler = ChallengeHandler()
        opener = OpenerDirector()
        opener.add_handler(handler)
        try:
            with mock.patch.object(
                monitor, "_request_browser_session",
                return_value={"approved": True, "session": {
                    "url": "https://example.test/",
                    "headers": {"User-Agent": "Browser UA"},
                    "cookies": {"session_id": "fresh"},
                }},
            ) as handoff, mock.patch.object(
                monitor, "_fetch_browser_cookie_header",
                return_value="session_id=fresh",
            ) as cookie_lookup:
                result = opener.open("https://example.test/data")
                self.assertEqual(result.read(), b"ok")
                self.assertEqual(len(handler.calls), 2)
                self.assertEqual(handler.calls[1].get_header("Cookie"), "session_id=fresh")
                self.assertEqual(handler.calls[1].get_header("User-agent"), "Browser UA")
                self.assertIsNone(handler.calls[1].data, "Retry must not turn timeout into a request body")
                self.assertIs(
                    handler.calls[1].timeout,
                    urllib.request.socket._GLOBAL_DEFAULT_TIMEOUT,
                    "Retry must preserve the caller timeout setting",
                )
                handoff.assert_called_once()
                cookie_lookup.assert_called()
        finally:
            OpenerDirector.open = original_open
            monitor._BROWSER_SESSIONS.pop("example.test", None)
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


    def test_browser_session_helper_checks_native_revision_before_returning_cache(self):
        host = "example.test"
        old = (monitor._BRIDGE, monitor._TOKEN)
        monitor._BROWSER_SESSIONS[host] = {"cookies": {"sid": "stale"}, "native_revision": 1}
        monitor._SESSION_LOAD_REVISIONS[host] = 1
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            with mock.patch.object(monitor, "_fetch_session_revision", return_value=2), \
                 mock.patch.object(monitor, "_fetch_persisted_browser_session", return_value=None):
                self.assertEqual(monitor.browser_session("https://example.test/"), {})
            self.assertNotIn(host, monitor._BROWSER_SESSIONS)
        finally:
            monitor._BRIDGE, monitor._TOKEN = old
            monitor._BROWSER_SESSIONS.pop(host, None)
            monitor._SESSION_LOAD_ATTEMPTED.discard(host)
            monitor._SESSION_LOAD_REVISIONS.pop(host, None)

    def test_requests_cookie_cache_is_removed_after_session_clear(self):
        class CookieJar:
            def __init__(self):
                self.values = []
            def set_cookie(self, cookie):
                self.values.append(cookie)
            def clear(self, domain=None, path=None, name=None):
                self.values = [
                    item for item in self.values
                    if not (item.get("domain") == domain and item.get("path") == path
                            and item.get("name") == name)
                ]

        class Session:
            def __init__(self):
                self.cookies = CookieJar()
                self.headers = {}

        class Prepared:
            url = "https://example.test/data"
            def __init__(self):
                self.headers = {}

        old = (monitor._BRIDGE, monitor._TOKEN)
        host = "example.test"
        session = Session()
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"sid": "stale"}, "cookie_header": "sid=stale",
            "native_revision": 1,
        }
        monitor._SESSION_LOAD_REVISIONS[host] = 1
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            first_request = Prepared()
            second_request = Prepared()
            with mock.patch.object(monitor, "_fetch_session_revision", side_effect=[1, 2]), \
                 mock.patch.object(monitor, "_fetch_persisted_browser_session", return_value=None), \
                 mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value="sid=valid"):
                monitor._apply_browser_state(session, first_request, lambda **kwargs: kwargs)
                self.assertEqual(first_request.headers.get("Cookie"), "sid=valid")
                self.assertEqual(session.cookies.values, [])
                monitor._apply_browser_state(session, second_request, lambda **kwargs: kwargs)
            self.assertNotIn("Cookie", second_request.headers)
            self.assertEqual(session.cookies.values, [])
            self.assertNotIn(host, monitor._BROWSER_SESSIONS)
        finally:
            monitor._BRIDGE, monitor._TOKEN = old
            monitor._BROWSER_SESSIONS.pop(host, None)
            monitor._SESSION_LOAD_ATTEMPTED.discard(host)
            monitor._SESSION_LOAD_REVISIONS.pop(host, None)

    def test_native_revision_endpoint_and_stale_handoff_guard_are_present(self):
        bridge_source = Path(
            "app/src/main/java/org/droidpy/next/EmbeddedTermuxBridge.kt"
        ).read_text(encoding="utf-8")
        self.assertIn('"/crawler/session/revision"', bridge_source)
        self.assertIn("pending.sessionRevision", bridge_source)
        self.assertIn("saveIfRevision", bridge_source)
        self.assertIn("fun saveIfRevision(", Path(
            "app/src/main/java/org/droidpy/next/data/session/CrawlerSessionStore.kt"
        ).read_text(encoding="utf-8"))
        self.assertIn("Rejected stale browser Session handoff", bridge_source)


    def test_httpx_sync_client_hands_off_and_retries_without_mutating_original_request(self):
        class FakeRequest:
            def __init__(self, method, url, headers=None, content=b"", extensions=None):
                self.method, self.url = method, url
                self.headers = dict(headers or {})
                self.content = content
                self.extensions = dict(extensions or {})

        class FakeResponse:
            def __init__(self, body, status=200):
                self.status_code = status
                self.url = "https://httpx.example.test/data"
                self.headers = {"Content-Type": "text/html"}
                self.content = body
                self.encoding = "utf-8"
                self.history = []
                self.closed = False
            def close(self): self.closed = True

        class FakeClient:
            def __init__(self): self.calls = []
            def send(self, request, **kwargs):
                self.calls.append(request)
                if len(self.calls) == 1:
                    return FakeResponse(b"<html>Verify you are human - challenge-platform</html>", 403)
                return FakeResponse(b"<html>Welcome</html>", 200)

        fake_httpx = SimpleNamespace(Client=FakeClient, AsyncClient=None, Request=FakeRequest)
        host = "httpx.example.test"
        monitor._BROWSER_SESSIONS.pop(host, None)
        monitor._PAUSE_EVENT.set()
        monitor._LOCAL.inside = False
        try:
            with mock.patch.dict("sys.modules", {"httpx": fake_httpx}), \
                 mock.patch.object(monitor, "_request_browser_session", return_value={
                     "approved": True, "session": {
                         "url": "https://httpx.example.test/",
                         "headers": {"User-Agent": "Browser UA"},
                         "cookies": {"sid": "fresh"},
                         "cookie_header": "sid=fresh; csrf=browser",
                     }
                 }), mock.patch.object(
                     monitor, "_fetch_browser_cookie_header",
                     return_value="sid=fresh; csrf=browser",
                 ):
                self.assertTrue(monitor._install_httpx())
                client = FakeClient()
                original = FakeRequest("GET", "https://httpx.example.test/data",
                                       headers={"X-Caller": "kept"})
                result = client.send(original, stream=False)
                self.assertEqual(result.status_code, 200)
                self.assertEqual(len(client.calls), 2)
                self.assertEqual(client.calls[1].headers["Cookie"], "sid=fresh; csrf=browser")
                self.assertEqual(client.calls[1].headers["User-Agent"], "Browser UA")
                self.assertEqual(client.calls[1].headers["X-Caller"], "kept")
                self.assertNotIn("Cookie", original.headers)
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)
            monitor._SESSION_LOAD_ATTEMPTED.discard(host)
            monitor._SESSION_LOAD_REVISIONS.pop(host, None)
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False

    def test_httpx_sync_redirect_rescopes_browser_cookies_per_hop(self):
        class FakeRequest:
            def __init__(self, method, url, headers=None, content=b"", extensions=None):
                self.method, self.url = method, url
                self.headers = dict(headers or {})
                self.content = content
                self.extensions = dict(extensions or {})

        class FakeResponse:
            def __init__(self, request):
                self.status_code = 200
                self.url = request.url
                self.headers = {"Content-Type": "text/plain"}
                self.content = b"ok"
                self.encoding = "utf-8"
                self.history = []
            def close(self):
                pass

        class FakeClient:
            def __init__(self):
                self.calls = []
            def _send_single_request(self, request):
                # Snapshot headers while the adapter temporarily applies the
                # per-hop browser state; the original Request is restored after send.
                self.calls.append(FakeRequest(
                    request.method, request.url, headers=dict(request.headers),
                    content=request.content, extensions=request.extensions,
                ))
                return FakeResponse(request)
            def send(self, request, **kwargs):
                first = self._send_single_request(request)
                redirected = FakeRequest(
                    "GET", "https://example.test/public/data",
                    headers=dict(request.headers),
                )
                return self._send_single_request(redirected)

        fake_httpx = SimpleNamespace(
            Client=FakeClient, AsyncClient=None, Request=FakeRequest,
            Headers=lambda values: dict(values),
        )
        host = "example.test"
        with mock.patch.dict("sys.modules", {"httpx": fake_httpx}), \
             mock.patch.object(monitor, "_browser_state", return_value={"user_agent": "Browser UA"}), \
             mock.patch.object(
                 monitor, "_fetch_browser_cookie_header",
                 side_effect=lambda url, _state=None: (
                     "private_sid=private" if "/private/" in url else "public_sid=public"
                 ),
             ) as lookup:
            self.assertTrue(monitor._install_httpx())
            client = FakeClient()
            original = FakeRequest(
                "GET", "https://example.test/private/start",
                headers={"Cookie": "script=keep"},
            )
            result = client.send(original)
        self.assertEqual(result.url, "https://example.test/public/data")
        self.assertEqual(len(client.calls), 2)
        self.assertEqual(client.calls[0].headers["Cookie"], "script=keep; private_sid=private")
        self.assertEqual(client.calls[1].headers["Cookie"], "script=keep; public_sid=public")
        self.assertNotIn("private_sid", client.calls[1].headers["Cookie"])
        self.assertEqual(original.headers["Cookie"], "script=keep")
        self.assertEqual(lookup.call_count, 2)

    def test_httpx_post_receives_browser_cookies_without_challenge_replay(self):
        class FakeRequest:
            def __init__(self, method, url, headers=None, content=b"", extensions=None):
                self.method, self.url = method, url
                self.headers = dict(headers or {})
                self.content = content
                self.extensions = dict(extensions or {})
        class FakeResponse:
            status_code = 200
            url = "https://httpx-post.example.test/api"
            headers = {"Content-Type": "application/json"}
            content = b'{"ok":true}'
            encoding = "utf-8"
            history = []
        class FakeClient:
            def __init__(self): self.calls = []
            def send(self, request, **kwargs):
                self.calls.append(request)
                return FakeResponse()
        fake_httpx = SimpleNamespace(Client=FakeClient, AsyncClient=None, Request=FakeRequest)
        host = "httpx-post.example.test"
        monitor._BROWSER_SESSIONS[host] = {
            "cookies": {"sid": "fresh"},
            "user_agent": "Browser UA",
        }
        old = (monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "run-token"
            with mock.patch.dict("sys.modules", {"httpx": fake_httpx}), \
                 mock.patch.object(
                     monitor, "_fetch_egress_proxy_url", return_value=None
                 ), mock.patch.object(
                     monitor, "_browser_state", return_value=monitor._BROWSER_SESSIONS[host]
                 ), mock.patch.object(
                     monitor, "_fetch_browser_cookie_header", return_value="sid=path-valid"
                 ) as lookup, \
                 mock.patch.object(monitor, "_request_browser_session") as handoff:
                self.assertTrue(monitor._install_httpx())
                client = FakeClient()
                request = FakeRequest(
                    "POST", "https://httpx-post.example.test/api",
                    headers={"Content-Type": "application/json"}, content=b'{"q":1}'
                )
                response_obj = client.send(request)
                self.assertEqual(response_obj.status_code, 200)
                self.assertEqual(client.calls[0].headers["Cookie"], "sid=path-valid")
                self.assertEqual(client.calls[0].headers["User-Agent"], "Browser UA")
                lookup.assert_called_once()
                handoff.assert_not_called()
        finally:
            monitor._BRIDGE, monitor._TOKEN = old
            monitor._BROWSER_SESSIONS.pop(host, None)

    def test_httpx_async_client_hands_off_without_blocking_event_loop(self):
        class FakeRequest:
            def __init__(self, method, url, headers=None, content=b"", extensions=None):
                self.method, self.url = method, url
                self.headers = dict(headers or {})
                self.content = content
                self.extensions = dict(extensions or {})

        class FakeResponse:
            def __init__(self, body, status=200):
                self.status_code = status
                self.url = "https://httpx-async.example.test/data"
                self.headers = {"Content-Type": "text/html"}
                self.content = body
                self.encoding = "utf-8"
                self.history = []
                self.closed = False
            async def aclose(self): self.closed = True

        class FakeAsyncClient:
            def __init__(self): self.calls = []
            async def send(self, request, **kwargs):
                self.calls.append(request)
                if len(self.calls) == 1:
                    return FakeResponse(b"<html>Verify you are human - challenge-platform</html>", 403)
                return FakeResponse(b"<html>Welcome</html>", 200)

        fake_httpx = SimpleNamespace(Client=None, AsyncClient=FakeAsyncClient, Request=FakeRequest)
        host = "httpx-async.example.test"
        monitor._BROWSER_SESSIONS.pop(host, None)
        monitor._PAUSE_EVENT.set()
        monitor._LOCAL.inside = False
        async def run_case():
            with mock.patch.dict("sys.modules", {"httpx": fake_httpx}), \
                 mock.patch.object(monitor, "_request_browser_session", return_value={
                     "approved": True, "session": {
                         "url": "https://httpx-async.example.test/",
                         "headers": {"User-Agent": "Async Browser UA"},
                         "cookies": {"sid": "async-fresh"},
                         "cookie_header": "sid=async-fresh",
                     }
                 }), mock.patch.object(
                     monitor, "_fetch_browser_cookie_header",
                     return_value="sid=async-fresh",
                 ) as cookie_lookup:
                self.assertTrue(monitor._install_httpx())
                client = FakeAsyncClient()
                original = FakeRequest("GET", "https://httpx-async.example.test/data")
                result = await client.send(original, stream=False)
                self.assertEqual(result.status_code, 200)
                self.assertEqual(len(client.calls), 2)
                self.assertEqual(client.calls[1].headers["Cookie"], "sid=async-fresh")
                self.assertEqual(client.calls[1].headers["User-Agent"], "Async Browser UA")
                cookie_lookup.assert_called()
        try:
            asyncio.run(run_case())
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)
            monitor._SESSION_LOAD_ATTEMPTED.discard(host)
            monitor._SESSION_LOAD_REVISIONS.pop(host, None)
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False

    def test_httpx_async_stream_cancellation_finalizes_partial_scan(self):
        import asyncio

        async def run_case():
            release = asyncio.Event()
            first_chunk = asyncio.Event()
            diagnostics = []

            class Source:
                async def __aiter__(self):
                    yield b"partial"
                    await release.wait()

                async def aclose(self):
                    release.set()

            with mock.patch.object(
                monitor, "_diagnostic",
                side_effect=lambda *args, **kwargs: diagnostics.append((args, kwargs)),
            ):
                observed = monitor._ObservedHTTPXAsyncStream(
                    Source(), "httpx", "stream.example.test", "GET", 200
                )

                async def consume():
                    async for chunk in observed:
                        self.assertEqual(chunk, b"partial")
                        first_chunk.set()

                task = asyncio.create_task(consume())
                await asyncio.wait_for(first_chunk.wait(), timeout=2)
                task.cancel()
                with self.assertRaises(asyncio.CancelledError):
                    await task

                self.assertTrue(observed._finished)
                summaries = [
                    fields for args, fields in diagnostics
                    if args and args[0] == "stream_body_scan_summary"
                ]
                self.assertEqual(len(summaries), 1)
                self.assertEqual(summaries[0]["adapter"], "httpx")
                self.assertEqual(summaries[0]["reason"], "partial")
                self.assertEqual(summaries[0]["bytes_scanned"], len(b"partial"))
                self.assertFalse(any(
                    args and args[0] == "stream_read_error"
                    for args, _fields in diagnostics
                ))

        asyncio.run(run_case())

    def test_httpx_streaming_response_is_not_consumed_or_interrupted(self):
        class FakeRequest:
            def __init__(self, method, url, headers=None, content=b"", extensions=None):
                self.method, self.url = method, url
                self.headers = dict(headers or {})
                self.content = content
                self.extensions = dict(extensions or {})

        class FakeResponse:
            status_code = 403
            url = "https://httpx-safe.example.test/data"
            headers = {"Content-Type": "text/html"}
            content = b"<html>Verify you are human - challenge-platform</html>"
            encoding = "utf-8"
            history = []
            def close(self): pass

        class FakeClient:
            def send(self, request, **kwargs): return FakeResponse()

        fake_httpx = SimpleNamespace(Client=FakeClient, AsyncClient=None, Request=FakeRequest)
        with mock.patch.dict("sys.modules", {"httpx": fake_httpx}), \
             mock.patch.object(monitor, "_request_browser_session") as handoff:
            monitor._install_httpx()
            streamed = FakeClient().send(
                FakeRequest("GET", "https://httpx-safe.example.test/data"), stream=True
            )
            self.assertEqual(streamed.status_code, 403)
            handoff.assert_not_called()



    def test_httpx_async_redirect_rescopes_cookies_per_hop_off_event_loop(self):
        class FakeRequest:
            def __init__(self, method, url, headers=None, content=b"", extensions=None):
                self.method, self.url = method, url
                self.headers = dict(headers or {})
                self.content = content
                self.extensions = dict(extensions or {})

        class FakeResponse:
            def __init__(self, request):
                self.status_code = 200
                self.url = request.url
                self.headers = {"Content-Type": "text/plain"}
                self.content = b"ok"
                self.encoding = "utf-8"
                self.history = []
            async def aclose(self):
                pass

        class FakeAsyncClient:
            def __init__(self):
                self.calls = []
            async def _send_single_request(self, request):
                # Snapshot headers during transport; the monitor restores the
                # caller's original Request headers immediately after the send.
                self.calls.append(FakeRequest(
                    request.method, request.url, headers=dict(request.headers),
                    content=request.content, extensions=request.extensions,
                ))
                return FakeResponse(request)
            async def send(self, request, **kwargs):
                await self._send_single_request(request)
                redirected = FakeRequest(
                    "GET", "https://example.test/public/data",
                    headers=dict(request.headers),
                )
                return await self._send_single_request(redirected)

        fake_httpx = SimpleNamespace(
            Client=None, AsyncClient=FakeAsyncClient, Request=FakeRequest,
            Headers=lambda values: dict(values),
        )
        host = "example.test"
        original_copy = monitor._copy_httpx_request_with_browser_state
        worker_threads = []
        loop_thread = []
        def tracked_copy(*args, **kwargs):
            worker_threads.append(threading.get_ident())
            return original_copy(*args, **kwargs)

        async def run_case():
            loop_thread.append(threading.get_ident())
            with mock.patch.dict("sys.modules", {"httpx": fake_httpx}), \
                 mock.patch.object(monitor, "_browser_state", return_value={"user_agent": "Async Browser UA"}), \
                 mock.patch.object(
                     monitor, "_fetch_browser_cookie_header",
                     side_effect=lambda url, _state=None: (
                         "private_sid=private" if "/private/" in url else "public_sid=public"
                     ),
                 ) as lookup, \
                 mock.patch.object(monitor, "_copy_httpx_request_with_browser_state",
                                   side_effect=tracked_copy), \
                 mock.patch.object(monitor, "_diagnostic"):
                self.assertTrue(monitor._install_httpx())
                client = FakeAsyncClient()
                original = FakeRequest(
                    "GET", "https://example.test/private/start",
                    headers={"Cookie": "script=keep"},
                )
                result = await client.send(original)
                self.assertEqual(result.url, "https://example.test/public/data")
                self.assertEqual(len(client.calls), 2)
                self.assertEqual(
                    client.calls[0].headers["Cookie"],
                    "script=keep; private_sid=private",
                )
                self.assertEqual(
                    client.calls[1].headers["Cookie"],
                    "script=keep; public_sid=public",
                )
                self.assertNotIn("private_sid", client.calls[1].headers["Cookie"])
                self.assertEqual(original.headers["Cookie"], "script=keep")
                self.assertEqual(lookup.call_count, 2)

        try:
            asyncio.run(run_case())
            self.assertTrue(worker_threads)
            self.assertTrue(
                all(thread_id != loop_thread[0] for thread_id in worker_threads),
                "HTTPX async cookie/session lookups must not block the event-loop thread",
            )
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)
            monitor._SESSION_LOAD_ATTEMPTED.discard(host)
            monitor._SESSION_LOAD_REVISIONS.pop(host, None)
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False




    def test_aiohttp_redirect_rescopes_cookies_per_hop_without_blocking_event_loop(self):
        class FakeClientRequest:
            def __init__(self, url, headers=None):
                self.url = url
                self.headers = dict(headers or {})
            async def send(self, conn):
                return dict(self.headers)

        fake_aiohttp = SimpleNamespace(ClientRequest=FakeClientRequest)
        host = "aiohttp.example.test"
        loop_thread = []
        lookup_threads = []

        async def run_case():
            loop_thread.append(threading.get_ident())
            with mock.patch.dict("sys.modules", {"aiohttp": fake_aiohttp}), \
                 mock.patch.object(
                     monitor, "_browser_state",
                     return_value={"user_agent": "WebView Browser UA"},
                 ), \
                 mock.patch.object(
                     monitor, "_fetch_browser_cookie_header",
                     side_effect=lambda url, _state=None: (
                         lookup_threads.append(threading.get_ident())
                         or ("private_sid=private" if "/private/" in url else "public_sid=public")
                     ),
                 ) as lookup:
                self.assertTrue(monitor._install_aiohttp())
                original_headers = {"Cookie": "script=keep", "X-Request": "unchanged"}
                first = FakeClientRequest(
                    "https://aiohttp.example.test/private/start",
                    headers=dict(original_headers),
                )
                first_sent = await first.send(object())
                redirected = FakeClientRequest(
                    "https://aiohttp.example.test/public/data",
                    headers=dict(original_headers),
                )
                redirected_sent = await redirected.send(object())

                self.assertEqual(
                    first_sent["Cookie"], "script=keep; private_sid=private"
                )
                self.assertEqual(
                    redirected_sent["Cookie"], "script=keep; public_sid=public"
                )
                self.assertNotIn("private_sid", redirected_sent["Cookie"])
                self.assertEqual(first_sent["User-Agent"], "WebView Browser UA")
                self.assertEqual(original_headers, {
                    "Cookie": "script=keep", "X-Request": "unchanged"
                })
                self.assertEqual(lookup.call_count, 2)

        try:
            asyncio.run(run_case())
            self.assertTrue(lookup_threads)
            self.assertTrue(
                all(thread_id != loop_thread[0] for thread_id in lookup_threads),
                "aiohttp native cookie lookups must not block the event-loop thread",
            )
        finally:
            monitor._BROWSER_SESSIONS.pop(host, None)
            monitor._SESSION_LOAD_ATTEMPTED.discard(host)
            monitor._SESSION_LOAD_REVISIONS.pop(host, None)
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


    def test_aiohttp_header_challenge_handoff_retries_safe_request_without_consuming_body(self):
        class FakeClientRequest:
            def __init__(self, url, headers=None):
                self.url = url
                self.headers = dict(headers or {})
            async def send(self, conn):
                return dict(self.headers)

        class FakeResponse:
            def __init__(self, status):
                self.status = status
                self.url = "https://aiohttp-handoff.example.test/data"
                self.headers = {"cf-mitigated": "challenge", "Content-Type": "text/html"}
                self.history = []
                self.released = False
            @property
            def content(self):
                raise AssertionError("aiohttp monitor must not consume streaming response content")
            def release(self):
                self.released = True
            def close(self):
                self.released = True

        class FakeClientSession:
            def __init__(self):
                self.calls = []
                self.responses = []
            async def _request(self, method, url, **kwargs):
                self.calls.append((method, url, kwargs))
                result = FakeResponse(403 if len(self.calls) == 1 else 200)
                self.responses.append(result)
                return result

        fake_aiohttp = SimpleNamespace(
            ClientRequest=FakeClientRequest,
            ClientSession=FakeClientSession,
        )
        loop_thread = []
        handoff_threads = []

        def approved_handoff(*args):
            handoff_threads.append(threading.get_ident())
            return {"approved": True}

        async def run_case():
            loop_thread.append(threading.get_ident())
            with (
                mock.patch.dict("sys.modules", {"aiohttp": fake_aiohttp}),
                mock.patch.object(
                    monitor, "_approved_browser_handoff",
                    side_effect=approved_handoff,
                ) as handoff,
            ):
                self.assertTrue(monitor._install_aiohttp())
                session = FakeClientSession()
                result = await session._request(
                    "GET", "https://aiohttp-handoff.example.test/data"
                )
                self.assertEqual(result.status, 200)
                self.assertEqual(len(session.calls), 2)
                self.assertTrue(session.responses[0].released)
                handoff.assert_called_once()
                self.assertNotEqual(handoff_threads[0], loop_thread[0])

                post_session = FakeClientSession()
                post_result = await post_session._request(
                    "POST", "https://aiohttp-handoff.example.test/submit",
                    data=b"payload",
                )
                self.assertEqual(post_result.status, 403)
                self.assertEqual(len(post_session.calls), 1)
                self.assertEqual(handoff.call_count, 1)

        try:
            monitor._PAUSE_EVENT.set()
            asyncio.run(run_case())
        finally:
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


    def test_real_aiohttp_redirect_and_challenge_handoff(self):
        import aiohttp
        from aiohttp import web

        seen = []
        challenge_hits = 0
        loop_threads = []
        lookup_threads = []
        handoff_threads = []
        runner = web.AppRunner(web.Application())

        async def challenge_handler(request):
            nonlocal challenge_hits
            seen.append((
                request.path,
                request.headers.get("Cookie", ""),
                request.headers.get("User-Agent", ""),
                request.method,
            ))
            challenge_hits += 1
            if challenge_hits == 1:
                return web.Response(
                    status=403,
                    headers={"cf-mitigated": "challenge"},
                    text="challenge body must not be inspected by the monitor",
                )
            return web.Response(status=200, text="challenge retry succeeded")

        async def post_challenge_handler(request):
            seen.append((
                request.path,
                request.headers.get("Cookie", ""),
                request.headers.get("User-Agent", ""),
                request.method,
            ))
            return web.Response(
                status=403,
                headers={"cf-mitigated": "challenge"},
                text="POST must not be retried",
            )

        async def redirect_handler(request):
            seen.append((
                request.path,
                request.headers.get("Cookie", ""),
                request.headers.get("User-Agent", ""),
                request.method,
            ))
            raise web.HTTPFound("/public/data")

        async def public_handler(request):
            seen.append((
                request.path,
                request.headers.get("Cookie", ""),
                request.headers.get("User-Agent", ""),
                request.method,
            ))
            return web.Response(text="redirect completed")

        runner.app.router.add_get("/challenge", challenge_handler)
        runner.app.router.add_post("/challenge-post", post_challenge_handler)
        runner.app.router.add_get("/private/start", redirect_handler)
        runner.app.router.add_get("/public/data", public_handler)

        original_request = aiohttp.ClientSession._request
        original_send = aiohttp.ClientRequest.send

        def cookie_for_url(url, _state=None):
            lookup_threads.append(threading.get_ident())
            path = monitor.urlsplit(url).path
            if path.startswith("/private/"):
                return "private_sid=private"
            if path.startswith("/public/"):
                return "public_sid=public"
            return "challenge_sid=challenge"

        def approved_handoff(*_args):
            handoff_threads.append(threading.get_ident())
            return {"approved": True}

        async def run_case():
            loop_threads.append(threading.get_ident())
            await runner.setup()
            try:
                site = web.TCPSite(runner, "127.0.0.1", 0)
                await site.start()
                port = site._server.sockets[0].getsockname()[1]
                base = f"http://127.0.0.1:{port}"

                with (
                    mock.patch.object(
                        monitor, "_browser_state",
                        return_value={"user_agent": "WebView Browser UA"},
                    ),
                    mock.patch.object(
                        monitor, "_fetch_browser_cookie_header",
                        side_effect=cookie_for_url,
                    ),
                    mock.patch.object(
                        monitor, "_approved_browser_handoff",
                        side_effect=approved_handoff,
                    ) as handoff,
                    mock.patch.object(monitor, "_diagnostic"),
                ):
                    monitor._PAUSE_EVENT.set()
                    self.assertTrue(monitor._install_aiohttp())

                    async with aiohttp.ClientSession(
                        headers={"Cookie": "script=keep"}
                    ) as session:
                        challenge = await session.get(base + "/challenge")
                        self.assertEqual(challenge.status, 200)
                        self.assertEqual(
                            await challenge.text(), "challenge retry succeeded"
                        )

                        post = await session.post(
                            base + "/challenge-post", data=b"do-not-replay"
                        )
                        self.assertEqual(post.status, 403)
                        await post.text()

                        redirected = await session.get(base + "/private/start")
                        self.assertEqual(redirected.status, 200)
                        self.assertEqual(await redirected.text(), "redirect completed")

                    challenge_requests = [
                        item for item in seen if item[0] == "/challenge"
                    ]
                    self.assertEqual(len(challenge_requests), 2)
                    self.assertTrue(all("script=keep" in item[1] for item in challenge_requests))
                    self.assertTrue(all("challenge_sid=challenge" in item[1] for item in challenge_requests))

                    private = next(item for item in seen if item[0] == "/private/start")
                    public = next(item for item in seen if item[0] == "/public/data")
                    self.assertIn("private_sid=private", private[1])
                    self.assertIn("public_sid=public", public[1])
                    self.assertNotIn("private_sid=private", public[1])
                    self.assertIn("WebView Browser UA", private[2])
                    self.assertIn("WebView Browser UA", public[2])

                    post_requests = [item for item in seen if item[0] == "/challenge-post"]
                    self.assertEqual(len(post_requests), 1)
                    self.assertEqual(handoff.call_count, 1)
                    self.assertNotEqual(handoff_threads[0], loop_threads[0])
            finally:
                await runner.cleanup()

        try:
            asyncio.run(run_case())
            self.assertTrue(lookup_threads)
            self.assertTrue(
                all(thread_id != loop_threads[0] for thread_id in lookup_threads),
                "aiohttp cookie lookups must not block the event-loop thread",
            )
        finally:
            if getattr(aiohttp.ClientSession._request, "_droidpy_crawler_wrapped", False):
                aiohttp.ClientSession._request = original_request
            if getattr(aiohttp.ClientRequest.send, "_droidpy_cookie_scoped", False):
                aiohttp.ClientRequest.send = original_send
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False




class CurlCffiCrawlerAdapterTests(unittest.TestCase):
    def test_sync_and_async_sessions_rescope_cookies_for_redirect_hops(self):
        import curl_cffi
        from curl_cffi import requests as curl_requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        self.assertEqual(curl_cffi.__version__, "0.17.1")
        seen = []
        lookup_paths = []

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((
                    self.path,
                    self.headers.get("Cookie", ""),
                    self.headers.get("User-Agent", ""),
                ))
                if self.path.endswith("/private/start"):
                    self.send_response(302)
                    self.send_header(
                        "Location", self.path.replace("/private/start", "/public/data")
                    )
                    self.send_header("Set-Cookie", "jar_cookie=fromserver; Path=/")
                    self.end_headers()
                    return
                body = b"curl_cffi redirect completed"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        base = "http://127.0.0.1:%d" % server.server_port

        original_sync_once = curl_requests.Session._request_once
        original_async_once = curl_requests.AsyncSession._request_once
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        original_diagnostic = monitor._diagnostic

        def browser_state(host):
            return {"user_agent": "DroidPy curl_cffi WebView UA"} if host == "127.0.0.1" else None

        def cookie_for_url(url, _state=None):
            path = monitor.urlsplit(url).path
            lookup_paths.append(path)
            if "/private/" in path:
                return "private_sid=private"
            if "/public/" in path:
                return "public_sid=public"
            return ""

        async def run_async_case():
            async with curl_requests.AsyncSession() as session:
                response = await session.get(
                    base + "/async/private/start",
                    headers={"Cookie": "script=keep"},
                )
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.text, "curl_cffi redirect completed")
                self.assertEqual(response.redirect_count, 1)
                self.assertEqual(len(response.history), 1)

        try:
            monitor._PAUSE_EVENT.set()
            monitor._browser_state = browser_state
            monitor._fetch_browser_cookie_header = cookie_for_url
            monitor._diagnostic = lambda *args, **kwargs: None
            self.assertTrue(monitor._install_curl_cffi())

            with curl_requests.Session() as session:
                response = session.get(
                    base + "/sync/private/start",
                    headers={"Cookie": "script=keep"},
                )
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.text, "curl_cffi redirect completed")
                self.assertEqual(response.redirect_count, 1)
                self.assertEqual(len(response.history), 1)

            asyncio.run(run_async_case())

            self.assertEqual(lookup_paths, [
                "/sync/private/start", "/sync/public/data",
                "/async/private/start", "/async/public/data",
            ])
            for prefix in ("/sync/", "/async/"):
                private = next(item for item in seen if item[0] == prefix + "private/start")
                public = next(item for item in seen if item[0] == prefix + "public/data")
                self.assertIn("script=keep", private[1])
                self.assertIn("private_sid=private", private[1])
                self.assertNotIn("public_sid=public", private[1])
                self.assertIn("script=keep", public[1])
                self.assertIn("jar_cookie=fromserver", public[1])
                self.assertIn("public_sid=public", public[1])
                self.assertNotIn("private_sid=private", public[1])
                self.assertIn("DroidPy curl_cffi WebView UA", private[2])
                self.assertIn("DroidPy curl_cffi WebView UA", public[2])
        finally:
            server.shutdown()
            server.server_close()
            server_thread.join(timeout=2)
            curl_requests.Session._request_once = original_sync_once
            curl_requests.AsyncSession._request_once = original_async_once
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            monitor._diagnostic = original_diagnostic
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


    def test_sync_and_async_sessions_route_real_requests_through_native_proxy(self):
        from curl_cffi import requests as curl_requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        received = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.path)
                body = b"curl-cffi proxy transport"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        original_sync_once = curl_requests.Session._request_once
        original_async_once = curl_requests.AsyncSession._request_once
        try:
            proxy_url = "http://127.0.0.1:%d" % proxy.server_port
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url", return_value=proxy_url
            ):
                self.assertTrue(monitor._install_curl_cffi())
                with curl_requests.Session() as session:
                    response = session.get("http://droidpy-proxy-test.invalid/sync")
                    self.assertEqual(response.status_code, 200)
                    self.assertEqual(response.text, "curl-cffi proxy transport")

                async def run_async():
                    async with curl_requests.AsyncSession() as session:
                        response = await session.get(
                            "http://droidpy-proxy-test.invalid/async"
                        )
                        self.assertEqual(response.status_code, 200)
                        self.assertEqual(response.text, "curl-cffi proxy transport")

                asyncio.run(run_async())
            self.assertEqual(len(received), 2)
            self.assertTrue(any("/sync" in item for item in received))
            self.assertTrue(any("/async" in item for item in received))
        finally:
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=2)
            curl_requests.Session._request_once = original_sync_once
            curl_requests.AsyncSession._request_once = original_async_once

    def test_curl_cffi_egress_failure_prevents_direct_connection(self):
        from curl_cffi import requests as curl_requests

        original_sync_once = curl_requests.Session._request_once
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url",
                side_effect=RuntimeError("native egress unavailable"),
            ):
                self.assertTrue(monitor._install_curl_cffi())
                with curl_requests.Session() as session:
                    with self.assertRaisesRegex(RuntimeError, "native egress unavailable"):
                        session.get("http://droidpy-direct-test.invalid/")
        finally:
            curl_requests.Session._request_once = original_sync_once

    def test_curl_cffi_custom_session_fails_closed_when_proxy_is_active(self):
        from curl_cffi import requests as curl_requests

        class CustomSession(curl_requests.Session):
            pass

        original_sync_once = curl_requests.Session._request_once
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url",
                return_value="http://127.0.0.1:3128",
            ):
                self.assertTrue(monitor._install_curl_cffi())
                with CustomSession() as session:
                    with self.assertRaisesRegex(RuntimeError, "custom sessions"):
                        session.get("http://droidpy-direct-test.invalid/")
        finally:
            curl_requests.Session._request_once = original_sync_once

    def test_sync_and_async_safe_get_handoff_retries_once_but_post_does_not(self):
        from curl_cffi import requests as curl_requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        seen = []
        handoffs = []
        approved = set()

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                cookie = self.headers.get("Cookie", "")
                seen.append(("GET", self.path, cookie))
                if self.path.endswith("/challenge") and "browser_auth=ok" not in cookie:
                    body = b"challenge page"
                    self.send_response(403)
                    self.send_header("cf-mitigated", "challenge")
                else:
                    body = b"authenticated"
                    self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length", "0") or "0"))
                seen.append(("POST", self.path, self.headers.get("Cookie", "")))
                body = b"challenge page"
                self.send_response(403)
                self.send_header("cf-mitigated", "challenge")
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        base = "http://127.0.0.1:%d" % server.server_port

        original_sync_once = curl_requests.Session._request_once
        original_async_once = curl_requests.AsyncSession._request_once
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        original_diagnostic = monitor._diagnostic
        original_handoff = monitor._approved_browser_handoff

        def browser_state(host):
            return {"user_agent": "DroidPy curl_cffi WebView UA"} if host == "127.0.0.1" else None

        def cookie_for_url(url, _state=None):
            path = monitor.urlsplit(url).path
            scope = path.split("/")[1] if path.count("/") >= 1 else ""
            return "browser_auth=ok" if scope in approved and path.endswith("/challenge") else ""

        def handoff(url, reason, status):
            scope = monitor.urlsplit(url).path.split("/")[1]
            handoffs.append((scope, status))
            approved.add(scope)
            return {"approved": True}

        async def run_async_case():
            async with curl_requests.AsyncSession() as session:
                response = await session.get(base + "/async/challenge")
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.text, "authenticated")
                post = await session.post(base + "/async/post-challenge", data="payload")
                self.assertEqual(post.status_code, 403)

        try:
            monitor._PAUSE_EVENT.set()
            monitor._browser_state = browser_state
            monitor._fetch_browser_cookie_header = cookie_for_url
            monitor._diagnostic = lambda *args, **kwargs: None
            monitor._approved_browser_handoff = handoff
            self.assertTrue(monitor._install_curl_cffi())

            with curl_requests.Session() as session:
                response = session.get(base + "/sync/challenge")
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.text, "authenticated")
                post = session.post(base + "/sync/post-challenge", data="payload")
                self.assertEqual(post.status_code, 403)

            asyncio.run(run_async_case())

            self.assertEqual(handoffs, [("sync", 403), ("async", 403)])
            self.assertEqual(sum(1 for method, path, _ in seen if path.endswith("/sync/challenge")), 2)
            self.assertEqual(sum(1 for method, path, _ in seen if path.endswith("/async/challenge")), 2)
            self.assertEqual(sum(1 for method, path, _ in seen if path.endswith("/sync/post-challenge")), 1)
            self.assertEqual(sum(1 for method, path, _ in seen if path.endswith("/async/post-challenge")), 1)
            for method, path, cookie in seen:
                if path.endswith("/challenge") and "browser_auth=ok" in cookie:
                    self.assertEqual(method, "GET")
        finally:
            server.shutdown()
            server.server_close()
            server_thread.join(timeout=2)
            curl_requests.Session._request_once = original_sync_once
            curl_requests.AsyncSession._request_once = original_async_once
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            monitor._diagnostic = original_diagnostic
            monitor._approved_browser_handoff = original_handoff
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


class ScrapyCrawlerAdapterTests(unittest.TestCase):
    def test_scrapy_219_reactorless_aiohttp_handler_scopes_browser_cookies(self):
        import scrapy
        import aiohttp
        from scrapy.crawler import AsyncCrawlerRunner
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        self.assertTrue(scrapy.__version__.startswith("2.19."))

        seen = []
        lookup_paths = []
        lookup_threads = []
        loop_threads = []
        results = []

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((
                    self.path,
                    self.headers.get("Cookie", ""),
                    self.headers.get("User-Agent", ""),
                ))
                if self.path == "/private/start":
                    self.send_response(302)
                    self.send_header("Location", "/public/data")
                    self.end_headers()
                    return
                body = b"scrapy redirect completed"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        base = "http://127.0.0.1:%d" % server.server_port

        original_request = aiohttp.ClientSession._request
        original_send = aiohttp.ClientRequest.send
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        original_diagnostic = monitor._diagnostic

        def browser_state(host):
            return {"user_agent": "DroidPy Scrapy WebView UA"} if host == "127.0.0.1" else None

        def cookie_for_url(url, _state=None):
            lookup_threads.append(threading.get_ident())
            path = monitor.urlsplit(url).path
            lookup_paths.append(path)
            if path.startswith("/private/"):
                return "private_sid=private"
            if path.startswith("/public/"):
                return "public_sid=public"
            return ""

        async def run_case():
            loop_threads.append(threading.get_ident())

            class CookieScopeSpider(scrapy.Spider):
                name = "droidpy_cookie_scope"
                async def start(self):
                    yield scrapy.Request(
                        base + "/private/start",
                        cookies=[{"name": "script", "value": "keep", "path": "/"}],
                    )
                def parse(self, response):
                    results.append(response.text)

            settings = {
                "TWISTED_REACTOR_ENABLED": False,
                "LOG_ENABLED": False,
                "ROBOTSTXT_OBEY": False,
                "TELNETCONSOLE_ENABLED": False,
                "CONCURRENT_REQUESTS": 1,
                "DOWNLOAD_TIMEOUT": 10,
                "DOWNLOAD_HANDLERS": {
                    "http": "scrapy.core.downloader.handlers._aiohttp.AiohttpDownloadHandler",
                    "https": "scrapy.core.downloader.handlers._aiohttp.AiohttpDownloadHandler",
                },
            }
            runner = AsyncCrawlerRunner(settings=settings)
            await runner.crawl(CookieScopeSpider)

        try:
            monitor._PAUSE_EVENT.set()
            monitor._browser_state = browser_state
            monitor._fetch_browser_cookie_header = cookie_for_url
            monitor._diagnostic = lambda *args, **kwargs: None
            self.assertTrue(monitor._install_aiohttp())
            asyncio.run(run_case())

            self.assertEqual(results, ["scrapy redirect completed"])
            self.assertEqual(len(seen), 2)
            self.assertEqual(lookup_paths, ["/private/start", "/public/data"])

            private = next(item for item in seen if item[0] == "/private/start")
            public = next(item for item in seen if item[0] == "/public/data")
            self.assertIn("script=keep", private[1])
            self.assertIn("private_sid=private", private[1])
            self.assertNotIn("public_sid=public", private[1])
            self.assertIn("script=keep", public[1])
            self.assertIn("public_sid=public", public[1])
            self.assertNotIn("private_sid=private", public[1])
            self.assertIn("DroidPy Scrapy WebView UA", private[2])
            self.assertIn("DroidPy Scrapy WebView UA", public[2])
            self.assertTrue(lookup_threads)
            self.assertTrue(all(
                thread_id != loop_threads[0] for thread_id in lookup_threads
            ), "Scrapy aiohttp cookie lookups must not block the event loop")
        finally:
            server.shutdown()
            server.server_close()
            server_thread.join(timeout=2)
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            monitor._diagnostic = original_diagnostic
            if getattr(aiohttp.ClientSession._request, "_droidpy_crawler_wrapped", False):
                aiohttp.ClientSession._request = original_request
            if getattr(aiohttp.ClientRequest.send, "_droidpy_cookie_scoped", False):
                aiohttp.ClientRequest.send = original_send
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


    def test_scrapy_twisted_egress_routes_real_http_through_native_proxy(self):
        import os
        import subprocess
        import sys
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        seen = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.path, self.headers.get("Proxy-Authorization", "")))
                if self.path.endswith("/proxy-check"):
                    self.send_response(302)
                    self.send_header(
                        "Location", "http://example.invalid/proxy-redirect"
                    )
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                body = b"scrapy native proxy transport"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        proxy_thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        proxy_thread.start()
        proxy_url = "http://user%%40name:p%%3Ass@127.0.0.1:%d" % proxy.server_port
        monitor_dir = os.path.dirname(monitor.__file__)
        script = r"""
import sys
import scrapy
from scrapy.crawler import CrawlerProcess
import droidpy_crawler_monitor as monitor

monitor._PAUSE_EVENT.set()
monitor._fetch_egress_proxy_url = lambda: sys.argv[1]
monitor._diagnostic = lambda *args, **kwargs: None
assert monitor._install_scrapy_twisted()

class Spider(scrapy.Spider):
    name = "droidpy_twisted_egress_test"
    async def start(self):
        yield scrapy.Request("http://example.invalid/proxy-check")
    def parse(self, response):
        print("DROIDPY_PROXY_RESULT:" + response.text)

process = CrawlerProcess(settings={
    "LOG_ENABLED": True,
    "LOG_LEVEL": "ERROR",
    "ROBOTSTXT_OBEY": False,
    "CONCURRENT_REQUESTS": 1,
    "DOWNLOAD_TIMEOUT": 10,
    "RETRY_ENABLED": False,
    "TELNETCONSOLE_ENABLED": False,
})
process.crawl(Spider)
process.start()
"""
        env = os.environ.copy()
        env["PYTHONPATH"] = monitor_dir + os.pathsep + env.get("PYTHONPATH", "")
        for name in ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY",
                     "http_proxy", "https_proxy", "all_proxy"):
            env.pop(name, None)
        try:
            result = subprocess.run(
                [sys.executable, "-c", script, proxy_url],
                capture_output=True,
                text=True,
                timeout=60,
                env=env,
            )
            self.assertEqual(
                result.returncode, 0, msg=result.stdout + "\n" + result.stderr
            )
            self.assertIn("DROIDPY_PROXY_RESULT:scrapy native proxy transport", result.stdout)
            self.assertEqual(len(seen), 2)
            self.assertTrue(seen[0][0].endswith("http://example.invalid/proxy-check"))
            self.assertTrue(seen[1][0].endswith("http://example.invalid/proxy-redirect"))
            import base64
            expected_auth = "Basic " + base64.b64encode(
                "user@name:p:ss".encode("utf-8")
            ).decode("ascii")
            self.assertEqual([item[1] for item in seen], [expected_auth, expected_auth])
        finally:
            proxy.shutdown()
            proxy.server_close()
            proxy_thread.join(timeout=2)


    def test_scrapy_twisted_egress_fails_closed_for_unsupported_or_custom_routes(self):
        import scrapy

        request = scrapy.Request("http://example.invalid/")
        for proxy_url in (
            "https://proxy.example:8443",
            "socks5h://proxy.example:1080",
        ):
            with self.subTest(proxy_url=proxy_url):
                with self.assertRaisesRegex(RuntimeError, "refusing direct connection"):
                    monitor._apply_scrapy_twisted_egress(request, proxy_url)

        overridden = scrapy.Request(
            "http://example.invalid/", meta={"proxy": "http://other-proxy:8080"}
        )
        with self.assertRaisesRegex(RuntimeError, "custom proxy overrides"):
            monitor._apply_scrapy_twisted_egress(
                overridden, "http://native-proxy:8080"
            )

        auth_overridden = scrapy.Request(
            "http://example.invalid/",
            headers={"Proxy-Authorization": "Basic dXNlcjpwYXNz"},
        )
        with self.assertRaisesRegex(RuntimeError, "custom proxy authentication"):
            monitor._apply_scrapy_twisted_egress(
                auth_overridden, "http://native-proxy:8080"
            )


    def test_scrapy_default_twisted_handler_scopes_cookies_and_hands_off_challenge(self):
        import os
        import subprocess
        import sys
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        seen = []

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                cookie = self.headers.get("Cookie", "")
                user_agent = self.headers.get("User-Agent", "")
                seen.append((self.path, cookie, user_agent))
                if self.path == "/private/start":
                    body = b"redirecting"
                    self.send_response(302)
                    self.send_header("Location", "/public/data")
                    self.send_header("Set-Cookie", "server_cookie=fromserver; Path=/")
                elif self.path == "/cross/private/start":
                    body = b"cross redirecting"
                    self.send_response(302)
                    self.send_header(
                        "Location",
                        "http://127.0.0.2:%d/cross/public/data" % server.server_port,
                    )
                    self.send_header("Set-Cookie", "cross_server=from_host1; Path=/")
                elif self.path == "/cross/public/data":
                    body = b"cross origin completed"
                    self.send_response(200)
                elif self.path == "/challenge" and "browser_auth=ok" not in cookie:
                    body = b"challenge page"
                    self.send_response(403)
                    self.send_header("cf-mitigated", "challenge")
                elif self.path == "/public/data":
                    body = b"scrapy redirect completed"
                    self.send_response(200)
                else:
                    body = b"authenticated"
                    self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("0.0.0.0", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        base = "http://127.0.0.1:%d" % server.server_port
        monitor_dir = os.path.dirname(monitor.__file__)
        script = r"""
import sys
import scrapy
from scrapy.crawler import CrawlerProcess
import droidpy_crawler_monitor as monitor

base = sys.argv[1]
from urllib.parse import urlsplit
cross_base = "http://127.0.0.2:%d" % urlsplit(base).port
approved = False
handoff_count = 0

def browser_state(host):
    return {"user_agent": "DroidPy Scrapy Twisted WebView UA"} if host in ("127.0.0.1", "127.0.0.2") else None

def cookie_lookup(url, _state=None):
    from urllib.parse import urlsplit
    path = urlsplit(url).path
    if path == "/private/start":
        return "private_sid=private"
    if path == "/public/data":
        return "public_sid=public"
    if path == "/cross/private/start":
        return "cross_private=private"
    if path == "/cross/public/data":
        return "cross_public=public"
    if path == "/challenge" and approved:
        return "browser_auth=ok"
    return ""

def handoff(url, reason, status):
    global approved, handoff_count
    approved = True
    handoff_count += 1
    return {"approved": True}

monitor._PAUSE_EVENT.set()
monitor._browser_state = browser_state
monitor._fetch_browser_cookie_header = cookie_lookup
monitor._approved_browser_handoff = handoff
monitor._diagnostic = lambda *args, **kwargs: None
assert monitor._install_scrapy_twisted()

class Spider(scrapy.Spider):
    name = "droidpy_twisted_adapter_test"

    async def start(self):
        print("DROIDPY_START")
        yield scrapy.Request(base + "/private/start", headers={"Cookie": "script=keep"})
        yield scrapy.Request(base + "/cross/private/start", headers={"Cookie": "cross_script=secret"})
        yield scrapy.Request(base + "/challenge")

    def parse(self, response):
        print("DROIDPY_RESULT:" + response.text)

process = CrawlerProcess(settings={
    "LOG_ENABLED": True,
    "LOG_LEVEL": "ERROR",
    "ROBOTSTXT_OBEY": False,
    "CONCURRENT_REQUESTS": 1,
    "DOWNLOAD_TIMEOUT": 10,
    "RETRY_ENABLED": False,
    "TELNETCONSOLE_ENABLED": False,
})
process.crawl(Spider)
process.start()
print("DROIDPY_HANDOFFS:" + str(handoff_count))
"""
        env = os.environ.copy()
        env["PYTHONPATH"] = monitor_dir + os.pathsep + env.get("PYTHONPATH", "")
        try:
            result = subprocess.run(
                [sys.executable, "-c", script, base],
                capture_output=True,
                text=True,
                timeout=60,
                env=env,
            )
            self.assertEqual(result.returncode, 0, msg=result.stdout + "\n" + result.stderr)
            self.assertIn(
                "DROIDPY_START", result.stdout,
                msg="stdout=%r stderr=%r seen=%r" % (result.stdout, result.stderr, seen),
            )
            self.assertIn(
                "DROIDPY_RESULT:scrapy redirect completed", result.stdout,
                msg="stdout=%r stderr=%r seen=%r" % (result.stdout, result.stderr, seen),
            )
            self.assertIn("DROIDPY_RESULT:cross origin completed", result.stdout)
            self.assertIn("DROIDPY_RESULT:authenticated", result.stdout)
            self.assertIn("DROIDPY_HANDOFFS:1", result.stdout)

            private = next(item for item in seen if item[0] == "/private/start")
            public = next(item for item in seen if item[0] == "/public/data")
            self.assertIn("script=keep", private[1])
            self.assertIn("private_sid=private", private[1])
            self.assertNotIn("public_sid=public", private[1])
            self.assertIn("script=keep", public[1])
            self.assertIn("public_sid=public", public[1])
            self.assertIn("server_cookie=fromserver", public[1])
            self.assertNotIn("private_sid=private", public[1])

            cross_private = next(item for item in seen if item[0] == "/cross/private/start")
            cross_public = next(item for item in seen if item[0] == "/cross/public/data")
            self.assertIn("cross_script=secret", cross_private[1])
            self.assertIn("cross_private=private", cross_private[1])
            self.assertNotIn("cross_script=secret", cross_public[1])
            self.assertNotIn("cross_private=private", cross_public[1])
            self.assertNotIn("cross_server=from_host1", cross_public[1])
            self.assertIn("cross_public=public", cross_public[1])

            challenge = [item for item in seen if item[0] == "/challenge"]
            self.assertEqual(len(challenge), 2)
            self.assertNotIn("browser_auth=ok", challenge[0][1])
            self.assertIn("browser_auth=ok", challenge[1][1])
            self.assertTrue(all("DroidPy Scrapy Twisted WebView UA" in item[2] for item in seen))
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)


class Urllib3CrawlerAdapterTests(unittest.TestCase):
    def test_stream_response_is_observed_incrementally_without_changing_bytes(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        marker = "请完成验证".encode("utf-8")
        body = (
            b"<html><body>" + b"A" * (
                monitor._CHALLENGE_BODY_SCAN_LIMIT + 96 * 1024
            ) + marker + b"</body></html>"
        )
        diagnostics = []

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                for offset in range(0, len(body), 32 * 1024):
                    self.wfile.write(body[offset:offset + 32 * 1024])
                    self.wfile.flush()

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_diagnostic = monitor._diagnostic
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_installed = monitor._INSTALLED
        try:
            monitor._PAUSE_EVENT.set()
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            self.assertTrue(monitor._install_urllib3())
            response = manager.request(
                "GET",
                "http://127.0.0.1:%d/stream" % server.server_port,
                preload_content=False,
            )
            self.assertTrue(getattr(response, "_droidpy_stream_observed", False))
            received = b"".join(response.stream(amt=32 * 1024))
            self.assertEqual(received, body)

            stages = [args[0] for args, _ in diagnostics if args]
            self.assertIn("stream_body_observer_installed", stages)
            self.assertIn("stream_challenge_body_detected", stages)
            summary = next(
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            )
            self.assertEqual(summary["adapter"], "urllib3")
            self.assertEqual(summary["bytes_scanned"], len(body))
            self.assertIn("body:explicit", summary["challenge_signals"])
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            monitor._diagnostic = original_diagnostic
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed

    def test_stream_consumer_stop_is_reported_as_partial_not_read_error(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"<html><body>" + b"A" * (256 * 1024) + b"tail</body></html>"

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                for offset in range(0, len(body), 32 * 1024):
                    self.wfile.write(body[offset:offset + 32 * 1024])
                    self.wfile.flush()

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_diagnostic = monitor._diagnostic
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_installed = monitor._INSTALLED
        diagnostics = []
        try:
            monitor._PAUSE_EVENT.set()
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            self.assertTrue(monitor._install_urllib3())
            response = manager.request(
                "GET",
                "http://127.0.0.1:%d/partial" % server.server_port,
                preload_content=False,
            )
            iterator = response.stream(amt=32 * 1024)
            first_chunk = next(iterator)
            iterator.close()

            summaries = [
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1)
            self.assertEqual(summaries[0]["adapter"], "urllib3")
            self.assertEqual(summaries[0]["reason"], "partial")
            self.assertEqual(summaries[0]["bytes_scanned"], len(first_chunk))
            self.assertNotIn(
                "stream_read_error",
                [args[0] for args, _ in diagnostics if args],
            )
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            monitor._diagnostic = original_diagnostic
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed

    def test_read1_is_observed_incrementally_without_changing_bytes(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"<html><body>read1-partial-and-unread</body></html>"
        diagnostics = []

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                self.wfile.flush()

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_diagnostic = monitor._diagnostic
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_installed = monitor._INSTALLED
        try:
            monitor._PAUSE_EVENT.set()
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            self.assertTrue(monitor._install_urllib3())
            response = manager.request(
                "GET",
                "http://127.0.0.1:%d/read1" % server.server_port,
                preload_content=False,
            )
            chunks = [response.read1(7)]
            while True:
                chunk = response.read1(7)
                if not chunk:
                    break
                chunks.append(chunk)
            self.assertEqual(b"".join(chunks), body)

            summaries = [
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1)
            self.assertEqual(summaries[0]["adapter"], "urllib3")
            self.assertEqual(summaries[0]["reason"], "complete")
            self.assertEqual(summaries[0]["bytes_scanned"], len(body))
            self.assertNotIn(
                "stream_read_error",
                [args[0] for args, _ in diagnostics if args],
            )
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            monitor._diagnostic = original_diagnostic
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed

    def test_response_close_finalizes_partial_read(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"<html><body>partial-and-unread</body></html>"
        diagnostics = []

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                self.wfile.flush()

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_diagnostic = monitor._diagnostic
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_installed = monitor._INSTALLED
        try:
            monitor._PAUSE_EVENT.set()
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            self.assertTrue(monitor._install_urllib3())
            response = manager.request(
                "GET",
                "http://127.0.0.1:%d/close" % server.server_port,
                preload_content=False,
            )
            partial = response.read(7)
            self.assertEqual(partial, body[:7])
            response.close()

            summaries = [
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1)
            self.assertEqual(summaries[0]["adapter"], "urllib3")
            self.assertEqual(summaries[0]["reason"], "partial")
            self.assertEqual(summaries[0]["bytes_scanned"], len(partial))
            self.assertNotIn(
                "stream_read_error",
                [args[0] for args, _ in diagnostics if args],
            )
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            monitor._diagnostic = original_diagnostic
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed

    def test_non_html_stream_response_is_not_wrapped(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                body = b'{"ok":true}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_installed = monitor._INSTALLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        try:
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            self.assertTrue(monitor._install_urllib3())
            response = manager.request(
                "GET",
                "http://127.0.0.1:%d/json" % server.server_port,
                preload_content=False,
            )
            self.assertFalse(getattr(response, "_droidpy_stream_observed", False))
            self.assertEqual(b"".join(response.stream(amt=1024)), b'{"ok":true}')
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token



    def test_pool_manager_redirect_rescopes_browser_cookie_for_each_path(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        seen = []
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.path, self.headers.get("Cookie", "")))
                if self.path == "/private/start":
                    self.send_response(302)
                    self.send_header("Location", "/public/data")
                    self.end_headers()
                    return
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b"ok")
            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_installed = monitor._INSTALLED
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_skip = getattr(monitor._LOCAL, "urllib3_skip", False)
        try:
            monitor._ENABLED = True
            # This test covers cookie scoping only; keep egress on the system route.
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._browser_state = lambda host: {"user_agent": "DroidPy-Test"} if host == "127.0.0.1" else {}
            monitor._fetch_browser_cookie_header = lambda url, state: (
                "private_only=1" if monitor.urlsplit(url).path == "/private/start"
                else "public_only=1" if monitor.urlsplit(url).path == "/public/data"
                else ""
            )
            self.assertTrue(monitor._install_urllib3())
            response = manager.request(
                "GET", "http://127.0.0.1:%d/private/start" % server.server_port,
                headers={"Cookie": "script_cookie=keep"},
                redirect=True,
            )
            self.assertEqual(response.status, 200)
            self.assertEqual(len(seen), 2)
            self.assertIn("script_cookie=keep", seen[0][1])
            self.assertIn("private_only=1", seen[0][1])
            self.assertNotIn("public_only=1", seen[0][1])
            self.assertIn("script_cookie=keep", seen[1][1])
            self.assertIn("public_only=1", seen[1][1])
            self.assertNotIn("private_only=1", seen[1][1])
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed
            monitor._LOCAL.urllib3_skip = original_skip
            try:
                delattr(monitor._LOCAL, "urllib3_cookie_context")
            except AttributeError:
                pass


    def test_pool_manager_safe_get_handoff_retries_once_but_post_does_not(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        seen = []
        handoffs = []
        approved = set()

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                cookie = self.headers.get("Cookie", "")
                seen.append(("GET", self.path, cookie))
                if self.path.endswith("/challenge") and "browser_auth=ok" not in cookie:
                    body = b"challenge page"
                    self.send_response(403)
                    self.send_header("cf-mitigated", "challenge")
                else:
                    body = b"authenticated"
                    self.send_response(200)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length", "0") or "0"))
                seen.append(("POST", self.path, self.headers.get("Cookie", "")))
                body = b"challenge page"
                self.send_response(403)
                self.send_header("cf-mitigated", "challenge")
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_installed = monitor._INSTALLED
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        original_diagnostic = monitor._diagnostic
        original_handoff = monitor._approved_browser_handoff
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_skip = getattr(monitor._LOCAL, "urllib3_skip", False)
        had_context = hasattr(monitor._LOCAL, "urllib3_cookie_context")
        original_context = getattr(monitor._LOCAL, "urllib3_cookie_context", None)

        def browser_state(host):
            return {"user_agent": "DroidPy urllib3 WebView UA"} if host == "127.0.0.1" else None

        def cookie_for_url(url, _state=None):
            path = monitor.urlsplit(url).path
            scope = path.split("/")[1]
            return "browser_auth=ok" if scope in approved and path.endswith("/challenge") else ""

        def handoff(url, reason, status):
            scope = monitor.urlsplit(url).path.split("/")[1]
            handoffs.append((scope, status))
            approved.add(scope)
            return {"approved": True}

        try:
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._browser_state = browser_state
            monitor._fetch_browser_cookie_header = cookie_for_url
            monitor._diagnostic = lambda *args, **kwargs: None
            monitor._approved_browser_handoff = handoff
            monitor._PAUSE_EVENT.set()
            self.assertTrue(monitor._install_urllib3())

            base = "http://127.0.0.1:%d" % server.server_port
            response = manager.request("GET", base + "/sync/challenge")
            self.assertEqual(
                response.status, 200,
                "handoffs=%r seen=%r reason=%r context=%r" % (
                    handoffs, seen,
                    getattr(monitor._LOCAL, "classification_reason", None),
                    getattr(monitor._LOCAL, "urllib3_cookie_context", None),
                ),
            )
            self.assertEqual(response.data, b"authenticated")

            post = manager.request("POST", base + "/sync/post-challenge", body=b"payload")
            self.assertEqual(post.status, 403)

            self.assertEqual(handoffs, [("sync", 403)])
            self.assertEqual(
                sum(1 for method, path, _ in seen if path.endswith("/sync/challenge")), 2
            )
            self.assertEqual(
                sum(1 for method, path, _ in seen if path.endswith("/sync/post-challenge")), 1
            )
            challenge_requests = [item for item in seen if item[1].endswith("/sync/challenge")]
            self.assertNotIn("browser_auth=ok", challenge_requests[0][2])
            self.assertIn("browser_auth=ok", challenge_requests[1][2])
        finally:
            manager.clear()
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            monitor._INSTALLED = original_installed
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            monitor._diagnostic = original_diagnostic
            monitor._approved_browser_handoff = original_handoff
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._LOCAL.urllib3_skip = original_skip
            if had_context:
                monitor._LOCAL.urllib3_cookie_context = original_context
            else:
                try:
                    delattr(monitor._LOCAL, "urllib3_cookie_context")
                except AttributeError:
                    pass


    def test_requests_redirect_uses_one_cookie_scope_per_hop_with_urllib3_enabled(self):
        import requests
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        seen = []
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                seen.append((self.path, self.headers.get("Cookie", ""),
                             self.headers.get("User-Agent", "")))
                if self.path == "/private/start":
                    self.send_response(302)
                    self.send_header("Location", "/public/data")
                    self.send_header("Set-Cookie", "jar_cookie=fromserver; Path=/")
                    self.end_headers()
                    return
                self.send_response(200)
                self.end_headers()
                self.wfile.write(b"ok")
            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_installed = monitor._INSTALLED
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_session_send = requests.sessions.Session.send
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_skip = getattr(monitor._LOCAL, "urllib3_skip", False)
        lookup_urls = []
        try:
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._browser_state = lambda host: (
                {"user_agent": "DroidPy-Requests-Test"} if host == "127.0.0.1" else None
            )
            def cookie_for_url(url, state):
                lookup_urls.append(url)
                return (
                    "private_only=1" if monitor.urlsplit(url).path == "/private/start"
                    else "public_only=1" if monitor.urlsplit(url).path == "/public/data"
                    else ""
                )
            monitor._fetch_browser_cookie_header = cookie_for_url

            self.assertTrue(monitor._install_requests())
            self.assertTrue(monitor._install_urllib3())
            with requests.Session() as session:
                response = session.get(
                    "http://127.0.0.1:%d/private/start" % server.server_port,
                    headers={"Cookie": "script_cookie=keep"},
                    allow_redirects=True,
                )
                self.assertEqual(response.status_code, 200)
                self.assertEqual(response.text, "ok")

            self.assertEqual([monitor.urlsplit(url).path for url in lookup_urls],
                             ["/private/start", "/public/data"])
            self.assertEqual(len(seen), 2)
            self.assertIn("script_cookie=keep", seen[0][1])
            self.assertIn("private_only=1", seen[0][1])
            self.assertNotIn("public_only=1", seen[0][1])
            self.assertIn("script_cookie=keep", seen[1][1])
            self.assertIn("jar_cookie=fromserver", seen[1][1])
            self.assertIn("public_only=1", seen[1][1])
            self.assertNotIn("private_only=1", seen[1][1])
            self.assertTrue(all("DroidPy-Requests-Test" in item[2] for item in seen))
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            requests.adapters.HTTPAdapter.send = original_adapter_send
            requests.sessions.Session.send = original_session_send
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._INSTALLED = original_installed
            monitor._LOCAL.urllib3_skip = original_skip
            for name in ("urllib3_cookie_context", "requests_cookie_context"):
                try:
                    delattr(monitor._LOCAL, name)
                except AttributeError:
                    pass


class UrllibEgressAdapterTests(unittest.TestCase):
    def test_urllib_urlopen_routes_real_http_request_through_native_proxy(self):
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        received = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.path)
                body = b"routed-through-urllib-native-proxy"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        previous_opener = urllib.request._opener
        opener = urllib.request.build_opener()
        previous_proxy_maps = [
            (handler, dict(handler.proxies or {}))
            for handler in opener.handlers
            if type(handler) is urllib.request.ProxyHandler
        ]
        urllib.request._opener = opener
        try:
            proxy_url = "http://127.0.0.1:%d" % proxy.server_port
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url", return_value=proxy_url
            ):
                self.assertTrue(monitor._install_urllib())
                with urllib.request.urlopen(
                    "http://example.invalid/urllib-route", timeout=5
                ) as response_obj:
                    self.assertEqual(response_obj.status, 200)
                    self.assertEqual(
                        response_obj.read(), b"routed-through-urllib-native-proxy"
                    )
            self.assertEqual(received, ["http://example.invalid/urllib-route"])
        finally:
            for handler, proxies in previous_proxy_maps:
                handler.proxies = proxies
            urllib.request._opener = previous_opener
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=2)

    def test_urllib_selected_socks_profile_fails_closed(self):
        with mock.patch.object(
            monitor, "_fetch_egress_proxy_url",
            return_value="socks5h://127.0.0.1:1080",
        ):
            self.assertTrue(monitor._install_urllib())
            with self.assertRaisesRegex(RuntimeError, "SOCKS egress is not supported"):
                urllib.request.urlopen("http://example.invalid/no-direct-route", timeout=1)

    def test_urllib_selected_proxy_rejects_custom_protocol_handler(self):
        class CustomHTTPHandler(urllib.request.HTTPHandler):
            def http_open(self, request):
                return None

        opener = urllib.request.build_opener(CustomHTTPHandler)
        with mock.patch.object(
            monitor, "_fetch_egress_proxy_url",
            return_value="http://127.0.0.1:3128",
        ):
            self.assertTrue(monitor._install_urllib())
            with self.assertRaisesRegex(RuntimeError, "custom protocol handler"):
                opener.open("http://example.invalid/no-bypass", timeout=1)


class Urllib3EgressAdapterTests(unittest.TestCase):
    def test_pool_manager_routes_real_http_request_through_native_proxy(self):
        import urllib3
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        received = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.path)
                body = b"routed-through-urllib3-native-proxy"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        manager = urllib3.PoolManager()
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_fetch = monitor._fetch_egress_proxy_url
        try:
            proxy_url = "http://127.0.0.1:%d" % proxy.server_port
            monitor._LOCAL.urllib3_skip = False
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url", return_value=proxy_url
            ):
                self.assertTrue(monitor._install_urllib3())
                response = manager.request(
                    "GET", "http://example.invalid/urllib3-route", retries=False
                )
            self.assertEqual(response.status, 200)
            self.assertEqual(response.data, b"routed-through-urllib3-native-proxy")
            self.assertEqual(received, ["http://example.invalid/urllib3-route"])
        finally:
            manager.clear()
            proxy_manager = getattr(manager, "_droidpy_proxy_manager", None)
            if proxy_manager is not None:
                proxy_manager.clear()
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=2)
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._fetch_egress_proxy_url = original_fetch
            try:
                delattr(manager, "_droidpy_proxy_manager")
            except AttributeError:
                pass
            try:
                delattr(monitor._LOCAL, "urllib3_cookie_context")
            except AttributeError:
                pass

    def test_urllib3_socks_profile_fails_closed(self):
        import urllib3

        manager = urllib3.PoolManager()
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url",
                return_value="socks5h://127.0.0.1:1080",
            ):
                self.assertTrue(monitor._install_urllib3())
                with self.assertRaisesRegex(RuntimeError, "SOCKS egress is not supported"):
                    manager.request("GET", "http://example.invalid/no-direct-route")
        finally:
            manager.clear()
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen

    def test_custom_connection_pool_fails_closed_when_proxy_is_active(self):
        import urllib3

        class CustomPool(urllib3.HTTPConnectionPool):
            pass

        pool = CustomPool("example.invalid", port=80)
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url",
                return_value="http://127.0.0.1:3128",
            ):
                self.assertTrue(monitor._install_urllib3())
                with self.assertRaisesRegex(RuntimeError, "custom connection pools"):
                    pool.urlopen("GET", "/must-not-bypass", retries=False)
        finally:
            pool.close()
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen

    def test_direct_connection_pool_fails_closed_when_proxy_is_active(self):
        import urllib3

        pool = urllib3.HTTPConnectionPool("example.invalid", port=80)
        original_manager_urlopen = urllib3.PoolManager.urlopen
        original_pool_urlopen = urllib3.HTTPConnectionPool.urlopen
        original_fetch = monitor._fetch_egress_proxy_url
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url",
                return_value="http://127.0.0.1:3128",
            ):
                self.assertTrue(monitor._install_urllib3())
                with self.assertRaisesRegex(RuntimeError, "direct connection pools"):
                    pool.urlopen("GET", "/must-not-bypass", retries=False)
        finally:
            pool.close()
            urllib3.PoolManager.urlopen = original_manager_urlopen
            urllib3.HTTPConnectionPool.urlopen = original_pool_urlopen
            monitor._fetch_egress_proxy_url = original_fetch
            try:
                delattr(monitor._LOCAL, "urllib3_cookie_context")
            except AttributeError:
                pass


class RequestsEgressAdapterTests(unittest.TestCase):
    def setUp(self):
        self.old = (
            monitor._BRIDGE, monitor._TOKEN,
            monitor._EGRESS_CONFIG_LOADED, monitor._EGRESS_PROXY_URL,
            monitor._EGRESS_CONFIG_FAILED,
            getattr(monitor._LOCAL, "inside", False),
        )
        monitor._BRIDGE = "http://127.0.0.1:8767"
        monitor._TOKEN = "test-bridge-token"
        monitor._EGRESS_CONFIG_LOADED = False
        monitor._EGRESS_PROXY_URL = None
        monitor._EGRESS_CONFIG_FAILED = False
        monitor._LOCAL.inside = False

    def tearDown(self):
        (
            monitor._BRIDGE, monitor._TOKEN,
            monitor._EGRESS_CONFIG_LOADED, monitor._EGRESS_PROXY_URL,
            monitor._EGRESS_CONFIG_FAILED, inside,
        ) = self.old
        monitor._LOCAL.inside = inside

    def test_native_proxy_credentials_are_url_encoded_and_never_logged(self):
        import json

        config = {
            "ok": True, "active": True, "type": "HTTP_CONNECT",
            "host": "127.0.0.1", "port": 3128,
            "credentials": {"username": "user@name", "password": "p:/?word"},
        }
        captured = {}

        class FakeResponse:
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def read(self): return json.dumps(config).encode("utf-8")

        def fake_urlopen(request, timeout):
            captured["url"] = request.full_url
            captured["method"] = request.get_method()
            captured["token"] = request.get_header("X-droidpy-token")
            captured["body"] = request.data
            captured["timeout"] = timeout
            return FakeResponse()

        with mock.patch.object(monitor.urllib.request, "urlopen", side_effect=fake_urlopen):
            proxy_url = monitor._fetch_egress_proxy_url()

        self.assertEqual(
            proxy_url,
            "http://user%40name:p%3A%2F%3Fword@127.0.0.1:3128",
        )
        self.assertEqual(captured, {
            "url": "http://127.0.0.1:8767/network/egress/config",
            "method": "POST",
            "token": "test-bridge-token",
            "body": b"{}",
            "timeout": 3,
        })
        self.assertFalse(monitor._LOCAL.inside)
        self.assertNotIn("user@name", repr(captured))
        self.assertNotIn("p:/?word", repr(captured))

    def test_selected_but_unavailable_proxy_fails_closed_and_is_not_retried_as_direct(self):
        with mock.patch.object(
            monitor.urllib.request, "urlopen", side_effect=OSError("bridge offline")
        ) as opened:
            with self.assertRaisesRegex(RuntimeError, "refusing direct connection"):
                monitor._fetch_egress_proxy_url()
            with self.assertRaisesRegex(RuntimeError, "refusing direct connection"):
                monitor._fetch_egress_proxy_url()
        opened.assert_called_once()
        self.assertTrue(monitor._EGRESS_CONFIG_FAILED)

    def test_system_route_profile_does_not_force_a_proxy(self):
        import json

        class FakeResponse:
            def __enter__(self): return self
            def __exit__(self, *args): return False
            def read(self):
                return json.dumps({
                    "ok": True, "active": False, "type": "SYSTEM_ROUTE"
                }).encode("utf-8")

        with mock.patch.object(
            monitor.urllib.request, "urlopen", return_value=FakeResponse()
        ):
            self.assertIsNone(monitor._fetch_egress_proxy_url())
        self.assertTrue(monitor._EGRESS_CONFIG_LOADED)
        self.assertFalse(monitor._EGRESS_CONFIG_FAILED)

    def test_requests_real_transport_uses_selected_local_proxy(self):
        import requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        received = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.path)
                body = b"routed-through-droidpy-proxy"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_session_send = requests.sessions.Session.send
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        original_installed = monitor._INSTALLED
        original_browser_state = monitor._browser_state
        original_cookie_lookup = monitor._fetch_browser_cookie_header
        try:
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._browser_state = lambda host: None
            monitor._fetch_browser_cookie_header = lambda *args, **kwargs: ""
            proxy_url = "http://127.0.0.1:%d" % proxy.server_port
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url", return_value=proxy_url
            ):
                self.assertTrue(monitor._install_requests())
                with requests.Session() as session:
                    session.trust_env = False
                    response_obj = session.get(
                        "http://example.invalid/private/data",
                        timeout=5,
                    )
                self.assertEqual(response_obj.status_code, 200)
                self.assertEqual(response_obj.content, b"routed-through-droidpy-proxy")
            self.assertEqual(received, ["http://example.invalid/private/data"])
        finally:
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=2)
            requests.adapters.HTTPAdapter.send = original_adapter_send
            requests.sessions.Session.send = original_session_send
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            monitor._INSTALLED = original_installed
            monitor._browser_state = original_browser_state
            monitor._fetch_browser_cookie_header = original_cookie_lookup
            for name in ("urllib3_skip", "requests_cookie_context"):
                try:
                    delattr(monitor._LOCAL, name)
                except AttributeError:
                    pass

class HttpxEgressAdapterTests(unittest.TestCase):
    def test_httpx_sync_and_async_clients_route_real_requests_through_native_proxy(self):
        import httpx
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        received = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.path)
                body = b"routed-through-httpx-native-proxy"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        proxy_url = "http://127.0.0.1:%d" % proxy.server_port
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url", return_value=proxy_url
            ):
                self.assertTrue(monitor._install_httpx())
                with httpx.Client(trust_env=False) as client:
                    sync_response = client.get(
                        "http://example.invalid/sync-route", timeout=5
                    )
                self.assertEqual(sync_response.status_code, 200)
                self.assertEqual(
                    sync_response.content, b"routed-through-httpx-native-proxy"
                )

                async def fetch_async():
                    async with httpx.AsyncClient(trust_env=False) as client:
                        return await client.get(
                            "http://example.invalid/async-route", timeout=5
                        )

                async_response = asyncio.run(fetch_async())
                self.assertEqual(async_response.status_code, 200)
                self.assertEqual(
                    async_response.content, b"routed-through-httpx-native-proxy"
                )
            self.assertEqual(received, [
                "http://example.invalid/sync-route",
                "http://example.invalid/async-route",
            ])
        finally:
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=2)

    def test_httpx_selected_proxy_refuses_custom_transport_bypass(self):
        import httpx

        with mock.patch.object(
            monitor, "_fetch_egress_proxy_url",
            return_value="http://127.0.0.1:3128",
        ):
            self.assertTrue(monitor._install_httpx())
            with self.assertRaisesRegex(RuntimeError, "custom HTTPX transports"):
                httpx.Client(transport=httpx.MockTransport(
                    lambda request: httpx.Response(200)
                ))

    def test_httpx_selected_proxy_failure_never_constructs_direct_client(self):
        import httpx

        with mock.patch.object(
            monitor, "_fetch_egress_proxy_url",
            side_effect=RuntimeError(
                "DroidPy egress configuration is unavailable; refusing direct connection"
            ),
        ):
            self.assertTrue(monitor._install_httpx())
            with self.assertRaisesRegex(RuntimeError, "refusing direct connection"):
                httpx.Client(trust_env=False)
            with self.assertRaisesRegex(RuntimeError, "refusing direct connection"):
                httpx.AsyncClient(trust_env=False)

class AiohttpStreamObserverTests(unittest.TestCase):
    def test_observer_is_lazy_and_preserves_read_methods(self):
        class FakeReader:
            def __init__(self):
                self.data = bytearray(b"first\nsecond\n")
                self.read_calls = 0

            def at_eof(self):
                return not self.data

            async def read(self, n=-1):
                self.read_calls += 1
                if n < 0:
                    n = len(self.data)
                result = bytes(self.data[:n])
                del self.data[:n]
                return result

            async def readany(self):
                return await self.read(-1)

            async def readexactly(self, n):
                result = await self.read(n)
                if len(result) != n:
                    raise asyncio.IncompleteReadError(result, n)
                return result

            async def readline(self):
                index = self.data.find(b"\n")
                if index < 0:
                    return await self.read(-1)
                return await self.read(index + 1)

            async def readuntil(self, separator=b"\n"):
                index = self.data.find(separator)
                if index < 0:
                    raise asyncio.IncompleteReadError(bytes(self.data), None)
                return await self.read(index + len(separator))

        reader = FakeReader()
        observed = monitor._ObservedAiohttpContent(
            reader, "example.invalid", "GET", 200
        )
        self.assertEqual(reader.read_calls, 0)
        self.assertEqual(observed._scanner._received, 0)

        async def consume():
            first = await observed.read(5)
            second = await observed.readline()
            third = await observed.readuntil(b"\n")
            return first, second, third

        result = asyncio.run(consume())
        self.assertEqual(result, (b"first", b"\n", b"second\n"))
        self.assertEqual(reader.read_calls, 3)
        self.assertEqual(observed._scanner._received, 13)
        self.assertTrue(observed._scanner._finished)

    def test_aiohttp_read_cancellation_reports_partial_scan(self):
        class FakeReader:
            def __init__(self):
                self.calls = 0
                self.block_started = None

            async def read(self, n=-1):
                self.calls += 1
                if self.calls == 1:
                    return b"partial"
                self.block_started.set()
                await asyncio.Event().wait()

        diagnostics = []
        reader = FakeReader()
        observed = monitor._ObservedAiohttpContent(
            reader, "example.invalid", "GET", 200
        )

        async def cancel_read():
            reader.block_started = asyncio.Event()
            self.assertEqual(await observed.read(16), b"partial")
            task = asyncio.create_task(observed.read(16))
            await reader.block_started.wait()
            task.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await task

        with mock.patch.object(
            monitor, "_diagnostic",
            side_effect=lambda *args, **kwargs: diagnostics.append((args, kwargs)),
        ):
            asyncio.run(cancel_read())

        self.assertTrue(observed._scanner._finished)
        summaries = [
            kwargs for args, kwargs in diagnostics
            if args and args[0] == "stream_body_scan_summary"
        ]
        self.assertEqual(len(summaries), 1)
        self.assertEqual(summaries[0]["adapter"], "aiohttp")
        self.assertEqual(summaries[0]["reason"], "partial")
        self.assertEqual(summaries[0]["bytes_scanned"], len(b"partial"))
        self.assertFalse(any(
            args and args[0] == "stream_read_error"
            for args, _kwargs in diagnostics
        ))

    def test_observer_preserves_aiohttp_iterator_shapes(self):
        class FakeReader:
            def __init__(self):
                self.chunks = [b"alpha", b"beta"]

            def at_eof(self):
                return not self.chunks

            async def iter_chunked(self, n):
                while self.chunks:
                    yield self.chunks.pop(0)

            async def iter_any(self):
                while self.chunks:
                    yield self.chunks.pop(0)

            async def iter_chunks(self):
                while self.chunks:
                    yield self.chunks.pop(0), True

            def __aiter__(self):
                async def generate():
                    while self.chunks:
                        yield self.chunks.pop(0)
                return generate()

        async def collect(iterator):
            return [item async for item in iterator]

        for method_name, expected in (
            ("iter_chunked", [b"alpha", b"beta"]),
            ("iter_any", [b"alpha", b"beta"]),
            ("iter_chunks", [(b"alpha", True), (b"beta", True)]),
            ("__aiter__", [b"alpha", b"beta"]),
        ):
            reader = FakeReader()
            observed = monitor._ObservedAiohttpContent(
                reader, "example.invalid", "GET", 200
            )
            iterator = (
                observed.__aiter__() if method_name == "__aiter__"
                else getattr(observed, method_name)(4)
                if method_name == "iter_chunked"
                else getattr(observed, method_name)()
            )
            self.assertEqual(asyncio.run(collect(iterator)), expected)
            self.assertEqual(observed._scanner._received, 9)
            self.assertTrue(observed._scanner._finished)


    def test_aiohttp_iterator_early_close_reports_partial_scan(self):
        class FakeReader:
            def __init__(self):
                self.chunks = [b"first", b"second"]

            async def iter_chunked(self, n):
                while self.chunks:
                    yield self.chunks.pop(0)

            async def iter_any(self):
                while self.chunks:
                    yield self.chunks.pop(0)

            async def iter_chunks(self):
                while self.chunks:
                    yield self.chunks.pop(0), True

            def __aiter__(self):
                async def generate():
                    while self.chunks:
                        yield self.chunks.pop(0)
                return generate()

        async def stop_after_first(iterator):
            first = await anext(iterator)
            await iterator.aclose()
            return first

        for method_name in ("__aiter__", "iter_chunked", "iter_any", "iter_chunks"):
            diagnostics = []
            reader = FakeReader()
            observed = monitor._ObservedAiohttpContent(
                reader, "example.invalid", "GET", 200
            )
            iterator = (
                observed.__aiter__() if method_name == "__aiter__"
                else getattr(observed, method_name)(5)
                if method_name == "iter_chunked"
                else getattr(observed, method_name)()
            )
            with mock.patch.object(
                monitor, "_diagnostic",
                side_effect=lambda *args, **kwargs: diagnostics.append((args, kwargs)),
            ):
                self.assertEqual(
                    asyncio.run(stop_after_first(iterator)),
                    (b"first", True) if method_name == "iter_chunks" else b"first",
                )

            self.assertTrue(observed._scanner._finished, method_name)
            summaries = [
                kwargs for args, kwargs in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1, method_name)
            self.assertEqual(summaries[0]["adapter"], "aiohttp")
            self.assertEqual(summaries[0]["reason"], "partial")
            self.assertEqual(summaries[0]["bytes_scanned"], 5)
            self.assertFalse(any(
                args and args[0] == "stream_read_error"
                for args, _kwargs in diagnostics
            ))

    def test_response_release_and_close_finalize_partial_scans(self):
        import aiohttp
        from aiohttp import web

        runner = web.AppRunner(web.Application())
        payload = b"<html><body>" + b"A" * 128 + b"</body></html>"

        async def handler(request):
            response = web.StreamResponse(
                status=200,
                headers={"Content-Type": "text/html; charset=utf-8"},
            )
            await response.prepare(request)
            await response.write(payload)
            await response.write_eof()
            return response

        runner.app.router.add_get("/release", handler)
        runner.app.router.add_get("/close", handler)
        runner.app.router.add_get("/context", handler)
        runner.app.router.add_get("/wait", handler)
        original_request = aiohttp.ClientSession._request
        original_send = aiohttp.ClientRequest.send
        diagnostics = []

        async def run_case():
            await runner.setup()
            try:
                site = web.TCPSite(runner, "127.0.0.1", 0)
                await site.start()
                port = site._server.sockets[0].getsockname()[1]
                with (
                    mock.patch.object(monitor, "_browser_state", return_value=None),
                    mock.patch.object(monitor, "_fetch_egress_proxy_url", return_value=None),
                    mock.patch.object(
                        monitor, "_diagnostic",
                        side_effect=lambda *args, **kwargs: diagnostics.append((args, kwargs)),
                    ),
                ):
                    monitor._PAUSE_EVENT.set()
                    self.assertTrue(monitor._install_aiohttp())
                    async with aiohttp.ClientSession(trust_env=False) as session:
                        for path in ("release", "close", "context", "wait"):
                            url = "http://127.0.0.1:%d/%s" % (port, path)
                            if path == "context":
                                async with session.get(url) as response:
                                    observed = response.content
                                    self.assertIsInstance(
                                        observed, monitor._ObservedAiohttpContent
                                    )
                                    self.assertEqual(
                                        await observed.read(7), payload[:7]
                                    )
                                self.assertTrue(observed._scanner._finished)
                                continue
                            response = await session.get(url)
                            if path == "wait":
                                observed = response.content
                                self.assertIsInstance(
                                    observed, monitor._ObservedAiohttpContent
                                )
                                self.assertEqual(await observed.read(7), payload[:7])
                                await response.wait_for_close()
                                self.assertTrue(observed._scanner._finished)
                                continue
                            observed = response.content
                            self.assertIsInstance(
                                observed, monitor._ObservedAiohttpContent
                            )
                            self.assertEqual(await observed.read(7), payload[:7])
                            if path == "release":
                                response.release()
                            else:
                                response.close()
                            self.assertTrue(observed._scanner._finished)
                summaries = [
                    fields for args, fields in diagnostics
                    if args and args[0] == "stream_body_scan_summary"
                ]
                self.assertEqual(len(summaries), 4)
                self.assertTrue(all(item["reason"] == "partial" for item in summaries))
                self.assertTrue(all(item["bytes_scanned"] == 7 for item in summaries))
            finally:
                await runner.cleanup()

        try:
            asyncio.run(run_case())
        finally:
            if getattr(aiohttp.ClientSession._request, "_droidpy_crawler_wrapped", False):
                aiohttp.ClientSession._request = original_request
            if getattr(aiohttp.ClientRequest.send, "_droidpy_cookie_scoped", False):
                aiohttp.ClientRequest.send = original_send
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False


    def test_real_client_response_payload_wrapper_preserves_read_cache(self):
        import aiohttp
        from aiohttp import web

        body = (
            b"<html><body>"
            + "请完成".encode("utf-8")
            + "验证".encode("utf-8")
            + b"</body></html>"
        )
        runner = web.AppRunner(web.Application())

        async def handler(request):
            response = web.StreamResponse(
                status=200,
                headers={"Content-Type": "text/html; charset=utf-8"},
            )
            await response.prepare(request)
            await response.write(body[:18])
            await response.write(body[18:31])
            await response.write(body[31:])
            await response.write_eof()
            return response

        runner.app.router.add_get("/stream", handler)
        original_request = aiohttp.ClientSession._request
        original_send = aiohttp.ClientRequest.send
        diagnostics = []

        async def run_case():
            await runner.setup()
            try:
                site = web.TCPSite(runner, "127.0.0.1", 0)
                await site.start()
                port = site._server.sockets[0].getsockname()[1]
                with (
                    mock.patch.object(monitor, "_browser_state", return_value=None),
                    mock.patch.object(monitor, "_fetch_egress_proxy_url", return_value=None),
                    mock.patch.object(monitor, "_diagnostic",
                                       side_effect=lambda *args, **kwargs: diagnostics.append((args, kwargs))),
                ):
                    monitor._PAUSE_EVENT.set()
                    self.assertTrue(monitor._install_aiohttp())
                    async with aiohttp.ClientSession(trust_env=False) as session:
                        response = await session.get(
                            "http://127.0.0.1:%d/stream" % port
                        )
                        self.assertEqual(response.status, 200)
                        wrapped_content = response.content
                        self.assertIsInstance(
                            wrapped_content, monitor._ObservedAiohttpContent
                        )
                        self.assertIsNone(response._body)
                        received = await response.read()
                        self.assertEqual(received, body)
                        self.assertEqual(response._body, body)
                        self.assertEqual(wrapped_content._scanner._received, len(body))
                        self.assertTrue(wrapped_content._scanner._finished)
                        self.assertIs(response.content, wrapped_content)
            finally:
                await runner.cleanup()

        try:
            asyncio.run(run_case())
        finally:
            if getattr(aiohttp.ClientSession._request, "_droidpy_crawler_wrapped", False):
                aiohttp.ClientSession._request = original_request
            if getattr(aiohttp.ClientRequest.send, "_droidpy_cookie_scoped", False):
                aiohttp.ClientRequest.send = original_send
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False

        self.assertTrue(any(
            args and args[0] == "stream_challenge_body_detected"
            for args, _kwargs in diagnostics
        ))


class AiohttpEgressAdapterTests(unittest.TestCase):
    def test_aiohttp_request_routes_real_http_traffic_through_native_proxy(self):
        import aiohttp
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        received = []

        class ProxyHandler(BaseHTTPRequestHandler):
            def do_GET(self):
                received.append(self.path)
                body = b"routed-through-aiohttp-native-proxy"
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), ProxyHandler)
        thread = threading.Thread(target=proxy.serve_forever, daemon=True)
        thread.start()
        proxy_url = "http://127.0.0.1:%d" % proxy.server_port
        try:
            with mock.patch.object(
                monitor, "_fetch_egress_proxy_url", return_value=proxy_url
            ):
                self.assertTrue(monitor._install_aiohttp())

                async def fetch():
                    async with aiohttp.ClientSession(trust_env=False) as session:
                        async with session.get(
                            "http://example.invalid/aiohttp-route", timeout=5
                        ) as response:
                            return response.status, await response.read()

                status, body = asyncio.run(fetch())
                self.assertEqual(status, 200)
                self.assertEqual(body, b"routed-through-aiohttp-native-proxy")
            self.assertEqual(received, ["http://example.invalid/aiohttp-route"])
        finally:
            proxy.shutdown()
            proxy.server_close()
            thread.join(timeout=2)

    def test_aiohttp_socks_profile_fails_closed_without_supported_transport(self):
        import aiohttp

        with mock.patch.object(
            monitor, "_fetch_egress_proxy_url", return_value="socks5h://127.0.0.1:1080"
        ):
            self.assertTrue(monitor._install_aiohttp())

            async def fetch():
                async with aiohttp.ClientSession(trust_env=False) as session:
                    await session.get("http://example.invalid/should-not-go-direct")

            with self.assertRaisesRegex(RuntimeError, "requires aiohttp-socks"):
                asyncio.run(fetch())

    def test_aiohttp_selected_proxy_rejects_custom_connector_bypass(self):
        import aiohttp

        class CustomConnector(aiohttp.TCPConnector):
            pass

        with mock.patch.object(
            monitor, "_fetch_egress_proxy_url",
            return_value="http://127.0.0.1:3128",
        ):
            self.assertTrue(monitor._install_aiohttp())

            async def fetch():
                connector = CustomConnector()
                try:
                    async with aiohttp.ClientSession(
                        connector=connector, trust_env=False
                    ) as session:
                        await session.get("http://example.invalid/should-not-go-direct")
                finally:
                    await connector.close()

            with self.assertRaisesRegex(RuntimeError, "custom connector"):
                asyncio.run(fetch())



class YtDlpEgressCompatibilityTests(unittest.TestCase):
    @staticmethod
    def fake_ytdlp_handlers():
        package = types.ModuleType("yt_dlp")
        package.__path__ = []
        networking = types.ModuleType("yt_dlp.networking")
        networking.__path__ = []
        backend = types.ModuleType("yt_dlp.networking._urllib")

        class YtDlpHTTPHandler(urllib.request.BaseHandler):
            def http_open(self, request):
                return None

            def https_open(self, request):
                return None

        class YtDlpProxyHandler(urllib.request.BaseHandler):
            def __init__(self):
                self.proxies = {}

            def http_open(self, request):
                return None

            def https_open(self, request):
                return None

        class YtDlpRedirectHandler(urllib.request.HTTPRedirectHandler):
            # Mirrors yt-dlp's custom override: it strips Cookie before the
            # redirected request is rebuilt, bypassing a base-class-only patch.
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                if code not in (301, 302, 303, 307, 308):
                    return None
                new_headers = {
                    key: value for key, value in req.headers.items()
                    if key.title() not in ("Cookie", "Proxy-Authorization")
                }
                return urllib.request.Request(
                    newurl, headers=new_headers,
                    origin_req_host=req.origin_req_host,
                    unverifiable=True, method=req.get_method(), data=req.data,
                )

        YtDlpHTTPHandler.__module__ = backend.__name__
        YtDlpProxyHandler.__module__ = backend.__name__
        YtDlpRedirectHandler.__module__ = backend.__name__
        backend.HTTPHandler = YtDlpHTTPHandler
        backend.ProxyHandler = YtDlpProxyHandler
        backend.RedirectHandler = YtDlpRedirectHandler
        modules = {
            "yt_dlp": package,
            "yt_dlp.networking": networking,
            "yt_dlp.networking._urllib": backend,
        }
        return modules, YtDlpHTTPHandler, YtDlpProxyHandler

    def test_yt_dlp_redirect_handler_rescopes_browser_cookies_after_cookie_stripping(self):
        modules, _, _ = self.fake_ytdlp_handlers()
        redirect_type = modules["yt_dlp.networking._urllib"].RedirectHandler
        original_redirect = redirect_type.redirect_request
        monitor._BROWSER_SESSIONS.pop("other.test", None)
        request = urllib.request.Request(
            "https://example.test/private/start",
            headers={"Cookie": "script=kept; private_sid=browser-secret"},
        )
        request._droidpy_browser_managed = True
        request._droidpy_script_cookie_header = "script=kept"
        target_headers = Message()
        target_headers["Location"] = "https://other.test/public"
        try:
            with mock.patch.dict(sys.modules, modules):
                monitor._install_urllib_redirect_cookie_scope()
                with mock.patch.object(
                    monitor, "_browser_state", return_value={"user_agent": "Browser UA"}
                ), mock.patch.object(
                    monitor, "_fetch_browser_cookie_header", return_value="public_sid=valid"
                ) as lookup:
                    redirected = redirect_type().redirect_request(
                        request, None, 302, "Found", target_headers,
                        "https://other.test/public",
                    )
            self.assertIsNotNone(redirected)
            self.assertEqual(
                redirected.get_header("Cookie"),
                "script=kept; public_sid=valid",
            )
            self.assertNotIn("private_sid", redirected.get_header("Cookie"))
            self.assertTrue(redirected._droidpy_browser_managed)
            self.assertEqual(redirected._droidpy_script_cookie_header, "script=kept")
            lookup.assert_called_once_with(
                "https://other.test/public", {"user_agent": "Browser UA"}
            )
        finally:
            redirect_type.redirect_request = original_redirect
            monitor._BROWSER_SESSIONS.pop("other.test", None)

    def test_yt_dlp_redirect_handler_does_not_forward_browser_cookie_without_target_match(self):
        modules, _, _ = self.fake_ytdlp_handlers()
        redirect_type = modules["yt_dlp.networking._urllib"].RedirectHandler
        original_redirect = redirect_type.redirect_request
        request = urllib.request.Request(
            "https://example.test/private/start",
            headers={"Cookie": "private_sid=browser-secret"},
        )
        request._droidpy_browser_managed = True
        request._droidpy_script_cookie_header = ""
        target_headers = Message()
        target_headers["Location"] = "https://external.test/public"
        try:
            with mock.patch.dict(sys.modules, modules):
                monitor._install_urllib_redirect_cookie_scope()
                with mock.patch.object(
                    monitor, "_browser_state", return_value=None
                ), mock.patch.object(
                    monitor, "_fetch_browser_cookie_header", return_value=""
                ) as lookup:
                    redirected = redirect_type().redirect_request(
                        request, None, 302, "Found", target_headers,
                        "https://external.test/public",
                    )
            self.assertIsNotNone(redirected)
            self.assertIsNone(redirected.get_header("Cookie"))
            lookup.assert_called_once_with("https://external.test/public", None)
        finally:
            redirect_type.redirect_request = original_redirect

    def test_yt_dlp_urllib_backend_uses_native_http_proxy(self):
        modules, http_type, proxy_type = self.fake_ytdlp_handlers()
        proxy = proxy_type()
        opener = SimpleNamespace(handlers=[proxy, http_type()])
        with mock.patch.dict(sys.modules, modules):
            self.assertTrue(monitor._apply_urllib_egress(
                opener, "http://127.0.0.1:3128"
            ))
        self.assertEqual(proxy.proxies, {
            "http": "http://127.0.0.1:3128",
            "https": "http://127.0.0.1:3128",
        })

    def test_yt_dlp_urllib_backend_uses_native_socks5_proxy(self):
        modules, http_type, proxy_type = self.fake_ytdlp_handlers()
        proxy = proxy_type()
        opener = SimpleNamespace(handlers=[proxy, http_type()])
        with mock.patch.dict(sys.modules, modules):
            self.assertTrue(monitor._apply_urllib_egress(
                opener, "socks5h://127.0.0.1:1080"
            ))
        self.assertEqual(proxy.proxies, {
            "http": "socks5h://127.0.0.1:1080",
            "https": "socks5h://127.0.0.1:1080",
        })

    def test_yt_dlp_backend_still_rejects_unrecognized_protocol_handlers(self):
        modules, http_type, proxy_type = self.fake_ytdlp_handlers()

        class CustomHandler:
            def http_open(self, request):
                return None

        opener = SimpleNamespace(handlers=[
            proxy_type(), http_type(), CustomHandler()
        ])
        with mock.patch.dict(sys.modules, modules):
            with self.assertRaisesRegex(RuntimeError, "custom protocol handler"):
                monitor._apply_urllib_egress(
                    opener, "http://127.0.0.1:3128"
                )

    def test_yt_dlp_opener_director_uses_droidpy_handoff_and_retries_with_browser_session(self):
        from urllib.request import OpenerDirector, HTTPDefaultErrorHandler, HTTPErrorProcessor

        modules, http_type, proxy_type = self.fake_ytdlp_handlers()
        redirect_type = modules["yt_dlp.networking._urllib"].RedirectHandler
        original_open = OpenerDirector.open
        approved = {"value": False}
        seen = []

        def http_open(handler, request):
            cookie = request.get_header("Cookie") or ""
            seen.append((request.full_url, cookie))
            if "browser_auth=ok" in cookie:
                body = b"yt-dlp retry authenticated"
                status = 200
            else:
                body = b"<html>Verify you are human - challenge-platform</html>"
                status = 403
            headers = Message()
            headers["Content-Type"] = "text/html; charset=utf-8"
            result = urllib.response.addinfourl(
                io.BytesIO(body), headers, request.full_url, status
            )
            result.msg = "OK" if status == 200 else "Forbidden"
            return result

        http_type.http_open = http_open
        http_type.https_open = http_open
        opener = OpenerDirector()
        opener.add_handler(http_type())
        opener.add_handler(proxy_type())
        opener.add_handler(redirect_type())
        opener.add_handler(HTTPDefaultErrorHandler())
        opener.add_handler(HTTPErrorProcessor())

        def browser_cookie(url, state=None):
            return "browser_auth=ok" if approved["value"] else ""

        def handoff(url, reason, status):
            self.assertEqual(status, 403)
            approved["value"] = True
            return {"approved": True}

        monitor._PAUSE_EVENT.set()
        monitor._LOCAL.inside = False
        monitor._LOCAL.urllib_open_depth = 0
        try:
            with (
                mock.patch.dict(sys.modules, modules),
                mock.patch.object(monitor, "_fetch_egress_proxy_url", return_value=None),
                mock.patch.object(
                    monitor, "_browser_state",
                    return_value={"user_agent": "DroidPy test browser"},
                ),
                mock.patch.object(
                    monitor, "_fetch_browser_cookie_header",
                    side_effect=browser_cookie,
                ),
                mock.patch.object(
                    monitor, "_approved_browser_handoff",
                    side_effect=handoff,
                ) as handoff_mock,
                mock.patch.object(monitor, "_diagnostic") as diagnostic,
            ):
                self.assertTrue(monitor._install_urllib())
                result = opener.open("https://example.test/yt-dlp-challenge")
                self.assertEqual(result.read(), b"yt-dlp retry authenticated")

                self.assertEqual(len(seen), 2)
                self.assertEqual(seen[0][1], "")
                self.assertEqual(seen[1][1], "browser_auth=ok")
                handoff_mock.assert_called_once()

                stages = [
                    call.args[0]
                    for call in diagnostic.call_args_list
                    if call.args
                ]
                self.assertIn("challenge_detected", stages)
                self.assertIn("request_retry_started", stages)
                self.assertIn("request_retry_completed", stages)
                self.assertEqual(monitor._LOCAL.urllib_open_depth, 0)
        finally:
            OpenerDirector.open = original_open
            monitor._PAUSE_EVENT.set()
            monitor._LOCAL.inside = False
            monitor._LOCAL.urllib_open_depth = 0

    def test_stdlib_urllib_still_rejects_unsupported_socks_proxy(self):
        opener = urllib.request.build_opener()
        with mock.patch.dict(sys.modules, {
            "yt_dlp": None,
            "yt_dlp.networking": None,
            "yt_dlp.networking._urllib": None,
        }):
            with self.assertRaisesRegex(RuntimeError, "SOCKS egress is not supported"):
                monitor._apply_urllib_egress(
                    opener, "socks5h://127.0.0.1:1080"
                )



class RequestsStreamingDiagnosticsTests(unittest.TestCase):
    def test_streaming_body_middle_marker_is_observed_without_changing_bytes(self):
        body = (
            b"A" * (70 * 1024)
            + b" Verify you are human - challenge-platform "
            + b"B" * (90 * 1024)
        )

        class Raw:
            def __init__(self, payload):
                self.parts = [
                    payload[offset:offset + 32768]
                    for offset in range(0, len(payload), 32768)
                ]
                self.closed = False

            def read(self, *args, **kwargs):
                if self.parts:
                    return self.parts.pop(0)
                self.closed = True
                return b""

            def close(self):
                self.closed = True

        response = types.SimpleNamespace(
            raw=Raw(body),
            url="https://example.test/stream",
            status_code=403,
            headers={"Content-Length": str(len(body))},
            encoding="utf-8",
        )
        with mock.patch.object(monitor, "_diagnostic") as diagnostic:
            monitor._monitor_requests_stream(response, "GET")
            self.assertEqual(response.raw.parts[0], body[:32768])
            received = bytearray()
            while True:
                chunk = response.raw.read()
                if not chunk:
                    break
                received.extend(chunk)

        self.assertEqual(bytes(received), body)
        stages = [call.args[0] for call in diagnostic.call_args_list if call.args]
        self.assertIn("stream_challenge_body_detected", stages)
        self.assertIn("stream_body_scan_summary", stages)
        summary = next(
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_body_scan_summary"
        )
        self.assertGreaterEqual(summary["challenge_confidence"], 80)
        self.assertGreaterEqual(summary["challenge_signal_count"], 1)
        self.assertIn("body:explicit", summary["challenge_signals"])
        self.assertEqual(summary["bytes_scanned"], len(body))
        self.assertGreaterEqual(summary["windows_scanned"], 1)
        detected = next(
            call.kwargs for call in diagnostic.call_args_list
            if call.args and call.args[0] == "stream_challenge_body_detected"
        )
        self.assertGreaterEqual(detected["challenge_confidence"], 80)
        self.assertGreaterEqual(detected["challenge_signal_count"], 1)
        self.assertIn("body:explicit", detected["challenge_signals"])

    def test_streaming_http_403_is_diagnosed_without_consuming_response_body(self):
        import requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"<html>Access denied</html>"

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(403)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_session_send = requests.sessions.Session.send
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_installed = monitor._INSTALLED
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        try:
            monitor._INSTALLED = False
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._PAUSE_EVENT.set()
            with mock.patch.object(monitor, "_browser_state", return_value=None), \
                 mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value=""), \
                 mock.patch.object(monitor, "_diagnostic") as diagnostic, \
                 mock.patch.object(monitor, "_request_browser_session") as handoff:
                self.assertTrue(monitor._install_requests())
                with requests.Session() as session:
                    response_obj = session.get(
                        "http://127.0.0.1:%d/stream" % server.server_port,
                        stream=True,
                        timeout=5,
                    )
                    self.assertEqual(response_obj.status_code, 403)
                    self.assertFalse(response_obj._content)
                    self.assertEqual(response_obj.content, body)
                    response_obj.close()

                stages = [call.args[0] for call in diagnostic.call_args_list if call.args]
                self.assertIn("streaming_http_error_uninspected", stages)
                handoff.assert_not_called()
        finally:
            requests.sessions.Session.send = original_session_send
            requests.adapters.HTTPAdapter.send = original_adapter_send
            monitor._INSTALLED = original_installed
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)


class YtDlpCapabilityDiagnosticsTests(unittest.TestCase):
    def test_capability_diagnostic_reports_available_impersonation_targets(self):
        package = types.ModuleType("yt_dlp")
        package.__path__ = []

        class FakeYoutubeDL:
            def __init__(self, options):
                self.options = options

            def _get_available_impersonate_targets(self):
                return [(object(), "curl_cffi"), (object(), "curl_cffi")]

        package.YoutubeDL = FakeYoutubeDL
        version = types.ModuleType("yt_dlp.version")
        version.__version__ = "test-version"
        curl = types.ModuleType("curl_cffi")
        curl.__version__ = "test-curl-version"

        with mock.patch.dict(sys.modules, {
            "yt_dlp": package,
            "yt_dlp.version": version,
            "curl_cffi": curl,
        }), mock.patch.object(monitor, "_diagnostic") as diagnostic:
            monitor._diagnose_yt_dlp_capabilities()

        diagnostic.assert_called_once()
        args, fields = diagnostic.call_args
        self.assertEqual(args[0], "yt_dlp_capabilities")
        self.assertEqual(fields["adapter"], "urllib,curl_cffi")
        self.assertEqual(fields["target_count"], 2)
        self.assertEqual(fields["yt_dlp_version"], "test-version")
        self.assertEqual(fields["curl_cffi_version"], "test-curl-version")
        self.assertEqual(fields["target_probe"], "ok")
        self.assertIn("yt_dlp=test-version", fields["reason"])
        self.assertIn("curl_cffi=test-curl-version", fields["reason"])
        self.assertIn("target_probe=ok", fields["reason"])

    def test_capability_diagnostic_reports_missing_yt_dlp_without_crashing(self):
        with mock.patch.dict(sys.modules, {
            "yt_dlp": None,
            "yt_dlp.version": None,
            "curl_cffi": None,
        }), mock.patch.object(monitor, "_diagnostic") as diagnostic:
            monitor._diagnose_yt_dlp_capabilities()

        diagnostic.assert_called_once_with(
            "yt_dlp_capabilities",
            adapter="yt_dlp",
            reason="yt_dlp_unavailable",
            target_count=0,
            yt_dlp_version="missing",
            curl_cffi_version="not_checked",
            target_probe="unavailable",
        )


if __name__ == "__main__":
    unittest.main()

class CrawlerStreamMetricsTests(unittest.TestCase):
    class FakeRaw:
        def __init__(self, chunks, fail_after=None):
            self.chunks = iter(chunks)
            self.closed = False
            self.fail_after = fail_after
            self.read_count = 0

        def read(self, *args, **kwargs):
            self.read_count += 1
            if self.fail_after is not None and self.read_count > self.fail_after:
                raise OSError("network interrupted")
            try:
                chunk = next(self.chunks)
            except StopIteration:
                self.closed = True
                return b""
            if not chunk:
                self.closed = True
            return chunk

        def close(self):
            self.closed = True

    def make_response(self, chunks, fail_after=None):
        return SimpleNamespace(
            url="https://cdn.example.test/media/segment.ts?private=query",
            status_code=200,
            headers={"Content-Length": "6"},
            raw=self.FakeRaw(chunks, fail_after=fail_after),
        )

    def test_requests_raw_read_metrics_preserve_chunks_and_report_completion(self):
        events = []
        response = self.make_response([b"abc", b"def", b""])
        with mock.patch.object(
            monitor, "_diagnostic",
            side_effect=lambda stage, **fields: events.append((stage, fields)),
        ):
            monitor._monitor_requests_stream(response, "GET")
            chunks = []
            while True:
                chunk = response.raw.read(3, decode_content=True)
                if not chunk:
                    break
                chunks.append(chunk)
        self.assertEqual(chunks, [b"abc", b"def"])
        completed = [fields for stage, fields in events
                     if stage == "stream_read_completed"]
        self.assertEqual(len(completed), 1)
        self.assertEqual(completed[0]["bytes_received"], 6)
        self.assertEqual(completed[0]["chunk_count"], 2)
        self.assertEqual(completed[0]["content_length"], 6)
        self.assertEqual(completed[0]["reason"], "exhausted")
        self.assertNotIn("url", completed[0])

    def test_requests_raw_read_metrics_report_consumer_close_without_reading_more(self):
        events = []
        response = self.make_response([b"abc", b"def"])
        with mock.patch.object(
            monitor, "_diagnostic",
            side_effect=lambda stage, **fields: events.append((stage, fields)),
        ):
            monitor._monitor_requests_stream(response, "GET")
            self.assertEqual(response.raw.read(3), b"abc")
            response.raw.close()
        closed = [fields for stage, fields in events
                  if stage == "stream_read_closed"]
        self.assertEqual(len(closed), 1)
        self.assertEqual(closed[0]["bytes_received"], 3)
        self.assertEqual(closed[0]["reason"], "consumer_stopped")
        self.assertEqual(response.raw.read_count, 1)

    def test_requests_raw_read_metrics_reraise_read_errors(self):
        events = []
        response = self.make_response([b"abc"], fail_after=1)
        with mock.patch.object(
            monitor, "_diagnostic",
            side_effect=lambda stage, **fields: events.append((stage, fields)),
        ):
            monitor._monitor_requests_stream(response, "GET")
            self.assertEqual(response.raw.read(3), b"abc")
            with self.assertRaises(OSError):
                response.raw.read(3)
        self.assertTrue(any(stage == "stream_read_error" for stage, _ in events))
        self.assertTrue(any(stage == "stream_read_closed" for stage, _ in events))

    def test_requests_iter_content_is_counted_at_the_shared_raw_read_boundary(self):
        import requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"streamed response body"

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_session_send = requests.sessions.Session.send
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_installed = monitor._INSTALLED
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        try:
            monitor._INSTALLED = False
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._PAUSE_EVENT.set()
            with mock.patch.object(monitor, "_browser_state", return_value=None), \
                 mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value=""), \
                 mock.patch.object(monitor, "_diagnostic") as diagnostic:
                self.assertTrue(monitor._install_requests())
                with requests.Session() as session:
                    response_obj = session.get(
                        "http://127.0.0.1:%d/stream" % server.server_port,
                        stream=True,
                        timeout=5,
                    )
                    self.assertEqual(response_obj.status_code, 200)
                    self.assertEqual(b"".join(response_obj.iter_content(5)), body)
                    response_obj.close()

                stages = [call.args[0] for call in diagnostic.call_args_list if call.args]
                self.assertIn("stream_read_started", stages)
                self.assertIn("stream_read_completed", stages)
                completed = [
                    call.kwargs for call in diagnostic.call_args_list
                    if call.args and call.args[0] == "stream_read_completed"
                ]
                self.assertEqual(completed[-1]["bytes_received"], len(body))
        finally:
            requests.sessions.Session.send = original_session_send
            requests.adapters.HTTPAdapter.send = original_adapter_send
            monitor._INSTALLED = original_installed
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_requests_raw_readinto_is_observed_without_changing_bytes(self):
        import requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"readinto preserves the response bytes"

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_session_send = requests.sessions.Session.send
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_installed = monitor._INSTALLED
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        try:
            monitor._INSTALLED = False
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._PAUSE_EVENT.set()
            with (
                mock.patch.object(monitor, "_browser_state", return_value=None),
                mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value=""),
                mock.patch.object(monitor, "_diagnostic") as diagnostic,
            ):
                self.assertTrue(monitor._install_requests())
                with requests.Session() as session:
                    response_obj = session.get(
                        "http://127.0.0.1:%d/readinto" % server.server_port,
                        stream=True,
                        timeout=5,
                    )
                    self.assertEqual(response_obj.status_code, 200)
                    buffer = bytearray(7)
                    received = bytearray()
                    while True:
                        count = response_obj.raw.readinto(buffer)
                        if count == 0:
                            break
                        received.extend(buffer[:count])
                    response_obj.close()

                self.assertEqual(bytes(received), body)
                completed = [
                    call.kwargs for call in diagnostic.call_args_list
                    if call.args and call.args[0] == "stream_read_completed"
                ]
                self.assertEqual(len(completed), 1)
                self.assertEqual(completed[0]["bytes_received"], len(body))
                self.assertGreaterEqual(completed[0]["chunk_count"], 1)
        finally:
            requests.sessions.Session.send = original_session_send
            requests.adapters.HTTPAdapter.send = original_adapter_send
            monitor._INSTALLED = original_installed
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_requests_raw_read1_is_observed_without_changing_bytes(self):
        import requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        body = b"read1 preserves the response bytes across incremental reads"

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_session_send = requests.sessions.Session.send
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_installed = monitor._INSTALLED
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        try:
            monitor._INSTALLED = False
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._PAUSE_EVENT.set()
            with (
                mock.patch.object(monitor, "_browser_state", return_value=None),
                mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value=""),
                mock.patch.object(monitor, "_diagnostic") as diagnostic,
            ):
                self.assertTrue(monitor._install_requests())
                with requests.Session() as session:
                    response_obj = session.get(
                        "http://127.0.0.1:%d/read1" % server.server_port,
                        stream=True,
                        timeout=5,
                    )
                    self.assertEqual(response_obj.status_code, 200)
                    received = bytearray()
                    while True:
                        chunk = response_obj.raw.read1(7)
                        if not chunk:
                            break
                        received.extend(chunk)
                    response_obj.close()

                self.assertEqual(bytes(received), body)
                completed = [
                    call.kwargs for call in diagnostic.call_args_list
                    if call.args and call.args[0] == "stream_read_completed"
                ]
                self.assertEqual(len(completed), 1)
                self.assertEqual(completed[0]["bytes_received"], len(body))
                self.assertGreater(completed[0]["chunk_count"], 1)
        finally:
            requests.sessions.Session.send = original_session_send
            requests.adapters.HTTPAdapter.send = original_adapter_send
            monitor._INSTALLED = original_installed
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_requests_raw_read1_detects_marker_split_across_scan_window(self):
        import requests
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        marker = "请完成验证".encode("utf-8")
        body = b"A" * (64 * 1024 - 9) + marker + b"B" * (70 * 1024)

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(403)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_session_send = requests.sessions.Session.send
        original_adapter_send = requests.adapters.HTTPAdapter.send
        original_installed = monitor._INSTALLED
        original_enabled = monitor._ENABLED
        original_bridge, original_token = monitor._BRIDGE, monitor._TOKEN
        try:
            monitor._INSTALLED = False
            monitor._ENABLED = True
            monitor._BRIDGE = ""
            monitor._TOKEN = ""
            monitor._PAUSE_EVENT.set()
            with (
                mock.patch.object(monitor, "_browser_state", return_value=None),
                mock.patch.object(monitor, "_fetch_browser_cookie_header", return_value=""),
                mock.patch.object(monitor, "_diagnostic") as diagnostic,
            ):
                self.assertTrue(monitor._install_requests())
                with requests.Session() as session:
                    response_obj = session.get(
                        "http://127.0.0.1:%d/read1-boundary" % server.server_port,
                        stream=True,
                        timeout=5,
                    )
                    self.assertEqual(response_obj.status_code, 403)
                    received = bytearray()
                    while True:
                        chunk = response_obj.raw.read1(4096)
                        if not chunk:
                            break
                        received.extend(chunk)
                    response_obj.close()

                self.assertEqual(bytes(received), body)
                detected = [
                    call.kwargs for call in diagnostic.call_args_list
                    if call.args and call.args[0] == "stream_challenge_body_detected"
                ]
                self.assertTrue(detected)
                self.assertGreaterEqual(detected[-1]["challenge_confidence"], 80)
                self.assertIn("body:explicit", detected[-1]["challenge_signals"])
                summaries = [
                    call.kwargs for call in diagnostic.call_args_list
                    if call.args and call.args[0] == "stream_body_scan_summary"
                ]
                self.assertEqual(len(summaries), 1)
                self.assertEqual(summaries[0]["bytes_scanned"], len(body))
                self.assertGreaterEqual(summaries[0]["windows_scanned"], 2)
        finally:
            requests.sessions.Session.send = original_session_send
            requests.adapters.HTTPAdapter.send = original_adapter_send
            monitor._INSTALLED = original_installed
            monitor._ENABLED = original_enabled
            monitor._BRIDGE, monitor._TOKEN = original_bridge, original_token
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)

    def test_challenge_detected_diagnostic_includes_assessed_confidence(self):
        import json

        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, size=-1):
                return b'{"ok":true}'

        def capture_request(request, timeout=2):
            captured["payload"] = json.loads(request.data.decode("utf-8"))
            return FakeResponse()

        original = (monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN)
        previous_confidence = getattr(monitor._LOCAL, "challenge_confidence", None)
        previous_count = getattr(monitor._LOCAL, "challenge_signal_count", None)
        try:
            monitor._ENABLED = True
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "test-bridge-token"
            monitor._LOCAL.challenge_confidence = 90
            monitor._LOCAL.challenge_signal_count = 2
            with mock.patch("urllib.request.urlopen", side_effect=capture_request):
                monitor._diagnostic("challenge_detected", host="example.test", status=403)
        finally:
            monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN = original
            if previous_confidence is None:
                if hasattr(monitor._LOCAL, "challenge_confidence"):
                    del monitor._LOCAL.challenge_confidence
            else:
                monitor._LOCAL.challenge_confidence = previous_confidence
            if previous_count is None:
                if hasattr(monitor._LOCAL, "challenge_signal_count"):
                    del monitor._LOCAL.challenge_signal_count
            else:
                monitor._LOCAL.challenge_signal_count = previous_count

        self.assertEqual(captured["payload"]["challenge_confidence"], 90)
        self.assertEqual(captured["payload"]["challenge_signal_count"], 2)
        self.assertEqual(captured["payload"]["stage"], "challenge_detected")

    def test_stream_challenge_diagnostic_fields_survive_payload_sanitization(self):
        import json

        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, size=-1):
                return b'{"ok":true}'

        def capture_request(request, timeout=2):
            captured["payload"] = json.loads(request.data.decode("utf-8"))
            return FakeResponse()

        original = (monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._ENABLED = True
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "test-bridge-token"
            with mock.patch("urllib.request.urlopen", side_effect=capture_request):
                monitor._diagnostic(
                    "stream_challenge_body_detected",
                    host="example.test",
                    challenge_confidence=90,
                    challenge_signal_count=1,
                    challenge_signals="body:explicit",
                )
        finally:
            monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN = original

        payload = captured["payload"]
        self.assertEqual(payload["challenge_confidence"], 90)
        self.assertEqual(payload["challenge_signal_count"], 1)
        self.assertEqual(payload["challenge_signals"], "body:explicit")
        self.assertNotIn("body", payload)
        self.assertNotIn("url", payload)


    def test_diagnostic_preserves_stream_counters_above_32_bit(self):
        import json

        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, size=-1):
                return b'{"ok":true}'

        def capture_request(request, timeout=2):
            captured["payload"] = json.loads(request.data.decode("utf-8"))
            return FakeResponse()

        original = (monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN)
        try:
            monitor._ENABLED = True
            monitor._BRIDGE = "http://127.0.0.1:8767"
            monitor._TOKEN = "test-bridge-token"
            with mock.patch("urllib.request.urlopen", side_effect=capture_request):
                monitor._diagnostic(
                    "stream_read_completed",
                    bytes_received=5_000_000_000,
                    chunk_count=123,
                    content_length=6_000_000_000,
                    elapsed_ms=9876,
                )
        finally:
            monitor._ENABLED, monitor._BRIDGE, monitor._TOKEN = original

        self.assertEqual(captured["payload"]["bytes_received"], 5_000_000_000)
        self.assertEqual(captured["payload"]["chunk_count"], 123)
        self.assertEqual(captured["payload"]["content_length"], 6_000_000_000)


class RealResponseSampleManifestTests(unittest.TestCase):
    """Run de-identified, provenance-tracked real response samples when available."""

    MANIFEST_PATH = Path(__file__).with_name("crawler_real_response_samples.json")
    ALLOWED_CLASSES = {"block", "attribution_only", "widget_present", "negative"}
    ALLOWED_SOURCES = {"own_capture", "vendor_demo", "own_site", "public_site"}
    EXPECTED_CLASSIFICATION_BY_CAPTURE_CLASS = {
        "block": "actual_challenge",
        "attribution_only": "vendor_attribution",
        "widget_present": "widget_present",
        "negative": "no_signal",
    }
    ALLOWED_CLASSIFICATIONS = set(EXPECTED_CLASSIFICATION_BY_CAPTURE_CLASS.values())

    @classmethod
    def setUpClass(cls):
        with cls.MANIFEST_PATH.open("r", encoding="utf-8") as sample_file:
            cls.manifest = json.load(sample_file)
        cls.samples = cls.manifest.get("samples", [])

    def test_manifest_schema_and_provenance_are_valid(self):
        self.assertEqual(self.manifest.get("schema_version"), 1)
        self.assertTrue({
            "large_body_middle_marker",
            "large_body_tail_marker",
            "streaming_body_incremental_observation",
            "streaming_body_not_preconsumed",
        }.issubset(set(self.manifest.get("required_boundaries", []))))
        self.assertEqual(
            set(self.manifest.get("required_kinds", [])),
            self.ALLOWED_CLASSES,
        )
        self.assertIsInstance(self.samples, list)
        seen_ids = set()
        for sample in self.samples:
            with self.subTest(sample=sample.get("id", "<missing-id>")):
                self.assertRegex(sample["id"], r"^[a-z0-9][a-z0-9-]+$")
                self.assertNotIn(sample["id"], seen_ids)
                seen_ids.add(sample["id"])
                self.assertIn(sample["capture_class"], self.ALLOWED_CLASSES)
                self.assertIn(sample["source_type"], self.ALLOWED_SOURCES)
                self.assertRegex(
                    sample["captured_at"],
                    r"^20\d{2}-\d{2}-\d{2}T.*(?:Z|[+-]\d{2}:\d{2})$",
                )
                self.assertIsInstance(sample["status"], int)
                self.assertGreaterEqual(sample["status"], 100)
                self.assertLessEqual(sample["status"], 599)
                self.assertIsInstance(sample["headers"], dict)
                self.assertIsInstance(sample["body_excerpt"], str)
                self.assertTrue(sample["body_excerpt"].strip())
                self.assertRegex(sample["body_sha256"], r"^[0-9a-f]{64}$")
                self.assertIn(
                    sample["expected_classification"],
                    self.ALLOWED_CLASSIFICATIONS,
                )
                self.assertEqual(
                    sample["expected_classification"],
                    self.EXPECTED_CLASSIFICATION_BY_CAPTURE_CLASS[sample["capture_class"]],
                )
                self.assertIsInstance(sample["expected_handoff"], bool)
                self.assertNotIn("url", sample)
                self.assertNotIn("body", sample)
                if sample["capture_class"] == "block":
                    self.assertEqual(sample["source_type"], "own_capture")
                    self.assertTrue(sample["expected_handoff"])
                else:
                    self.assertFalse(sample["expected_handoff"])

    def test_manifest_samples_and_confusion_matrix(self):
        if not self.samples:
            self.skipTest(
                "Real-response corpus is pending approved captures; "
                "an empty corpus cannot establish a confusion matrix."
            )
        matrix = {"tp": 0, "fn": 0, "fp": 0, "tn": 0}
        for sample in self.samples:
            with self.subTest(sample=sample["id"]):
                confidence, signals, _ = monitor._assess_challenge(
                    sample["headers"],
                    sample["body_excerpt"],
                    host=sample.get("host", ""),
                    status=sample["status"],
                )
                actual_positive = confidence >= 80
                actual_classification = monitor._challenge_classification(
                    confidence, signals
                )
                expected_positive = sample["capture_class"] == "block"
                self.assertEqual(
                    actual_classification, sample["expected_classification"]
                )
                self.assertEqual(actual_positive, sample["expected_handoff"])
                if expected_positive and actual_positive:
                    matrix["tp"] += 1
                elif expected_positive:
                    matrix["fn"] += 1
                elif actual_positive:
                    matrix["fp"] += 1
                else:
                    matrix["tn"] += 1

        print(
            "Real-response sample confusion matrix: "
            f"TP={matrix['tp']} FN={matrix['fn']} "
            f"FP={matrix['fp']} TN={matrix['tn']}; "
            f"samples={len(self.samples)}"
        )
        self.assertEqual(
            matrix["fp"],
            0,
            "A normal, attribution-only, or widget page must never trigger handoff.",
        )


class CurlCffiStreamObserverTests(unittest.TestCase):
    def test_sync_and_async_html_streams_are_observed_without_changing_bytes(self):
        import asyncio
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        from curl_cffi import requests as curl_requests

        marker = "请完成验证".encode("utf-8")
        body = (
            b"<html><body>" + b"A" * (
                monitor._CHALLENGE_BODY_SCAN_LIMIT + 96 * 1024
            ) + marker + b"</body></html>"
        )
        received_paths = []

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                received_paths.append(self.path)
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                for offset in range(0, len(body), 32 * 1024):
                    self.wfile.write(body[offset:offset + 32 * 1024])
                    self.wfile.flush()

            def log_message(self, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        original_sync_once = curl_requests.Session._request_once
        original_async_once = curl_requests.AsyncSession._request_once
        original_diagnostic = monitor._diagnostic
        diagnostics = []
        base = "http://127.0.0.1:%d" % server.server_port

        try:
            monitor._PAUSE_EVENT.set()
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            self.assertTrue(monitor._install_curl_cffi())

            with curl_requests.Session() as session:
                response = session.get(base + "/sync", stream=True)
                self.assertIsNotNone(response._stream)
                received = b"".join(response.iter_content())
                self.assertEqual(received, body)

            async def read_async():
                async with curl_requests.AsyncSession() as session:
                    response = await session.get(base + "/async", stream=True)
                    self.assertIsNotNone(response._stream)
                    chunks = []
                    async for chunk in response.aiter_content():
                        chunks.append(chunk)
                    self.assertEqual(b"".join(chunks), body)

            asyncio.run(read_async())


            stages = [item[0][0] for item in diagnostics if item[0]]
            self.assertGreaterEqual(
                stages.count("stream_body_observer_installed"), 2
            )
            self.assertGreaterEqual(
                stages.count("stream_challenge_body_detected"), 2
            )
            summaries = [
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 2)
            self.assertTrue(all(item["adapter"] == "curl_cffi" for item in summaries))
            self.assertTrue(all(item["bytes_scanned"] == len(body) for item in summaries))
            self.assertTrue(all("body:explicit" in item["challenge_signals"]
                                for item in summaries))
            self.assertEqual(sorted(received_paths), ["/async", "/sync"])
        finally:
            curl_requests.Session._request_once = original_sync_once
            curl_requests.AsyncSession._request_once = original_async_once
            monitor._diagnostic = original_diagnostic
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)


    def test_async_stream_cancellation_finalizes_partial_scan(self):
        import asyncio

        diagnostics = []
        original_diagnostic = monitor._diagnostic
        body = b"partial"

        class AsyncResponse:
            _stream = object()
            headers = {"Content-Type": "text/html; charset=utf-8"}
            url = "https://example.test/curl-async-cancel"
            status_code = 200

            async def aiter_content(self, *args, **kwargs):
                yield body
                await asyncio.Event().wait()
                yield b"unread"

            async def aclose(self):
                self.closed = True

        async def cancel_after_partial_read():
            response = AsyncResponse()
            self.assertTrue(monitor._monitor_curl_cffi_stream(response, "GET"))
            iterator = response.aiter_content()
            self.assertEqual(await iterator.__anext__(), body)
            pending = asyncio.create_task(iterator.__anext__())
            await asyncio.sleep(0)
            pending.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await pending
            await response.aclose()
            await iterator.aclose()
            self.assertTrue(response.closed)

        try:
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            asyncio.run(cancel_after_partial_read())
            summaries = [
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 1)
            self.assertEqual(summaries[0]["adapter"], "curl_cffi")
            self.assertEqual(summaries[0]["reason"], "partial")
            self.assertEqual(summaries[0]["bytes_scanned"], len(body))
            stages = [args[0] for args, _ in diagnostics if args]
            self.assertNotIn("stream_read_error", stages)
        finally:
            monitor._diagnostic = original_diagnostic


    def test_response_close_finalizes_partial_sync_and_async_streams(self):
        import asyncio

        diagnostics = []
        original_diagnostic = monitor._diagnostic
        body = b"partial"

        class SyncResponse:
            _stream = object()
            headers = {"Content-Type": "text/html; charset=utf-8"}
            url = "https://example.test/curl-sync-close"
            status_code = 200

            def iter_content(self, *args, **kwargs):
                yield body
                yield b"unread"

            def close(self):
                self.closed = True

        class AsyncResponse:
            _stream = object()
            headers = {"Content-Type": "text/html; charset=utf-8"}
            url = "https://example.test/curl-async-close"
            status_code = 200

            async def aiter_content(self, *args, **kwargs):
                yield body
                yield b"unread"

            async def aclose(self):
                self.closed = True

        try:
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            sync_response = SyncResponse()
            self.assertTrue(monitor._monitor_curl_cffi_stream(sync_response, "GET"))
            sync_iterator = sync_response.iter_content()
            self.assertEqual(next(sync_iterator), body)
            sync_response.close()
            sync_iterator.close()
            self.assertTrue(sync_response.closed)

            async def close_async_early():
                response = AsyncResponse()
                self.assertTrue(monitor._monitor_curl_cffi_stream(response, "GET"))
                iterator = response.aiter_content()
                self.assertEqual(await iterator.__anext__(), body)
                await response.aclose()
                await iterator.aclose()
                self.assertTrue(response.closed)

            asyncio.run(close_async_early())

            summaries = [
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            ]
            self.assertEqual(len(summaries), 2)
            self.assertTrue(all(item["adapter"] == "curl_cffi" for item in summaries))
            self.assertTrue(all(item["reason"] == "partial" for item in summaries))
            self.assertTrue(all(item["bytes_scanned"] == len(body)
                                for item in summaries))
        finally:
            monitor._diagnostic = original_diagnostic



class ScrapyTwistedStreamObserverTests(unittest.TestCase):
    def test_twisted_deliver_body_scans_consumed_html_without_changing_bytes(self):
        marker = "请完成验证".encode("utf-8")
        body = b"A" * (monitor._CHALLENGE_BODY_SCAN_LIMIT + 96 * 1024) + marker
        received = []
        diagnostics = []

        class Response:
            code = 200
            url = "https://example.test/scrapy-stream"
            headers = {"Content-Type": b"text/html; charset=utf-8"}

            def deliverBody(self, protocol):
                class Transport:
                    pass
                protocol.makeConnection(Transport())
                for offset in range(0, len(body), 32 * 1024):
                    chunk = body[offset:offset + 32 * 1024]
                    received.append(chunk)
                    protocol.dataReceived(chunk)
                protocol.connectionLost(None)

        class ConsumerProtocol:
            def makeConnection(self, transport):
                self.transport = transport

            def dataReceived(self, data):
                self.received = getattr(self, "received", b"") + data

            def connectionLost(self, reason):
                self.reason = reason

        original_diagnostic = monitor._diagnostic
        try:
            monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                (args, kwargs)
            )
            from twisted.web.http_headers import Headers
            response = Response()
            # Twisted Headers.getRawHeaders() returns a list of raw byte values.
            response.headers = Headers({
                b"Content-Type": [b"text/html; charset=utf-8"]
            })
            self.assertTrue(monitor._monitor_scrapy_twisted_stream(response, "GET"))
            consumer = ConsumerProtocol()
            response.deliverBody(consumer)
            self.assertEqual(consumer.received, body)
            self.assertEqual(b"".join(received), body)
            stages = [args[0] for args, _ in diagnostics if args]
            self.assertIn("stream_body_observer_installed", stages)
            self.assertIn("stream_challenge_body_detected", stages)
            summary = next(
                fields for args, fields in diagnostics
                if args and args[0] == "stream_body_scan_summary"
            )
            self.assertEqual(summary["adapter"], "scrapy_twisted")
            self.assertEqual(summary["bytes_scanned"], len(body))
            self.assertIn("body:explicit", summary["challenge_signals"])
        finally:
            monitor._diagnostic = original_diagnostic

    def test_twisted_connection_loss_reason_distinguishes_complete_and_partial(self):
        from twisted.internet.error import ConnectionDone
        from twisted.web.client import ResponseDone
        from twisted.web.http import PotentialDataLoss
        from twisted.web.http_headers import Headers

        class Failure:
            def __init__(self, value):
                self.value = value

            def check(self, *error_types):
                return next(
                    (error_type for error_type in error_types
                     if isinstance(self.value, error_type)),
                    None,
                )

        for reason, expected in (
            (None, "complete"),
            (Failure(ConnectionDone()), "complete"),
            (Failure(ResponseDone()), "complete"),
            (ResponseDone(), "complete"),
            (Failure(PotentialDataLoss()), "partial"),
            (Failure(RuntimeError("connection lost")), "partial"),
        ):
            diagnostics = []

            class Response:
                code = 200
                url = "https://example.test/twisted-close"
                headers = Headers({b"Content-Type": [b"text/html"]})

                def deliverBody(self, protocol):
                    protocol.makeConnection(object())
                    protocol.dataReceived(b"partial body")
                    protocol.connectionLost(reason)

            class ConsumerProtocol:
                def makeConnection(self, transport):
                    self.transport = transport

                def dataReceived(self, data):
                    self.received = getattr(self, "received", b"") + data

                def connectionLost(self, received_reason):
                    self.reason = received_reason

            original_diagnostic = monitor._diagnostic
            try:
                monitor._diagnostic = lambda *args, **kwargs: diagnostics.append(
                    (args, kwargs)
                )
                response = Response()
                self.assertTrue(
                    monitor._monitor_scrapy_twisted_stream(response, "GET")
                )
                consumer = ConsumerProtocol()
                response.deliverBody(consumer)
                self.assertIs(consumer.reason, reason)
                summary = next(
                    fields for args, fields in diagnostics
                    if args and args[0] == "stream_body_scan_summary"
                )
                self.assertEqual(summary["reason"], expected)
                self.assertEqual(summary["bytes_scanned"], len(b"partial body"))
            finally:
                monitor._diagnostic = original_diagnostic

    def test_twisted_non_html_response_is_not_wrapped(self):
        from twisted.web.http_headers import Headers

        class Response:
            deliverBody = lambda self, protocol: None

        response = Response()
        response.headers = Headers({
            b"Content-Type": [b"application/json"]
        })
        self.assertFalse(
            monitor._monitor_scrapy_twisted_stream(response, "GET")
        )


class ChallengeClassificationPriorityRegressionTests(unittest.TestCase):
    def test_explicit_challenge_overrides_widget_and_mount_container(self):
        body = (
            "<main>請完成驗證</main>"
            '<div id="tcaptcha"></div>'
            '<div class="cf-turnstile" data-sitekey="public-test-key"></div>'
        ).encode("utf-8")
        result = monitor._classify(response(status=200, body=body))

        self.assertEqual(result, "網站出現人機驗證或安全挑戰")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertEqual(
            monitor._LOCAL.challenge_classification,
            "actual_challenge",
        )
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)
        self.assertIn("container:tencent.captcha", monitor._LOCAL.challenge_signals)
        self.assertIn("widget:cloudflare.turnstile", monitor._LOCAL.challenge_signals)
        self.assertEqual(
            monitor._LOCAL.challenge_vendors,
            ("cloudflare", "tencent"),
        )

    def test_widget_markup_in_explanatory_examples_is_suppressed_per_marker(self):
        examples = (
            b"<main><h1>Developer guide</h1><p>For example:</p>"
            b'<div class="g-recaptcha" data-sitekey="public-key"></div></main>',
            b"<main><h1>Integration guide</h1><p>Example widget:</p>"
            b'<div class="h-captcha" data-sitekey="public-key"></div></main>',
            b"<main><h1>Documentation</h1><p>For example:</p>"
            b'<input name="geetest_challenge"></main>',
            b"<main><h1>Developer guide</h1><p>For example:</p>"
            b'<div class="cf-turnstile" data-sitekey="public-key"></div></main>',
        )
        for body in examples:
            with self.subTest(body=body):
                self.assertIsNone(monitor._classify(response(status=200, body=body)))
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")

    def test_live_widget_is_not_suppressed_by_an_unrelated_example(self):
        body = (
            b"<main><h1>Developer guide</h1><p>For example:</p>"
            b'<div class="g-recaptcha"></div></main>'
            + b"x" * 300
            + b'<section><div class="cf-turnstile" data-sitekey="live-key"></div></section>'
        )
        self.assertIsNone(monitor._classify(response(status=200, body=body)))
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertNotIn("widget:google.recaptcha", monitor._LOCAL.challenge_signals)
        self.assertIn("widget:cloudflare.turnstile", monitor._LOCAL.challenge_signals)

    def test_multiple_weak_provider_signals_never_reach_handoff_threshold(self):
        body = (
            b'<div id="tcaptcha"></div>'
            b'<div id="captcha-element"></div>'
            b'<div class="cf-turnstile" data-sitekey="public-test-key"></div>'
            b'<div class="g-recaptcha" data-sitekey="public-test-key"></div>'
        )
        result = monitor._classify(response(status=200, body=body))

        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 65)
        self.assertEqual(
            monitor._LOCAL.challenge_classification,
            "widget_present",
        )
        self.assertEqual(
            monitor._LOCAL.challenge_vendors,
            ("aliyun", "cloudflare", "google", "tencent"),
        )
        self.assertLess(monitor._LOCAL.challenge_confidence, 80)
        self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_google_recaptcha_widget_requires_real_html_element(self):
        negative_cases = (
            ("attribute_text_in_paragraph", b'<p>Example markup: class="g-recaptcha" data-sitekey="public-key"</p>'),
            ("attribute_text_in_comment", b'<!-- <div class="g-recaptcha" data-sitekey="public-key"></div> -->'),
            ("response_field_text_only", b'<p>name="g-recaptcha-response"</p>'),
            ("script_element_with_widget_class", b'<script class="g-recaptcha" data-sitekey="public-key"></script>'),
            ("span_element_with_widget_class", b'<span class="g-recaptcha" data-sitekey="public-key"></span>'),
            ("meta_element_with_widget_class", b'<meta class="g-recaptcha" data-sitekey="public-key">'),
        )
        for name, body in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertNotIn("google", monitor._LOCAL.challenge_vendors)

        positive_cases = (
            b'<div class="g-recaptcha" data-sitekey="public-key"></div>',
            b'<textarea name="g-recaptcha-response"></textarea>',
            b'<div class=g-recaptcha></div>',
            b'<textarea name=g-recaptcha-response></textarea>',
        )
        for body in positive_cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_classification, "widget_present")
                self.assertEqual(monitor._LOCAL.challenge_signals, ("widget:google.recaptcha",))
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("google",))

    def test_hcaptcha_sdk_requires_script_src_on_exact_vendor_host(self):
        negative_cases = (
            (
                "lookalike_hostname",
                b'<script src="https://js.hcaptcha.com.example.test/1/api.js"></script>',
            ),
            (
                "unrelated_host_with_vendor_path",
                b'<script src="https://example.test/hcaptcha.com/1/api.js"></script>',
            ),
            (
                "vendor_url_in_plain_prose",
                b"<p>Documentation: https://js.hcaptcha.com/1/api.js</p>",
            ),
        )
        for name, body in negative_cases:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

        positive_cases = (
            b'<script src="https://js.hcaptcha.com/1/api.js"></script>',
            b'<script src="https://hcaptcha.com/1/api.js?render=explicit"></script>',
        )
        for body in positive_cases:
            with self.subTest(body=body):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
                self.assertEqual(monitor._LOCAL.challenge_signals, ("sdk:hcaptcha.api",))
                self.assertEqual(monitor._LOCAL.challenge_vendors, ("hcaptcha",))


    def test_widget_markup_inside_script_style_or_template_is_not_rendered(self):
        inert_examples = (
            (
                "recaptcha_html_string_in_script",
                b"""<script>const sample = '<div class="g-recaptcha" data-sitekey="fake"></div>';</script>""",
            ),
            (
                "turnstile_html_string_in_script",
                b"""<script>const sample = '<div class="cf-turnstile" data-sitekey="fake"></div>';</script>""",
            ),
            (
                "hcaptcha_html_string_in_script",
                b"""<script>const sample = '<div class="h-captcha" data-sitekey="fake"></div>';</script>""",
            ),
            (
                "geetest_field_in_script",
                b"""<script>const sample = '<input name="geetest_challenge">';</script>""",
            ),
            (
                "tencent_mount_container_in_script",
                b"""<script>const sample = '<div id="tcaptcha"></div>';</script>""",
            ),
            (
                "aliyun_mount_container_in_script",
                b"""<script>const sample = '<div id="captcha-element"></div>';</script>""",
            ),
            (
                "turnstile_markup_in_style",
                b"""<style>.sample::after { content: '<div class="cf-turnstile">'; }</style>""",
            ),
            (
                "hcaptcha_markup_in_inert_template",
                b"""<template><div class="h-captcha" data-sitekey="fake"></div></template>""",
            ),
        )
        for name, body in inert_examples:
            with self.subTest(name=name):
                result = monitor._classify(response(status=200, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertEqual(monitor._LOCAL.challenge_signals, ())
                self.assertEqual(monitor._LOCAL.challenge_vendors, ())

    def test_real_provider_sdk_script_remains_attribution_only_after_markup_filter(self):
        body = (
            b'<script src="https://js.hcaptcha.com/1/api.js"></script>'
            b"""<script>const sample = '<div class="h-captcha"></div>';</script>"""
        )
        result = monitor._classify(response(status=200, body=body))
        self.assertIsNone(result)
        self.assertEqual(monitor._LOCAL.challenge_confidence, 35)
        self.assertEqual(monitor._LOCAL.challenge_classification, "vendor_attribution")
        self.assertEqual(monitor._LOCAL.challenge_signals, ("sdk:hcaptcha.api",))
        self.assertEqual(monitor._LOCAL.challenge_vendors, ("hcaptcha",))


    def test_challenge_text_inside_non_rendered_markup_does_not_trigger_handoff(self):
        hidden_markers = (
            ("strong_marker_in_script", "<script>const sample = '請完成驗證';</script>".encode("utf-8")),
            ("strong_marker_in_style", "<style>.sample::after { content: '請完成驗證'; }</style>".encode("utf-8")),
            ("strong_marker_in_template", "<template><p>請完成驗證</p></template>".encode("utf-8")),
            ("strong_marker_in_comment", "<!-- 請完成驗證 -->".encode("utf-8")),
            ("weak_marker_in_script", b"<script>const sample = 'checking your browser';</script>"),
            ("vendor_marker_in_script", b"<script>const sample = 'px-captcha';</script>"),
            ("incapsula_marker_in_template", b"<template>Incapsula Incident ID</template>"),
            ("f5_rejection_in_comment", b"<!-- The requested URL was rejected. Your support ID is 123 -->"),
        )
        for name, body in hidden_markers:
            with self.subTest(name=name):
                result = monitor._classify(response(status=403, body=body))
                self.assertIsNone(result)
                self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                self.assertEqual(monitor._LOCAL.challenge_classification, "no_signal")
                self.assertNotIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_visible_challenge_text_still_triggers_when_hidden_examples_are_present(self):
        body = (
            b"<script>const sample = 'Please complete verification';</script>"
            + "<main><h1>請完成驗證</h1></main>".encode("utf-8")
        )
        result = monitor._classify(response(status=403, body=body))
        self.assertEqual(result, "網站出現人機驗證或安全挑戰")
        self.assertEqual(monitor._LOCAL.challenge_confidence, 90)
        self.assertIn("body:explicit", monitor._LOCAL.challenge_signals)

    def test_first_capture_batch_has_all_four_evidence_classes_and_zero_false_positives(self):
        fixture_path = (
            Path(__file__).parent
            / "fixtures"
            / "challenge_capture_batch_1.json"
        )
        captures = json.loads(fixture_path.read_text(encoding="utf-8"))
        self.assertEqual(
            {capture["capture_class"] for capture in captures},
            {"block", "attribution_only", "widget_present", "negative"},
        )
        self.assertEqual(len(captures), 5)

        negative_count = 0
        for capture in captures:
            with self.subTest(capture=capture["id"]):
                response_obj = response(
                    status=capture["status"],
                    headers=capture.get("headers", {}),
                    body=capture["body"].encode("utf-8"),
                )
                result = monitor._classify(response_obj)
                self.assertEqual(
                    monitor._LOCAL.challenge_classification,
                    capture["expected_classification"],
                )
                self.assertEqual(
                    monitor._LOCAL.challenge_confidence,
                    capture["expected_confidence"],
                )
                self.assertEqual(
                    result is not None,
                    capture["expected_handoff"],
                )
                for signal in capture.get("required_signals", []):
                    self.assertIn(signal, monitor._LOCAL.challenge_signals)
                for signal in capture.get("forbidden_signals", []):
                    self.assertNotIn(signal, monitor._LOCAL.challenge_signals)
                if capture["capture_class"] == "negative":
                    negative_count += 1
                    self.assertEqual(
                        monitor._LOCAL.challenge_classification,
                        "no_signal",
                    )
                    self.assertEqual(monitor._LOCAL.challenge_confidence, 0)
                    self.assertIsNone(result)

        self.assertEqual(negative_count, 2)

    def test_real_response_manifest_enforces_capture_contract_without_faking_coverage(self):
        manifest_path = Path(__file__).parent / "crawler_real_response_samples.json"
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        contract = manifest["sample_contract"]
        allowed_sources = set(contract["source_type_allowed"])
        allowed_classes = set(contract["capture_class_allowed"])
        required_fields = set(contract["required_fields"])

        self.assertEqual(
            allowed_classes,
            {"block", "attribution_only", "widget_present", "negative"},
        )
        self.assertEqual(
            allowed_sources,
            {"own_capture", "vendor_demo", "own_site", "public_site"},
        )
        self.assertEqual(len(required_fields), len(contract["required_fields"]))
        self.assertTrue({
            "id", "source_type", "capture_class", "expected_classification",
            "expected_handoff", "status", "headers", "body_excerpt",
            "body_sha256", "captured_at",
        }.issubset(required_fields))

        samples = manifest["samples"]
        self.assertIsInstance(samples, list)
        sample_ids = [sample["id"] for sample in samples]
        self.assertEqual(len(sample_ids), len(set(sample_ids)))

        for sample in samples:
            with self.subTest(sample=sample.get("id")):
                self.assertTrue(required_fields.issubset(sample))
                self.assertIn(sample["source_type"], allowed_sources)
                self.assertIn(sample["capture_class"], allowed_classes)
                self.assertIsInstance(sample["status"], int)
                self.assertGreaterEqual(sample["status"], 100)
                self.assertLessEqual(sample["status"], 599)
                self.assertIsInstance(sample["headers"], dict)
                self.assertIsInstance(sample["body_excerpt"], str)
                self.assertRegex(sample["body_sha256"], r"^[0-9a-f]{64}$")
                self.assertIsInstance(sample["expected_handoff"], bool)
                self.assertTrue(sample["id"].strip())
                self.assertTrue(sample["body_excerpt"].strip())
                self.assertTrue(sample["captured_at"].strip())

                if sample["capture_class"] == "block":
                    self.assertEqual(sample["source_type"], "own_capture")
                    self.assertTrue(sample["expected_handoff"])
                else:
                    self.assertFalse(sample["expected_handoff"])

        observed_classes = {sample["capture_class"] for sample in samples}
        if manifest["coverage_status"] == "complete":
            self.assertEqual(observed_classes, allowed_classes)
            self.assertTrue(any(
                sample["capture_class"] == "block"
                and sample["source_type"] == "own_capture"
                and sample["expected_handoff"]
                for sample in samples
            ))
        else:
            self.assertEqual(manifest["coverage_status"], "pending_real_captures")
            # Partial real captures are valid while evidence collection is in progress.
            # The manifest remains pending until all four classes are reviewed.

