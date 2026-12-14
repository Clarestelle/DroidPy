from __future__ import annotations

import io
import struct
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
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

    def test_toolchain_prepare_uses_system_shell_for_pkg_wrapper(self):
        completed = __import__("subprocess").CompletedProcess(args=[], returncode=0)
        with mock.patch.object(droidpy_native.shutil, "which", return_value="/private/.droidpy_bin/pkg"):
            with mock.patch.object(droidpy_native.subprocess, "run", side_effect=[completed, completed]) as run:
                self.assertEqual(droidpy_native.prepare("rust"), 0)
        self.assertEqual(run.call_args_list[0].args[0], ["/system/bin/sh", "/private/.droidpy_bin/pkg", "update", "-y"])
        self.assertEqual(run.call_args_list[1].args[0][:5], ["/system/bin/sh", "/private/.droidpy_bin/pkg", "install", "-y", "rust"])

    def test_toolchain_prepare_dry_run_does_not_execute_pkg(self):
        with mock.patch.object(droidpy_native.shutil, "which", return_value="/usr/bin/pkg"):
            with mock.patch.object(droidpy_native.subprocess, "run") as run:
                self.assertEqual(droidpy_native.prepare("rust", dry_run=True), 0)
                run.assert_not_called()



class ManagedPipInstallTests(unittest.TestCase):
    def test_missing_clang_prepares_managed_toolchain_and_retries_once(self):
        calls = []
        responses = [
            (1, "error: command 'clang' failed: No such file or directory\n"),
            (0, "Successfully built and installed sample-package\n"),
        ]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["--prefer-binary", "sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        self.assertEqual(calls[0], [
            sys.executable, "-m", "pip", "install", "--prefer-binary", "sample-package"
        ])
        self.assertEqual(calls[1], calls[0])
        prepare.assert_called_once_with()

    def test_target_prefixed_android_clang_missing_triggers_managed_toolchain(self):
        calls = []
        responses = [
            (1, "error: command 'aarch64-linux-android-clang' failed: No such file or directory\n"),
            (0, "Successfully built sample-package\n"),
        ]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        prepare.assert_called_once_with()

    def test_cmake_missing_compiler_diagnostic_triggers_managed_toolchain(self):
        calls = []
        responses = [
            (1, "CMake Error: The CMAKE_C_COMPILER: clang is not a full path to an existing compiler tool.\n"),
            (0, "Successfully built sample-package\n"),
        ]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        prepare.assert_called_once_with()

    def test_missing_linker_executable_triggers_managed_toolchain(self):
        calls = []
        responses = [
            (1, "error: linker 'aarch64-linux-android-clang' not found\n"),
            (0, "Successfully built sample-package\n"),
        ]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        prepare.assert_called_once_with()


    def test_absolute_android_compiler_path_missing_triggers_managed_toolchain(self):
        calls = []
        responses = [
            (1, "FileNotFoundError: [Errno 2] No such file or directory: '/data/user/0/org.droidpy/files/usr/bin/aarch64-linux-android-clang'\\n"),
            (0, "Successfully built sample-package\\n"),
        ]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        prepare.assert_called_once_with()

    def test_absolute_compiler_command_path_missing_triggers_managed_toolchain(self):
        calls = []
        responses = [
            (1, "error: command '/data/user/0/org.droidpy/files/usr/bin/clang' failed: No such file or directory\\n"),
            (0, "Successfully built sample-package\\n"),
        ]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        prepare.assert_called_once_with()

    def test_missing_rust_compiler_also_triggers_managed_toolchain(self):
        calls = []
        responses = [(1, "error: can't find Rust compiler\n"), (0, "installed\n")]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-rust-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 2)
        prepare.assert_called_once_with()

    def test_network_failure_does_not_install_compilers_or_retry(self):
        calls = []
        responses = [(1, "Temporary failure in name resolution\n")]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        prepare.assert_not_called()

    def test_unrelated_missing_header_does_not_trigger_toolchain_install(self):
        calls = []
        responses = [(1, "fatal error: sample_dependency.h: No such file or directory\n")]

        def run_command(command):
            calls.append(command)
            return responses.pop(0)

        prepare = mock.Mock(return_value=0)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)
        prepare.assert_not_called()

    def test_toolchain_install_failure_does_not_retry_pip(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "rustc: command not found\n"

        prepare = mock.Mock(return_value=23)
        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
                prepare_toolchain=prepare,
            )

        self.assertEqual(status, 23)
        self.assertEqual(len(calls), 1)
        prepare.assert_called_once_with()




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
