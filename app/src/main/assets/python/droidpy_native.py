#!/usr/bin/env python3
"""DroidPy Android package compatibility and shared-library diagnostics.

This helper never loads an arbitrary shared object. ELF metadata is inspected
statically so ABI and DT_NEEDED checks are safe for untrusted package files.
"""
from __future__ import annotations

import argparse
import importlib.machinery
import json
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
    print("原生套件策略：優先使用相容的 Android 預編譯套件；不要求裝置端編譯工具。")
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


def remove_apt_manifest(package: str, prefix_path: str | os.PathLike[str] | None = None) -> int:
    """Remove only package-owned files; retain paths listed by another package."""
    if not _valid_package_name(package):
        print("套件名稱格式不合法；拒絕移除。", file=sys.stderr)
        return 2
    prefix = (Path(prefix_path) if prefix_path is not None else _prefix()).resolve()
    info_dir = prefix / "var" / "lib" / "dpkg" / "info"
    manifest = info_dir / (package + ".list")
    if not manifest.is_file():
        print(f"{package} 沒有 DroidPy 檔案清單（舊版安裝）；為避免誤刪共用檔案，暫不移除。", file=sys.stderr)
        return 2
    try:
        owned = manifest.read_text(encoding="utf-8").splitlines()
    except OSError as error:
        print(f"無法讀取套件檔案清單：{error}", file=sys.stderr)
        return 2
    shared: set[str] = set()
    for other in info_dir.glob("*.list"):
        if other == manifest or not other.is_file():
            continue
        try:
            shared.update(other.read_text(encoding="utf-8").splitlines())
        except OSError:
            print(f"無法檢查共用檔案清單 {other.name}；停止移除以保護相依套件。", file=sys.stderr)
            return 2
    removed_bytes = 0
    removed_files = 0
    for relative in owned:
        if not relative or relative in shared:
            continue
        rel_path = PurePosixPath(relative)
        if rel_path.is_absolute() or ".." in rel_path.parts or "." in rel_path.parts:
            print(f"檔案清單含不安全路徑：{relative}；停止移除。", file=sys.stderr)
            return 2
        target = prefix.joinpath(*rel_path.parts)
        try:
            if not target.parent.resolve().is_relative_to(prefix):
                print(f"檔案路徑超出套件環境：{relative}；停止移除。", file=sys.stderr)
                return 2
            metadata = target.lstat()
        except FileNotFoundError:
            continue
        except OSError as error:
            print(f"無法檢查 {relative}：{error}", file=sys.stderr)
            return 2
        if not (stat.S_ISREG(metadata.st_mode) or stat.S_ISLNK(metadata.st_mode)):
            continue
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
    print(f"已移除 {package}：{removed_files} 個檔案／連結，約 {removed_bytes} bytes；共用檔案已保留。")
    return 0




# Detect only explicit missing native compiler/build commands.
# Network, resolver, source-code and missing-system-library failures must not
# be misreported as missing toolchains or trigger a toolchain installation.
_NATIVE_TOOL_NAME = (
    r"(?:[A-Za-z0-9_.+-]*)(?:clang\+\+|clang|g\+\+|gcc|c\+\+|cc|"
    r"rustc|cargo|cmake|ninja|make|pkg-config)(?:-[A-Za-z0-9_.+-]+)?"
)
_NATIVE_TOOL_PATH = r"(?:[^\s'\"\x60]*[/\\\\])?" + _NATIVE_TOOL_NAME
_MISSING_NATIVE_TOOL = re.compile(
    r"(?:command\s+['\"]?" + _NATIVE_TOOL_PATH + r"['\"]?\s+failed:.*(?:not found|no such file)|"
    r"(?<![A-Za-z0-9_.+-])" + _NATIVE_TOOL_PATH + r":?\s+(?:command\s+)?not found|"
    r"can't find (?:a )?(?:C|C\+\+|Rust) compiler|"
    r"no such file or directory:\s*['\"]?" + _NATIVE_TOOL_PATH + r"|"
    r"(?:linker|executable|program)\s+['\"]?" + _NATIVE_TOOL_PATH + r"['\"]?\s+(?:not found|does not exist)|"
    r"CMAKE_(?:C|CXX)_COMPILER.{0,160}(?:not found|not set|could not be found|does not exist|not a full path)|"
    r"unable to find a build program corresponding to ['\"]?" + _NATIVE_TOOL_PATH + ")",
    re.IGNORECASE | re.DOTALL,
)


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


