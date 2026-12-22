#!/usr/bin/env python3
"""DroidPy Android package compatibility and shared-library diagnostics.

This helper never loads an arbitrary shared object. ELF metadata is inspected
statically so ABI and DT_NEEDED checks are safe for untrusted package files.
"""
from __future__ import annotations

import argparse
import filecmp
import shutil
import importlib.machinery
import os
import platform
import re
import struct
import stat
import subprocess
import sys
import sysconfig
from dataclasses import dataclass
from pathlib import Path, PurePosixPath

EM_AARCH64 = 183
EM_ARM = 40
EM_X86_64 = 62
EM_386 = 3
ET_DYN = 3
PT_LOAD = 1
PT_DYNAMIC = 2
DT_NULL = 0
DT_NEEDED = 1
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14
DT_RPATH = 15
DT_RUNPATH = 29

@dataclass(frozen=True)
class ElfInfo:
    bits: int
    machine: int
    elf_type: int
    needed: tuple[str, ...]
    soname: str | None
    rpath: str | None
    runpath: str | None


def _cstring(data: bytes, offset: int) -> str:
    if offset < 0 or offset >= len(data):
        return ""
    end = data.find(b"\0", offset)
    if end < 0:
        end = len(data)
    return data[offset:end].decode("utf-8", "replace")


def read_elf(path: str | os.PathLike[str]) -> ElfInfo:
    """Read ELF headers and dynamic tags without executing or loading the file."""
    raw = Path(path).read_bytes()
    if len(raw) < 16 or raw[:4] != b"\x7fELF":
        raise ValueError("不是 ELF 動態函式庫")
    elf_class, encoding = raw[4], raw[5]
    if elf_class not in (1, 2) or encoding not in (1, 2):
        raise ValueError("不支援的 ELF class 或 byte order")
    endian = "<" if encoding == 1 else ">"
    bits = 32 if elf_class == 1 else 64
    if bits == 64:
        header_fmt = endian + "16sHHIQQQIHHHHHH"
        ph_fmt = endian + "IIQQQQQQ"
        dyn_fmt = endian + "qQ"
    else:
        header_fmt = endian + "16sHHIIIIIHHHHHH"
        ph_fmt = endian + "IIIIIIII"
        dyn_fmt = endian + "iI"
    header_size = struct.calcsize(header_fmt)
    if len(raw) < header_size:
        raise ValueError("ELF 標頭不完整")
    header = struct.unpack_from(header_fmt, raw, 0)
    elf_type, machine = header[1], header[2]
    phoff, phentsize, phnum = header[5], header[9], header[10]
    expected_ph_size = struct.calcsize(ph_fmt)
    if phentsize < expected_ph_size or phoff + phentsize * phnum > len(raw):
        raise ValueError("ELF program header 區段不完整")

    loads: list[tuple[int, int, int]] = []
    dynamic: tuple[int, int] | None = None
    for index in range(phnum):
        values = struct.unpack_from(ph_fmt, raw, phoff + index * phentsize)
        if bits == 64:
            p_type, _flags, p_offset, p_vaddr, _paddr, p_filesz, _memsz, _align = values
        else:
            p_type, p_offset, p_vaddr, _paddr, p_filesz, _memsz, _flags, _align = values
        if p_offset + p_filesz > len(raw):
            raise ValueError("ELF program segment 超出檔案範圍")
        if p_type == PT_LOAD:
            loads.append((p_vaddr, p_offset, p_filesz))
        elif p_type == PT_DYNAMIC:
            dynamic = (p_offset, p_filesz)

    if dynamic is None:
        return ElfInfo(bits, machine, elf_type, (), None, None, None)

    entries: list[tuple[int, int]] = []
    dyn_size = struct.calcsize(dyn_fmt)
    dyn_offset, dyn_length = dynamic
    for offset in range(dyn_offset, dyn_offset + dyn_length - dyn_size + 1, dyn_size):
        tag, value = struct.unpack_from(dyn_fmt, raw, offset)
        if tag == DT_NULL:
            break
        entries.append((tag, value))

    strtab_vaddr = next((value for tag, value in entries if tag == DT_STRTAB), None)
    strtab_size = next((value for tag, value in entries if tag == DT_STRSZ), None)
    strings = b""
    if strtab_vaddr is not None:
        for vaddr, file_offset, file_size in loads:
            if vaddr <= strtab_vaddr < vaddr + file_size:
                start = file_offset + (strtab_vaddr - vaddr)
                available = file_size - (strtab_vaddr - vaddr)
                length = min(strtab_size or available, available)
                strings = raw[start:start + length]
                break

    def tag_string(tag_id: int) -> str | None:
        value = next((value for tag, value in entries if tag == tag_id), None)
        result = _cstring(strings, value) if value is not None else ""
        return result or None

    needed = tuple(
        value for tag, offset in entries
        if tag == DT_NEEDED and (value := _cstring(strings, offset))
    )
    return ElfInfo(bits, machine, elf_type, needed, tag_string(DT_SONAME),
                   tag_string(DT_RPATH), tag_string(DT_RUNPATH))


