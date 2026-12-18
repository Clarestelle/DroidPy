package org.droidpy.next.ui.settings

import org.droidpy.next.BuildConfig

internal val nativePackageCategories = listOf("all", "crawler", "data", "media", "web", "automation", "dev", "database", "document", "security", "system")

data class NativeCatalogPackage(
    val id: String,
    val name: String,
    val category: String,
    val tier: String,
    val description: String,
    val runtimeHint: String,
    val aliases: List<String>,
    val mode: String,
    val target: String,
    val testCommand: String = ""
)


internal val nativePackageCatalog = listOf(
    NativeCatalogPackage("requests", "requests", "crawler", "popular", "最經典的 HTTP 網路請求與 Session Cookie 爬蟲核心", "純 Python / Termux & 沙盒皆可用", listOf("http", "req", "crawler", "session"), "pip", "requests", "python -c 'import requests; print(requests.__version__)'"),
    NativeCatalogPackage("beautifulsoup4", "beautifulsoup4", "crawler", "popular", "網頁 HTML / XML 結構解析與 CSS 選擇器擷取", "純 Python / Termux & 沙盒皆可用", listOf("bs4", "beautifulsoup", "soup", "html"), "pip", "beautifulsoup4", "python -c 'import bs4; print(bs4.__version__)'"),
    NativeCatalogPackage("httpx", "httpx", "crawler", "popular", "支援 HTTP/2 與 asyncio 非同步的高效能爬蟲客戶端", "純 Python / Termux & 沙盒皆可用", listOf("async http", "http2", "h2"), "pip", "httpx", "python -c 'import httpx; print(httpx.__version__)'"),
    NativeCatalogPackage("python-lxml", "lxml", "crawler", "popular", "超高速 C 語言 XPath / HTML 解析引擎（Termux 預編譯；Frostwork 可選用 lxml 模式）", "PyPI 優先；若 Android ARM64／Python ABI 無相容 wheel，才使用 Termux 預編譯 lxml", listOf("lxml", "xpath", "xml"), "pip", "lxml", "python -c 'from lxml import etree; print(etree.LXML_VERSION)'"),
    NativeCatalogPackage("aiohttp", "aiohttp", "crawler", "popular", "非同步 HTTP Client / Server 框架，適合高併發爬蟲", "沙盒 WASM / Termux pip", listOf("async", "websocket"), "pip", "aiohttp", "python -c 'import aiohttp; print(aiohttp.__version__)'"),
    NativeCatalogPackage("w3lib", "w3lib", "crawler", "popular", "Scrapy 生態系的 URL、HTTP、編碼與 HTML 輔助工具", "DroidPy 內建 Frostwork 0.3.1+android 純 Python 相容層，支援 w3lib 2.6+，不需 Rust 編譯", listOf("scrapy", "url", "encoding", "html"), "pip", "w3lib", "python -c 'import w3lib; print(w3lib.__version__)'"),
    NativeCatalogPackage("pandas", "pandas", "data", "popular", "強大的 CSV / Excel 表格清洗、分組與時間序列分析", "PyPI 優先；若 Android ARM64／Python ABI 無相容 wheel，才使用 Termux 預編譯 pandas", listOf("pd", "dataframe", "csv", "excel"), "pip", "pandas", "python -c 'import pandas; print(pandas.__version__)'"),
    NativeCatalogPackage("matplotlib", "matplotlib", "data", "popular", "折線圖、長條圖與感測器波形圖繪製工具", "PyPI 優先；原生相依套件不相容時才使用 Termux 預編譯版本", listOf("plt", "plot", "chart", "pyplot"), "pip", "matplotlib", "python -c 'import matplotlib; print(matplotlib.__version__)'"),
    NativeCatalogPackage("scipy", "scipy", "data", "popular", "進階科學計算、最佳化、傅立葉轉換與統計檢定", "PyPI 優先；若 Android 原生 wheel 不相容，才使用 Termux／TUR 預編譯版本", listOf("stats", "fft", "optimize"), "pip", "scipy", "python -c 'import scipy; print(scipy.__version__)'"),
    NativeCatalogPackage("sympy", "sympy", "data", "popular", "符號微積分、方程式求解與數學推導引擎", "純 Python / Termux & 沙盒皆可用", listOf("math", "calculus", "algebra"), "pip", "sympy", "python -c 'import sympy; print(sympy.__version__)'"),
    NativeCatalogPackage("openpyxl", "openpyxl", "data", "popular", "純 Python 讀寫 .xlsx Excel 試算表與樣式", "純 Python / Termux & 沙盒皆可用", listOf("xlsx", "excel", "spreadsheet"), "pip", "openpyxl", "python -c 'import openpyxl; print(openpyxl.__version__)'"),
    NativeCatalogPackage("yt-dlp", "yt-dlp", "media", "popular", "跨平台影音串流解析與下載神器（建議搭 ffmpeg）", "PyPI 優先；只有確認平台相容性問題時才使用 Termux 備援", listOf("youtube", "yt", "video", "dl"), "pip", "yt-dlp", "yt-dlp --version"),
    NativeCatalogPackage("curl-cffi", "curl-cffi", "crawler", "advanced", "提供 curl-impersonate 傳輸能力的 HTTP 用戶端，供 yt-dlp 合法 Session／相容性測試使用", "PyPI 官方 cp314 Android ARM64 wheel 與 DroidPy ABI 標籤相符；仍須在裝置上驗證原生函式庫載入與 impersonation targets", listOf("curl_cffi", "curl impersonate", "impersonation"), "pip", "curl-cffi", "python -c 'import curl_cffi; from yt_dlp import YoutubeDL; targets = YoutubeDL._get_available_impersonate_targets(); print(\"curl_cffi\", curl_cffi.__version__); print(\"impersonation_targets\", len(targets)); print(targets)'"),
    NativeCatalogPackage("ffmpeg", "ffmpeg", "media", "popular", "原生 C/C++ 音訊與視訊轉碼剪輯命令列工具", "Termux 系統級 pkg 二進位工具", listOf("mp4", "mp3", "video", "audio", "transcode"), "pkg", "ffmpeg", "ffmpeg -version"),
    NativeCatalogPackage("qrcode", "qrcode", "media", "popular", "快速產生純文字或圖片版 QR Code 二維條碼", "純 Python / Termux & 沙盒皆可用", listOf("qr", "barcode", "scan"), "pip", "qrcode", "python -c 'import qrcode; print(qrcode.__version__ if hasattr(qrcode, \"__version__\") else \"qrcode ready\")'"),
    NativeCatalogPackage("pypdf", "pypdf", "media", "popular", "純 Python 合併、拆分、加密與擷取 PDF 文字", "純 Python / Termux & 沙盒皆可用", listOf("pdf", "pypdf2", "merge"), "pip", "pypdf", "python -c 'import pypdf; print(pypdf.__version__)'"),
    NativeCatalogPackage("jinja2", "jinja2", "web", "popular", "現代化 HTML / 設定檔 / 程式碼模板引擎", "純 Python / Termux & 沙盒皆可用", listOf("template", "html"), "pip", "jinja2", "python -c 'import jinja2; print(jinja2.__version__)'"),
    NativeCatalogPackage("pyyaml", "pyyaml", "system", "popular", "讀寫 YAML 設定檔與 CI/CD Workflow 描述檔", "沙盒 WASM / Termux 皆可用", listOf("yaml", "yml", "config"), "pip", "pyyaml", "python -c 'import yaml; print(yaml.__version__)'"),
    NativeCatalogPackage("python-dotenv", "python-dotenv", "system", "popular", "自動從 .env 檔案載入專案環境變數", "純 Python / Termux & 沙盒皆可用", listOf("env", "dotenv", "secret"), "pip", "python-dotenv", "python -c 'import dotenv; print(\"dotenv ready\")'"),
    NativeCatalogPackage("clang", "clang", "system", "popular", "Android 原生 C / C++ 編譯器（編譯原生擴充必備）", "Termux pkg 原生套件", listOf("gcc", "c++", "compiler", "cc"), "pkg", "clang", "clang --version"),
    NativeCatalogPackage("cmake", "cmake", "system", "popular", "跨平台 C/C++ 專案建置系統，可搭配 Ninja 管理多檔案專案", "Termux pkg 原生套件", listOf("build", "c++", "cpp"), "pkg", "cmake", "cmake --version"),
    NativeCatalogPackage("rust", "rust", "system", "popular", "Rust 編譯器與 Cargo 套件管理器，用於建立原生 ARM64 專案", "Termux 官方 ARM64 套件；首次 Cargo 建置可能下載相依套件並耗用較多儲存空間", listOf("rustc", "cargo", "crates"), "pkg", "rust", "rustc --version && cargo --version"),
    NativeCatalogPackage("ninja", "ninja", "system", "popular", "快速且輕量的原生建置工具，搭配 CMake 建置 C/C++ 專案", "Termux pkg 原生套件", listOf("build system", "cmake"), "pkg", "ninja", "ninja --version"),
    NativeCatalogPackage("make", "make", "system", "popular", "GNU Make 建置工具，支援傳統 Makefile 專案", "Termux pkg 原生套件", listOf("gmake", "makefile"), "pkg", "make", "make --version"),
    NativeCatalogPackage("pkg-config", "pkg-config", "system", "popular", "查詢 C/C++ 原生函式庫的標頭與連結參數", "Termux pkg 原生套件", listOf("pkgconfig", "native dependencies"), "pkg", "pkg-config", "pkg-config --version"),
    NativeCatalogPackage("lld", "lld", "system", "popular", "LLVM Linker，提供 C/C++ 與 Rust 原生程式連結工具", "Termux pkg 原生套件", listOf("linker", "ld.lld", "llvm"), "pkg", "lld", "ld.lld --version"),
    NativeCatalogPackage("git", "git", "system", "popular", "在手機工作區複製 GitHub 倉庫與管理程式碼版本", "Termux pkg 原生套件", listOf("github", "clone", "vcs"), "pkg", "git", "git --version"),
    NativeCatalogPackage("psutil", "psutil", "system", "popular", "讀取 CPU、記憶體、磁碟、網路與程序狀態", "PyPI 優先；若 Android 原生 wheel 不相容，才使用 Termux 預編譯版本", listOf("process", "cpu", "memory", "monitor"), "pip", "psutil", "python -c 'import psutil; print(psutil.__version__)'"),
    NativeCatalogPackage("urllib3", "urllib3", "crawler", "popular", "成熟穩定的 HTTP 連線池、重試與 TLS 請求工具", "純 Python；適合測試連線池與重試", listOf("http", "connection pool", "retry"), "pip", "urllib3", "python -c 'import urllib3; print(urllib3.__version__); print(urllib3.PoolManager().request(\"GET\", \"https://example.com\").status)'"),
    NativeCatalogPackage("fake-useragent", "fake-useragent", "crawler", "popular", "產生常見瀏覽器 User-Agent，方便測試爬蟲請求標頭", "純 Python；不保證每個網站接受所有 UA", listOf("user agent", "ua", "browser"), "pip", "fake-useragent", "python -c 'from fake_useragent import UserAgent; print(UserAgent().random)'"),
    NativeCatalogPackage("tenacity", "tenacity", "crawler", "popular", "為網路請求加入重試、退避與錯誤恢復策略", "純 Python；適合測試失敗重試", listOf("retry", "backoff"), "pip", "tenacity", "python -c 'from tenacity import retry, stop_after_attempt; print(\"tenacity ready\")'"),
    NativeCatalogPackage("feedparser", "feedparser", "crawler", "popular", "解析 RSS／Atom 新聞訂閱來源", "純 Python；可測試 RSS XML 解析", listOf("rss", "atom", "feed"), "pip", "feedparser", "python -c 'import feedparser; print(feedparser.parse(\"\").bozo)'"),
    NativeCatalogPackage("parsel", "parsel", "crawler", "advanced", "提供 XPath 與 CSS 選擇器的網頁資料擷取介面", "依賴 lxml；建議先安裝 python-lxml", listOf("xpath", "css selector", "scrapy"), "pip", "parsel", "python -c 'from parsel import Selector; print(Selector(text=\"<h1>OK</h1>\").css(\"h1::text\").get())'"),
    NativeCatalogPackage("python-numpy", "numpy", "data", "popular", "多維陣列、矩陣運算與科學計算基礎", "PyPI 優先；若 Android ARM64／Python ABI 無相容 wheel，才使用 Termux 預編譯 NumPy", listOf("np", "array", "matrix"), "pip", "numpy", "python -c 'import numpy as np; print(np.__version__); print(np.array([1,2,3]).mean())'"),
    NativeCatalogPackage("python-dateutil", "python-dateutil", "data", "popular", "彈性日期解析、時區與日期偏移計算", "PyPI 純 Python 套件，預設直接由 PyPI 安裝", listOf("date", "datetime", "timezone"), "pip", "python-dateutil", "python -c 'from dateutil.parser import parse; print(parse(\"2026-12-06T18:30:00Z\"))'"),
    NativeCatalogPackage("tabulate", "tabulate", "data", "popular", "將資料整理成漂亮的純文字表格，適合終端機報表", "純 Python；適合直接在終端機查看結果", listOf("table", "report", "pretty table"), "pip", "tabulate", "python -c 'from tabulate import tabulate; print(tabulate([[1,2],[3,4]], headers=[\"A\",\"B\"]))'"),
    NativeCatalogPackage("tqdm", "tqdm", "data", "popular", "為長時間工作顯示終端機進度條", "純 Python；可直接觀察終端機進度", listOf("progress", "progress bar"), "pip", "tqdm", "python -c 'from tqdm import trange; [None for _ in trange(3, desc=\"DroidPy test\")]; print(\"done\")'"),
    NativeCatalogPackage("rich", "rich", "data", "popular", "彩色終端輸出、表格、進度條與語法高亮", "純 Python；特別適合測試終端顯示", listOf("console", "terminal", "color", "table"), "pip", "rich", "python -c 'from rich import print; from rich.table import Table; t=Table(); t.add_column(\"套件\"); t.add_row(\"Rich\"); print(t)'"),
    NativeCatalogPackage("python-pillow", "pillow", "media", "popular", "圖片讀取、縮放、裁切、格式轉換與繪圖", "PyPI 優先；若 Android 原生 wheel 不相容，才使用 Termux 預編譯 Pillow", listOf("pil", "image", "png", "jpeg"), "pip", "pillow", "python -c 'from PIL import Image; im=Image.new(\"RGB\",(32,32),(255,0,0)); print(im.size, im.getpixel((0,0)))'"),
    NativeCatalogPackage("mutagen", "mutagen", "media", "advanced", "讀取與編輯 MP3、FLAC、MP4 等音訊中繼資料", "純 Python；可先用測試音訊檔驗證", listOf("mp3", "flac", "metadata", "audio tags"), "pip", "mutagen", "python -c 'import mutagen; print(mutagen.version_string)'"),
    NativeCatalogPackage("pydub", "pydub", "media", "advanced", "簡化音訊剪輯、片段拼接與格式轉換", "純 Python 包裝層；實際轉碼需要 ffmpeg", listOf("audio", "wav", "mp3", "sound"), "pip", "pydub", "python -c 'from pydub import AudioSegment; print(\"pydub ready\", AudioSegment.silent(duration=250).duration_seconds)'"),
    NativeCatalogPackage("flask", "flask", "web", "popular", "輕量 Python Web Server，適合建立本機 API 與測試頁面", "純 Python；可在 DroidPy 內啟動 localhost 服務", listOf("web server", "api", "micro framework"), "pip", "flask", "python -c 'import flask; print(flask.__version__ if hasattr(flask,\"__version__\") else \"Flask ready\")'"),
    NativeCatalogPackage("uvicorn", "uvicorn", "web", "advanced", "ASGI 開發伺服器，搭配 FastAPI／Starlette 使用", "純 Python；可搭配本機 API 測試", listOf("asgi", "server", "fastapi"), "pip", "uvicorn", "python -c 'import uvicorn; print(uvicorn.__version__)'"),
    NativeCatalogPackage("websockets", "websockets", "web", "advanced", "WebSocket 雙向通訊，適合即時資料與推送測試", "純 Python；可在 localhost 測試雙向訊息", listOf("websocket", "ws", "realtime"), "pip", "websockets", "python -c 'import websockets; print(websockets.__version__)'"),
    NativeCatalogPackage("pytest", "pytest", "dev", "popular", "Python 自動化測試框架，執行 .py 測試案例", "純 Python；可測試 DroidPy 專案程式", listOf("test", "testing", "unit test"), "pip", "pytest", "python -c 'import pytest; print(pytest.__version__)'"),
    NativeCatalogPackage("black", "black", "dev", "advanced", "Python 自動排版工具，統一程式碼格式", "純 Python／平台 wheel；適合測試格式化", listOf("format", "formatter"), "pip", "black", "python -m black --version"),
    NativeCatalogPackage("ipython", "ipython", "dev", "popular", "互動式 Python Shell，提供補全與更好的互動體驗", "純 Python；可測試互動式命令列", listOf("interactive", "shell", "repl"), "pip", "ipython", "python -c 'import IPython; print(IPython.__version__)'"),
    NativeCatalogPackage("typer", "typer", "dev", "advanced", "用 Python 型別提示快速建立命令列工具", "純 Python；適合建立 CLI 小工具", listOf("cli", "command line"), "pip", "typer", "python -c 'import typer; print(typer.__version__)'"),
    NativeCatalogPackage("loguru", "loguru", "dev", "popular", "簡化日誌輸出、輪替與錯誤追蹤", "純 Python；可直接測試終端日誌", listOf("logging", "logger", "log"), "pip", "loguru", "python -c 'from loguru import logger; logger.info(\"DroidPy log test\")'"),
    NativeCatalogPackage("schedule", "schedule", "automation", "popular", "以簡單語法安排週期性 Python 任務", "純 Python；適合測試排程工作", listOf("scheduler", "cron", "timer", "job"), "pip", "schedule", "python -c 'import schedule; print(schedule.every(5).seconds)'"),
    NativeCatalogPackage("scrapy", "scrapy", "crawler", "advanced", "完整爬蟲框架，包含排程、下載器、中介層與 Item Pipeline", "依賴 Twisted 等套件；Beta 用於檢查 Android 相容性，安裝可能受平台限制", listOf("spider", "crawler framework", "pipeline"), "pip", "scrapy", "python -c 'import scrapy; print(scrapy.__version__)'"),
    NativeCatalogPackage("cssselect", "cssselect", "crawler", "advanced", "將 CSS 選擇器轉換為 XPath，供 lxml／Parsel 使用", "純 Python；建議搭配 python-lxml 測試", listOf("css selector", "xpath"), "pip", "cssselect", "python -c 'import cssselect; print(cssselect.__version__)'"),
    NativeCatalogPackage("tldextract", "tldextract", "crawler", "advanced", "解析網址的網域、子網域與公開後綴", "純 Python；第一次使用可能需要下載 Public Suffix List", listOf("domain", "public suffix", "url"), "pip", "tldextract", "python -c 'import tldextract; print(tldextract.extract(\"https://www.example.com\"))'"),
    NativeCatalogPackage("cloudscraper", "cloudscraper", "crawler", "advanced", "基於 Requests 的 Cloudflare 相容請求測試工具", "純 Python；不保證能繞過網站防護，僅用於合法測試", listOf("cloudflare", "requests", "anti bot"), "pip", "cloudscraper", "python -c 'import cloudscraper; print(cloudscraper.__version__)'"),
    NativeCatalogPackage("brotli", "Brotli", "crawler", "advanced", "Brotli 壓縮與解壓縮，常見於 HTTP 回應內容", "包含原生擴充；用來測試 ARM64 wheel 相容性", listOf("compression", "br", "http"), "pip", "Brotli", "python -c 'import brotli; x=brotli.compress(b\"DroidPy\"); print(brotli.decompress(x))'"),
    NativeCatalogPackage("charset-normalizer", "charset-normalizer", "crawler", "advanced", "偵測文字編碼，協助處理不同語系網頁", "純 Python；Requests 常見相依套件", listOf("encoding", "charset", "unicode"), "pip", "charset-normalizer", "python -c 'from charset_normalizer import from_bytes; print(from_bytes(\"繁體中文\".encode()).best().encoding)'"),
    NativeCatalogPackage("trafilatura", "trafilatura", "crawler", "advanced", "從網頁抽取主要文章、標題與正文，適合 Frostwork 內容擷取測試", "含多項解析相依套件；Beta 用於驗證相依性", listOf("article extraction", "readability", "content"), "pip", "trafilatura", "python -c 'import trafilatura; print(trafilatura.__version__)'"),
    NativeCatalogPackage("pyquery", "pyquery", "crawler", "advanced", "以類似 jQuery 的語法查詢 HTML 文件", "依賴 lxml；建議先安裝 python-lxml", listOf("jquery", "html", "css"), "pip", "pyquery", "python -c 'from pyquery import PyQuery; print(PyQuery(\"<h1>OK</h1>\")(\"h1\").text())'"),
    NativeCatalogPackage("requests-toolbelt", "requests-toolbelt", "crawler", "advanced", "擴充 Requests 的 Multipart、SSL 與傳輸工具", "純 Python；適合測試上傳與串流請求", listOf("requests", "multipart", "upload"), "pip", "requests-toolbelt", "python -c 'import requests_toolbelt; print(requests_toolbelt.__version__)'"),
    NativeCatalogPackage("selectolax", "selectolax", "crawler", "advanced", "高速 HTML5／Lexbor 解析器，供大型網頁抽取測試", "含原生擴充；重點測試 ARM64／Python ABI wheel", listOf("html parser", "lexbor", "fast parser"), "pip", "selectolax", "python -c 'from selectolax.parser import HTMLParser; print(HTMLParser(\"<title>OK</title>\").title.text())'"),
    NativeCatalogPackage("dnspython", "dnspython", "crawler", "advanced", "DNS 查詢、解析與網域診斷工具", "純 Python；適合網路工具與爬蟲診斷", listOf("dns", "domain", "resolver"), "pip", "dnspython", "python -c 'import dns; print(dns.__version__)'"),
    NativeCatalogPackage("sqlalchemy", "sqlalchemy", "database", "advanced", "Python SQL ORM 與資料庫連線層", "核心可用純 Python；部分加速元件含原生擴充", listOf("orm", "sql", "database"), "pip", "sqlalchemy", "python -c 'import sqlalchemy; print(sqlalchemy.__version__)'"),
    NativeCatalogPackage("aiosqlite", "aiosqlite", "database", "advanced", "以 asyncio 非同步方式操作 SQLite 資料庫", "純 Python；適合非同步資料管線", listOf("sqlite", "async database"), "pip", "aiosqlite", "python -c 'import aiosqlite; print(aiosqlite.__version__)'"),
    NativeCatalogPackage("peewee", "peewee", "database", "advanced", "輕量 ORM，支援 SQLite 等資料庫", "核心含 C 擴充選項；可測試純 Python 安裝", listOf("orm", "sqlite", "model"), "pip", "peewee", "python -c 'import peewee; print(peewee.__version__)'"),
    NativeCatalogPackage("tinydb", "tinydb", "database", "advanced", "純 Python JSON 文件型資料庫，適合小型專案", "純 Python；可離線測試 CRUD", listOf("json database", "document db"), "pip", "tinydb", "python -c 'from tinydb import TinyDB; import tempfile; d=TinyDB(tempfile.mktemp()); d.insert({\"ok\": True}); print(d.all())'"),
    NativeCatalogPackage("duckdb", "duckdb", "database", "advanced", "內嵌式分析資料庫，可直接查詢 CSV／Parquet", "原生 ARM64 wheel 相容性測試項目", listOf("analytics", "sql", "parquet"), "pip", "duckdb", "python -c 'import duckdb; print(duckdb.sql(\"select 42\").fetchall())'"),
    NativeCatalogPackage("cryptography", "cryptography", "security", "advanced", "TLS、雜湊、憑證與加密基礎函式庫", "含原生 Rust／OpenSSL 相依；Beta 重要相容性測試項目", listOf("ssl", "tls", "openssl", "encryption"), "pip", "cryptography", "python -c 'import cryptography; print(cryptography.__version__)'"),
    NativeCatalogPackage("pycryptodome", "pycryptodome", "security", "advanced", "常見對稱／非對稱加密與雜湊演算法實作", "含原生 C 擴充；測試 ARM64 wheel 或 Termux 相容性", listOf("crypto", "aes", "rsa", "hash"), "pip", "pycryptodome", "python -c 'from Crypto.Hash import SHA256; print(SHA256.new(b\"DroidPy\").hexdigest())'"),
    NativeCatalogPackage("paramiko", "paramiko", "security", "advanced", "SSHv2 用戶端，可用於自動化遠端管理", "依賴 cryptography、bcrypt 等套件；適合相依性測試", listOf("ssh", "sftp", "remote"), "pip", "paramiko", "python -c 'import paramiko; print(paramiko.__version__)'"),
    NativeCatalogPackage("bcrypt", "bcrypt", "security", "advanced", "安全密碼雜湊函式庫", "含原生 Rust 擴充；用來驗證平台 wheel 相容性", listOf("password hash", "hashing"), "pip", "bcrypt", "python -c 'import bcrypt; print(bcrypt.__version__)'"),
    NativeCatalogPackage("python-docx", "python-docx", "document", "advanced", "建立、讀取與修改 Microsoft Word DOCX 文件", "純 Python；可測試文件產生流程", listOf("docx", "word", "document"), "pip", "python-docx", "python -c 'import docx; print(docx.__version__)'"),
    NativeCatalogPackage("xlsxwriter", "XlsxWriter", "document", "advanced", "產生含格式、圖表與公式的 Excel XLSX 檔案", "純 Python；與 openpyxl 互補", listOf("xlsx", "excel", "spreadsheet"), "pip", "XlsxWriter", "python -c 'import xlsxwriter; print(xlsxwriter.__version__)'"),
    NativeCatalogPackage("xlrd", "xlrd", "document", "advanced", "讀取舊式 Excel XLS 檔案", "純 Python；主要支援 XLS 格式", listOf("xls", "excel", "spreadsheet"), "pip", "xlrd", "python -c 'import xlrd; print(xlrd.__version__)'"),
    NativeCatalogPackage("python-pptx", "python-pptx", "document", "advanced", "建立與讀取 PowerPoint PPTX 簡報", "純 Python；可測試 Office 文件處理", listOf("pptx", "powerpoint", "presentation"), "pip", "python-pptx", "python -c 'import pptx; print(pptx.__version__)'"),
    NativeCatalogPackage("odfpy", "odfpy", "document", "advanced", "讀寫 OpenDocument ODT／ODS／ODP 文件", "純 Python；可測試開放文件格式", listOf("odf", "odt", "ods", "odp"), "pip", "odfpy", "python -c 'import odf; print(\"odfpy ready\")'"),
    NativeCatalogPackage("reportlab", "reportlab", "document", "advanced", "以 Python 產生 PDF 文件與報表", "含可選原生元件；適合 PDF 輸出測試", listOf("pdf", "document", "report"), "pip", "reportlab", "python -c 'import reportlab; print(reportlab.Version)'"),
    NativeCatalogPackage("pdfplumber", "pdfplumber", "document", "advanced", "擷取 PDF 文字、表格與版面資訊", "依賴 pdfminer.six、Pillow；純 Python 為主", listOf("pdf", "extract", "table"), "pip", "pdfplumber", "python -c 'import pdfplumber; print(pdfplumber.__version__)'"),
    NativeCatalogPackage("imageio", "imageio", "media", "advanced", "讀寫常見圖片、GIF 與影像序列", "純 Python 為主；部分格式需額外外部工具", listOf("image", "gif", "video"), "pip", "imageio", "python -c 'import imageio; print(imageio.__version__)'"),
    NativeCatalogPackage("moviepy", "moviepy", "media", "advanced", "以 Python 編輯、剪輯與合成影片", "依賴 FFmpeg；適合與系統 ffmpeg 搭配測試", listOf("video editing", "movie", "clip"), "pip", "moviepy", "python -c 'import moviepy; print(moviepy.__version__)'"),
    NativeCatalogPackage("ffmpeg-python", "ffmpeg-python", "media", "advanced", "以 Python 建構 FFmpeg 轉碼與濾鏡命令", "需另外安裝 Termux ffmpeg 二進位工具", listOf("ffmpeg", "video", "audio"), "pip", "ffmpeg-python", "python -c 'import ffmpeg; print(\"ffmpeg-python ready\")'"),
    NativeCatalogPackage("soundfile", "soundfile", "media", "advanced", "讀寫 WAV／FLAC 等音訊資料與 NumPy 陣列", "依賴原生 libsndfile；重要 ARM64 相容性測試", listOf("audio", "wav", "flac"), "pip", "soundfile", "python -c 'import soundfile; print(soundfile.__version__)'"),
    NativeCatalogPackage("coverage", "coverage", "dev", "advanced", "統計 Python 程式碼測試覆蓋率", "純 Python／平台 wheel；可搭配 pytest", listOf("test coverage", "pytest"), "pip", "coverage", "python -c 'import coverage; print(coverage.__version__)'"),
    NativeCatalogPackage("pytest-cov", "pytest-cov", "dev", "advanced", "在 pytest 測試中產生程式碼覆蓋率報告", "純 Python；搭配 coverage 使用", listOf("pytest", "coverage", "test"), "pip", "pytest-cov", "python -c 'import pytest_cov; print(\"pytest-cov ready\")'"),
    NativeCatalogPackage("flake8", "flake8", "dev", "advanced", "Python 程式碼風格與錯誤檢查工具", "純 Python；可搭配 DroidPy 編輯器測試", listOf("lint", "pep8", "style"), "pip", "flake8", "python -m flake8 --version"),
    NativeCatalogPackage("isort", "isort", "dev", "advanced", "自動整理 Python import 匯入順序", "純 Python；適合程式碼整理", listOf("imports", "formatter", "lint"), "pip", "isort", "python -m isort --version"),
    NativeCatalogPackage("mypy", "mypy", "dev", "advanced", "Python 靜態型別檢查工具", "含 mypyc／平台 wheel 差異；Beta 相容性測試", listOf("typing", "type checker", "static analysis"), "pip", "mypy", "python -m mypy --version"),
    NativeCatalogPackage("pylint", "pylint", "dev", "advanced", "完整 Python 靜態分析、錯誤與品質檢查", "純 Python；相依套件較多", listOf("lint", "static analysis", "code quality"), "pip", "pylint", "python -m pylint --version"),
    NativeCatalogPackage("pre-commit", "pre-commit", "dev", "advanced", "依設定在提交前自動執行程式碼檢查與格式化", "需 Git；部分 hook 會下載額外工具", listOf("git hooks", "lint", "automation"), "pip", "pre-commit", "python -m pre_commit --version"),
    NativeCatalogPackage("networkx", "networkx", "data", "advanced", "圖論、網路拓撲、路徑與關係分析", "純 Python；適合 Frostwork 連結圖分析", listOf("graph", "network", "path"), "pip", "networkx", "python -c 'import networkx as nx; print(nx.shortest_path(nx.path_graph(4), 0, 3))'"),
    NativeCatalogPackage("statsmodels", "statsmodels", "data", "advanced", "統計模型、迴歸分析與時間序列工具", "依賴 NumPy／SciPy／Pandas；原生相依性測試", listOf("statistics", "regression", "time series"), "pip", "statsmodels", "python -c 'import statsmodels; print(statsmodels.__version__)'"),
    NativeCatalogPackage("scikit-learn", "scikit-learn", "data", "advanced", "機器學習分類、迴歸、分群與特徵處理", "依賴 NumPy／SciPy 與原生編譯；列為 Beta 高難度相容性測試", listOf("sklearn", "machine learning", "ml"), "pip", "scikit-learn", "python -c 'import sklearn; print(sklearn.__version__)'"),
    NativeCatalogPackage("numexpr", "numexpr", "data", "advanced", "以向量化方式加速大型數值運算", "含原生 C 擴充；ARM64 wheel 測試", listOf("numpy", "expression", "performance"), "pip", "numexpr", "python -c 'import numexpr; print(numexpr.__version__)'"),
    NativeCatalogPackage("polars", "polars", "data", "advanced", "高效能 DataFrame 與 Lazy Query 資料處理引擎", "含 Rust 原生核心；列為 Frostwork 資料管線相容性測試", listOf("dataframe", "lazy", "arrow"), "pip", "polars", "python -c 'import polars as pl; print(pl.DataFrame({\"a\":[1,2]}).select(pl.col(\"a\").sum()))'"),
    NativeCatalogPackage("starlette", "starlette", "web", "advanced", "輕量 ASGI Web 框架，可與 Uvicorn 組合建立本機 API", "純 Python；適合測試本機 HTTP 服務", listOf("asgi", "web", "api"), "pip", "starlette", "python -c 'import starlette; print(starlette.__version__)'"),
    NativeCatalogPackage("click", "click", "dev", "popular", "建立帶參數、選項與子命令的命令列程式", "純 Python；適合 DroidPy CLI 腳本", listOf("cli", "command", "arguments"), "pip", "click", "python -c 'import click; print(click.__version__)'"),
    NativeCatalogPackage("colorama", "colorama", "dev", "popular", "跨平台終端機文字顏色與樣式控制", "純 Python；適合測試終端顯示效果", listOf("terminal color", "ansi", "console"), "pip", "colorama", "python -c 'import colorama; print(colorama.__version__)'"),
    NativeCatalogPackage("python-multipart", "python-multipart", "web", "advanced", "解析 HTTP multipart/form-data 表單與檔案上傳", "純 Python；適合測試 Web 表單上傳", listOf("multipart", "upload", "form data"), "pip", "python-multipart", "python -c 'import multipart; print(multipart.__version__)'"),
    NativeCatalogPackage("apscheduler", "apscheduler", "automation", "advanced", "功能完整的定時任務排程器，支援多種觸發方式", "純 Python；適合自動化腳本", listOf("scheduler", "cron", "job"), "pip", "apscheduler", "python -c 'import apscheduler; print(apscheduler.__version__)'"),
    NativeCatalogPackage("jq", "jq", "system", "popular", "命令列 JSON 查詢與轉換工具", "Termux 系統級二進位工具", listOf("json", "query", "filter"), "pkg", "jq", "jq --version"),
    NativeCatalogPackage("ripgrep", "ripgrep", "system", "popular", "高速搜尋程式碼與文字檔內容", "Termux 系統級二進位工具", listOf("rg", "grep", "search text"), "pkg", "ripgrep", "rg --version"),
    NativeCatalogPackage("tree", "tree", "system", "popular", "以樹狀結構列出資料夾與檔案", "Termux 系統級二進位工具", listOf("directory", "folder", "files"), "pkg", "tree", "tree --version"),
    NativeCatalogPackage("sqlite", "sqlite", "system", "popular", "輕量關聯式資料庫命令列工具", "Termux 系統級二進位工具；Python sqlite3 亦可搭配使用", listOf("database", "sql", "db"), "pkg", "sqlite", "sqlite3 :memory: 'select sqlite_version();'"),
    NativeCatalogPackage("tmux", "tmux", "system", "advanced", "終端機工作階段管理與多窗格工具", "Termux 系統級終端工具", listOf("terminal multiplexer", "session", "pane"), "pkg", "tmux", "tmux -V"),
    NativeCatalogPackage("openssh", "openssh", "system", "advanced", "SSH 用戶端與安全遠端連線工具", "Termux 系統級工具；僅提供客戶端／伺服器命令", listOf("ssh", "scp", "sftp"), "pkg", "openssh", "ssh -V"),
    NativeCatalogPackage("wget", "wget", "system", "popular", "命令列 HTTP／HTTPS 檔案下載工具", "Termux 系統級二進位工具", listOf("download", "http", "https"), "pkg", "wget", "wget --version"),
    NativeCatalogPackage("unzip", "unzip", "system", "popular", "解壓縮 ZIP 檔案與檢視壓縮包內容", "Termux 系統級二進位工具", listOf("zip", "archive", "extract"), "pkg", "unzip", "unzip -v"),
)