def _parse_official_pip_install_arguments(pip_arguments: list[str]) -> tuple[str, str, bool]:
    """Accept one package requirement and the supported safe install options."""
    upgrade = False
    prefer_binary = False
    packages: list[str] = []
    index = 0
    while index < len(pip_arguments):
        argument = pip_arguments[index]
        if argument in ("--upgrade", "-U"):
            upgrade = True
        elif argument == "--prefer-binary":
            prefer_binary = True
        elif argument == "--no-cache-dir":
            # The official package manager always disables its pip download cache.
            pass
        elif argument.startswith("-"):
            raise ValueError(
                f"官方 Python 終端 pip 暫不支援參數：{argument}。"
                "目前支援單一套件名稱、版本條件及 --upgrade/-U。"
            )
        else:
            packages.append(argument)
        index += 1

    if len(packages) != 1:
        raise ValueError("官方 Python 終端 pip 目前一次只接受一個套件；不支援空安裝或多套件安裝。")
    package = packages[0]
    requirement_pattern = (
        r"[A-Za-z0-9][A-Za-z0-9._+-]*"
        r"(?:\[[A-Za-z0-9._,-]+\])?"
        r"(?:===|==|~=|!=|<=|>=|<|>)?"
        r"[A-Za-z0-9.*+!_-]*"
    )
    if not re.fullmatch(requirement_pattern, package):
        raise ValueError(
            "官方 Python 終端 pip 目前只接受套件名稱與簡單版本條件；"
            "需求檔、Git URL、editable 與直接 URL 安裝尚未接線。"
        )
    return ("upgrade" if upgrade else "install"), package, prefer_binary


def _parse_pip_operation(arguments: list[str]) -> tuple[str, str, bool]:
    """Parse one safe install/upgrade or explicit non-interactive uninstall."""
    if not arguments:
        raise ValueError("用法：pip install PACKAGE 或 pip uninstall -y PACKAGE")
    action = arguments[0].strip().lower()
    if action in ("install", "upgrade"):
        operation, package, prefer_binary = _parse_official_pip_install_arguments(arguments[1:])
        return ("upgrade" if action == "upgrade" or operation == "upgrade" else "install"), package, prefer_binary
    if action == "uninstall":
        confirm = False
        packages: list[str] = []
        for argument in arguments[1:]:
            if argument in ("-y", "--yes"):
                confirm = True
            elif argument.startswith("-"):
                raise ValueError(f"pip uninstall 暫不支援參數：{argument}；請使用 -y/--yes。")
            else:
                packages.append(argument)
        if not confirm:
            raise ValueError("為避免互動輸入卡住，請使用 pip uninstall -y PACKAGE。")
        if len(packages) != 1 or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}", packages[0]):
            raise ValueError("目前一次只接受一個有效的套件名稱進行卸載。")
        return "uninstall", packages[0], False
    raise ValueError("目前只支援 pip install、pip upgrade 與 pip uninstall -y。")


