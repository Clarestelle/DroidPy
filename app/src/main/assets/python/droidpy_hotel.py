# -*- coding: utf-8 -*-
"""
🌸 DroidPy 酒店前台 🌸
腳本是客人，酒店全力配合：客人 import 缺套件時，
前台主動把套件送到房間（自動 pip 安裝後重試 import）。
設定環境變數 DROIDPY_HOTEL=0 可關閉自動安裝。
"""
import importlib
import importlib.abc
import os
import subprocess
import sys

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

_tried = set()


def _enabled():
    return os.environ.get("DROIDPY_HOTEL", "1") != "0"


def _install(package):
    print(f"🌸 酒店前台：客人需要 {package}，正在送到房間…", flush=True)
    try:
        r = subprocess.run(
            [sys.executable, "-m", "pip", "install", package],
            capture_output=True, text=True, timeout=600)
        if r.returncode == 0:
            print(f"✨ {package} 已送達", flush=True)
            importlib.invalidate_caches()
            return True
        print(f"💦 {package} 送達失敗：{(r.stderr or r.stdout)[-500:]}",
              flush=True)
    except Exception as e:
        print(f"💦 {package} 送達失敗：{e}", flush=True)
    return False


class _HotelFinder(importlib.abc.MetaPathFinder):
    """客人找不到東西時，前台去倉庫拿。"""

    def find_spec(self, fullname, path=None, target=None):
        # pip 自己執行時不介入，避免遞迴安裝卡死
        if any("pip" in (getattr(m, "__name__", "") or "")
               for m in list(sys.modules.values())[-50:]):
            return None
        if not _enabled() or "." in fullname or fullname in _tried:
            return None
        if fullname.startswith("_") or fullname in sys.builtin_module_names:
            return None
        _tried.add(fullname)
        package = MODULE_TO_PACKAGE.get(fullname, fullname)
        if _install(package):
            # 安裝成功後交給正常 finder 重新找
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
