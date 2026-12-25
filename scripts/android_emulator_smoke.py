#!/usr/bin/env python3
"""Install, launch and exercise the signed DroidPy Beta APK on an Android 11 AVD."""
from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path


PACKAGE_NAME = "org.droidpy.next.beta"
ANDROID_API = "30"


def run_adb(*args: str, timeout: int = 30, check: bool = True) -> str:
    result = subprocess.run(
        ["adb", *args],
        capture_output=True,
        text=True,
        timeout=timeout,
        check=False,
    )
    if check and result.returncode != 0:
        raise RuntimeError(
            f"adb {' '.join(args)} failed (exit={result.returncode})\n"
            f"stdout:\n{result.stdout}\nstderr:\n{result.stderr}"
        )
    return result.stdout.strip()


def parse_bounds(value: str) -> tuple[int, int, int, int] | None:
    match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", value or "")
    if not match:
        return None
    return tuple(int(part) for part in match.groups())


def find_matching_bounds(
    root: ET.Element,
    *,
    text: str | None = None,
    content_desc: str | None = None,
    hint: str | None = None,
    after_y: int | None = None,
    clickable: bool = True,
) -> tuple[int, int, int, int] | None:
    parents = {child: parent for parent in root.iter() for child in parent}
    matches: list[tuple[int, tuple[int, int, int, int]]] = []
    for node in root.iter("node"):
        attrs = node.attrib
        if attrs.get("visible-to-user", "true") != "true":
            continue
        if not (
            (text is not None and attrs.get("text") == text)
            or (content_desc is not None and attrs.get("content-desc") == content_desc)
            or (hint is not None and attrs.get("hint") == hint)
        ):
            continue
        node_bounds = parse_bounds(attrs.get("bounds", ""))
        if node_bounds is None:
            continue
        center_y = (node_bounds[1] + node_bounds[3]) // 2
        if after_y is not None and center_y <= after_y:
            continue

        chosen = node
        if clickable:
            ancestor = node
            while ancestor is not None and ancestor.attrib.get("clickable") != "true":
                ancestor = parents.get(ancestor)
            if ancestor is None:
                continue
            chosen = ancestor
        else:
            ancestor = node
            while ancestor is not None:
                if (ancestor.attrib.get("focusable") == "true" or
                        "EditText" in ancestor.attrib.get("class", "")):
                    chosen = ancestor
                    break
                ancestor = parents.get(ancestor)

        bounds = parse_bounds(chosen.attrib.get("bounds", ""))
        if bounds is None:
            continue
        y = (bounds[1] + bounds[3]) // 2
        matches.append((y, bounds))

    if not matches:
        return None
    return min(matches, key=lambda item: item[0])[1]


