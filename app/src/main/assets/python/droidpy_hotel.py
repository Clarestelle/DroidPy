# -*- coding: utf-8 -*-
"""
🌸 DroidPy 酒店前台 🌸
腳本是客人，酒店全力配合：客人 import 缺套件時，
前台透過 DroidPy 受管理的 pip 啟動器安裝後重試 import。
設定環境變數 DROIDPY_HOTEL=0 可關閉自動安裝。
"""
import importlib
import importlib.abc
import os
import subprocess
import sys
import time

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
_INSTALL_TIMEOUT_SECONDS = 600


def _enabled():
    return os.environ.get("DROIDPY_HOTEL", "0") == "1"


def _install(package):
    print(f"🌸 酒店前台：客人需要 {package}，正在送到房間…", flush=True)
    home = os.environ.get("HOME") or os.path.expanduser("~")
    pip_launcher = os.path.join(home, ".droidpy_bin", "pip")

    # 只允許走 DroidPy 管理的 pip wrapper，不能退回裸 pip 而繞過原生依賴準備。
    if not os.path.isfile(pip_launcher) or not os.access(pip_launcher, os.X_OK):
        print(f"💦 {package} 安裝失敗：找不到可執行的 DroidPy pip 啟動器：{pip_launcher}",
              flush=True)
        return False

    try:
        result = subprocess.run(
            [pip_launcher, "install", "--no-cache-dir", "--prefer-binary", package],
            capture_output=True,
            text=True,
            timeout=_INSTALL_TIMEOUT_SECONDS,
            check=False,
        )
        if result.returncode == 0:
            print(f"✨ {package} 安裝指令完成；正在刷新 Python 匯入快取", flush=True)
            importlib.invalidate_caches()
            return True

        detail = (result.stderr or result.stdout or "pip 未提供錯誤輸出").strip()
        print(f"💦 {package} 安裝失敗（exit={result.returncode}）：{detail[-1000:]}",
              flush=True)
    except subprocess.TimeoutExpired as error:
        detail = error.stderr or error.stdout or "pip 執行逾時，沒有額外輸出"
        if isinstance(detail, bytes):
            detail = detail.decode("utf-8", errors="replace")
        print(f"💦 {package} 安裝逾時（{_INSTALL_TIMEOUT_SECONDS}s）：{str(detail)[-1000:]}",
              flush=True)
    except OSError as error:
        print(f"💦 {package} 安裝程序無法啟動：{error}", flush=True)
    except Exception as error:
        print(f"💦 {package} 安裝時發生未預期錯誤：{type(error).__name__}: {error}",
              flush=True)
    return False


class _HotelFinder(importlib.abc.MetaPathFinder):
    """客人找不到東西時，前台透過受管理 pip 安裝。"""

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

        _tried.add(fullname)
        _failed_until.pop(fullname, None)
        # 安裝成功後交給正常 finder 重新找。
        importlib.invalidate_caches()
        for finder in sys.meta_path:
            if finder is self:
                continue
            try:
                spec = finder.find_spec(fullname, path, target)
            except Exception:
                spec = None
            if spec is not None:
                return spec
        return None


def install_hotel():
    if not any(isinstance(f, _HotelFinder) for f in sys.meta_path):
        sys.meta_path.append(_HotelFinder())
    return True


install_hotel()