def expected_machine() -> int | None:
    machine = platform.machine().lower()
    if machine in ("aarch64", "arm64"):
        return EM_AARCH64
    if machine.startswith("arm"):
        return EM_ARM
    if machine in ("x86_64", "amd64"):
        return EM_X86_64
    if machine in ("i386", "i686", "x86"):
        return EM_386
    return None


def inspect_library(path: str | os.PathLike[str], *, python_extension: bool = False) -> tuple[ElfInfo, list[str]]:
    info = read_elf(path)
    warnings: list[str] = []
    expected = expected_machine()
    if info.elf_type != ET_DYN:
        warnings.append("檔案不是 ET_DYN 動態函式庫")
    if expected is not None and info.machine != expected:
        warnings.append(f"CPU ABI 不符：檔案 e_machine={info.machine}，裝置預期={expected}")
    if expected is not None and info.bits != (64 if expected in (EM_AARCH64, EM_X86_64) else 32):
        warnings.append(f"ELF 位元數與目前裝置架構不符：{info.bits}-bit")
    if python_extension:
        suffixes = tuple(importlib.machinery.EXTENSION_SUFFIXES)
        name = Path(path).name
        if not any(name.endswith(suffix) for suffix in suffixes):
            warnings.append("檔名沒有目前 Python 的擴充模組 ABI 後綴；此 .so 不保證能直接 import")
    search_dirs = [Path(path).parent, Path(os.environ.get("PREFIX", sys.prefix)) / "lib", Path("/system/lib64"), Path("/vendor/lib64"), Path("/system/lib"), Path("/vendor/lib")]
    search_dirs.extend(Path(item) for item in os.environ.get("LD_LIBRARY_PATH", "").split(os.pathsep) if item)
    missing = [name for name in info.needed if not any((directory / name).exists() for directory in search_dirs)]
    if missing:
        warnings.append("找不到動態相依庫：" + ", ".join(missing))
    return info, warnings


def _prefix() -> Path:
    return Path(os.environ.get("PREFIX", sys.prefix))


def doctor() -> int:
    """Report the Android/Python ABI context without requiring compilers."""
    print(f"裝置架構：{platform.machine()}")
    print(f"Python：{sys.version.split()[0]}")
    print(f"Python SOABI：{sysconfig.get_config_var('SOABI') or '未知'}")
    print(f"Python 擴充後綴：{sysconfig.get_config_var('EXT_SUFFIX') or '未知'}")
    print(f"Python PREFIX：{sys.prefix}")
    print("原生套件策略：優先使用 Android 預編譯套件；需要原始碼建置時由 DroidPy 自動配置工具。")
    return 0


def _valid_package_name(name: str) -> bool:
    return bool(name) and all(char.isalnum() or char in "+.-" for char in name)


