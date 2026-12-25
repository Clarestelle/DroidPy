import importlib
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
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

    def test_install_uses_managed_pip_wrapper(self):
        with tempfile.TemporaryDirectory() as home:
            launcher = self._make_launcher(home)
            completed = SimpleNamespace(
                returncode=0, stdout="Successfully installed demo-package\n", stderr=""
            )
            with mock.patch.dict(os.environ, {"HOME": home}):
                with mock.patch.object(droidpy_hotel.subprocess, "run", return_value=completed) as run:
                    with mock.patch.object(droidpy_hotel.importlib, "invalidate_caches") as invalidate:
                        self.assertTrue(droidpy_hotel._install("demo-package"))

            self.assertEqual(run.call_args.args[0], [
                str(launcher), "install", "--no-cache-dir", "--prefer-binary", "demo-package"
            ])
            self.assertEqual(run.call_args.kwargs["timeout"], 600)
            invalidate.assert_called_once()

    def test_missing_managed_launcher_fails_without_bare_pip_fallback(self):
        with tempfile.TemporaryDirectory() as home:
            output = []
            with mock.patch.dict(os.environ, {"HOME": home}):
                with mock.patch.object(droidpy_hotel.subprocess, "run") as run:
                    with mock.patch("builtins.print", side_effect=lambda *a, **k: output.append(" ".join(map(str, a)))):
                        self.assertFalse(droidpy_hotel._install("demo-package"))

            run.assert_not_called()
            self.assertTrue(any("找不到可執行的 DroidPy pip 啟動器" in line for line in output))

    def test_pip_failure_keeps_stderr_and_exit_status(self):
        with tempfile.TemporaryDirectory() as home:
            self._make_launcher(home)
            failed = SimpleNamespace(returncode=23, stdout="stdout detail", stderr="resolver failed")
            output = []
            with mock.patch.dict(os.environ, {"HOME": home}):
                with mock.patch.object(droidpy_hotel.subprocess, "run", return_value=failed):
                    with mock.patch("builtins.print", side_effect=lambda *a, **k: output.append(" ".join(map(str, a)))):
                        self.assertFalse(droidpy_hotel._install("demo-package"))

            self.assertTrue(any("exit=23" in line and "resolver failed" in line for line in output))

    def test_timeout_is_reported_as_failure(self):
        with tempfile.TemporaryDirectory() as home:
            self._make_launcher(home)
            timeout = subprocess.TimeoutExpired(["pip"], 600, stderr="network stalled")
            output = []
            with mock.patch.dict(os.environ, {"HOME": home}):
                with mock.patch.object(droidpy_hotel.subprocess, "run", side_effect=timeout):
                    with mock.patch("builtins.print", side_effect=lambda *a, **k: output.append(" ".join(map(str, a)))):
                        self.assertFalse(droidpy_hotel._install("demo-package"))

            self.assertTrue(any("安裝逾時" in line and "network stalled" in line for line in output))

    def test_failed_import_retries_after_cooldown_not_on_every_import(self):
        finder = droidpy_hotel._HotelFinder()
        # 測試 finder 行為時隔離測試執行器可能預先載入的 pip 模組。
        with mock.patch.dict(os.environ, {"DROIDPY_HOTEL": "1"}):
            with mock.patch.dict(sys.modules):
                sys.modules.pop("pip", None)
                sys.modules.pop("_distutils_hack", None)
                with mock.patch.object(droidpy_hotel, "_install", side_effect=[False, True]) as install:
                    with mock.patch.object(droidpy_hotel.time, "monotonic", side_effect=[100.0, 100.0, 110.0, 131.0]):
                        self.assertIsNone(finder.find_spec("hotel_retry_probe"))
                        self.assertIsNone(finder.find_spec("hotel_retry_probe"))
                        self.assertIsNone(finder.find_spec("hotel_retry_probe"))

            self.assertEqual(install.call_count, 2)
            self.assertIn("hotel_retry_probe", droidpy_hotel._tried)
            self.assertNotIn("hotel_retry_probe", droidpy_hotel._failed_until)


if __name__ == "__main__":
    unittest.main()
