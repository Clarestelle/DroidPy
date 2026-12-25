# -*- coding: utf-8 -*-
"""
🌸 DroidPy 酒店前台 🌸
腳本是客人，酒店全力配合：客人 import 缺套件時，
前台透過 DroidPy 背景套件安裝服務安裝後重試 import。
設定環境變數 DROIDPY_HOTEL=0 可關閉自動安裝。
"""
import importlib
import importlib.abc
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

# import 名稱 → PyPI 套件名稱（不一致的常見對照）
MODULE_TO_PACKAGE = {
    "PIL": "Pillow", "cv2": "opencv-python", "yaml": "PyYAML",
    "bs4": "beautifulsoup4", "sklearn": "scikit-learn",
    "Crypto": "pycryptodome", "dotenv": "python-dotenv",
    "dateutil": "python-dateutil", "jwt": "PyJWT",
    "serial": "pyserial", "usb": "pyusb", "wx": "wxPython",
    "gi": "PyGObject", "OpenSSL": "pyOpenSSL",
    "attr": "attrs", "attrs": "attrs", "magic": "python-magic",
    "docx": "python-docx", "pptx": "python-pptx",
    "fitz": "PyMuPDF", "pdfplumber": "pdfplumber",
    "telegram": "python-telegram-bot", "discord": "discord.py",
    "moviepy": "moviepy", "skimage": "scikit-image",
    "mpl_toolkits": "matplotlib", "pylab": "matplotlib",
}

# 成功安裝後不重複安裝；失敗則冷卻一段時間，避免每次 import 都打網路。
_tried = set()
_failed_until = {}
_FAILURE_RETRY_SECONDS = 30
_INSTALL_TIMEOUT_SECONDS = 660


def _enabled():
    return os.environ.get("DROIDPY_HOTEL", "0") == "1"


def _install(package):
    print(f"🌸 酒店前台：客人需要 {package}，正在送到房間…", flush=True)
    home = os.environ.get("HOME") or os.path.expanduser("~")
    pip_launcher = os.path.join(home, ".droidpy_bin", "pip")

    # 先確認 DroidPy 的 pip 啟動器存在；實際安裝政策由 Kotlin resolver 統一決定。
    if not os.path.isfile(pip_launcher) or not os.access(pip_launcher, os.X_OK):
        print(f"💦 {package} 安裝失敗：找不到可執行的 DroidPy pip 啟動器：{pip_launcher}",
              flush=True)
        return False

    bridge_url = os.environ.get("DROIDPY_BRIDGE_URL", "").strip()
    package_token = os.environ.get("DROIDPY_PACKAGE_INSTALL_TOKEN", "").strip()
    if not bridge_url or not package_token:
        print("💦 酒店背景安裝服務未就緒：Bridge URL 或套件專用 token 缺失",
              flush=True)
        return False

    try:
        parsed = urllib.parse.urlsplit(bridge_url)
        bridge_port = parsed.port
    except ValueError as error:
        print(f"💦 酒店背景安裝服務 URL 無效：{error}", flush=True)
        return False
    if (parsed.scheme != "http" or parsed.hostname != "127.0.0.1" or
            bridge_port is None or parsed.path not in ("", "/") or parsed.query or parsed.fragment):
        print("💦 酒店背景安裝服務拒絕非本機 Bridge URL", flush=True)
        return False

    url = bridge_url.rstrip("/") + "/install-background"
    request = urllib.request.Request(
        url,
        data=json.dumps({"mode": "pip", "target": package}).encode("utf-8"),
        headers={
            "Content-Type": "application/json",
            "X-DroidPy-Package-Token": package_token,
        },
        method="POST",
    )

    try:
        with urllib.request.urlopen(request, timeout=_INSTALL_TIMEOUT_SECONDS) as response:
            raw = response.read()
        result = json.loads(raw.decode("utf-8"))
        exit_code = result.get("exitCode", 1)
        if result.get("ok") is True and result.get("operationCompleted") is True and exit_code == 0:
            print(f"✨ {package} 安裝程序完成（exit=0）；正在刷新 Python 匯入快取",
                  flush=True)
            importlib.invalidate_caches()
            return True

        detail = result.get("stderr") or result.get("stdout") or result.get("error") or "Bridge 未提供錯誤輸出"
        print(f"💦 {package} 安裝失敗（exit={exit_code}）：{str(detail)[-1000:]}",
              flush=True)
    except urllib.error.HTTPError as error:
        try:
            detail = error.read().decode("utf-8", errors="replace")
        except OSError:
            detail = str(error)
        print(f"💦 {package} 背景安裝 HTTP 失敗（status={error.code}）：{detail[-1000:]}",
              flush=True)
    except urllib.error.URLError as error:
        print(f"💦 {package} 無法連接 DroidPy 背景安裝服務：{error.reason}",
              flush=True)
    except TimeoutError as error:
        print(f"💦 {package} 背景安裝逾時（{_INSTALL_TIMEOUT_SECONDS}s）：{error}",
              flush=True)
    except (OSError, ValueError, json.JSONDecodeError) as error:
        print(f"💦 {package} 背景安裝回應無效或讀取失敗：{type(error).__name__}: {error}",
              flush=True)
    except Exception as error:
        print(f"💦 {package} 背景安裝發生未預期錯誤：{type(error).__name__}: {error}",
              flush=True)
    return False


class _HotelFinder(importlib.abc.MetaPathFinder):
    """客人找不到東西時，前台呼叫 DroidPy 共用相容性安裝政策。"""

    def find_spec(self, fullname, path=None, target=None):
        # pip 自己執行時不介入，避免遞迴安裝卡死。
        if "pip" in sys.modules or "_distutils_hack" in sys.modules:
            return None
        if not _enabled() or "." in fullname or fullname in _tried:
            return None
        if fullname.startswith("_") or fullname in sys.builtin_module_names:
            return None

        retry_at = _failed_until.get(fullname, 0)
        if time.monotonic() < retry_at:
            return None

        package = MODULE_TO_PACKAGE.get(fullname, fullname)
        if not _install(package):
            _failed_until[fullname] = time.monotonic() + _FAILURE_RETRY_SECONDS
            return None

        # pip 回報成功不等於 Python 已能 import；必須找到真正的 module spec。
        importlib.invalidate_caches()
        for finder in sys.meta_path:
            if finder is self:
                continue
            try:
                spec = finder.find_spec(fullname, path, target)
            except Exception:
                spec = None
            if spec is not None:
                _tried.add(fullname)
                _failed_until.pop(fullname, None)
                return spec

        _failed_until[fullname] = time.monotonic() + _FAILURE_RETRY_SECONDS
        print(f"💦 {package} 安裝指令已完成，但 Python 仍找不到模組 {fullname}",
              flush=True)
        return None


def install_hotel():
    if not any(isinstance(f, _HotelFinder) for f in sys.meta_path):
        sys.meta_path.append(_HotelFinder())
    return True


install_hotel()
