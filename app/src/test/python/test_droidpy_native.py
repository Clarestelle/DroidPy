from __future__ import annotations

import io
import os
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
        self.assertIn("由 DroidPy 自動配置工具", output.getvalue())
        self.assertNotIn("clang:", output.getvalue())



class PipInstallWithManagedToolchainTests(unittest.TestCase):
    def _create_pkg_launcher(self, home: str) -> Path:
        launcher = Path(home) / ".droidpy_bin" / "pkg"
        launcher.parent.mkdir(parents=True)
        launcher.write_text("#!/system/bin/sh\n", encoding="utf-8")
        return launcher

    def test_successful_pip_install_runs_once(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 0, "Successfully installed sample-package\n"

        with redirect_stdout(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["--prefer-binary", "sample-package"],
                run_command=run_command,
            )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 1)
        self.assertEqual(calls[0], [
            sys.executable, "-m", "pip", "install", "--prefer-binary", "sample-package"
        ])

    def test_missing_clang_installs_managed_compiler_then_retries_pip(self):
        calls = []

        def run_command(command):
            calls.append(command)
            if len(calls) == 1:
                return 1, "error: command 'clang' failed: No such file or directory\n"
            if len(calls) == 2:
                return 0, "clang installed\n"
            return 0, "Successfully installed sample-package\n"

        with tempfile.TemporaryDirectory() as home:
            launcher = self._create_pkg_launcher(home)
            output = io.StringIO()
            with mock.patch.dict(os.environ, {"HOME": home}):
                with redirect_stdout(output), redirect_stderr(output):
                    status = droidpy_native.pip_install_with_managed_toolchain(
                        ["sample-package"],
                        run_command=run_command,
                    )

        self.assertEqual(status, 0)
        self.assertEqual(len(calls), 3)
        self.assertEqual(calls[1], [
            "/system/bin/sh", str(launcher), "install", "-y", "clang"
        ])
        self.assertEqual(calls[2], calls[0])
        self.assertIn("自動準備原生建置依賴", output.getvalue())
        self.assertIn("重新執行 pip install", output.getvalue())

    def test_missing_rust_compiler_installs_rust_then_retries(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return (1, "error: can't find Rust compiler\n") if len(calls) == 1 else (0, "ok\n")

        with tempfile.TemporaryDirectory() as home:
            launcher = self._create_pkg_launcher(home)
            with mock.patch.dict(os.environ, {"HOME": home}):
                with redirect_stderr(io.StringIO()):
                    status = droidpy_native.pip_install_with_managed_toolchain(
                        ["sample-rust-package"],
                        run_command=run_command,
                    )

        self.assertEqual(status, 0)
        self.assertEqual(calls[1], [
            "/system/bin/sh", str(launcher), "install", "-y", "rust"
        ])
        self.assertEqual(calls[2], calls[0])

    def test_absolute_compiler_path_missing_installs_clang(self):
        calls = []

        def run_command(command):
            calls.append(command)
            if len(calls) == 1:
                return 1, "FileNotFoundError: No such file or directory: '/data/usr/bin/clang'\n"
            return 0, "ok\n"

        with tempfile.TemporaryDirectory() as home:
            launcher = self._create_pkg_launcher(home)
            with mock.patch.dict(os.environ, {"HOME": home}):
                with redirect_stderr(io.StringIO()):
                    status = droidpy_native.pip_install_with_managed_toolchain(
                        ["sample-package"],
                        run_command=run_command,
                    )

        self.assertEqual(status, 0)
        self.assertEqual(calls[1], [
            "/system/bin/sh", str(launcher), "install", "-y", "clang"
        ])

    def test_missing_known_native_header_installs_matching_termux_package(self):
        calls = []

        def run_command(command):
            calls.append(command)
            if len(calls) == 1:
                return 1, "fatal error: ffi.h: No such file or directory\n"
            return 0, "ok\n"

        with tempfile.TemporaryDirectory() as home:
            launcher = self._create_pkg_launcher(home)
            with mock.patch.dict(os.environ, {"HOME": home}):
                with redirect_stderr(io.StringIO()):
                    status = droidpy_native.pip_install_with_managed_toolchain(
                        ["cffi"],
                        run_command=run_command,
                    )

        self.assertEqual(status, 0)
        self.assertEqual(calls[1], [
            "/system/bin/sh", str(launcher), "install", "-y", "libffi"
        ])
        self.assertEqual(calls[2], calls[0])

    def test_maps_multiple_missing_build_dependencies_without_duplicates(self):
        output = (
            "error: command 'clang' failed: No such file or directory\n"
            "error: can't find Rust compiler\n"
            "fatal error: ffi.h: No such file or directory\n"
            "cannot find -lssl\n"
        )
        self.assertEqual(
            droidpy_native._native_build_packages_for_output(output),
            ["clang", "rust", "openssl", "libffi"],
        )

    def test_maps_lld_missing_native_libraries(self):
        output = (
            "ld.lld: error: unable to find library -lssl\n"
            "ld.lld: error: unable to find library -lffi\n"
        )
        self.assertEqual(
            droidpy_native._native_build_packages_for_output(output),
            ["openssl", "libffi"],
        )

    def test_network_failure_does_not_install_native_tools(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "Temporary failure in name resolution\n"

        with redirect_stderr(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
            )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)

    def test_unrecognized_missing_header_does_not_guess_a_package(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "fatal error: sample_dependency.h: No such file or directory\n"

        with redirect_stderr(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
                ["sample-package"],
                run_command=run_command,
            )

        self.assertEqual(status, 1)
        self.assertEqual(len(calls), 1)

    def test_toolchain_install_failure_does_not_retry_pip(self):
        calls = []

        def run_command(command):
            calls.append(command)
            if len(calls) == 1:
                return 1, "error: command 'clang' failed: No such file or directory\n"
            return 100, "Unable to locate package clang\n"

        with tempfile.TemporaryDirectory() as home:
            self._create_pkg_launcher(home)
            with mock.patch.dict(os.environ, {"HOME": home}):
                with redirect_stderr(io.StringIO()):
                    status = droidpy_native.pip_install_with_managed_toolchain(
                        ["sample-package"],
                        run_command=run_command,
                    )

        self.assertEqual(status, 100)
        self.assertEqual(len(calls), 2)

    def test_missing_internal_pkg_launcher_does_not_retry_pip(self):
        calls = []

        def run_command(command):
            calls.append(command)
            return 1, "error: command 'clang' failed: No such file or directory\n"

        with tempfile.TemporaryDirectory() as home:
            with mock.patch.dict(os.environ, {"HOME": home}):
                output = io.StringIO()
                with redirect_stderr(output):
                    status = droidpy_native.pip_install_with_managed_toolchain(
                        ["sample-package"],
                        run_command=run_command,
                    )

        self.assertEqual(status, 127)
        self.assertEqual(len(calls), 1)
        self.assertIn("內部套件管理器", output.getvalue())

    def test_pip_process_start_failure_is_reported(self):
        def run_command(_command):
            raise FileNotFoundError("python executable missing")

        with redirect_stderr(io.StringIO()):
            status = droidpy_native.pip_install_with_managed_toolchain(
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

    def test_preflights_all_owned_paths_before_deleting_any_file(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory)
            info = prefix / "var/lib/dpkg/info"
            info.mkdir(parents=True)
            safe_file = prefix / "bin/keep-until-preflight-passes"
            safe_file.parent.mkdir(parents=True)
            safe_file.write_text("must remain")
            outside_file = prefix.parent / (prefix.name + "-outside")
            outside_file.write_text("outside")
            self.addCleanup(outside_file.unlink, missing_ok=True)
            (info / "bad-package.list").write_text(
                "bin/keep-until-preflight-passes\n../" + outside_file.name + "\n"
            )

            output = io.StringIO()
            with redirect_stderr(output):
                status = droidpy_native.remove_apt_manifest("bad-package", prefix)

            self.assertEqual(status, 2)
            self.assertTrue(safe_file.exists(), "valid earlier entry must not be deleted")
            self.assertEqual(safe_file.read_text(), "must remain")
            self.assertTrue(outside_file.exists(), "path traversal target must remain untouched")
            self.assertTrue((info / "bad-package.list").exists(), "manifest must remain for diagnosis")
            self.assertIn("沒有刪除任何檔案", output.getvalue())

    def test_preflights_other_apt_manifests_before_deleting_target_files(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory)
            info = prefix / "var/lib/dpkg/info"
            info.mkdir(parents=True)
            package_file = prefix / "bin/first-tool"
            package_file.parent.mkdir(parents=True)
            package_file.write_text("first")
            (info / "first-package.list").write_text("bin/first-tool\n")
            # A malformed APT package manifest makes file ownership uncertain.
            (info / "second-package.list").write_text("../malformed-entry\n")
            self.assertEqual((info / "first-package.list").read_text(), "bin/first-tool\n")

            output = io.StringIO()
            with redirect_stderr(output):
                status = droidpy_native.remove_apt_manifest("first-package", prefix)

            self.assertEqual(status, 2)
            self.assertTrue(package_file.exists(), "target files must remain if APT ownership preflight fails")
            self.assertTrue((info / "first-package.list").exists())
            self.assertTrue((info / "second-package.list").exists())
            self.assertIn("沒有刪除任何檔案", output.getvalue())

    def test_refuses_manifest_path_traversal(self):
        with tempfile.TemporaryDirectory() as directory:
            prefix = Path(directory)
            info = prefix / "var/lib/dpkg/info"
            info.mkdir(parents=True)
            (info / "bad-package.list").write_text("../outside\n")
            self.assertEqual(droidpy_native.remove_apt_manifest("bad-package", prefix), 2)



class LegacyPackageTreeMigrationTests(unittest.TestCase):
    def test_merges_legacy_packages_into_one_site_packages_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy/site-packages"
            target = root / "prefix/lib/python3.14/site-packages"
            (source / "sample_pkg").mkdir(parents=True)
            (source / "sample_pkg/__init__.py").write_text("VALUE = 42\n")
            (source / "sample_pkg-1.0.dist-info").mkdir()
            (source / "sample_pkg-1.0.dist-info/METADATA").write_text("Name: sample-pkg\nVersion: 1.0\n")
            (source / "sample_alias").symlink_to("sample_pkg")

            copied = droidpy_native.migrate_path_tree(source, target)

            self.assertEqual(copied, 3)
            self.assertEqual((target / "sample_pkg/__init__.py").read_text(), "VALUE = 42\n")
            self.assertEqual((target / "sample_pkg-1.0.dist-info/METADATA").read_text(), "Name: sample-pkg\nVersion: 1.0\n")
            self.assertTrue((target / "sample_alias").is_symlink())
            self.assertEqual((target / "sample_alias").readlink(), Path("sample_pkg"))
            self.assertFalse(source.exists())

    def test_merges_non_overlapping_files_in_existing_namespace_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy/site-packages"
            target = root / "prefix/site-packages"
            (source / "google/cloud").mkdir(parents=True)
            (target / "google/auth").mkdir(parents=True)
            (source / "google/cloud/__init__.py").write_text("CLOUD = True\n")
            (target / "google/auth/__init__.py").write_text("AUTH = True\n")

            self.assertEqual(droidpy_native.migrate_path_tree(source, target), 1)
            self.assertTrue((target / "google/auth/__init__.py").is_file())
            self.assertTrue((target / "google/cloud/__init__.py").is_file())

    def test_identical_existing_files_are_deduplicated(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy"
            target = root / "prefix"
            source.mkdir()
            target.mkdir()
            (source / "same.py").write_text("same\n")
            (target / "same.py").write_text("same\n")

            self.assertEqual(droidpy_native.migrate_path_tree(source, target), 0)
            self.assertEqual((target / "same.py").read_text(), "same\n")
            self.assertFalse(source.exists())

    def test_conflicting_legacy_file_is_backed_up_and_other_files_migrate(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy"
            target = root / "prefix"
            (source / "yt_dlp").mkdir(parents=True)
            (target / "yt_dlp").mkdir(parents=True)
            (source / "yt_dlp/YoutubeDL.py").write_text("legacy version\n")
            (target / "yt_dlp/YoutubeDL.py").write_text("runtime version\n")
            (source / "new_module.py").write_text("NEW = True\n")

            copied = droidpy_native.migrate_path_tree(source, target)

            backup = root / ".droidpy-legacy-conflicts/legacy/yt_dlp/YoutubeDL.py"
            self.assertEqual(copied, 1)
            self.assertEqual((target / "yt_dlp/YoutubeDL.py").read_text(), "runtime version\n")
            self.assertEqual((target / "new_module.py").read_text(), "NEW = True\n")
            self.assertEqual(backup.read_text(), "legacy version\n")
            self.assertFalse(source.exists())

    def test_conflict_backup_collision_stops_before_migration_and_preserves_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy"
            target = root / "prefix"
            (source / "pkg").mkdir(parents=True)
            (target / "pkg").mkdir(parents=True)
            backup = root / ".droidpy-legacy-conflicts/legacy/pkg/module.py"
            backup.parent.mkdir(parents=True)
            (source / "pkg/module.py").write_text("legacy\n")
            (target / "pkg/module.py").write_text("runtime\n")
            backup.write_text("unrelated backup\n")
            (source / "new_module.py").write_text("NEW = True\n")

            with self.assertRaisesRegex(ValueError, "backup already exists with different content"):
                droidpy_native.migrate_path_tree(source, target)

            self.assertFalse((target / "new_module.py").exists())
            self.assertEqual((target / "pkg/module.py").read_text(), "runtime\n")
            self.assertEqual((source / "pkg/module.py").read_text(), "legacy\n")
            self.assertEqual(backup.read_text(), "unrelated backup\n")

    def test_symlinked_directories_are_preserved_without_following_targets(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy"
            target = root / "prefix"
            outside = root / "outside"
            source.mkdir()
            target.mkdir()
            outside.mkdir()
            (outside / "secret.txt").write_text("outside\n")
            (source / "external-link").symlink_to(outside, target_is_directory=True)

            droidpy_native.migrate_path_tree(source, target)

            self.assertTrue((target / "external-link").is_symlink())
            self.assertEqual((target / "external-link").readlink(), outside)
            self.assertFalse((target / "secret.txt").exists(), "the external target must not be copied into the destination tree")
            self.assertEqual((outside / "secret.txt").read_text(), "outside\n")



    def test_rejects_overlapping_source_and_destination_trees(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = root / "legacy"
            source.mkdir()
            (source / "keep.py").write_text("keep\n")

            with self.assertRaisesRegex(ValueError, "must not overlap"):
                droidpy_native.migrate_path_tree(source, source)

            with self.assertRaisesRegex(ValueError, "must not overlap"):
                droidpy_native.migrate_path_tree(source, source / "nested")

            self.assertEqual((source / "keep.py").read_text(), "keep\n")


if __name__ == "__main__":
    unittest.main()