def record_apt_manifest(deb_path: str | os.PathLike[str], payload_path: str | os.PathLike[str],
                        prefix_path: str | os.PathLike[str] | None = None) -> int:
    """Record files copied from one Termux .deb for safe future removal."""
    prefix = Path(prefix_path) if prefix_path is not None else _prefix()
    deb = Path(deb_path)
    payload = Path(payload_path)
    result = subprocess.run([str(prefix / "bin" / "dpkg-deb"), "-f", str(deb), "Package"],
                            capture_output=True, text=True, check=False)
    package = result.stdout.strip().splitlines()[0] if result.returncode == 0 and result.stdout.strip() else ""
    if not _valid_package_name(package):
        print("無法從 .deb 讀取有效的套件名稱；未建立檔案清單。", file=sys.stderr)
        return 2
    if not payload.is_dir():
        print("套件解壓目錄不存在；未建立檔案清單。", file=sys.stderr)
        return 2
    info_dir = prefix / "var" / "lib" / "dpkg" / "info"
    info_dir.mkdir(parents=True, exist_ok=True)
    manifest = info_dir / (package + ".list")
    temporary = info_dir / (package + ".list.droidpy-tmp")
    entries: list[str] = []
    for root, dirs, files in os.walk(payload, followlinks=False):
        symlink_dirs = [name for name in dirs if (Path(root) / name).is_symlink()]
        dirs[:] = [name for name in dirs if name not in symlink_dirs]
        for name in files + symlink_dirs:
            item = Path(root) / name
            relative = item.relative_to(payload).as_posix()
            if relative and not relative.startswith("/") and ".." not in PurePosixPath(relative).parts:
                entries.append(relative)
    try:
        temporary.write_text("".join(entry + "\n" for entry in sorted(set(entries))), encoding="utf-8")
        temporary.replace(manifest)
    except OSError as error:
        temporary.unlink(missing_ok=True)
        print(f"無法保存套件檔案清單：{error}", file=sys.stderr)
        return 2
    print(f"已記錄 {package} 的 {len(set(entries))} 個檔案／連結。")
    return 0


def _normalize_apt_manifest_entry(entry: str) -> str:
    """Validate and canonicalize one package-relative manifest path."""
    if not entry or "\x00" in entry or "\\" in entry or entry.startswith("/"):
        raise ValueError("空白、NUL、反斜線或絕對路徑不允許")
    parts = entry.split("/")
    if any(part in ("", ".", "..") for part in parts):
        raise ValueError("路徑含空白區段、'.' 或 '..'")
    normalized = PurePosixPath(entry).as_posix()
    if normalized != entry:
        raise ValueError("路徑不是標準化的相對路徑")
    return normalized


def _read_apt_manifest_entries(manifest: Path) -> set[str]:
    """Read and validate every entry before any package file is changed."""
    entries: set[str] = set()
    for raw_entry in manifest.read_text(encoding="utf-8").splitlines():
        if not raw_entry:
            continue
        entries.add(_normalize_apt_manifest_entry(raw_entry))
    return entries