private fun normalizePackageSearchText(value: String): String =
    value.lowercase().replace('_', '-').trim()

private fun packageSearchDistance(left: String, right: String, maxDistance: Int): Int {
    if (kotlin.math.abs(left.length - right.length) > maxDistance) return maxDistance + 1
    if (left == right) return 0
    var previous = IntArray(right.length + 1) { it }
    var current = IntArray(right.length + 1)
    for (i in left.indices) {
        current[0] = i + 1
        var rowMinimum = current[0]
        for (j in right.indices) {
            val cost = if (left[i] == right[j]) 0 else 1
            current[j + 1] = minOf(
                current[j] + 1,
                previous[j + 1] + 1,
                previous[j] + cost
            )
            rowMinimum = minOf(rowMinimum, current[j + 1])
        }
        if (rowMinimum > maxDistance) return maxDistance + 1
        val swap = previous
        previous = current
        current = swap
    }
    return previous[right.length]
}

private fun fuzzyPackageTokenScore(queryToken: String, candidate: String): Int {
    val token = normalizePackageSearchText(queryToken)
    val value = normalizePackageSearchText(candidate)
    if (token.length < 3 || value.length < 3) return 0
    val candidates = value.split(Regex("[^a-z0-9.+-]+")).filter { it.isNotBlank() }
    val maxDistance = if (token.length <= 5) 1 else 2
    val bestDistance = candidates
        .filter { kotlin.math.abs(it.length - token.length) <= maxDistance }
        .minOfOrNull { packageSearchDistance(token, it, maxDistance) }
        ?: return 0
    return when (bestDistance) {
        1 -> 360
        2 -> if (token.length >= 6) 300 else 0
        else -> 0
    }
}