def _stream_pip_bridge_operation(
    operation: str,
    package: str,
    prefer_binary: bool,
    *,
    endpoint: str,
    provider_label: str,
    environ=None,
    urlopen=None,
) -> int:
    """Send one pip operation to the authenticated loopback bridge and stream NDJSON output."""
    environment = os.environ if environ is None else environ
    bridge_url = environment.get("DROIDPY_BRIDGE_URL", "").strip()
    bridge_token = environment.get("DROIDPY_BRIDGE_TOKEN", "").strip()
    if not bridge_url or not bridge_token:
        print(
            f"DroidPy：{provider_label} 已選定，但本機套件橋接尚未就緒；"
            "未執行直接 pip 操作。",
            file=sys.stderr,
        )
        return 1

    from urllib.parse import urlsplit
    import urllib.error
    import urllib.request

    parsed_url = urlsplit(bridge_url)
    if (
        parsed_url.scheme != "http"
        or parsed_url.hostname not in ("127.0.0.1", "localhost")
        or parsed_url.port is None
        or parsed_url.path not in ("", "/")
        or parsed_url.query
        or parsed_url.fragment
        or parsed_url.username
        or parsed_url.password
    ):
        print("DroidPy：拒絕不安全的本機套件橋接位址。", file=sys.stderr)
        return 1

    request_body = json.dumps(
        {
            "operation": operation,
            "package": package,
            "trustedHost": False,
            "preferBinary": prefer_binary,
        },
        ensure_ascii=False,
        separators=(",", ":"),
    ).encode("utf-8")
    request = urllib.request.Request(
        bridge_url.rstrip("/") + endpoint,
        data=request_body,
        headers={
            "Content-Type": "application/json; charset=utf-8",
            "X-DroidPy-Token": bridge_token,
        },
        method="POST",
    )
    opener = urlopen or urllib.request.urlopen
    done_exit_code: int | None = None
    try:
        with opener(request, timeout=300) as response:
            for raw_line in response:
                line = raw_line.decode("utf-8", "replace") if isinstance(raw_line, bytes) else str(raw_line)
                if not line.strip():
                    continue
                try:
                    event = json.loads(line)
                except json.JSONDecodeError:
                    sys.stderr.write("DroidPy：套件橋接回傳無法辨識的事件。\\n")
                    sys.stderr.flush()
                    continue
                event_type = event.get("type")
                data = event.get("data", "")
                if event_type == "stdout":
                    sys.stdout.write(data)
                    sys.stdout.flush()
                elif event_type == "stderr":
                    sys.stderr.write(data)
                    sys.stderr.flush()
                elif event_type == "done":
                    done_exit_code = int(event.get("exitCode", 1))
        if done_exit_code is None:
            print(f"DroidPy：{provider_label} 套件橋接中斷，未收到完成狀態。", file=sys.stderr)
            return 1
        return done_exit_code
    except urllib.error.HTTPError as error:
        detail = error.read(2048).decode("utf-8", "replace")
        print(f"DroidPy：{provider_label} 套件橋接拒絕請求（HTTP {error.code}）。{detail}", file=sys.stderr)
        return 1
    except (OSError, urllib.error.URLError, TimeoutError) as error:
        print(
            f"DroidPy：無法連接{provider_label}套件橋接（{error.__class__.__name__}）。"
            "未執行直接 pip 操作。",
            file=sys.stderr,
        )
        return 1


def _run_official_pip_install(
    pip_arguments: list[str],
    *,
    environ=None,
    urlopen=None,
) -> int:
    """Forward the existing official-runtime install syntax to its authenticated bridge."""
    try:
        operation, package, prefer_binary = _parse_official_pip_install_arguments(pip_arguments)
    except ValueError as error:
        print(f"DroidPy：{error}", file=sys.stderr)
        return 2
    return _stream_pip_bridge_operation(
        operation,
        package,
        prefer_binary,
        endpoint="/official-pip-stream",
        provider_label="官方 CPython",
        environ=environ,
        urlopen=urlopen,
    )


def _run_official_pip_operation(arguments: list[str], *, environ=None, urlopen=None) -> int:
    try:
        operation, package, prefer_binary = _parse_pip_operation(arguments)
    except ValueError as error:
        print(f"DroidPy：{error}", file=sys.stderr)
        return 2
    return _stream_pip_bridge_operation(
        operation,
        package,
        prefer_binary,
        endpoint="/official-pip-stream",
        provider_label="官方 CPython",
        environ=environ,
        urlopen=urlopen,
    )