def remove_apt_manifest(package: str, prefix_path: str | os.PathLike[str] | None = None) -> int:
    """Remove this package's files while preserving paths owned by other APT packages."""
    if not _valid_package_name(package):
        print("套件名稱格式不合法；拒絕移除。", file=sys.stderr)
        return 2
    prefix = (Path(prefix_path) if prefix_path is not None else _prefix()).resolve()
    info_dir = prefix / "var" / "lib" / "dpkg" / "info"
    manifest = info_dir / (package + ".list")
    if not manifest.is_file():
        print(f"{package} 沒有 DroidPy 檔案清單（舊版安裝）；無法確認套件檔案範圍，暫不移除。", file=sys.stderr)
        return 2

    try:
        owned = _read_apt_manifest_entries(manifest)
        other_package_paths: set[str] = set()
        for other_manifest in info_dir.glob("*.list"):
            if other_manifest == manifest or not other_manifest.is_file():
                continue
            try:
                other_package_paths.update(_read_apt_manifest_entries(other_manifest))
            except (OSError, UnicodeError, ValueError) as error:
                raise ValueError(
                    f"無法安全檢查其他 APT 套件清單 {other_manifest.name}：{error}"
                ) from error
    except (OSError, UnicodeError, ValueError) as error:
        print(f"APT 檔案清單預檢失敗；沒有刪除任何檔案：{error}", file=sys.stderr)
        return 2

    # Validate the complete target deletion plan before the first unlink.
    deletion_plan: list[tuple[Path, os.stat_result, str]] = []
    for relative in sorted(owned - other_package_paths):
        target = prefix.joinpath(*PurePosixPath(relative).parts)
        try:
            if not target.parent.resolve().is_relative_to(prefix):
                raise ValueError(f"檔案路徑超出套件環境：{relative}")
            metadata = target.lstat()
        except FileNotFoundError:
            continue
        except (OSError, ValueError) as error:
            print(f"APT 檔案清單預檢失敗；沒有刪除任何檔案：{relative}：{error}", file=sys.stderr)
            return 2
        if stat.S_ISREG(metadata.st_mode) or stat.S_ISLNK(metadata.st_mode):
            deletion_plan.append((target, metadata, relative))

    removed_bytes = 0
    removed_files = 0
    for target, metadata, relative in deletion_plan:
        try:
            target.unlink()
            removed_bytes += metadata.st_size
            removed_files += 1
        except OSError as error:
            print(f"無法移除 {relative}：{error}", file=sys.stderr)
            return 1
    try:
        manifest.unlink()
    except OSError as error:
        print(f"檔案已清理，但無法移除套件清單：{error}", file=sys.stderr)
        return 1
    print(f"已移除 {package}：{removed_files} 個檔案／連結，約 {removed_bytes} bytes；其他 APT 套件列管的路徑已保留。")
    return 0



# Detect only explicit missing native compiler/build commands.
# Network, resolver, source-code and missing-system-library failures must not
# be misreported as missing toolchains or trigger a toolchain installation.
_NATIVE_TOOL_NAME = (
    r"(?:[A-Za-z0-9_.+-]*)(?:clang\+\+|clang|g\+\+|gcc|c\+\+|cc|"
    r"rustc|cargo|cmake|ninja|make|pkg-config|ld\.lld|llvm-ar|llvm-ranlib|"
    r"autoconf|automake|libtool|swig)(?:-[A-Za-z0-9_.+-]+)?"
)
_NATIVE_TOOL_PATH = r"(?:[^\s'\"\x60]*[/\\\\])?" + _NATIVE_TOOL_NAME
_MISSING_NATIVE_TOOL = re.compile(
    r"(?:command\s+['\"]?" + _NATIVE_TOOL_PATH + r"['\"]?\s+failed:.*(?:not found|no such file)|"
    r"(?<![A-Za-z0-9_.+-])" + _NATIVE_TOOL_PATH + r":?\s+(?:command\s+)?not found|"
    r"(?:can't|cannot) find (?:a )?(?:C|C\+\+|Rust) compiler|"
    r"no such file or directory:\s*['\"]?" + _NATIVE_TOOL_PATH + r"|"
    r"(?:linker|executable|program)\s+['\"]?" + _NATIVE_TOOL_PATH + r"['\"]?\s+(?:not found|does not exist)|"
    r"CMAKE_(?:C|CXX)_COMPILER.{0,160}(?:not found|not set|could not be found|does not exist|not a full path)|"
    r"unable to find a build program corresponding to ['\"]?" + _NATIVE_TOOL_PATH + ")",
    re.IGNORECASE | re.DOTALL,
)
_MISSING_NATIVE_HEADER = re.compile(
    r"(?:fatal error|error):\s*['\"]?([A-Za-z0-9_./+-]+\.(?:h|hpp))['\"]?:?\s*"
    r"(?:file not found|no such file or directory)|"
    r"(?:cannot find|unable to find library)\s+-l(?:ssl|crypto|ffi|z|sqlite3|lzma|bz2|png|jpeg|xml2|xslt|sndfile|yaml|pq|curl|openblas|zstd|lz4|brotlidec)\b",
    re.IGNORECASE,
)


