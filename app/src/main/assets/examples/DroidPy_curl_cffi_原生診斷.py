#!/usr/bin/env python3
# -*- coding: utf-8 -*-
# SPDX-License-Identifier: GPL-3.0-only
"""Diagnose curl_cffi native loading and yt-dlp impersonation support on-device.

Run inside DroidPy's embedded Python runtime. This script does not access the
network, install packages, or modify the Python environment.
"""
from __future__ import annotations

import importlib
import json
import platform
import sys
import sysconfig
from pathlib import Path


def _native_library_names(package_file: str) -> list[str]:
    """List bundled shared-library filenames without loading or modifying them."""
    package_dir = Path(package_file).resolve().parent
    candidates = list(package_dir.glob("*.so"))
    candidates.extend((package_dir.parent / "curl_cffi.libs").glob("*.so"))
    return sorted({path.name for path in candidates if path.is_file()})


def _target_label(target: object) -> str:
    """Format yt-dlp's private ImpersonateTarget object defensively."""
    fields = (
        getattr(target, "client", None),
        getattr(target, "version", None),
        getattr(target, "os", None),
        getattr(target, "os_version", None),
    )
    values = [str(value) for value in fields if value]
    return "-".join(values) if values else str(target)


def run_diagnostic() -> dict:
    report: dict = {
        "runtime": {
            "python": sys.version.splitlines()[0],
            "implementation": platform.python_implementation(),
            "machine": platform.machine(),
            "platform": sysconfig.get_platform(),
            "soabi": sysconfig.get_config_var("SOABI"),
        },
        "curl_cffi": {
            "status": "NOT_CHECKED",
            "version": None,
            "module": None,
            "bundled_native_libraries": [],
            "session_init": "NOT_CHECKED",
            "impersonation_session_init": "NOT_CHECKED",
            "error": None,
        },
        "yt_dlp": {
            "status": "NOT_CHECKED",
            "version": None,
            "curl_cffi_handler": False,
            "available_target_count": 0,
            "targets": [],
            "error": None,
        },
    }

    try:
        curl_cffi = importlib.import_module("curl_cffi")
        curl_requests = importlib.import_module("curl_cffi.requests")
        report["curl_cffi"]["version"] = getattr(curl_cffi, "__version__", "unknown")
        report["curl_cffi"]["module"] = getattr(curl_cffi, "__file__", None)
        if report["curl_cffi"]["module"]:
            report["curl_cffi"]["bundled_native_libraries"] = _native_library_names(
                report["curl_cffi"]["module"]
            )

        # Session construction creates the native Curl handle and loads its
        # bundled libcurl/OpenSSL dependencies without sending an HTTP request.
        session = curl_requests.Session()
        try:
            if getattr(session, "curl", None) is None:
                raise RuntimeError("curl_cffi Session did not create a Curl handle")
        finally:
            session.close()
        report["curl_cffi"]["session_init"] = "PASS"

        # Exercise the browser-impersonation configuration path locally only.
        impersonation_session = curl_requests.Session(impersonate="chrome")
        try:
            if getattr(impersonation_session, "curl", None) is None:
                raise RuntimeError("impersonation Session did not create a Curl handle")
        finally:
            impersonation_session.close()
        report["curl_cffi"]["impersonation_session_init"] = "PASS"
        report["curl_cffi"]["status"] = "PASS"
    except Exception as exc:
        report["curl_cffi"]["status"] = "FAIL"
        report["curl_cffi"]["error"] = "{}: {}".format(type(exc).__name__, exc)

    try:
        yt_dlp = importlib.import_module("yt_dlp")
        youtube_dl_module = importlib.import_module("yt_dlp.YoutubeDL")
        YoutubeDL = youtube_dl_module.YoutubeDL
        report["yt_dlp"]["version"] = getattr(
            getattr(yt_dlp, "version", None), "__version__", "unknown"
        )
        ydl = YoutubeDL({"quiet": True, "no_warnings": True, "cachedir": False})
        get_targets = getattr(ydl, "_get_available_impersonate_targets", None)
        if not callable(get_targets):
            raise RuntimeError("yt-dlp does not expose its impersonation target probe")

        available_targets = get_targets()
        report["yt_dlp"]["available_target_count"] = len(available_targets)
        for target, handler in available_targets:
            handler_name = str(handler)
            report["yt_dlp"]["targets"].append({
                "target": _target_label(target),
                "handler": handler_name,
            })
            if handler_name == "curl_cffi":
                report["yt_dlp"]["curl_cffi_handler"] = True

        if report["yt_dlp"]["curl_cffi_handler"]:
            report["yt_dlp"]["status"] = "PASS"
        else:
            report["yt_dlp"]["status"] = "FAIL"
            report["yt_dlp"]["error"] = (
                "yt-dlp did not register any available curl_cffi impersonation targets"
            )
    except Exception as exc:
        report["yt_dlp"]["status"] = "FAIL"
        report["yt_dlp"]["error"] = "{}: {}".format(type(exc).__name__, exc)

    return report


def main() -> int:
    report = run_diagnostic()
    print("DroidPy / curl_cffi 原生相容性診斷")
    print("=" * 52)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print()
    print("此診斷不連網、不安裝套件、不修改環境。")

    curl_ok = report["curl_cffi"]["status"] == "PASS"
    ytdlp_ok = report["yt_dlp"]["status"] == "PASS"
    if curl_ok and ytdlp_ok:
        print("RESULT: PASS — curl_cffi 原生載入與 yt-dlp impersonation 整合正常")
        return 0
    if not curl_ok:
        print("RESULT: FAIL — curl_cffi 匯入或原生 Session 初始化失敗")
        return 1
    print("RESULT: PARTIAL — curl_cffi 可載入，但 yt-dlp 整合尚未通過")
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
