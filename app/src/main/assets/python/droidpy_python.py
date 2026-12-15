#!/usr/bin/env python3
"""Route interactive terminal Python commands to DroidPy's selected JNI CPython."""

import json
import os
import select
import sys
import threading
import time
import urllib.error
import urllib.request

BRIDGE = os.environ.get("DROIDPY_BRIDGE_URL", "").rstrip("/")
TOKEN = os.environ.get("DROIDPY_BRIDGE_TOKEN", "")
ENTRY = ".droidpy-terminal-python.py"


def _request(path, payload, timeout=8):
    if not BRIDGE or not TOKEN:
        raise RuntimeError("DroidPy official Python bridge is unavailable; restart the terminal.")
    body = json.dumps(payload, ensure_ascii=True, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        BRIDGE + path,
        data=body,
        headers={"Content-Type": "application/json", "X-DroidPy-Token": TOKEN},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read().decode("utf-8", "replace")


def _send_input(stop_event):
    while not stop_event.is_set():
        try:
            readable, _, _ = select.select([sys.stdin], [], [], 0.1)
            if not readable:
                continue
            value = sys.stdin.readline()
            if value == "":
                return
            deadline = time.monotonic() + 4.0
            while not stop_event.is_set():
                try:
                    _request("/stdin", {"data": value, "appendNewline": False}, timeout=3)
                    break
                except urllib.error.HTTPError as error:
                    if error.code != 409 or time.monotonic() >= deadline:
                        return
                    time.sleep(0.05)
                except Exception:
                    return
        except (OSError, ValueError):
            return


def _consume_stream(path, payload, forward_input=False):
    stop_event = threading.Event()
    if forward_input:
        threading.Thread(
            target=_send_input, args=(stop_event,), name="DroidPy-stdin", daemon=True
        ).start()

    exit_code = 1
    body = json.dumps(payload, ensure_ascii=True, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        BRIDGE + path,
        data=body,
        headers={"Content-Type": "application/json", "X-DroidPy-Token": TOKEN},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=None) as response:
            for raw_line in response:
                if not raw_line.strip():
                    continue
                try:
                    event = json.loads(raw_line.decode("utf-8", "replace"))
                except ValueError:
                    sys.stderr.write(raw_line.decode("utf-8", "replace"))
                    continue
                kind = event.get("type")
                data = event.get("data", "")
                if kind == "stdout":
                    sys.stdout.write(data)
                    sys.stdout.flush()
                elif kind == "stderr":
                    sys.stderr.write(data)
                    sys.stderr.flush()
                elif kind == "done":
                    exit_code = int(event.get("exitCode", 1))
    except urllib.error.HTTPError as error:
        try:
            detail = error.read().decode("utf-8", "replace")
        except Exception:
            detail = str(error)
        sys.stderr.write(detail + ("" if detail.endswith("\n") else "\n"))
        exit_code = 1
    except Exception as error:
        sys.stderr.write("DroidPy Python bridge failed: " + str(error) + "\n")
        exit_code = 1
    finally:
        stop_event.set()
    return exit_code


def _python_source(arguments):
    cwd = os.getcwd()
    return "\n".join(
        [
            "import code, os, runpy, sys",
            "os.chdir(" + repr(cwd) + ")",
            "_droidpy_args = " + repr(arguments),
            "if not _droidpy_args:",
            "    code.interact(banner='Python ' + sys.version.split()[0] + ' (DroidPy official runtime)', exitmsg='')",
            "elif _droidpy_args[0] in ('--version', '-V'):",
            "    print('Python ' + sys.version.split()[0])",
            "elif _droidpy_args[0] == '--help':",
            "    print('usage: python [option] ... [-c cmd | -m mod | file] [arg] ...')",
            "elif _droidpy_args[0] == '-c':",
            "    if len(_droidpy_args) < 2:",
            "        raise SystemExit('argument expected for -c')",
            "    sys.path[0] = ''",
            "    sys.argv = ['-c'] + _droidpy_args[2:]",
            "    _droidpy_globals = {'__name__': '__main__', '__file__': '<string>'}",
            "    exec(compile(_droidpy_args[1], '<string>', 'exec'), _droidpy_globals, _droidpy_globals)",
            "elif _droidpy_args[0] == '-m':",
            "    if len(_droidpy_args) < 2:",
            "        raise SystemExit('argument expected for -m')",
            "    sys.path[0] = ''",
            "    sys.argv = _droidpy_args[1:]",
            "    runpy.run_module(_droidpy_args[1], run_name='__main__', alter_sys=True)",
            "elif _droidpy_args[0] == '-':",
            "    raise SystemExit('DroidPy terminal Python does not support reading a program from stdin yet')",
            "else:",
            "    _droidpy_script = os.path.abspath(_droidpy_args[0])",
            "    sys.path[0] = os.path.dirname(_droidpy_script)",
            "    sys.argv = [_droidpy_script] + _droidpy_args[1:]",
            "    runpy.run_path(_droidpy_script, run_name='__main__')",
        ]
    )


def _run_pip(arguments):
    if not arguments:
        sys.stderr.write("usage: python -m pip install PACKAGE | uninstall PACKAGE | list\n")
        return 2
    command = arguments[0]
    if command in ("--version", "-V"):
        source = "import pip; print('pip ' + pip.__version__)"
        return _consume_stream(
            "/run-stream",
            {"entry": ENTRY, "files": [{"name": ENTRY, "content": source}], "columns": 80, "rows": 24},
        )
    if command in ("install", "uninstall"):
        rest = arguments[1:]
        if any(flag in rest for flag in ("-r", "--requirement", "-e", "--editable")):
            sys.stderr.write("DroidPy terminal pip currently accepts package requirements, not requirement files or editable installs.\n")
            return 2
        packages = []
        skip_value = False
        for item in rest:
            if skip_value:
                skip_value = False
                continue
            if item in ("--trusted-host",):
                skip_value = True
                continue
            if item.startswith("-"):
                continue
            packages.append(item)
        if not packages:
            sys.stderr.write("DroidPy: a package requirement is required.\n")
            return 2
        operation = "upgrade" if command == "install" and ("--upgrade" in rest or "-U" in rest) else command
        trusted = "--trusted-host" in rest
        prefer_binary = "--prefer-binary" in rest or "--only-binary=:all:" in rest
        result = 0
        for package in packages:
            result = _consume_stream(
                "/official-pip-stream",
                {
                    "operation": operation,
                    "package": package,
                    "trustedHost": trusted,
                    "preferBinary": prefer_binary,
                },
            )
            if result != 0:
                break
        return result
    if command == "list":
        return _consume_stream("/official-pip-stream", {"operation": "list"})
    if command == "outdated":
        return _consume_stream("/official-pip-stream", {"operation": "outdated"})
    sys.stderr.write("DroidPy: python -m pip supports install, uninstall, list, outdated and --version in the official terminal runtime.\n")
    return 2


def main():
    if not BRIDGE or not TOKEN:
        sys.stderr.write("DroidPy official Python bridge is unavailable; restart the terminal.\n")
        return 126
    arguments = sys.argv[1:]
    if len(arguments) >= 2 and arguments[0] == "-m" and arguments[1] == "pip":
        return _run_pip(arguments[2:])
    payload = {
        "entry": ENTRY,
        "files": [{"name": ENTRY, "content": _python_source(arguments)}],
        "columns": 80,
        "rows": 24,
    }
    interactive = not arguments or (arguments and arguments[0] not in ("--version", "-V", "--help"))
    return _consume_stream("/run-stream", payload, forward_input=bool(interactive))


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except KeyboardInterrupt:
        try:
            _request("/stop", {"source": "terminal-python-command"}, timeout=3)
        except Exception:
            pass
        raise SystemExit(130)
