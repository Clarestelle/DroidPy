from __future__ import annotations

import io
import json
import struct
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

import droidpy_native


def make_elf64_aarch64(*, machine: int = droidpy_native.EM_AARCH64, elf_type: int = droidpy_native.ET_DYN) -> bytes:
    """Build a tiny ELF64 fixture with PT_LOAD, PT_DYNAMIC and DT_NEEDED."""
    data = bytearray(0x400)
    ident = b"\x7fELF" + bytes((2, 1, 1)) + bytes(9)
    header = struct.pack(
        "<16sHHIQQQIHHHHHH", ident, elf_type, machine, 1, 0, 64, 0, 0,
        64, 56, 2, 0, 0, 0,
    )
    data[:len(header)] = header
    load = struct.pack("<IIQQQQQQ", droidpy_native.PT_LOAD, 4, 0x100, 0x1000, 0, 0x300, 0x300, 0x1000)
    dynamic = struct.pack("<IIQQQQQQ", droidpy_native.PT_DYNAMIC, 4, 0x180, 0x1080, 0, 0x60, 0x60, 8)
    data[64:120] = load
    data[120:176] = dynamic
    strings = b"\0libc.so\0libandroid-support.so\0libsample.so\0"
    data[0x240:0x240 + len(strings)] = strings
    tags = [
        (droidpy_native.DT_STRTAB, 0x1140),
        (droidpy_native.DT_STRSZ, len(strings)),
        (droidpy_native.DT_NEEDED, 1),
        (droidpy_native.DT_NEEDED, 9),
        (droidpy_native.DT_SONAME, 31),
        (droidpy_native.DT_NULL, 0),
    ]
    for index, pair in enumerate(tags):
        struct.pack_into("<qQ", data, 0x180 + index * 16, *pair)
    return bytes(data)


class NativeElfInspectionTests(unittest.TestCase):
    def write_fixture(self, payload: bytes) -> Path:
        temp = tempfile.NamedTemporaryFile(delete=False, suffix=".so")
        temp.write(payload)
        temp.close()
        self.addCleanup(Path(temp.name).unlink, missing_ok=True)
        return Path(temp.name)

    def test_reads_aarch64_shared_library_and_dynamic_dependencies(self):
        path = self.write_fixture(make_elf64_aarch64())
        info = droidpy_native.read_elf(path)
        self.assertEqual(info.bits, 64)
        self.assertEqual(info.machine, droidpy_native.EM_AARCH64)
        self.assertEqual(info.elf_type, droidpy_native.ET_DYN)
        self.assertEqual(info.needed, ("libc.so", "libandroid-support.so"))
        self.assertEqual(info.soname, "libsample.so")

    def test_rejects_non_elf_file(self):
        path = self.write_fixture(b"not an ELF shared library")
        with self.assertRaisesRegex(ValueError, "不是 ELF"):
            droidpy_native.read_elf(path)

    def test_detects_wrong_cpu_abi(self):
        path = self.write_fixture(make_elf64_aarch64(machine=droidpy_native.EM_X86_64))
        with mock.patch.object(droidpy_native, "expected_machine", return_value=droidpy_native.EM_AARCH64):
            _info, warnings = droidpy_native.inspect_library(path)
        self.assertTrue(any("CPU ABI 不符" in warning for warning in warnings))

    def test_detects_non_shared_elf_object(self):
        path = self.write_fixture(make_elf64_aarch64(elf_type=2))
        with mock.patch.object(droidpy_native, "expected_machine", return_value=droidpy_native.EM_AARCH64):
            _info, warnings = droidpy_native.inspect_library(path)
        self.assertTrue(any("不是 ET_DYN" in warning for warning in warnings))

    def test_python_extension_mode_checks_interpreter_abi_suffix(self):
        path = self.write_fixture(make_elf64_aarch64())
        with mock.patch.object(droidpy_native, "expected_machine", return_value=droidpy_native.EM_AARCH64):
            with mock.patch.object(droidpy_native.importlib.machinery, "EXTENSION_SUFFIXES", [".cpython-test.so"]):
                _info, warnings = droidpy_native.inspect_library(path, python_extension=True)
        self.assertTrue(any("Python 的擴充模組 ABI 後綴" in warning for warning in warnings))

    def test_doctor_does_not_require_compiler_toolchains(self):
        output = io.StringIO()
        with redirect_stdout(output):
            self.assertEqual(droidpy_native.doctor(), 0)
        self.assertIn("Python SOABI", output.getvalue())
        self.assertIn(f"Python PREFIX：{sys.prefix}", output.getvalue())
        self.assertNotIn("Termux PREFIX", output.getvalue())
        self.assertIn("不要求裝置端編譯工具", output.getvalue())
        self.assertNotIn("clang:", output.getvalue())