class AndroidEmulatorSmoke:
    def __init__(self, apk: Path, evidence_dir: Path, package_name: str = PACKAGE_NAME):
        self.apk = apk
        self.evidence_dir = evidence_dir
        self.package_name = package_name
        self.evidence_dir.mkdir(parents=True, exist_ok=True)

    def save_logcat(self) -> None:
        result = subprocess.run(
            ["adb", "logcat", "-d", "-v", "time"],
            capture_output=True,
            text=True,
            timeout=45,
            check=False,
        )
        output = result.stdout + ("\n" + result.stderr if result.stderr else "")
        path = self.evidence_dir / "logcat.txt"
        path.write_text(output, encoding="utf-8")
        if not path.is_file() or path.stat().st_size == 0:
            raise RuntimeError("logcat evidence was not written")

    def dump_ui(self, name: str) -> ET.Element:
        remote = f"/sdcard/droidpy-{name}.xml"
        run_adb("shell", "uiautomator", "dump", remote, timeout=45)
        local = self.evidence_dir / f"{name}.xml"
        run_adb("pull", remote, str(local), timeout=45)
        if not local.is_file() or local.stat().st_size == 0:
            raise RuntimeError(f"UI hierarchy file missing or empty: {local}")
        return ET.parse(local).getroot()

    def screenshot(self, name: str) -> None:
        remote = f"/sdcard/droidpy-{name}.png"
        run_adb("shell", "screencap", "-p", remote, timeout=30)
        local = self.evidence_dir / f"{name}.png"
        run_adb("pull", remote, str(local), timeout=30)
        if not local.is_file() or local.stat().st_size == 0:
            raise RuntimeError(f"Screenshot missing or empty: {local}")

    def tap(self, bounds: tuple[int, int, int, int]) -> None:
        left, top, right, bottom = bounds
        x = (left + right) // 2
        y = (top + bottom) // 2
        run_adb("shell", "input", "tap", str(x), str(y))
        time.sleep(1.0)

    def tap_text(
        self,
        *,
        text: str | None = None,
        content_desc: str | None = None,
        hint: str | None = None,
        after_y: int | None = None,
        clickable: bool = True,
    ) -> tuple[int, int, int, int]:
        root = self.dump_ui("interaction")
        bounds = find_matching_bounds(
            root,
            text=text,
            content_desc=content_desc,
            hint=hint,
            after_y=after_y,
            clickable=clickable,
        )
        if bounds is None:
            raise RuntimeError(
                f"UI target not found: text={text!r}, content_desc={content_desc!r}, hint={hint!r}"
            )
        self.tap(bounds)
        return bounds

    def wait_for_ui_text(
        self,
        expected: str,
        timeout: int = 30,
        failure_texts: tuple[str, ...] = (),
    ) -> ET.Element:
        deadline = time.monotonic() + timeout
        last_root: ET.Element | None = None
        while time.monotonic() < deadline:
            last_root = self.dump_ui("wait")
            visible = " ".join(
                node.attrib.get("text", "")
                for node in last_root.iter("node")
                if node.attrib.get("visible-to-user", "true") == "true"
            )
            for failure in failure_texts:
                if failure in visible:
                    raise RuntimeError(f"UI reported failure while waiting for {expected!r}: {visible[:3000]}")
            if expected in visible:
                return last_root
            time.sleep(2)
        visible = " ".join(node.attrib.get("text", "") for node in last_root.iter("node")) if last_root is not None else ""
        raise RuntimeError(f"UI text did not appear: {expected!r}; current text={visible[:3000]}")

    def tap_text_scrolling(self, text: str, attempts: int = 5, clickable: bool = False) -> tuple[int, int, int, int]:
        for _ in range(attempts):
            root = self.dump_ui("scroll-search")
            bounds = find_matching_bounds(root, text=text, clickable=clickable)
            if bounds is not None:
                self.tap(bounds)
                return bounds
            run_adb("shell", "input", "swipe", "540", "1500", "540", "520", "450")
            time.sleep(0.5)
        raise RuntimeError(f"UI text did not become visible after scrolling: {text!r}")

    def wait_for_runtime(self, timeout: int = 300) -> str:
        deadline = time.monotonic() + timeout
        last_log = ""
        while time.monotonic() < deadline:
            last_log = run_adb("logcat", "-d", "-s", "DroidPyRuntimeStartup", timeout=30, check=False)
            if "startup_failed" in last_log:
                raise RuntimeError("DroidPy runtime startup failed:\n" + last_log[-12000:])
            if "startup_ready" in last_log:
                return last_log
            pid = run_adb("shell", "pidof", self.package_name, check=False)
            if not pid:
                raise RuntimeError("DroidPy process exited before runtime startup completed")
            time.sleep(2)
        raise RuntimeError("Timed out waiting for DroidPyRuntimeStartup startup_ready:\n" + last_log[-12000:])

    def run(self) -> None:
        if not self.apk.is_file() or self.apk.stat().st_size <= 0:
            raise RuntimeError(f"Beta APK is missing or empty: {self.apk}")

        api = run_adb("shell", "getprop", "ro.build.version.sdk")
        abilist = run_adb("shell", "getprop", "ro.product.cpu.abilist")
        if api != ANDROID_API:
            raise RuntimeError(f"Expected Android API {ANDROID_API}, emulator reports {api}")
        if "arm64-v8a" not in abilist:
            raise RuntimeError(f"Android 11 emulator lacks ARM64 native bridge ABI: {abilist}")

        run_adb("shell", "settings", "put", "global", "window_animation_scale", "0")
        run_adb("shell", "settings", "put", "global", "transition_animation_scale", "0")
        run_adb("shell", "settings", "put", "global", "animator_duration_scale", "0")
        install_output = run_adb("install", "-r", str(self.apk), timeout=180)
        if "Success" not in install_output:
            raise RuntimeError("APK installation did not report Success: " + install_output)
        installed_path = run_adb("shell", "pm", "path", self.package_name)
        if "package:" not in installed_path:
            raise RuntimeError("Package manager cannot find installed DroidPy APK")

        run_adb("shell", "pm", "grant", self.package_name, "android.permission.READ_EXTERNAL_STORAGE")
        run_adb("shell", "pm", "grant", self.package_name, "android.permission.WRITE_EXTERNAL_STORAGE")
        run_adb("shell", "am", "force-stop", self.package_name)
        run_adb("shell", "monkey", "-p", self.package_name, "1")
        self.wait_for_runtime()
        pid = run_adb("shell", "pidof", self.package_name)
        if not pid:
            raise RuntimeError("DroidPy did not remain running after launch")

        self.screenshot("home")
        home = self.dump_ui("home")
        if find_matching_bounds(home, content_desc="設定") is None:
            raise RuntimeError("DroidPy home screen does not expose the Settings action")

        self.tap_text(content_desc="設定")
        self.wait_for_ui_text("設定", timeout=20)
        self.tap_text(text="套件管理")
        self.wait_for_ui_text("套件管理", timeout=20)
        self.wait_for_ui_text("裝置架構", timeout=45)
        self.screenshot("package-manager")

        field_bounds = self.tap_text_scrolling("套件名稱或關鍵字", clickable=False)
        run_adb("shell", "input", "text", "idna")
        run_adb("shell", "input", "keyevent", "4")
        time.sleep(1)
        self.dump_ui("package-search")
        self.tap_text(text="安裝", after_y=field_bounds[3])
        self.wait_for_ui_text("操作已完成", timeout=600, failure_texts=("操作失敗", "Operation failed"))
        self.screenshot("package-install-result")
        self.tap_text(text="關閉")
        deadline = time.monotonic() + 60
        installed = False
        while time.monotonic() < deadline:
            root = self.dump_ui("installed-package-check")
            matches = [
                node for node in root.iter("node")
                if node.attrib.get("text", "").strip().lower() == "idna"
            ]
            if len(matches) >= 2:
                installed = True
                break
            time.sleep(2)
        if not installed:
            raise RuntimeError("Package install completed but idna did not appear in the refreshed installed list")

        self.screenshot("package-installed")
        self.dump_ui("package-installed")
        self.save_logcat()
        print(f"Android emulator smoke passed: package={self.package_name}, api={api}, abi={abilist}, pid={pid}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True, type=Path)
    parser.add_argument("--evidence-dir", required=True, type=Path)
    parser.add_argument("--package", default=PACKAGE_NAME)
    args = parser.parse_args()
    smoke = AndroidEmulatorSmoke(args.apk, args.evidence_dir, args.package)
    try:
        smoke.run()
    except Exception:
        try:
            smoke.screenshot("failure")
        except Exception as capture_error:
            print(f"Could not capture failure screenshot: {capture_error}", file=sys.stderr)
        try:
            smoke.dump_ui("failure")
        except Exception as capture_error:
            print(f"Could not capture failure hierarchy: {capture_error}", file=sys.stderr)
        try:
            smoke.save_logcat()
        except Exception as capture_error:
            print(f"Could not save failure logcat: {capture_error}", file=sys.stderr)
        raise
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