def _native_build_packages_for_output(output: str) -> list[str]:
    """Map explicit missing compiler/build-tool/header errors to Termux packages."""
    packages: set[str] = set()
    missing_tools = " ".join(match.group(0).lower() for match in _MISSING_NATIVE_TOOL.finditer(output))
    if missing_tools:
        if re.search(
            r"\b(?:clang\+\+|clang|g\+\+|gcc|c\+\+|cc|ld\.lld|llvm-ar|llvm-ranlib)\b|"
            r"\bC(?:\+\+)? compiler\b|CMAKE_(?:C|CXX)_COMPILER",
            missing_tools,
            re.IGNORECASE,
        ):
            packages.add("clang")
        if re.search(r"\b(?:rustc|cargo)\b|Rust compiler", missing_tools, re.IGNORECASE):
            packages.add("rust")
        for tool, package in (
            ("cmake", "cmake"),
            ("ninja", "ninja"),
            ("make", "make"),
            ("pkg-config", "pkg-config"),
            ("autoconf", "autoconf"),
            ("automake", "automake"),
            ("libtool", "libtool"),
            ("swig", "swig"),
        ):
            if re.search(r"\b" + re.escape(tool) + r"\b", missing_tools, re.IGNORECASE):
                packages.add(package)

    missing_headers = " ".join(match.group(0).lower() for match in _MISSING_NATIVE_HEADER.finditer(output))
    for pattern, package in (
        (r"openssl/|(?:cannot find|unable to find library)\s+-l(?:ssl|crypto)\b", "openssl"),
        (r"\bffi\.h\b|(?:cannot find|unable to find library)\s+-lffi\b", "libffi"),
        (r"\bzlib\.h\b|(?:cannot find|unable to find library)\s+-lz\b", "zlib"),
        (r"\bsqlite3\.h\b|(?:cannot find|unable to find library)\s+-lsqlite3\b", "libsqlite"),
        (r"\blzma\.h\b|(?:cannot find|unable to find library)\s+-llzma\b", "liblzma"),
        (r"\bbzlib\.h\b|(?:cannot find|unable to find library)\s+-lbz2\b", "libbz2"),
        (r"\bpng\.h\b|(?:cannot find|unable to find library)\s+-lpng\b", "libpng"),
        (r"\bjpeglib\.h\b|(?:cannot find|unable to find library)\s+-ljpeg\b", "libjpeg-turbo"),
        (r"\bft2build\.h\b|freetype2/", "freetype"),
        (r"\blibxml/|(?:cannot find|unable to find library)\s+-lxml2\b", "libxml2"),
        (r"\blibxslt/|(?:cannot find|unable to find library)\s+-lxslt\b", "libxslt"),
        (r"\bsndfile\.h\b|(?:cannot find|unable to find library)\s+-lsndfile\b", "libsndfile"),
        (r"\byaml\.h\b|(?:cannot find|unable to find library)\s+-lyaml\b", "libyaml"),
        (r"\blibpq-fe\.h\b|(?:cannot find|unable to find library)\s+-lpq\b", "libpq"),
        (r"\bcurl/curl\.h\b|(?:cannot find|unable to find library)\s+-lcurl\b", "libcurl"),
        (r"\b(?:cblas|openblas_config)\.h\b|(?:cannot find|unable to find library)\s+-lopenblas\b", "libopenblas"),
        (r"\bzstd\.h\b|(?:cannot find|unable to find library)\s+-lzstd\b", "zstd"),
        (r"\blz4\.h\b|(?:cannot find|unable to find library)\s+-llz4\b", "liblz4"),
        (r"\bbrotli/decode\.h\b|(?:cannot find|unable to find library)\s+-lbrotlidec\b", "brotli"),
    ):
        if re.search(pattern, missing_headers, re.IGNORECASE):
            packages.add(package)

    order = (
        "clang", "rust", "cmake", "ninja", "make", "pkg-config",
        "autoconf", "automake", "libtool", "swig", "openssl", "libffi",
        "zlib", "libsqlite", "liblzma", "libbz2", "libpng", "libjpeg-turbo",
        "freetype", "libxml2", "libxslt", "libsndfile", "libyaml", "libpq",
        "libcurl", "libopenblas", "zstd", "liblz4", "brotli",
    )
    return [package for package in order if package in packages]