class PipInstallWithoutToolchainTests(unittest.TestCase):
    def test_official_requirement_accepts_extras_and_version_constraints(self):
        self.assertEqual(
            droidpy_native._parse_official_pip_install_arguments(["httpx[socks]>=0.27"]),
            ("install", "httpx[socks]>=0.27", False),
        )

    def test_official_provider_streams_terminal_install_through_local_bridge(self):
        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def __iter__(self):
                return iter([
                    json.dumps({"type": "stdout", "data": "Collecting sample-package\n"}).encode("utf-8") + b"\n",
                    json.dumps({"type": "stderr", "data": "warning\n"}).encode("utf-8") + b"\n",
                    json.dumps({"type": "done", "exitCode": 0}).encode("utf-8") + b"\n",
                ])

        def fake_urlopen(request, timeout):
            captured["url"] = request.full_url
            captured["token"] = request.get_header("X-droidpy-token")
            captured["timeout"] = timeout
            captured["body"] = json.loads(request.data.decode("utf-8"))
            return FakeResponse()

        stdout = io.StringIO()
        stderr = io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            status = droidpy_native.pip_install_without_toolchain(
                ["--upgrade", "--prefer-binary", "sample-package>=1.2"],
                environ={
                    "DROIDPY_PYTHON_PROVIDER": "official-jni",
                    "DROIDPY_BRIDGE_URL": "http://127.0.0.1:8767",
                    "DROIDPY_BRIDGE_TOKEN": "test-token",
                },
                urlopen=fake_urlopen,
            )

        self.assertEqual(status, 0)
        self.assertEqual(captured["url"], "http://127.0.0.1:8767/official-pip-stream")
        self.assertEqual(captured["token"], "test-token")
        self.assertEqual(captured["body"], {
            "operation": "upgrade",
            "package": "sample-package>=1.2",
            "trustedHost": False,
            "preferBinary": True,
        })
        self.assertIn("Collecting sample-package", stdout.getvalue())
        self.assertIn("warning", stderr.getvalue())

    def test_termux_provider_streams_terminal_install_through_termux_transaction(self):
        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def __iter__(self):
                return iter([
                    json.dumps({"type": "stdout", "data": "Staging sample-package\\n"}).encode("utf-8") + b"\\n",
                    json.dumps({"type": "done", "exitCode": 0}).encode("utf-8") + b"\\n",
                ])

        def fake_urlopen(request, timeout):
            captured["url"] = request.full_url
            captured["token"] = request.get_header("X-droidpy-token")
            captured["body"] = json.loads(request.data.decode("utf-8"))
            return FakeResponse()

        stdout = io.StringIO()
        with redirect_stdout(stdout):
            status = droidpy_native.pip_install_without_toolchain(
                ["--upgrade", "--prefer-binary", "sample-package>=1.2"],
                environ={
                    "DROIDPY_PYTHON_PROVIDER": "termux",
                    "DROIDPY_BRIDGE_URL": "http://127.0.0.1:8767",
                    "DROIDPY_BRIDGE_TOKEN": "termux-test-token",
                },
                urlopen=fake_urlopen,
            )

        self.assertEqual(status, 0)
        self.assertEqual(captured["url"], "http://127.0.0.1:8767/termux-pip-stream")
        self.assertEqual(captured["token"], "termux-test-token")
        self.assertEqual(captured["body"], {
            "operation": "upgrade",
            "package": "sample-package>=1.2",
            "trustedHost": False,
            "preferBinary": True,
        })
        self.assertIn("Staging sample-package", stdout.getvalue())

    def test_termux_uninstall_requires_explicit_yes_before_network(self):
        calls = []
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            status = droidpy_native.pip_operation_without_toolchain(
                ["uninstall", "sample-package"],
                environ={
                    "DROIDPY_PYTHON_PROVIDER": "termux",
                    "DROIDPY_BRIDGE_URL": "http://127.0.0.1:8767",
                    "DROIDPY_BRIDGE_TOKEN": "termux-test-token",
                },
                urlopen=lambda *_args, **_kwargs: calls.append(True),
            )
        self.assertEqual(status, 2)
        self.assertEqual(calls, [])
        self.assertIn("pip uninstall -y", output.getvalue())

    def test_termux_uninstall_is_forwarded_to_termux_transaction(self):
        captured = {}

        class FakeResponse:
            def __enter__(self):
                return self

            def __exit__(self, *_args):
                return False

            def __iter__(self):
                return iter([
                    json.dumps({"type": "stdout", "data": "Uninstalled sample-package\\n"}).encode("utf-8") + b"\\n",
                    json.dumps({"type": "done", "exitCode": 0}).encode("utf-8") + b"\\n",
                ])

        def fake_urlopen(request, timeout):
            captured["url"] = request.full_url
            captured["body"] = json.loads(request.data.decode("utf-8"))
            return FakeResponse()

        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_operation_without_toolchain(
                ["uninstall", "-y", "sample-package"],
                environ={
                    "DROIDPY_PYTHON_PROVIDER": "termux",
                    "DROIDPY_BRIDGE_URL": "http://127.0.0.1:8767",
                    "DROIDPY_BRIDGE_TOKEN": "termux-test-token",
                },
                urlopen=fake_urlopen,
            )

        self.assertEqual(status, 0)
        self.assertEqual(captured["url"], "http://127.0.0.1:8767/termux-pip-stream")
        self.assertEqual(captured["body"], {
            "operation": "uninstall",
            "package": "sample-package",
            "trustedHost": False,
            "preferBinary": False,
        })

    def test_termux_provider_never_falls_back_when_bridge_is_missing(self):
        calls = []
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            status = droidpy_native.pip_install_without_toolchain(
                ["sample-package"],
                run_command=lambda command: calls.append(command) or (0, ""),
                environ={"DROIDPY_PYTHON_PROVIDER": "termux"},
            )
        self.assertEqual(status, 1)
        self.assertEqual(calls, [])
        self.assertIn("未執行直接 pip 操作", output.getvalue())

    def test_official_provider_never_falls_back_when_bridge_is_missing(self):
        calls = []
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            status = droidpy_native.pip_install_without_toolchain(
                ["sample-package"],
                run_command=lambda command: calls.append(command) or (0, ""),
                environ={"DROIDPY_PYTHON_PROVIDER": "official-jni"},
            )
        self.assertEqual(status, 1)
        self.assertEqual(calls, [])
        self.assertIn("未執行直接 pip 操作", output.getvalue())

    def test_official_provider_rejects_unsupported_pip_flags_before_network(self):
        calls = []
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            status = droidpy_native.pip_install_without_toolchain(
                ["--requirement", "requirements.txt"],
                environ={
                    "DROIDPY_PYTHON_PROVIDER": "official-jni",
                    "DROIDPY_BRIDGE_URL": "http://127.0.0.1:8767",
                    "DROIDPY_BRIDGE_TOKEN": "test-token",
                },
                urlopen=lambda *_args, **_kwargs: calls.append(True),
            )
        self.assertEqual(status, 2)
        self.assertEqual(calls, [])

    def test_official_provider_rejects_non_loopback_bridge_url(self):
        calls = []
        output = io.StringIO()
        with redirect_stdout(output), redirect_stderr(output):
            status = droidpy_native.pip_install_without_toolchain(
                ["sample-package"],
                environ={
                    "DROIDPY_PYTHON_PROVIDER": "official-jni",
                    "DROIDPY_BRIDGE_URL": "http://example.com:8767",
                    "DROIDPY_BRIDGE_TOKEN": "test-token",
                },
                urlopen=lambda *_args, **_kwargs: calls.append(True),
            )
        self.assertEqual(status, 1)
        self.assertEqual(calls, [])

    def test_successful_pip_install_runs_once(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 0, "Successfully installed sample-package\n"

        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_without_toolchain(
                ["--prefer-binary", "sample-package"],
                run_command=run_command,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 1)
        self.assertEqual(calls[0], [
            sys.executable, "-m", "pip", "install", "--prefer-binary", "sample-package"
        ])

    def test_missing_clang_reports_limit_without_installing_toolchain_or_retrying(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "error: command 'clang' failed: No such file or directory\n"

        output = io.StringIO()
        with redirect_stdout(output):
            with redirect_stderr(output):
                status = droidpy_native.pip_install_without_toolchain(
                    ["sample-package"],
                    run_command=run_command,
                )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        self.assertIn("DroidPy 不會自動安裝", output.getvalue())
        self.assertIn("Android wheel", output.getvalue())

    def test_missing_rust_compiler_does_not_install_rust_or_retry(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "error: can't find Rust compiler\n"

        output = io.StringIO()
        with redirect_stdout(output):
            with redirect_stderr(output):
                status = droidpy_native.pip_install_without_toolchain(
                    ["sample-rust-package"],
                    run_command=run_command,
                )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        self.assertIn("C/C++／Rust", output.getvalue())

    def test_absolute_compiler_path_missing_does_not_retry(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, (
                "FileNotFoundError: [Errno 2] No such file or directory: "
                "'/data/user/0/org.droidpy/files/usr/bin/clang'\n"
            )

        output = io.StringIO()
        with redirect_stdout(output):
            with redirect_stderr(output):
                status = droidpy_native.pip_install_without_toolchain(
                    ["sample-package"],
                    run_command=run_command,
                )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        self.assertIn("DroidPy 不會自動安裝", output.getvalue())

    def test_network_failure_is_returned_without_toolchain_message(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "Temporary failure in name resolution\n"

        output = io.StringIO()
        with redirect_stdout(output):
            with redirect_stderr(output):
                status = droidpy_native.pip_install_without_toolchain(
                    ["sample-package"],
                    run_command=run_command,
                )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        self.assertNotIn("DroidPy 不會自動安裝", output.getvalue())

    def test_missing_system_header_is_not_misreported_as_missing_compiler(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "fatal error: sample_dependency.h: No such file or directory\n"

        output = io.StringIO()
        with redirect_stdout(output):
            with redirect_stderr(output):
                status = droidpy_native.pip_install_without_toolchain(
                    ["sample-package"],
                    run_command=run_command,
                )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        self.assertNotIn("DroidPy 不會自動安裝", output.getvalue())

    def test_pip_process_start_failure_is_reported(self):
        def run_command(_command):
            raise FileNotFoundError("python executable missing")

        with redirect_stderr(io.StringIO()):
            status = droidpy_native.pip_install_without_toolchain(
                ["sample-package"],
                run_command=run_command,
            )

        self.assertEqual(status, 127)


class AptPackageManifestTests(unittest.TestCase):
    def test_records_package_files_and_removes_only_unshared_paths(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            prefix = root / "prefix"
            payload = root / "payload"
            (prefix / "bin").mkdir(parents=True)
            (payload / "bin").mkdir(parents=True)
            (prefix / "bin" / "owned-tool").write_text("owned")
            (prefix / "bin" / "shared-tool").write_text("shared")
            (prefix / "bin" / "owned-link").symlink_to("owned-tool")
            (payload / "bin" / "owned-tool").write_text("owned")
            (payload / "bin" / "shared-tool").write_text("shared")
            (payload / "bin" / "owned-link").symlink_to("owned-tool")
            info = prefix / "var/lib/dpkg/info"
            info.mkdir(parents=True)
            (info / "another-package.list").write_text("bin/shared-tool\n")
            completed = __import__("subprocess").CompletedProcess(
                args=[], returncode=0, stdout="sample-package\n", stderr=""
            )
            with mock.patch.object(droidpy_native.subprocess, "run", return_value=completed):
                self.assertEqual(
                    droidpy_native.record_apt_manifest(root / "sample.deb", payload, prefix), 0
                )
            self.assertEqual(droidpy_native.remove_apt_manifest("sample-package", prefix), 0)
            self.assertFalse((prefix / "bin/owned-tool").exists())
            self.assertFalse((prefix / "bin/owned-link").is_symlink())
            self.assertEqual((prefix / "bin/shared-tool").read_text(), "shared")
            self.assertFalse((info / "sample-package.list").exists())

    def test_refuses_legacy_package_without_manifest(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory)
            (prefix / "bin").mkdir()
            protected = prefix / "bin/unknown-owned-file"
            protected.write_text("keep")
            self.assertEqual(droidpy_native.remove_apt_manifest("legacy-package", prefix), 2)
            self.assertTrue(protected.exists())

    def test_refuses_manifest_path_traversal(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory)
            info = prefix / "var/lib/dpkg/info"
            info.mkdir(parents=True)
            (info / "bad-package.list").write_text("../outside\n")
            self.assertEqual(droidpy_native.remove_apt_manifest("bad-package", prefix), 2)


if __name__ == "__main__":
    unittest.main()
