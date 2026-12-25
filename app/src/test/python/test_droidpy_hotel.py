import importlib.machinery
import io
import json
import os
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import droidpy_hotel


class HotelManagedInstallerTests(unittest.TestCase):
    def setUp(self):
        droidpy_hotel._tried.clear()
        droidpy_hotel._failed_until.clear()

    def _make_launcher(self, home):
        launcher = Path(home) / ".droidpy_bin" / "pip"
        launcher.parent.mkdir(parents=True, exist_ok=True)
        launcher.write_text("#!/system/bin/sh\n", encoding="utf-8")
        launcher.chmod(0o755)
        return launcher

    def _environment(self, home):
        return {
            "HOME": home,
            "DROIDPY_BRIDGE_URL": "http://127.0.0.1:43127",
            "DROIDPY_PACKAGE_INSTALL_TOKEN": "scoped-test-token",
        }

    def _response(self, **values):
        payload = {
            "ok": True,
            "operationCompleted": True,
            "exitCode": 0,
            "stdout": "Successfully installed demo-package\n",
            "stderr": "",
        }
        payload.update(values)
        return io.BytesIO(json.dumps(payload).encode("utf-8"))

    def test_install_uses_scoped_background_endpoint_and_checks_real_exit_status(self):
        with tempfile.TemporaryDirectory() as home:
            self._make_launcher(home)
            with mock.patch.dict(os.environ, self._environment(home)):
                with mock.patch.object(droidpy_hotel.urllib.request, "urlopen", return_value=self._response()) as urlopen:
                    with mock.patch.object(droidpy_hotel.importlib, "invalidate_caches") as invalidate:
                        self.assertTrue(droidpy_hotel._install("demo-package"))

            request = urlopen.call_args.args[0]
            self.assertEqual(request.full_url, "http://127.0.0.1:43127/install-background")
            self.assertEqual(request.get_header("X-droidpy-package-token"), "scoped-test-token")
            self.assertEqual(json.loads(request.data), {"mode": "pip", "target": "demo-package"})
            self.assertEqual(urlopen.call_args.kwargs["timeout"], 660)
            invalidate.assert_called_once()

    def test_missing_managed_launcher_fails_without_request(self):
        with tempfile.TemporaryDirectory() as home:
            output = []
            with mock.patch.dict(os.environ, self._environment(home)):
                with mock.patch.object(droidpy_hotel.urllib.request, "urlopen") as urlopen:
                    with mock.patch("builtins.print", side_effect=lambda *a, **k: output.append(" ".join(map(str, a)))):
                        self.assertFalse(droidpy_hotel._install("demo-package"))

            urlopen.assert_not_called()
            self.assertTrue(any("找不到可執行的 DroidPy pip 啟動器" in line for line in output))

    def test_bridge_install_failure_keeps_exit_status_and_error(self):
        with tempfile.TemporaryDirectory() as home:
            self._make_launcher(home)
            output = []
            failed = self._response(
                ok=False, exitCode=23, stdout="", stderr="resolver failed"
            )
            with mock.patch.dict(os.environ, self._environment(home)):
                with mock.patch.object(droidpy_hotel.urllib.request, "urlopen", return_value=failed):
                    with mock.patch("builtins.print", side_effect=lambda *a, **k: output.append(" ".join(map(str, a)))):
                        self.assertFalse(droidpy_hotel._install("demo-package"))

            self.assertTrue(any("exit=23" in line and "resolver failed" in line for line in output))

    def test_background_install_timeout_is_reported(self):
        with tempfile.TemporaryDirectory() as home:
            self._make_launcher(home)
            output = []
            with mock.patch.dict(os.environ, self._environment(home)):
                with mock.patch.object(droidpy_hotel.urllib.request, "urlopen", side_effect=TimeoutError("network stalled")):
                    with mock.patch("builtins.print", side_effect=lambda *a, **k: output.append(" ".join(map(str, a)))):
                        self.assertFalse(droidpy_hotel._install("demo-package"))

            self.assertTrue(any("背景安裝逾時" in line and "network stalled" in line for line in output))

    def test_non_loopback_bridge_url_is_rejected(self):
        with tempfile.TemporaryDirectory() as home:
            self._make_launcher(home)
            env = self._environment(home)
            env["DROIDPY_BRIDGE_URL"] = "http://example.com:43127"
            with mock.patch.dict(os.environ, env):
                with mock.patch.object(droidpy_hotel.urllib.request, "urlopen") as urlopen:
                    self.assertFalse(droidpy_hotel._install("demo-package"))
            urlopen.assert_not_called()

    def test_failed_import_retries_after_cooldown_and_requires_import_spec(self):
        finder = droidpy_hotel._HotelFinder()
        installed_spec = importlib.machinery.ModuleSpec("hotel_retry_probe", loader=None)
        installed_finder = mock.Mock()
        installed_finder.find_spec.return_value = installed_spec
        with mock.patch.dict(os.environ, {"DROIDPY_HOTEL": "1"}):
            with mock.patch.dict(droidpy_hotel.sys.modules):
                droidpy_hotel.sys.modules.pop("pip", None)
                droidpy_hotel.sys.modules.pop("_distutils_hack", None)
                with mock.patch.object(droidpy_hotel.sys, "meta_path", [finder, installed_finder]):
                    with mock.patch.object(droidpy_hotel, "_install", side_effect=[False, True]) as install:
                        with mock.patch.object(droidpy_hotel.time, "monotonic", side_effect=[100.0, 100.0, 110.0, 131.0]):
                            self.assertIsNone(finder.find_spec("hotel_retry_probe"))
                            self.assertIsNone(finder.find_spec("hotel_retry_probe"))
                            self.assertIs(installed_spec, finder.find_spec("hotel_retry_probe"))

        self.assertEqual(install.call_count, 2)
        self.assertIn("hotel_retry_probe", droidpy_hotel._tried)
        self.assertNotIn("hotel_retry_probe", droidpy_hotel._failed_until)

    def test_successful_pip_but_missing_module_spec_is_not_cached_as_success(self):
        finder = droidpy_hotel._HotelFinder()
        with mock.patch.dict(os.environ, {"DROIDPY_HOTEL": "1"}):
            with mock.patch.dict(droidpy_hotel.sys.modules):
                droidpy_hotel.sys.modules.pop("pip", None)
                droidpy_hotel.sys.modules.pop("_distutils_hack", None)
                with mock.patch.object(droidpy_hotel.sys, "meta_path", [finder]):
                    with mock.patch.object(droidpy_hotel, "_install", return_value=True):
                        with mock.patch.object(droidpy_hotel.time, "monotonic", side_effect=[200.0, 200.0]):
                            self.assertIsNone(finder.find_spec("module_still_missing"))

        self.assertNotIn("module_still_missing", droidpy_hotel._tried)
        self.assertIn("module_still_missing", droidpy_hotel._failed_until)


if __name__ == "__main__":
    unittest.main()
