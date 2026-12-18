#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DroidPy Android Python ABI / wheel-tag diagnostic.

Run this script inside DroidPy's embedded Termux Python runtime:
    python DroidPy_Android_Wheel_ABI_診斷.py

It reports the active interpreter's ABI and pip-compatible wheel tags. It does
not install packages, access the network, or modify the runtime.
"""
from __future__ import annotations

import json
import platform
import sys
import sysconfig
from importlib import metadata


CANDIDATE_WHEELS = {
    "curl_cffi_cp314_android_arm64": {
        "filename": "curl_cffi-0.17.1-cp314-cp314-android_24_arm64_v8a.whl",
        "tag": "cp314-cp314-android_24_arm64_v8a",
    },
    "curl_cffi_cp315_android_arm64": {
        "filename": "curl_cffi-0.17.1-cp315-cp315-android_24_arm64_v8a.whl",
        "tag": "cp315-cp315-android_24_arm64_v8a",
    },
}


def _get_supported_tags():
    """Read pip's actual supported tags, with packaging as a fallback."""
    errors = []
    for module_name in ("pip._vendor.packaging.tags", "packaging.tags"):
        try:
            module = __import__(module_name, fromlist=["sys_tags"])
            return [str(tag) for tag in module.sys_tags()], module_name, errors
        except Exception as exc:
            errors.append("{}: {}".format(module_name, type(exc).__name__))
    return [], None, errors


def _distribution_version(name):
    try:
        return metadata.version(name)
    except metadata.PackageNotFoundError:
        return None
    except Exception as exc:
        return "unavailable ({})".format(type(exc).__name__)


def collect_report():
    supported_tags, tag_source, tag_errors = _get_supported_tags()
    supported_tag_set = set(supported_tags)

    config_vars = {
        "SOABI": sysconfig.get_config_var("SOABI"),
        "EXT_SUFFIX": sysconfig.get_config_var("EXT_SUFFIX"),
        "MULTIARCH": sysconfig.get_config_var("MULTIARCH"),
        "LDVERSION": sysconfig.get_config_var("LDVERSION"),
        "Py_ENABLE_SHARED": sysconfig.get_config_var("Py_ENABLE_SHARED"),
        "ABIFLAGS": sysconfig.get_config_var("ABIFLAGS"),
    }

    wheel_checks = {}
    for name, wheel in CANDIDATE_WHEELS.items():
        wheel_checks[name] = {
            "filename": wheel["filename"],
            "tag": wheel["tag"],
            "tag_is_supported": wheel["tag"] in supported_tag_set,
        }

    return {
        "diagnostic": "DroidPy Android Python ABI / wheel-tag diagnostic",
        "schema_version": 1,
        "python": {
            "version": sys.version,
            "version_info": list(sys.version_info[:]),
            "implementation": sys.implementation.name,
            "implementation_version": list(sys.implementation.version),
            "executable": sys.executable,
            "prefix": sys.prefix,
            "base_prefix": sys.base_prefix,
            "platform": sys.platform,
            "machine": platform.machine(),
            "architecture": list(platform.architecture()),
            "libc": list(platform.libc_ver()),
        },
        "sysconfig": {
            "platform": sysconfig.get_platform(),
            "config_vars": config_vars,
        },
        "packages": {
            "pip": _distribution_version("pip"),
            "packaging": _distribution_version("packaging"),
        },
        "wheel_tag_probe": {
            "tag_source": tag_source,
            "tag_count": len(supported_tags),
            "candidate_wheels": wheel_checks,
            "supported_tags": supported_tags,
            "tag_errors": tag_errors,
        },
    }


def main():
    report = collect_report()
    print("=== DroidPy Android Python ABI 診斷 ===")
    python_info = report["python"]
    config = report["sysconfig"]
    print("Python：{} ({})".format(
        python_info["version"].split()[0], python_info["implementation"]))
    print("架構：{} / sys.platform={}".format(
        python_info["machine"], python_info["platform"]))
    print("Python platform：{}".format(config["platform"]))
    print("SOABI：{}".format(config["config_vars"]["SOABI"]))
    print("EXT_SUFFIX：{}".format(config["config_vars"]["EXT_SUFFIX"]))
    print("pip：{}".format(report["packages"]["pip"] or "未安裝"))
    print("支援 wheel tags：{}".format(report["wheel_tag_probe"]["tag_count"]))
    for name, result in report["wheel_tag_probe"]["candidate_wheels"].items():
        status = "MATCH" if result["tag_is_supported"] else "NO MATCH"
        print("{}：{}".format(name, status))
    print()
    print("=== 完整 JSON（請整段回傳，勿刪除 supported_tags）===")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