internal val visibleNativePackageCatalog: List<NativeCatalogPackage> =
    if (BuildConfig.FLAVOR == "beta") nativePackageCatalog
    else nativePackageCatalog.filter { it.tier == "popular" }

internal val visibleNativePackageCategories: List<String> =
    listOf("all") + nativePackageCategories.filter { category ->
        category != "all" && visibleNativePackageCatalog.any { it.category == category }
    }

internal fun searchNativePackageCatalog(query: String, category: String, limit: Int = 200): List<NativeCatalogPackage> {
    val q = normalizePackageSearchText(query)
    val queryTokens = q.split(Regex("\\s+")).filter { it.isNotBlank() }
    return visibleNativePackageCatalog.asSequence()
        .filter { category == "all" || it.category == category }
        .map { item ->
            val name = normalizePackageSearchText(item.name)
            val aliases = item.aliases.map(::normalizePackageSearchText)
            val searchableText = normalizePackageSearchText(item.description + " " + item.runtimeHint)
            val score = when {
                q.isBlank() -> if (item.tier == "popular") 20 else 10
                name == q -> 1200
                aliases.any { it == q } -> 1120
                name.startsWith(q) -> 1000
                aliases.any { it.startsWith(q) } -> 920
                name.contains(q) -> 850
                aliases.any { it.contains(q) } -> 800
                searchableText.contains(q) -> 620
                else -> {
                    val tokenScores = queryTokens.map { token ->
                        val direct = when {
                            name == token -> 900
                            name.startsWith(token) -> 760
                            name.contains(token) -> 680
                            aliases.any { it == token } -> 840
                            aliases.any { it.startsWith(token) } -> 720
                            aliases.any { it.contains(token) } -> 640
                            searchableText.split(Regex("[^a-z0-9.+-]+")).any { it == token } -> 500
                            else -> 0
                        }
                        if (direct > 0) direct else {
                            (listOf(name) + aliases).maxOfOrNull { fuzzyPackageTokenScore(token, it) } ?: 0
                        }
                    }
                    if (tokenScores.isNotEmpty() && tokenScores.all { it > 0 }) {
                        tokenScores.sum() / tokenScores.size
                    } else 0
                }
            }
            item to score
        }
        .filter { it.second > 0 }
        .sortedWith(compareByDescending<Pair<NativeCatalogPackage, Int>> { it.second }.thenBy { it.first.name })
        .take(limit)
        .map { it.first }
        .toList()
}
