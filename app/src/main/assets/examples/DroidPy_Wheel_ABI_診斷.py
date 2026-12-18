#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Probe the active DroidPy/Termux Python ABI and pip wheel compatibility tags.

Run this inside DroidPy's Python runtime. It performs no network access and
does not install or modify packages.
"""
from __future__ import annotations

import json
import platform
import sys
import sysconfig


CANDIDATE_WHEELS = (
    "cp314-cp314-android_24_arm64_v8a",
    "cp315-cp315-android_24_arm64_v8a",
)


def _supported_tags():
    """Return pip's supported tags, with a packaging fallback."""
    try:
        from pip._vendor.packaging.tags import sys_tags
        return list(sys_tags()), "pip._vendor.packaging.tags"
    except Exception:
        try:
            from packaging.tags import sys_tags
            return list(sys_tags()), "packaging.tags"
        except Exception as exc:
            return [], "unavailable: {}".format(type(exc).__name__)


def _pip_version():
    try:
        import pip
        return getattr(pip, "__version__", "unknown")
    except Exception:
        return None


def build_report():
    tags, tag_source = _supported_tags()
    supported = {str(tag) for tag in tags}
    config_vars = {}
    for key in ("SOABI", "EXT_SUFFIX", "MULTIARCH", "LDVERSION",
                "Py_ENABLE_SHARED", "ABIFLAGS"):
        try:
            config_vars[key] = sysconfig.get_config_var(key)
        except Exception as exc:
            config_vars[key] = "error: {}".format(type(exc).__name__)

    candidates = {
        wheel_tag: wheel_tag in supported
        for wheel_tag in CANDIDATE_WHEELS
    }
    return {
        "python": {
            "version": sys.version,
            "version_info": list(sys.version_info[:5]),
            "implementation": platform.python_implementation(),
            "executable": sys.executable,
            "sys_platform": sys.platform,
            "machine": platform.machine(),
            "architecture": list(platform.architecture()),
            "platform": sysconfig.get_platform(),
        },
        "sysconfig": config_vars,
        "pip": {
            "version": _pip_version(),
            "tag_source": tag_source,
            "supported_tag_count": len(tags),
            "candidate_wheel_tags": candidates,
            "top_supported_tags": [str(tag) for tag in tags[:30]],
        },
        "interpretation": {
            "curl_cffi_cp314_android_arm64_candidate": candidates[
                "cp314-cp314-android_24_arm64_v8a"
            ],
            "curl_cffi_cp315_android_arm64_candidate": candidates[
                "cp315-cp315-android_24_arm64_v8a"
            ],
            "warning": (
                "A matching tag is necessary but not sufficient. Native "
                "libraries, Android API level, dependencies and runtime "
                "loading still require an installation/import test."
            ),
        },
    }


def main():
    report = build_report()
    print("DroidPy / Termux Python Wheel ABI 診斷")
    print("=" * 52)
    print("Python:", report["python"]["version"].splitlines()[0])
    print("Implementation:", report["python"]["implementation"])
    print("Machine:", report["python"]["machine"])
    print("Platform:", report["python"]["platform"])
    print("SOABI:", report["sysconfig"].get("SOABI"))
    print("EXT_SUFFIX:", report["sysconfig"].get("EXT_SUFFIX"))
    print("MULTIARCH:", report["sysconfig"].get("MULTIARCH"))
    print("pip:", report["pip"]["version"])
    print("Supported tags:", report["pip"]["supported_tag_count"])
    print()
    for wheel_tag, matches in report["pip"]["candidate_wheel_tags"].items():
        print("{}: {}".format(wheel_tag, "MATCH" if matches else "NO MATCH"))
    print()
    print("完整 JSON 診斷資料：")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print()
    print("請將完整輸出貼回 DroidPy 診斷對話；此腳本不連網、不安裝套件。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