def _run_termux_pip_operation(arguments: list[str], *, environ=None, urlopen=None) -> int:
    try:
        operation, package, prefer_binary = _parse_pip_operation(arguments)
    except ValueError as error:
        print(f"DroidPy：{error}", file=sys.stderr)
        return 2
    return _stream_pip_bridge_operation(
        operation,
        package,
        prefer_binary,
        endpoint="/termux-pip-stream",
        provider_label="Termux Python",
        environ=environ,
        urlopen=urlopen,
    )


def pip_install_without_toolchain(
    pip_arguments: list[str],
    *,
    run_command=None,
    environ=None,
    urlopen=None,
) -> int:
    """Install through the selected provider without installing native toolchains."""
    if not pip_arguments:
        print("用法：droidpy_native.py pip-install <pip install arguments>", file=sys.stderr)
        return 2

    environment = os.environ if environ is None else environ
    provider = environment.get("DROIDPY_PYTHON_PROVIDER")
    if provider == "official-jni":
        return _run_official_pip_install(
            pip_arguments,
            environ=environment,
            urlopen=urlopen,
        )
    if provider == "termux":
        return _run_termux_pip_operation(
            ["install", *pip_arguments],
            environ=environment,
            urlopen=urlopen,
        )

    command = [sys.executable, "-m", "pip", "install", *pip_arguments]
    runner = run_command or _stream_command

    try:
        status, output = runner(command)
    except OSError as error:
        print(f"DroidPy pip 啟動失敗：{error}", file=sys.stderr)
        return 127

    if status != 0 and _MISSING_NATIVE_TOOL.search(output):
        print(
            "DroidPy：此套件目前沒有可用的相容預編譯套件或已配置的替代安裝路徑；"
            "原始碼建置需要 C/C++／Rust 工具。DroidPy 不會自動安裝這些工具，"
            "請改用相容的 Android wheel、套件庫預編譯版本或純 Python 替代套件。",
            file=sys.stderr,
        )
    return status


def pip_operation_without_toolchain(arguments: list[str], *, environ=None, urlopen=None) -> int:
    """Route terminal pip install/uninstall through the selected provider's transaction."""
    if not arguments:
        print("用法：pip install PACKAGE 或 pip uninstall -y PACKAGE", file=sys.stderr)
        return 2
    environment = os.environ if environ is None else environ
    provider = environment.get("DROIDPY_PYTHON_PROVIDER")
    if provider == "official-jni":
        return _run_official_pip_operation(arguments, environ=environment, urlopen=urlopen)
    if provider == "termux":
        return _run_termux_pip_operation(arguments, environ=environment, urlopen=urlopen)
    if arguments[0].lower() == "install":
        return pip_install_without_toolchain(arguments[1:], environ=environment, urlopen=urlopen)
    print("DroidPy：目前的 Python provider 不支援此受控 pip 操作。", file=sys.stderr)
    return 2


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="droidpy-native")
    sub = parser.add_subparsers(dest="action", required=True)
    sub.add_parser("doctor", help="檢查 Android／Python ABI 相容性")
    pip_install = sub.add_parser("pip-install", help="安裝套件；不會安裝或管理原生編譯工具")
    pip_install.add_argument("pip_args", nargs=argparse.REMAINDER)
    pip_operation = sub.add_parser("pip-operation", help="透過套件交易橋接安裝、升級或卸載套件")
    pip_operation.add_argument("pip_args", nargs=argparse.REMAINDER)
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
    if args.action == "pip-install":
        pip_args = args.pip_args[1:] if args.pip_args[:1] == ["--"] else args.pip_args
        return pip_install_without_toolchain(pip_args)
    if args.action == "pip-operation":
        pip_args = args.pip_args[1:] if args.pip_args[:1] == ["--"] else args.pip_args
        return pip_operation_without_toolchain(pip_args)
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