def _pkg_install_command(packages: list[str]) -> list[str]:
    """Run DroidPy's internal pkg wrapper through Android's system shell."""
    home = os.environ.get("HOME")
    if not home:
        raise FileNotFoundError("HOME is unavailable for DroidPy's internal pkg wrapper")
    launcher = Path(home) / ".droidpy_bin" / "pkg"
    if not launcher.is_file():
        raise FileNotFoundError(f"DroidPy's internal pkg wrapper is missing: {launcher}")
    return ["/system/bin/sh", str(launcher), "install", "-y", *packages]


def _stream_command(command: list[str]) -> tuple[int, str]:
    """Run a command while forwarding combined output live and retaining it for diagnosis."""
    process = subprocess.Popen(
        command,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    )
    captured: list[str] = []
    try:
        if process.stdout is not None:
            for line in process.stdout:
                sys.stdout.write(line)
                sys.stdout.flush()
                captured.append(line)
        return process.wait(), "".join(captured)
    except KeyboardInterrupt:
        process.terminate()
        try:
            process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()
        raise



def migrate_path_tree(source_path: str | os.PathLike[str], target_path: str | os.PathLike[str]) -> int:
    """Merge a legacy package tree without overwriting the active runtime.

    Conflicting legacy files are backed up beside the legacy source tree.
    All conflicts and backup paths are preflighted before any destination copy.
    The source is removed only after every conflict backup and migration copy
    has been verified successfully. Symlinks are copied as links, never followed.
    """
    source = Path(source_path)
    target = Path(target_path)
    if source.is_symlink():
        raise ValueError("legacy source root must not be a symbolic link")
    if not source.exists():
        return 0
    if not source.is_dir():
        raise ValueError("legacy source root is not a directory")
    if target.is_symlink():
        raise ValueError("runtime destination root must not be a symbolic link")
    if target.exists() and not target.is_dir():
        raise ValueError("runtime destination root is not a directory")
    source_resolved = source.resolve()
    target_resolved = target.resolve()
    if (source_resolved == target_resolved or
        source_resolved.is_relative_to(target_resolved) or
        target_resolved.is_relative_to(source_resolved)):
        raise ValueError("legacy source and runtime destination trees must not overlap")
    target.mkdir(parents=True, exist_ok=True)

    entries: list[tuple[Path, str, str | None]] = []
    for root, directories, filenames in os.walk(source, topdown=True, followlinks=False):
        root_path = Path(root)
        for name in list(directories):
            item = root_path / name
            relative = item.relative_to(source)
            if item.is_symlink():
                directories.remove(name)
                entries.append((relative, "symlink", os.readlink(item)))
            else:
                entries.append((relative, "directory", None))
        for name in filenames:
            item = root_path / name
            relative = item.relative_to(source)
            if item.is_symlink():
                entries.append((relative, "symlink", os.readlink(item)))
            elif item.is_file():
                entries.append((relative, "file", None))
            else:
                raise ValueError(f"unsupported special file in legacy tree: {relative}")

    def destination_for(relative: Path) -> Path:
        if relative.is_absolute() or any(part in ("", ".", "..") for part in relative.parts):
            raise ValueError(f"unsafe relative path in legacy tree: {relative}")
        current = target
        for part in relative.parts[:-1]:
            current = current / part
            if current.is_symlink():
                raise ValueError(f"destination parent is a symbolic link: {relative}")
            if current.exists() and not current.is_dir():
                raise ValueError(f"destination parent is not a directory: {relative}")
        return target.joinpath(*relative.parts)

    planned: list[tuple[Path, Path, str, str | None]] = []
    conflicts: list[tuple[Path, Path, Path]] = []
    for relative, kind, link_target in entries:
        source_item = source.joinpath(*relative.parts)
        destination = destination_for(relative)
        if kind == "directory":
            if destination.is_symlink() or (destination.exists() and not destination.is_dir()):
                raise ValueError(f"destination conflicts with legacy directory: {relative}")
        elif kind == "symlink":
            if destination.exists() or destination.is_symlink():
                if not destination.is_symlink() or os.readlink(destination) != link_target:
                    raise ValueError(f"destination conflicts with legacy symlink: {relative}")
        elif destination.exists() or destination.is_symlink():
            if destination.is_symlink() or not destination.is_file():
                raise ValueError(f"destination file has an incompatible type: {relative}")
            if not filecmp.cmp(source_item, destination, shallow=False):
                conflicts.append((source_item, destination, relative))
        planned.append((source_item, destination, kind, link_target))

    # 舊版衝突檔備份放在來源目錄旁，避免寫入或覆蓋目前 runtime。
    backup_root = source_resolved.parent / ".droidpy-legacy-conflicts" / source_resolved.name
    if conflicts:
        backup_parent = backup_root.parent
        if backup_parent.is_symlink() or (backup_parent.exists() and not backup_parent.is_dir()):
            raise ValueError("legacy conflict backup parent is not a safe directory")
        if backup_root.is_symlink() or (backup_root.exists() and not backup_root.is_dir()):
            raise ValueError("legacy conflict backup root is not a safe directory")

        # 先完整預檢所有備份路徑，避免備份階段才發現既有資料衝突。
        for _source_item, _destination, relative in conflicts:
            backup = backup_root.joinpath(*relative.parts)
            current = backup_root
            for part in relative.parts[:-1]:
                current = current / part
                if current.is_symlink():
                    raise ValueError(f"legacy conflict backup parent is a symbolic link: {relative}")
                if current.exists() and not current.is_dir():
                    raise ValueError(f"legacy conflict backup parent is not a directory: {relative}")
            if backup.exists() or backup.is_symlink():
                if backup.is_symlink() or not backup.is_file() or not filecmp.cmp(
                    _source_item, backup, shallow=False
                ):
                    raise ValueError(f"legacy conflict backup already exists with different content: {relative}")

    # 備份每個衝突檔；使用 xb 防止覆蓋已存在的備份。
    for source_item, _destination, relative in conflicts:
        backup = backup_root.joinpath(*relative.parts)
        backup.parent.mkdir(parents=True, exist_ok=True)
        if backup.exists():
            continue
        try:
            with source_item.open("rb") as source_stream, backup.open("xb") as backup_stream:
                shutil.copyfileobj(source_stream, backup_stream)
            shutil.copystat(source_item, backup, follow_symlinks=False)
            if (not backup.is_file() or backup.stat().st_size != source_item.stat().st_size or
                not filecmp.cmp(source_item, backup, shallow=False)):
                raise OSError(f"legacy conflict backup verification failed: {relative}")
        except Exception:
            try:
                backup.unlink(missing_ok=True)
            except OSError:
                pass
            raise

    copied = 0
    for _source_item, destination, kind, _link_target in sorted(
        planned, key=lambda entry: (len(entry[1].parts), entry[1].as_posix())
    ):
        if kind == "directory":
            destination.mkdir(parents=True, exist_ok=True)

    for source_item, destination, kind, link_target in planned:
        if kind == "directory":
            continue
        if destination.exists() or destination.is_symlink():
            continue
        destination.parent.mkdir(parents=True, exist_ok=True)
        if kind == "symlink":
            os.symlink(link_target, destination)
        else:
            shutil.copy2(source_item, destination)
            if (not destination.is_file() or destination.stat().st_size != source_item.stat().st_size or
                not filecmp.cmp(source_item, destination, shallow=False)):
                raise OSError(f"legacy package copy verification failed: {source_item.relative_to(source)}")
        copied += 1

    # 只有所有衝突備份及新檔複製均驗證完成，才移除舊來源。
    shutil.rmtree(source)
    return copied

def pip_install_with_managed_toolchain(
    pip_arguments: list[str],
    *,
    run_command=None,
) -> int:
    """Install through pip and provision only explicitly missing native build dependencies."""
    if not pip_arguments:
        print("用法：droidpy_native.py pip-install <pip install arguments>", file=sys.stderr)
        return 2

    command = [sys.executable, "-m", "pip", "install", *pip_arguments]
    runner = run_command or _stream_command

    try:
        status, output = runner(command)
    except OSError as error:
        print(f"DroidPy pip 啟動失敗：{error}", file=sys.stderr)
        return 127

    if status == 0:
        return 0

    packages = _native_build_packages_for_output(output)
    if not packages:
        return status

    print("DroidPy：正在自動準備原生建置依賴：" + ", ".join(packages), file=sys.stderr)
    try:
        install_command = _pkg_install_command(packages)
        install_status, _install_output = runner(install_command)
    except OSError as error:
        print(f"DroidPy：無法啟動內部套件管理器，原生建置依賴未安裝：{error}", file=sys.stderr)
        return 127

    if install_status != 0:
        print(
            f"DroidPy：原生建置依賴安裝失敗（exit={install_status}），未重試 pip。",
            file=sys.stderr,
        )
        return install_status

    print("DroidPy：原生建置依賴已就緒，重新執行 pip install。", file=sys.stderr)
    try:
        retry_status, _retry_output = runner(command)
    except OSError as error:
        print(f"DroidPy pip 重試啟動失敗：{error}", file=sys.stderr)
        return 127
    return retry_status


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="droidpy-native")
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("doctor", help="檢查 Android／Python ABI 相容性")
    migrate = sub.add_parser("migrate-path-tree", help="安全合併舊套件目錄到唯一 Python 環境")
    migrate.add_argument("--source", required=True)
    migrate.add_argument("--target", required=True)
    pip_install = sub.add_parser("pip-install", help="安裝套件；不會安裝或管理原生編譯工具")
    pip_install.add_argument("pip_args", nargs=argparse.REMAINDER)
    record = sub.add_parser("apt-record-files", help="記錄 APT 套件安裝檔案")
    record.add_argument("deb")
    record.add_argument("payload")
    remove = sub.add_parser("apt-remove-files", help="安全移除 APT 套件所屬檔案")
    remove.add_argument("package")
    inspect = sub.add_parser("inspect", help="靜態檢查 .so 的 ELF／ABI／動態相依")
    inspect.add_argument("path")
    inspect.add_argument("--python-extension", action="store_true", help="另外驗證目前 Python 的擴充模組檔名 ABI 後綴")
    args = parser.parse_args(argv)
    if args.action == "doctor":
        return doctor()
    if args.action == "migrate-path-tree":
        try:
            copied = migrate_path_tree(args.source, args.target)
        except (OSError, ValueError) as error:
            print(f"舊套件目錄遷移失敗；來源資料已保留：{error}", file=sys.stderr)
            return 2
        print(f"舊套件目錄遷移完成：複製 {copied} 個檔案／連結。")
        return 0
    if args.action == "pip-install":
        pip_args = args.pip_args[1:] if args.pip_args[:1] == ["--"] else args.pip_args
        return pip_install_with_managed_toolchain(pip_args)
    if args.action == "apt-record-files":
        return record_apt_manifest(args.deb, args.payload)
    if args.action == "apt-remove-files":
        return remove_apt_manifest(args.package)
    try:
        info, warnings = inspect_library(args.path, python_extension=args.python_extension)
    except (OSError, ValueError) as error:
        print(f"無法檢查：{error}", file=sys.stderr)
        return 2
    machine_names = {EM_AARCH64: "AArch64", EM_ARM: "ARM", EM_X86_64: "x86_64", EM_386: "x86"}
    print(f"ELF：{info.bits}-bit {machine_names.get(info.machine, 'machine ' + str(info.machine))}")
    print(f"目前 Python SOABI：{sysconfig.get_config_var('SOABI') or '未知'}")
    print(f"Python 擴充模組後綴：{sysconfig.get_config_var('EXT_SUFFIX') or '未知'}")
    print(f"類型：{'共享函式庫' if info.elf_type == ET_DYN else '非共享函式庫'}")
    print(f"SONAME：{info.soname or '未提供'}")
    print("DT_NEEDED：" + (", ".join(info.needed) if info.needed else "無"))
    if info.rpath:
        print("RPATH：" + info.rpath)
    if info.runpath:
        print("RUNPATH：" + info.runpath)
    for warning in warnings:
        print("注意：" + warning)
    return 1 if warnings else 0


if __name__ == "__main__":
    raise SystemExit(main())
