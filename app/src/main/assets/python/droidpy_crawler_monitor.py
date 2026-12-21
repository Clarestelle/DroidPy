"""DroidPy's opt-in crawler response monitor.

Loaded only inside the user's Python script process. It observes Requests responses,
classifies likely login/challenge pages, and asks the native app for a browser handoff.
It never logs request headers, cookies, bodies, or query strings.
"""
import email.utils
import io
import json
import os
import re
import threading
import time
from datetime import timezone
import urllib.request
from urllib.parse import quote, urlsplit

_ENABLED = os.environ.get("DROIDPY_CRAWLER_MONITOR") == "1"
_BRIDGE = os.environ.get("DROIDPY_BRIDGE_URL", "").rstrip("/")
_TOKEN = os.environ.get("DROIDPY_BRIDGE_TOKEN", "")
_INSTALLED = False
_LOCAL = threading.local()
_SESSION_LOCK = threading.RLock()
_BROWSER_SESSIONS = {}
_SESSION_LOAD_ATTEMPTED = set()
_SESSION_LOAD_REVISIONS = {}
_INTERVENTION_LOCK = threading.Lock()
_PAUSE_EVENT = threading.Event()
_PAUSE_EVENT.set()
_EGRESS_CONFIG_LOCK = threading.Lock()
_EGRESS_CONFIG_LOADED = False
_EGRESS_PROXY_URL = None
_EGRESS_CONFIG_FAILED = False
_CHALLENGE_BODY_HEAD_LIMIT = 64 * 1024
_CHALLENGE_BODY_TAIL_LIMIT = 64 * 1024
_CHALLENGE_BODY_SCAN_LIMIT = _CHALLENGE_BODY_HEAD_LIMIT + _CHALLENGE_BODY_TAIL_LIMIT
_KASADA_BODY_MARKER = re.compile(
    r"(?<![a-z0-9_])kpsdk(?![a-z0-9_])|(?<![a-z0-9_.-])ips\.js(?![a-z0-9_.-])"
)
_LOGIN_PATH = re.compile(r"/(?:login|log-in|signin|sign-in|authenticate|auth)(?:/|$)", re.I)
_CHALLENGE_STRONG_MARKERS = (
    # Distinctive challenge-page fingerprints. Generic wording is scored
    # separately so ordinary site copy cannot trigger a browser handoff alone.
    "cf-chl-", "cf-mitigated", "cf-browser-verification", "cf_chl_",
    "challenge-platform",
    "datadome captcha",
    "請完成驗證", "請完成人機驗證", "請確認您是真人",
    "請先驗證您不是機器人",
    "请完成验证", "请完成人机验证", "请确认您是真人",
    "请先验证您不是机器人",
)
_CHALLENGE_WEAK_MARKERS = (
    "checking your browser", "just a moment", "attention required",
    "automated traffic", "security check", "verify you are human",
    "are you a robot", "robot or human", "安全檢查", "安全驗證",
    "人機驗證", "訪問驗證", "安全检查", "安全验证",
    "人机验证", "访问验证",
)
_CHALLENGE_EXPLANATORY_CONTEXT = (
    "documentation", "developer guide", "integration guide", "tutorial",
    "sample code", "code example", "開發指南", "开发指南",
    "使用示例", "使用范例", "驗證元件", "验证组件",
    "常見情境", "常见场景",
)
_CHALLENGE_EXAMPLE_CONTEXT = (
    "for example", "example:", "example widget", "sample:",
    "本文介紹", "本文介绍", "用途及常見", "用途及常见",
    "例如", "範例提示", "范例提示",
)


def _has_explanatory_challenge_context(body, marker_start):
    """Check explanatory cues immediately before one specific challenge marker.

    Suppression is occurrence-scoped: a nearby quoted example cannot suppress
    another live marker elsewhere in the same response body.
    """
    normalized = str(body or "").lower()
    try:
        marker_start = int(marker_start)
    except (TypeError, ValueError):
        return False
    start = max(0, marker_start - 256)
    nearby = normalized[start:marker_start]
    has_educational_context = any(
        marker in nearby for marker in _CHALLENGE_EXPLANATORY_CONTEXT
    )
    has_example_context = any(
        marker in nearby for marker in _CHALLENGE_EXAMPLE_CONTEXT
    )
    return has_educational_context and has_example_context


def _has_unsuppressed_markup_match(body, patterns):
    """Check each widget marker independently against nearby explanatory copy."""
    normalized = str(body or "").lower()
    for pattern in patterns:
        for match in re.finditer(pattern, normalized):
            if not _has_explanatory_challenge_context(normalized, match.start()):
                return True
    return False


def _strip_non_rendered_markup(body):
    """Remove comments and inert element contents before detecting DOM widgets.

    SDK fingerprints are collected separately from the original markup. HTML
    strings embedded in script/style blocks or inert templates are examples,
    not evidence that a provider widget exists in the rendered document.
    """
    normalized = str(body or "").lower()
    normalized = re.sub(r"<!--[\s\S]*?-->", "", normalized)
    return re.sub(
        r"<(script|style|template)\b[^>]*>[\s\S]*?(?:</\1\s*>|$)",
        "",
        normalized,
        flags=re.I,
    )

def _has_live_challenge_platform_container(body):
    """Recognize the live Cloudflare challenge DOM node, not code samples."""
    markup = _strip_non_rendered_markup(body)
    markup = re.sub(
        r"<(pre|code)\\b[^>]*>[\\s\\S]*?</\\1\\s*>",
        "",
        markup,
        flags=re.I,
    )
    return re.search(
        r"""<div\\b[^>]*\\s(?:id|class)\\s*=\\s*(?:(['"])[^'"]*\\bchallenge-platform\\b[^'"]*\\1|challenge-platform(?=[\\s/>]))[^>]*>""",
        markup,
        flags=re.I,
    ) is not None

def _has_cloudflare_challenge_platform_script(body, host=""):
    """Recognize a Cloudflare challenge script on the page origin or Cloudflare host."""
    markup = re.sub(r"<!--[\s\S]*?-->", "", str(body or "").lower())
    markup = re.sub(
        r"<(style|template)\b[^>]*>[\s\S]*?(?:</\1\s*>|$)",
        "",
        markup,
        flags=re.I,
    )
    markup = re.sub(
        r"(<script\b[^>]*>)[\s\S]*?(?:</script\s*>|$)",
        r"\1",
        markup,
        flags=re.I,
    )
    page_host = str(host or "").strip().lower()
    for tag in re.findall(r"<script\b[^>]*>", markup, flags=re.I):
        source = re.search(r"""\bsrc\s*=\s*(['"])(.*?)\1""", tag, flags=re.I)
        if not source:
            continue
        raw_url = source.group(2).strip()
        try:
            parsed = urlsplit(raw_url)
            path = parsed.path or ""
            source_host = (parsed.hostname or "").lower()
        except (TypeError, ValueError):
            continue
        if not path.startswith("/cdn-cgi/challenge-platform/"):
            continue
        if parsed.netloc:
            if not source_host or source_host not in (
                page_host,
                "challenges.cloudflare.com",
            ):
                continue
        elif raw_url.startswith("//") or not raw_url.startswith("/"):
            continue
        return True
    return False

_LOGIN_MARKERS = (
    'type="password"', "type='password'", "name=\"password\"",
    "name='password'", "sign in to continue", "log in to continue",
    "please sign in", "please log in", "authentication required",
    "session expired", "your session has expired",
)
_FORBIDDEN_MARKERS = (
    "access denied", "permission denied", "not authorized",
    "you do not have permission",
)
 
_DIAGNOSTIC_FIELDS = ("host", "method", "reason", "status", "elapsed_ms",
                      "cookie_count", "local_storage_count", "session_storage_count",
                      "approved", "retry_status", "target_count", "adapter",
                      "yt_dlp_version", "curl_cffi_version", "target_probe",
                      "bytes_received", "chunk_count", "content_length", "retry_after_seconds",
                      "challenge_confidence", "challenge_signal_count",
                      "challenge_signals", "challenge_vendors",
                      "bytes_scanned", "windows_scanned")


def _fetch_egress_proxy_url():
    """Resolve the selected native egress profile once for this script process.

    Credentials travel only over the authenticated loopback bridge and remain
    in memory for the process lifetime. They are never copied into diagnostics
    or environment variables. A selected-but-unavailable profile fails closed.
    """
    global _EGRESS_CONFIG_LOADED, _EGRESS_PROXY_URL, _EGRESS_CONFIG_FAILED
    if not _BRIDGE or not _TOKEN:
        # Outside the DroidPy bridge there is no native profile to apply.
        return None
    with _EGRESS_CONFIG_LOCK:
        if _EGRESS_CONFIG_LOADED:
            if _EGRESS_CONFIG_FAILED:
                raise RuntimeError(
                    "DroidPy egress configuration is unavailable; refusing direct connection"
                )
            return _EGRESS_PROXY_URL

        previous_inside = getattr(_LOCAL, "inside", False)
        _LOCAL.inside = True
        try:
            request = urllib.request.Request(
                _BRIDGE + "/network/egress/config",
                data=b"{}",
                headers={"Content-Type": "application/json; charset=utf-8",
                         "X-DroidPy-Token": _TOKEN},
                method="POST",
            )
            with urllib.request.urlopen(request, timeout=3) as response:
                config = json.loads(response.read().decode("utf-8"))
            if not isinstance(config, dict) or config.get("ok") is not True:
                raise ValueError("Invalid native egress response")
            if config.get("active") is not True or config.get("type") == "SYSTEM_ROUTE":
                _EGRESS_PROXY_URL = None
            else:
                proxy_type = str(config.get("type") or "")
                scheme = {
                    "HTTP_CONNECT": "http",
                    "HTTPS_PROXY": "https",
                    "SOCKS5": "socks5h",
                }.get(proxy_type)
                if scheme is None:
                    raise ValueError("Unsupported native egress type")
                host = str(config.get("host") or "").strip()
                if (not host or any(char in host for char in "/\\@?#")
                        or any(char.isspace() for char in host)):
                    raise ValueError("Invalid native egress host")
                port = int(config.get("port"))
                if port < 1 or port > 65535:
                    raise ValueError("Invalid native egress port")
                if ":" in host and not host.startswith("["):
                    host = "[" + host + "]"
                credentials = config.get("credentials") or {}
                if not isinstance(credentials, dict):
                    raise ValueError("Invalid native egress credentials")
                username = credentials.get("username", "")
                password = credentials.get("password", "")
                if not isinstance(username, str) or not isinstance(password, str):
                    raise ValueError("Invalid native egress credentials")
                auth = ""
                if username or password:
                    auth = quote(username, safe="") + ":" + quote(password, safe="") + "@"
                _EGRESS_PROXY_URL = "%s://%s%s:%d" % (scheme, auth, host, port)
            _EGRESS_CONFIG_LOADED = True
            _EGRESS_CONFIG_FAILED = False
            return _EGRESS_PROXY_URL
        except Exception:
            _EGRESS_CONFIG_LOADED = True
            _EGRESS_CONFIG_FAILED = True
            _EGRESS_PROXY_URL = None
            raise RuntimeError(
                "DroidPy egress configuration is unavailable; refusing direct connection"
            ) from None
        finally:
            _LOCAL.inside = previous_inside


def _diagnostic(stage, **fields):
    """Send redacted crawler lifecycle metadata to the native diagnostic log."""
    if not _ENABLED or not _BRIDGE or not _TOKEN:
        return
    fields = dict(fields)
    if stage == "challenge_detected":
        fields.setdefault("challenge_confidence", getattr(_LOCAL, "challenge_confidence", 0))
        fields.setdefault("challenge_signal_count", getattr(_LOCAL, "challenge_signal_count", 0))
        fields.setdefault("challenge_signals", ",".join(getattr(_LOCAL, "challenge_signals", ())))
        fields.setdefault("challenge_vendors", ",".join(getattr(_LOCAL, "challenge_vendors", ())))
    payload = {"stage": str(stage)[:48]}
    for name in _DIAGNOSTIC_FIELDS:
        if name not in fields:
            continue
        value = fields[name]
        if name == "host":
            value = re.sub(r"[^A-Za-z0-9.:-]", "", str(value or ""))[:253]
        elif name in ("method", "adapter"):
            value = re.sub(r"[^A-Za-z0-9_,.-]", "", str(value or ""))[:32]
        elif name == "reason":
            value = re.sub(r"[^A-Za-z0-9 _()/-]", "", str(value or ""))[:100]
        elif name in ("yt_dlp_version", "curl_cffi_version"):
            value = re.sub(r"[^A-Za-z0-9.+_-]", "", str(value or ""))[:48]
        elif name == "target_probe":
            value = re.sub(r"[^A-Za-z0-9_-]", "", str(value or ""))[:48]
        elif name in ("challenge_signals", "challenge_vendors"):
            value = re.sub(r"[^a-z0-9_:.,-]", "", str(value or "").lower())[:512]
        elif name in ("bytes_received", "content_length"):
            try:
                value = max(0, min(int(value), 9223372036854775807))
            except (TypeError, ValueError):
                continue
        elif name in ("status", "elapsed_ms", "cookie_count", "local_storage_count",
                      "session_storage_count", "retry_status", "target_count",
                      "chunk_count", "retry_after_seconds", "challenge_confidence",
                      "challenge_signal_count"):
            try:
                value = max(0, min(int(value), 2147483647))
            except (TypeError, ValueError):
                continue
        elif name == "approved":
            value = bool(value)
        payload[name] = value
    previous_inside = getattr(_LOCAL, "inside", False)
    _LOCAL.inside = True
    try:
        request = urllib.request.Request(
            _BRIDGE + "/crawler/diagnostic",
            data=json.dumps(payload, separators=(",", ":")).encode("utf-8"),
            headers={"Content-Type": "application/json; charset=utf-8",
                     "X-DroidPy-Token": _TOKEN},
            method="POST",
        )
        with urllib.request.urlopen(request, timeout=2) as response:
            response.read(128)
    except Exception:
        # Diagnostics must never interrupt or alter the user's original script.
        pass
    finally:
        _LOCAL.inside = previous_inside



def _host(url):
    try:
        return (urlsplit(url).hostname or "").lower()
    except Exception:
        return ""


def _origin(url):
    """Return a normalized HTTP origin tuple; storage is never shared cross-origin."""
    try:
        parsed = urlsplit(str(url or ""))
        scheme = parsed.scheme.lower()
        host = (parsed.hostname or "").lower()
        if scheme not in ("http", "https") or not host:
            return None
        port = parsed.port or (443 if scheme == "https" else 80)
        return scheme, host, port
    except Exception:
        return None


def _merge_cookie_headers(existing, browser):
    """Prefer browser cookies while preserving duplicate browser cookie names."""
    browser_parts = [part.strip() for part in str(browser or "").split(";")
                     if part.strip() and "=" in part]
    if not browser_parts:
        return str(existing or "").strip()
    browser_names = {
        part.partition("=")[0].strip().lower() for part in browser_parts
    }
    existing_parts = [part.strip() for part in str(existing or "").split(";")
                      if part.strip() and "=" in part]
    extras = [
        part for part in existing_parts
        if part.partition("=")[0].strip().lower() not in browser_names
    ]
    return "; ".join(extras + browser_parts)


def _fetch_session_revision(host):
    """Read native invalidation metadata without requesting or logging secrets."""
    if not host or not _BRIDGE or not _TOKEN:
        return None
    payload = json.dumps({"host": host}, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        _BRIDGE + "/crawler/session/revision",
        data=payload,
        headers={"Content-Type": "application/json; charset=utf-8",
                 "X-DroidPy-Token": _TOKEN},
        method="POST",
    )
    previous_inside = getattr(_LOCAL, "inside", False)
    _LOCAL.inside = True
    try:
        with urllib.request.urlopen(request, timeout=2) as response:
            result = json.loads(response.read().decode("utf-8"))
        return int(result.get("revision")) if isinstance(result, dict) else None
    except Exception:
        return None
    finally:
        _LOCAL.inside = previous_inside


def _fetch_persisted_browser_session(host):
    """Load one encrypted native Session without exposing secrets to diagnostics."""
    if not host or not _BRIDGE or not _TOKEN:
        return None
    payload = json.dumps({"host": host}, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        _BRIDGE + "/crawler/session/load",
        data=payload,
        headers={"Content-Type": "application/json; charset=utf-8",
                 "X-DroidPy-Token": _TOKEN},
        method="POST",
    )
    previous_inside = getattr(_LOCAL, "inside", False)
    _LOCAL.inside = True
    try:
        with urllib.request.urlopen(request, timeout=3) as response:
            result = json.loads(response.read().decode("utf-8"))
        session = result.get("session") if isinstance(result, dict) else None
        if not isinstance(session, dict) or _host(session.get("url", "")) != host:
            return None
        cookies = session.get("cookies") or {}
        headers = session.get("headers") or {}
        local_storage = session.get("local_storage") or {}
        session_storage = session.get("session_storage") or {}
        return {
            "cookies": dict(cookies) if isinstance(cookies, dict) else {},
            "cookie_header": str(session.get("cookie_header") or ""),
            "user_agent": str(headers.get("User-Agent") or "") if isinstance(headers, dict) else None,
            "origin": str(session.get("origin") or ""),
            "local_storage": dict(local_storage) if isinstance(local_storage, dict) else {},
            "session_storage": dict(session_storage) if isinstance(session_storage, dict) else {},
            "updated_at": time.monotonic(),
            "native_revision": int(result.get("revision", 0)),
        }
    except Exception:
        return None
    finally:
        _LOCAL.inside = previous_inside


def _browser_state(host):
    if not host:
        return None
    native_revision = _fetch_session_revision(host) if _BRIDGE and _TOKEN else None
    # Fail closed when the native revision cannot be checked: never use a possibly
    # deleted Session from this process's memory cache.
    if _BRIDGE and _TOKEN and native_revision is None:
        with _SESSION_LOCK:
            _BROWSER_SESSIONS.pop(host, None)
            _SESSION_LOAD_ATTEMPTED.discard(host)
        return None
    with _SESSION_LOCK:
        previous_revision = _SESSION_LOAD_REVISIONS.get(host)
        if native_revision is not None and previous_revision != native_revision:
            _BROWSER_SESSIONS.pop(host, None)
            _SESSION_LOAD_ATTEMPTED.discard(host)
            _SESSION_LOAD_REVISIONS[host] = native_revision
        state = _BROWSER_SESSIONS.get(host)
        if state and (native_revision is None or state.get("native_revision") == native_revision):
            return state
        if state:
            _BROWSER_SESSIONS.pop(host, None)
            _SESSION_LOAD_ATTEMPTED.discard(host)
        if host in _SESSION_LOAD_ATTEMPTED:
            return None
        _SESSION_LOAD_ATTEMPTED.add(host)
    restored = _fetch_persisted_browser_session(host)
    if restored and (native_revision is None or restored.get("native_revision") == native_revision):
        with _SESSION_LOCK:
            state = _BROWSER_SESSIONS.setdefault(host, restored)
        _diagnostic(
            "session_restored", host=host,
            cookie_count=(sum(1 for part in restored.get("cookie_header", "").split(";") if "=" in part)
                          if restored.get("cookie_header") else len(restored.get("cookies") or {})),
            local_storage_count=len(restored.get("local_storage") or {}),
            session_storage_count=len(restored.get("session_storage") or {}),
        )
        return state
    return None


def _fetch_browser_cookie_header(url, state=None):
    """Ask Android WebView for cookies valid for this exact request URL.

    CookieManager applies domain, path, Secure and expiry rules. Never broaden a
    flattened cookie snapshot to every path on a host.
    """
    host = _host(url)
    if not host:
        return ""
    if not _BRIDGE or not _TOKEN:
        # A flattened host snapshot cannot preserve cookie Path, Secure, or expiry
        # rules. Without the native URL-scoped CookieManager endpoint, fail closed.
        return ""

    payload = json.dumps({"url": str(url), "host": host}, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        _BRIDGE + "/crawler/session/cookies",
        data=payload,
        headers={"Content-Type": "application/json; charset=utf-8",
                 "X-DroidPy-Token": _TOKEN},
        method="POST",
    )
    previous_inside = getattr(_LOCAL, "inside", False)
    _LOCAL.inside = True
    try:
        with urllib.request.urlopen(request, timeout=3) as response:
            result = json.loads(response.read().decode("utf-8"))
        if not isinstance(result, dict) or str(result.get("host") or "").lower() != host:
            return ""
        return str(result.get("cookie_header") or "").strip()
    except Exception:
        # Missing native cookies must fail closed; never fall back to a stale,
        # path-unscoped cookie snapshot from the encrypted Session.
        return ""
    finally:
        _LOCAL.inside = previous_inside


def _publish_browser_session(session_data, fallback_url):
    session_data = session_data if isinstance(session_data, dict) else {}
    session_url = str(session_data.get("url") or fallback_url or "")
    host = _host(session_url)
    if not host:
        return "", 0
    cookies = session_data.get("cookies") or {}
    headers = session_data.get("headers") or {}
    local_storage = session_data.get("local_storage") or {}
    session_storage = session_data.get("session_storage") or {}
    cookie_header = str(session_data.get("cookie_header") or "")
    revision = _fetch_session_revision(host) if _BRIDGE and _TOKEN else None
    with _SESSION_LOCK:
        _SESSION_LOAD_ATTEMPTED.add(host)
        if revision is not None:
            _SESSION_LOAD_REVISIONS[host] = revision
        _BROWSER_SESSIONS[host] = {
            "cookies": dict(cookies) if isinstance(cookies, dict) else {},
            "cookie_header": cookie_header,
            "user_agent": str(headers.get("User-Agent") or "") if isinstance(headers, dict) else None,
            "origin": str(session_data.get("origin") or ""),
            "local_storage": dict(local_storage) if isinstance(local_storage, dict) else {},
            "session_storage": dict(session_storage) if isinstance(session_storage, dict) else {},
            "updated_at": time.monotonic(),
            "native_revision": revision,
        }
    count = (sum(1 for part in cookie_header.split(";") if "=" in part)
             if cookie_header else len(cookies) if isinstance(cookies, dict) else 0)
    return host, count


def _parse_retry_after(value, now=None):
    """Parse Retry-After as delay-seconds or an HTTP date; never schedules a retry."""
    if value is None:
        return None
    text = str(value).strip()
    if not text:
        return None
    if re.fullmatch(r"[0-9]+", text):
        # Avoid huge integer strings and keep diagnostics within their numeric range.
        if len(text) > 10:
            return 2147483647
        return min(int(text), 2147483647)
    try:
        retry_at = email.utils.parsedate_to_datetime(text)
        if retry_at is None:
            return None
        if retry_at.tzinfo is None:
            retry_at = retry_at.replace(tzinfo=timezone.utc)
        current_time = time.time() if now is None else float(now)
        delay = max(0.0, retry_at.timestamp() - current_time)
        whole_seconds = int(delay)
        if delay > whole_seconds:
            whole_seconds += 1
        return min(whole_seconds, 2147483647)
    except (TypeError, ValueError, OverflowError, OSError):
        return None


def _header_value(headers, name):
    """Read a response header without depending on mapping key casing."""
    normalized_name = str(name or "").strip().lower()
    if not normalized_name:
        return ""
    try:
        value = headers.get(normalized_name)
        if value is not None:
            return str(value).strip().lower()
    except Exception:
        pass
    try:
        for key, value in headers.items():
            if str(key).strip().lower() == normalized_name:
                return str(value).strip().lower()
    except Exception:
        pass
    return ""


def _has_f5_shape_script_pair(body):
    """Match F5 Bot Defense only when one script resource uses both query tags.

    F5 permits custom script paths, so attribution is based on the same
    host/path carrying both documented query markers, never on a filename.
    """
    resources = {}
    for match in re.finditer(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(.*?)\1""",
        str(body or ""),
        re.I | re.S,
    ):
        raw_url = match.group(2).strip()
        try:
            parsed = urlsplit(raw_url)
            host = (parsed.hostname or "").lower()
            path = parsed.path or ""
            if not host or not path:
                continue
            tags = {
                part.split("=", 1)[0].strip().lower()
                for part in parsed.query.split("&")
                if part.strip()
            }
        except (TypeError, ValueError):
            continue
        if tags.intersection(("matcher", "single")):
            key = (host, path)
            resources.setdefault(key, set()).update(
                tags.intersection(("matcher", "single"))
            )
            if resources[key] == {"matcher", "single"}:
                return True
    return False


def _assess_challenge(headers, body, host="", status=0):
    """Return a conservative confidence score and fixed vendor signal labels.

    Vendor and widget fingerprints aid diagnosis. Widget presence and vendor
    attribution alone never trigger a browser handoff.
    """
    signals = []
    mitigated = _header_value(headers, "cf-mitigated")
    if mitigated == "challenge":
        signals.append("header:cloudflare.cf-mitigated")
    aws_waf_action = _header_value(headers, "x-amzn-waf-action")
    if aws_waf_action in ("challenge", "captcha"):
        signals.append("header:aws_waf.x-amzn-waf-action")
    datadome_response = _header_value(headers, "x-datadomeresponse")
    if datadome_response.isdigit():
        datadome_status = int(datadome_response)
        if 100 <= datadome_status <= 599 and datadome_status != 200:
            signals.append("header:datadome.x-datadomeresponse")

    # Presence-only fingerprints: useful for attribution, not proof of a block.
    header_names = set()
    try:
        header_names = {str(key).strip().lower() for key in headers.keys()}
    except Exception:
        pass
    if any(name.startswith("x-kpsdk-") for name in header_names):
        signals.append("header:kasada.x-kpsdk")
    if "x-iinfo" in header_names or _header_value(headers, "x-cdn") == "imperva":
        signals.append("header:imperva.incapsula")

    normalized = str(body or "").lower()
    # Text inside comments, scripts, styles and inert templates is not visible
    # page evidence. Keep the original markup for provider SDK/script pairing,
    # but score textual challenge markers only against rendered document text.
    # Text fingerprints must come from page text, not metadata/tag attributes.
    # Keep the original markup separately for SDK and widget structure checks.
    rendered_markup = _strip_non_rendered_markup(normalized)
    rendered_text = re.sub(r"<[^>]+>", " ", rendered_markup)
    if _has_cloudflare_challenge_platform_script(normalized, host=host):
        signals.append("body:cloudflare.challenge")
        signals.append("body:explicit")
    if _has_f5_shape_script_pair(body):
        signals.append("widget:f5.shape_bot_defense")
    incapsula_block = any(
        not _has_explanatory_challenge_context(rendered_text, match.start())
        for marker in ("incapsula incident id", "request unsuccessful")
        for match in re.finditer(re.escape(marker), rendered_text)
        if marker != "request unsuccessful" or "incapsula" in rendered_text
    )
    if incapsula_block:
        signals.append("body:imperva.incapsula-block")
    turnstile_sdk = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//challenges\.cloudflare\.com/turnstile/v0/api\.js(?:[?#][^'"]*)?\1""",
        normalized,
    ) is not None
    if turnstile_sdk:
        signals.append("sdk:cloudflare.turnstile")
    turnstile_markup = _strip_non_rendered_markup(normalized)
    turnstile_widget = _has_unsuppressed_markup_match(
        turnstile_markup,
        (
            r"""<div\b[^>]*\s(?:class|id)\s*=\s*(?:(['"])[^'"]*\bcf-turnstile\b[^'"]*\1|cf-turnstile(?=[\s/>]))[^>]*>""",
            r"""<(?:input|textarea)\b[^>]*\s(?:name|id)\s*=\s*(?:(['"])cf-turnstile-response\1|cf-turnstile-response(?=[\s/>]))[^>]*>""",
        ),
    )
    if turnstile_widget:
        signals.append("widget:cloudflare.turnstile")
    # Exclude commented documentation/examples from SDK attribution too.
    recaptcha_markup = re.sub(r"<!--[\s\S]*?-->", "", normalized)
    recaptcha_enterprise_sdk = (
        re.search(
            r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:www\.)?google\.com/recaptcha/enterprise\.js(?:[?#][^'"]*)?\1""",
            recaptcha_markup,
        ) is not None
        or re.search(
            r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:www\.)?recaptcha\.net/recaptcha/enterprise\.js(?:[?#][^'"]*)?\1""",
            recaptcha_markup,
        ) is not None
        or re.search(
            r"<script\b[^>]*>[\s\S]{0,8192}?\bgrecaptcha\.enterprise\b",
            recaptcha_markup,
        ) is not None
    )
    if recaptcha_enterprise_sdk:
        signals.append("sdk:google.recaptcha_enterprise")
    recaptcha_sdk = (
        re.search(
            r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:www\.)?google\.com/recaptcha/api\.js(?:[?#][^'"]*)?\1""",
            recaptcha_markup,
        ) is not None
        or re.search(
            r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:www\.)?recaptcha\.net/recaptcha/api\.js(?:[?#][^'"]*)?\1""",
            recaptcha_markup,
        ) is not None
    )
    if recaptcha_sdk:
        signals.append("sdk:google.recaptcha")
    recaptcha_widget_markup = _strip_non_rendered_markup(recaptcha_markup)
    recaptcha_widget = _has_unsuppressed_markup_match(
        recaptcha_widget_markup,
        (
            r"""<div\b[^>]*\s(?:class|id)\s*=\s*(?:(['"])[^'"]*\bg-recaptcha\b[^'"]*\1|g-recaptcha(?=[\s/>]))[^>]*>""",
            r"""<(?:input|textarea)\b[^>]*\s(?:name|id)\s*=\s*(?:(['"])g-recaptcha-response\1|g-recaptcha-response(?=[\s/>]))[^>]*>""",
        ),
    )
    if recaptcha_widget:
        widget_signal = (
            "widget:google.recaptcha_enterprise"
            if recaptcha_enterprise_sdk
            else "widget:google.recaptcha"
        )
        signals.append(widget_signal)
    # Ignore commented-out examples before identifying provider SDK integrations.
    provider_markup = re.sub(r"<!--[\s\S]*?-->", "", normalized)
    # Mainland China CAPTCHA provider SDKs. These fingerprints identify
    # vendor/API availability only; they do not prove a rendered widget or active challenge.
    tencent_sdk_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:turing\.captcha\.qcloud\.com|ca\.turing\.captcha\.qcloud\.com)/[^'"]*(?:tj|tc)captcha(?:-global)?\.js(?:[?#][^'"]*)?\1""",
        provider_markup,
    )
    provider_script_bodies = re.findall(
        r"<script\b[^>]*>([\s\S]*?)</script\s*>",
        provider_markup,
    )
    tencent_inline_api = any(
        re.search(r"\btencentcaptcha\s*\(", script_body[:8192])
        for script_body in provider_script_bodies
    )
    if tencent_sdk_script or tencent_inline_api:
        signals.append("sdk:tencent.captcha")
    aliyun_sdk_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:o\.alicdn\.com/captcha-frontend/aliyuncaptcha/aliyuncaptcha\.js|g\.alicdn\.com/awsc/awsc/awsc\.js)(?:[?#][^'"]*)?\1""",
        provider_markup,
    )
    aliyun_inline_api = any(
        re.search(r"""(?:\baliyuncaptchaconfig\b|\binitaliyuncaptcha\s*\(|awsc\.use\s*\(\s*[\'"]nc[\'"])""", script_body[:8192])
        for script_body in provider_script_bodies
    )
    if aliyun_sdk_script or aliyun_inline_api:
        signals.append("sdk:aliyun.captcha")
    # Official integration guides reserve these DOM nodes as mount targets.
    # Their presence does not prove that the provider rendered a widget.
    provider_dom_markup = _strip_non_rendered_markup(provider_markup)
    tencent_container = re.search(
        r"""<div\b[^>]*\sid\s*=\s*(?:(['"])tcaptcha\1|tcaptcha(?=[\s/>]))[^>]*>""",
        provider_dom_markup,
    )
    if tencent_container:
        signals.append("container:tencent.captcha")
    aliyun_container = re.search(
        r"""<div\b[^>]*\sid\s*=\s*(?:(['"])captcha-element\1|captcha-element(?=[\s/>]))[^>]*>""",
        provider_dom_markup,
    )
    if aliyun_container:
        signals.append("container:aliyun.captcha")
    dingxiang_sdk_script = re.search(
        r"""<script\b(?=[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:cdn\.dingxiang-inc\.com/ctu-group/captcha-ui/|cap\.dingxiang-inc\.com/|static\.dingxiang-inc\.com/|constid\.dingxiang-inc\.com/)[^'"]*\1)[^>]*>""",
        provider_markup,
    )
    dingxiang_script_id = re.search(
        r"""<script\b(?=[^>]*\bid\s*=\s*(['"])dx-captcha-script\1)[^>]*>""",
        provider_markup,
    )
    if dingxiang_sdk_script or dingxiang_script_id:
        signals.append("sdk:dingxiang.captcha")
    if re.search(
            r"""<script\b[^>]*\bsrc\s*=\s*([\'"])(?:https?:)?//cstaticdun\.126\.net/load\.min\.js(?:[?#][^\'"]*)?\1""",
            provider_markup,
    ):
        signals.append("sdk:netease.yidun")
    # Baidu AFD's security CAPTCHA is separate from Baidu WAF Nox/Tox.
    # Its documented browser API is BiocFacade.createCaptcha; the SDK may
    # be self-hosted, so also recognize the dedicated CAPTCHA resource hosts.
    baidu_afd_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:sec-captcha-cloud\.baidu\.com|sec-captcha-cloud-1\.baidu\.com)/[^'"]+\1""",
        provider_markup,
    ) is not None
    baidu_afd_inline_api = any(
        re.search(r"\bbiocfacade\.createcaptcha\s*\(", script_body[:8192])
        for script_body in provider_script_bodies
    )
    if baidu_afd_script or baidu_afd_inline_api:
        signals.append("sdk:baidu.afd_captcha")
    # Shumei (数美) documents the browser CAPTCHA SDK on its official CDN.
    # Keep regional CDN variants attribution-only; SDK presence is not a block.
    shumei_sdk_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:castatic\.fengkongcloud\.cn|castatic-xjp\.fengkongcloud\.cn|castatic-fjny\.fengkongcloud\.cn)/pr/[^'"]*(?:smcp\.min\.js|initSMCaptcha)[^'"]*\1""",
        provider_markup,
    ) is not None
    if shumei_sdk_script:
        signals.append("sdk:shumei.captcha")
    # Baidu WAF documents this JavaScript challenge component for Web pages.
    # Keep it attribution-only: component presence does not prove a block.
    baidu_nox_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//sec-captcha-waf\.cdn\.bcebos\.com/static/wb/[^'"]*nox_[^'"]*\.js(?:[?#][^'"]*)?\1""",
        provider_markup,
    ) is not None
    baidu_nox_inline_api = any(
        re.search(r"\bwindow\.__noximd\b", script_body[:8192])
        for script_body in provider_script_bodies
    )
    if baidu_nox_script or baidu_nox_inline_api:
        signals.append("sdk:baidu.waf_nox")
    # Baidu WAF also documents the Tox async-response component. It may
    # support dynamic-signature and CAPTCHA flows, but its presence alone
    # remains attribution-only and never triggers a browser handoff.
    baidu_tox_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//sec-captcha-waf\.cdn\.bcebos\.com/static/wb/[^'"]*tox_[^'"]*\.js(?:[?#][^'"]*)?\1""",
        provider_markup,
    ) is not None
    if baidu_tox_script:
        signals.append("sdk:baidu.waf_tox")
    f5_rejection = any(
        not _has_explanatory_challenge_context(rendered_text, match.start())
        and re.search(
            r"\b(?:your\s+)?support\s+id\b",
            rendered_text[match.end():match.end() + 256],
        ) is not None
        for match in re.finditer(
            re.escape("the requested url was rejected"), rendered_text
        )
    )
    if f5_rejection:
        signals.append("body:f5.asm-rejection")
        signals.append("body:explicit")
    hcaptcha_sdk = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:js\.)?hcaptcha\.com/1/api\.js(?:[?#][^'"]*)?\1""",
        normalized,
    ) is not None
    if hcaptcha_sdk:
        signals.append("sdk:hcaptcha.api")
    hcaptcha_markup = _strip_non_rendered_markup(normalized)
    hcaptcha_widget = _has_unsuppressed_markup_match(
        hcaptcha_markup,
        (
            r"""<div\b[^>]*\s(?:class|id)\s*=\s*(?:(['"])[^'"]*\bh-captcha\b[^'"]*\1|h-captcha(?=[\s/>]))[^>]*>""",
            r"""<(?:input|textarea)\b[^>]*\s(?:name|id)\s*=\s*(?:(['"])h-captcha-response\1|h-captcha-response(?=[\s/>]))[^>]*>""",
        ),
    )
    if hcaptcha_widget:
        signals.append("widget:hcaptcha.challenge")
    geetest_sdk_script = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['"])(?:https?:)?//(?:static\.geetest\.com/(?:static/js/gt(?:\.0\.5\.0)?\.js|v4/gt4\.js)|gcaptcha4\.(?:geetest\.com|geevisit\.com|gsensebot\.com)/|static\.geevisit\.com/)[^'"]*\1""",
        normalized,
    ) is not None
    geetest_inline_init = re.search(
        r"<script\b[^>]*>[\s\S]{0,8192}?\binitgeetest4?\s*\(",
        normalized,
    ) is not None
    geetest_sdk = geetest_sdk_script or geetest_inline_init
    if geetest_sdk:
        # SDK downloads and initialization code identify the vendor, but do
        # not establish that a CAPTCHA widget was rendered on this page.
        signals.append("sdk:geetest.api")
    geetest_markup = _strip_non_rendered_markup(normalized)
    geetest_widget = _has_unsuppressed_markup_match(
        geetest_markup,
        (
            r"""<(?:input|textarea)\b[^>]*\s(?:name|id)\s*=\s*(?:(['"])(?:geetest_challenge|geetest_validate|geetest_seccode)\1|(?:geetest_challenge|geetest_validate|geetest_seccode)(?=[\s/>]))[^>]*>""",
            r"""<div\b[^>]*\s(?:class|id)\s*=\s*(?:(['"])[^'"]*\bgeetest_holder\b[^'"]*\1|geetest_holder(?=[\s/>]))[^>]*>""",
        ),
    )
    if geetest_widget:
        signals.append("widget:geetest.challenge")
    # Prosopo Procaptcha uses a dedicated first-party bundle and a .procaptcha
    # mount element. SDK presence alone is attribution; require both the SDK
    # and a real rendered-page mount node before reporting widget presence.
    prosopo_sdk = re.search(
        r"""<script\b[^>]*\bsrc\s*=\s*(['\"])(?:https?:)?//js\.prosopo\.io/js/procaptcha\.bundle(?:\.iife)?\.js(?:[?#][^'\"]*)?\1""",
        normalized,
    ) is not None
    if prosopo_sdk:
        signals.append("sdk:prosopo.procaptcha")
    prosopo_markup = _strip_non_rendered_markup(normalized)
    prosopo_widget = _has_unsuppressed_markup_match(
        prosopo_markup,
        (
            r"""<(?:div|button)\b[^>]*\bclass\s*=\s*(?:(['\"])[^'\"]*\bprocaptcha\b[^'\"]*\1|procaptcha(?=[\s/>]))[^>]*>""",
        ),
    )
    if prosopo_sdk and prosopo_widget:
        signals.append("widget:prosopo.procaptcha")
    if _KASADA_BODY_MARKER.search(normalized):
        signals.append("body:kasada.kpsdk")

    # Preserve vendor attribution for distinctive explicit body fingerprints.
    # The generic explicit marker remains present and retains the same score.
    vendor_body_markers = (
        ("cf-chl-", "body:cloudflare.challenge"),
        ("cf-mitigated", "body:cloudflare.challenge"),
        ("cf-browser-verification", "body:cloudflare.challenge"),
        ("cf_chl_", "body:cloudflare.challenge"),
        ("akamai bot manager", "body:akamai.bot-manager"),
        ("px-captcha", "body:perimeterx.challenge"),
        ("perimeterx challenge", "body:perimeterx.challenge"),
        ("datadome captcha", "body:datadome.captcha"),
    )
    for marker, signal in vendor_body_markers:
        matches = re.finditer(re.escape(marker), rendered_text)
        for match in matches:
            # HUMAN documents mention this test-only header in prose. The
            # embedded token "px-captcha" is not a live PerimeterX fingerprint.
            if marker == "px-captcha" and rendered_text[
                max(0, match.start() - 2):match.start()
            ] == "x-":
                continue
            if not _has_explanatory_challenge_context(rendered_text, match.start()):
                signals.append(signal)
                break

    # Generic English verification copy remains weak regardless of status.
    # A 403/429 response does not turn quoted/help text into a challenge.
    walmart_host = host == "walmart.com" or host.endswith(".walmart.com")
    walmart_marker = any(
        not _has_explanatory_challenge_context(rendered_text, match.start())
        and "robot or human" in rendered_text[
            max(0, match.start() - 128):match.end() + 128
        ]
        for match in re.finditer(
            re.escape("activate and hold the button to confirm that you're human"),
            rendered_text,
        )
    )
    if status == 200 and walmart_host and walmart_marker:
        signals.append("body:walmart.human-challenge")
        signals.append("body:explicit")
    if _has_live_challenge_platform_container(normalized) or any(
        not _has_explanatory_challenge_context(rendered_text, match.start())
        for marker in _CHALLENGE_STRONG_MARKERS
        for match in re.finditer(re.escape(marker), rendered_text)
    ):
        signals.append("body:explicit")
    # Generic wording is one evidence class per response body. Multiple
    # synonymous phrases must not stack confidence and turn ordinary help or
    # troubleshooting copy into a stronger challenge signal.
    has_generic_marker = any(
        not _has_explanatory_challenge_context(rendered_text, match.start())
        for marker in _CHALLENGE_WEAK_MARKERS
        for match in re.finditer(re.escape(marker), rendered_text)
    )
    if has_generic_marker:
        signals.append("body:generic")

    # Count every matched marker for confidence diagnostics, while exposing
    # each fixed signal label only once to keep vendor attribution compact.
    signal_count = len(signals)
    signals = tuple(dict.fromkeys(signals))
    if any(signal in signals for signal in (
        "header:cloudflare.cf-mitigated",
        "header:aws_waf.x-amzn-waf-action",
        "header:datadome.x-datadomeresponse",
        "body:imperva.incapsula-block",
    )):
        confidence = 100 if "body:imperva.incapsula-block" not in signals else 90
    elif "body:explicit" in signals:
        confidence = 90
    elif signal_count:
        # Vendor attribution, widget presence, and generic wording are weak
        # evidence only; none can independently reach the handoff threshold.
        confidence = min(65, 35 + (signal_count - 1) * 10)
    else:
        confidence = 0
    return confidence, signals, signal_count


def _challenge_classification(confidence, signals):
    """Name the strongest evidence class without changing handoff policy.

    A high-confidence challenge marker wins. Otherwise, an embedded widget is
    distinct from vendor-only attribution, and generic copy remains weakest.
    HTTP status is deliberately not an input: 403/429 alone prove no challenge.
    """
    if int(confidence or 0) >= 80:
        return "actual_challenge"
    labels = tuple(str(signal) for signal in (signals or ()))
    if any(signal.startswith("widget:") for signal in labels):
        return "widget_present"
    if any(signal.startswith("container:") for signal in labels):
        return "integration_container"
    if any(
        signal.startswith(("header:", "body:", "sdk:"))
        and signal not in ("body:explicit", "body:generic")
        for signal in labels
    ):
        return "vendor_attribution"
    if "body:generic" in labels:
        return "generic_weak_signal"
    return "no_signal"


def _sample_challenge_body(body):
    """Return a bounded head+tail sample without scanning a large middle section.

    Small bodies are scanned in full. Large bodies contribute at most 64 KiB
    from each edge, which catches challenge/widget scripts commonly appended
    near the end without turning classification into an unbounded body scan.
    """
    raw = bytes(body or b"")
    if len(raw) <= _CHALLENGE_BODY_SCAN_LIMIT:
        return raw
    head = raw[:_CHALLENGE_BODY_HEAD_LIMIT]
    tail = raw[-_CHALLENGE_BODY_TAIL_LIMIT:]
    return head + b"\n<!-- droidpy body sample boundary -->\n" + tail


def _assess_challenge_body(headers, raw_body, host="", status=0, encoding="utf-8"):
    """Scan every body window with bounded working memory.

    Large response bodies are already buffered by non-streaming adapters. Scan
    them incrementally instead of sampling only the head and tail, so a marker
    in the middle cannot become a blind spot. Overlap keeps tokens and phrases
    split across adjacent windows intact. Confidence is the strongest single
    window's score; weak signals scattered across unrelated sections are not
    combined into a false handoff.
    """
    raw = bytes(raw_body or b"")
    if len(raw) <= _CHALLENGE_BODY_SCAN_LIMIT:
        text = raw.decode(encoding or "utf-8", errors="ignore").lower()
        return _assess_challenge(headers, text, host=host, status=status)

    confidence, header_signals, header_count = _assess_challenge(
        headers, "", host=host, status=status
    )
    signals = list(header_signals)
    signal_count = header_count
    window_size = 64 * 1024
    overlap = 8 * 1024
    step = window_size - overlap
    for offset in range(0, len(raw), step):
        window = raw[offset:offset + window_size]
        if not window:
            break
        text = window.decode(encoding or "utf-8", errors="ignore").lower()
        window_confidence, window_signals, window_count = _assess_challenge(
            {}, text, host=host, status=status
        )
        confidence = max(confidence, window_confidence)
        signal_count = max(signal_count, window_count)
        for signal in window_signals:
            if signal not in signals:
                signals.append(signal)
        if offset + window_size >= len(raw):
            break
    return confidence, tuple(signals), max(signal_count, len(signals))


def _classify(response, inspect_body=True, request_url=None):
    # Classification metadata is request-scoped even though it is stored in
    # thread-local state. Clear it before any early return (invalid host,
    # proxy auth, origin auth, or login redirect) can leave stale evidence.
    _LOCAL.classification_reason = "no_match"
    _LOCAL.challenge_confidence = 0
    _LOCAL.challenge_classification = "no_signal"
    _LOCAL.challenge_signal_count = 0
    _LOCAL.challenge_signals = ()
    _LOCAL.challenge_vendors = ()
    status = int(getattr(response, "status_code", getattr(response, "status", 0)) or 0)
    url = str(getattr(response, "url", "") or "")
    host = _host(url)
    if not host:
        _LOCAL.classification_reason = "invalid_response_host"
        return None
    history = getattr(response, "history", ()) or ()
    redirect_urls = [str(getattr(item, "url", "") or "") for item in history]
    # HTTP 407 is issued by the configured proxy, not the origin website.
    # Report proxy authentication separately; never expose proxy credentials.
    if status == 407:
        _LOCAL.classification_reason = "http_407_proxy_authentication_required"
        _diagnostic(
            "proxy_authentication_required",
            host=host,
            status=status,
            reason="http_407_proxy_authentication_required",
        )
        return None
    if status == 401:
        _LOCAL.classification_reason = "http_401"
        _diagnostic(
            "login_required_observed",
            host=host,
            status=status,
            reason="http_401",
        )
        return "網站要求重新登入（HTTP 401）"
    requested_path = urlsplit(str(request_url or "")).path or ""
    requested_is_login = bool(_LOGIN_PATH.search(requested_path))
    if not requested_is_login and any(
        _LOGIN_PATH.search(urlsplit(item).path or "") for item in redirect_urls + [url]
    ):
        _LOCAL.classification_reason = "login_path"
        return "請求被重新導向登入頁"
    headers = getattr(response, "headers", {}) or {}
    body = ""
    raw_body = b""
    body_encoding = getattr(response, "encoding", None) or "utf-8"
    if inspect_body:
        try:
            raw_body = bytes(getattr(response, "content", b"") or b"")
            body = _sample_challenge_body(raw_body).decode(
                body_encoding, errors="ignore"
            ).lower()
        except Exception:
            raw_body = b""
            body = ""
    challenge_confidence, challenge_signals, challenge_signal_count = (
        _assess_challenge_body(
            headers, raw_body, host=host, status=status, encoding=body_encoding
        )
    )
    _LOCAL.challenge_confidence = challenge_confidence
    _LOCAL.challenge_classification = _challenge_classification(
        challenge_confidence, challenge_signals
    )
    _LOCAL.challenge_signal_count = challenge_signal_count
    _LOCAL.challenge_signals = challenge_signals
    _LOCAL.challenge_vendors = tuple(sorted({
        signal.split(":", 2)[1].split(".", 1)[0]
        for signal in challenge_signals
        if ":" in signal
        and signal.split(":", 2)[1] not in ("explicit", "generic")
    }))
    challenge = challenge_confidence >= 80
    login_form = any(marker in body for marker in _LOGIN_MARKERS)
    # Explicit challenge markers may be returned with HTTP 404, but generic
    # login-form markup is common in embedded site chrome and is not enough
    # to turn an arbitrary 404 page into an authentication challenge.
    if challenge and status in (200, 202, 400, 403, 404, 405, 408, 410, 429, 500, 502, 503, 504):
        _LOCAL.classification_reason = "challenge_marker"
        return "網站出現人機驗證或安全挑戰"
    # Some sites return an HTTP 200 challenge document at a generic /blocked URL.
    # Check explicit challenge markers first so the existing manual browser
    # intervention can run; otherwise retain a distinct blocked-page result.
    response_path = (urlsplit(url).path or "").rstrip("/").lower()
    if response_path == "/blocked":
        _LOCAL.classification_reason = "blocked_path"
        _diagnostic(
            "access_denied_observed",
            host=host,
            status=status,
            reason="blocked_path",
        )
        return None
    # A plain HTTP 400 is a client/request error, not an authentication
    # challenge. Explicit challenge markers above retain priority.
    if status == 400:
        _LOCAL.classification_reason = "http_400_bad_request"
        _diagnostic(
            "bad_request",
            host=host,
            status=status,
            reason="http_400_bad_request",
        )
        return None
    # HTTP 405 indicates that the server does not permit the request method.
    # Report the method when available; do not retry or trigger browser handoff.
    if status == 405:
        _LOCAL.classification_reason = "http_405_method_not_allowed"
        diagnostic_fields = {
            "host": host,
            "status": status,
            "reason": "http_405_method_not_allowed",
        }
        request_method = str(
            getattr(getattr(response, "request", None), "method", "") or ""
        ).upper()
        if request_method:
            diagnostic_fields["method"] = request_method
        _diagnostic("method_not_allowed", **diagnostic_fields)
        return None
    # HTTP 410 means the requested resource is no longer available.
    # Keep it distinct from an ordinary missing resource (404).
    if status == 410:
        _LOCAL.classification_reason = "http_410_gone"
        _diagnostic(
            "resource_gone",
            host=host,
            status=status,
            reason="http_410_gone",
        )
        return None
    # HTTP 408 is a request timeout, not evidence that login or browser
    # intervention is required. Report it without retrying automatically.
    if status == 408:
        _LOCAL.classification_reason = "http_408_request_timeout"
        _diagnostic(
            "request_timeout",
            host=host,
            status=status,
            reason="http_408_request_timeout",
        )
        return None
    # A plain rate-limit response is not an authentication or browser challenge.
    # Explicit challenge markers above retain priority when a WAF uses HTTP 429.
    if status == 429:
        _LOCAL.classification_reason = "http_429_rate_limited"
        retry_after = None
        for header_name, header_value in headers.items():
            if str(header_name).lower() == "retry-after":
                retry_after = _parse_retry_after(header_value)
                break
        diagnostic_fields = {
            "host": host,
            "status": status,
            "reason": "http_429_rate_limited",
        }
        if retry_after is not None:
            diagnostic_fields["retry_after_seconds"] = retry_after
        _diagnostic("rate_limit_observed", **diagnostic_fields)
        return None
    # A plain 503 is a service-availability signal, not proof of a security
    # challenge. Explicit challenge markers above retain priority.
    if status == 503:
        retry_after = None
        for header_name, header_value in headers.items():
            if str(header_name).lower() == "retry-after":
                retry_after = _parse_retry_after(header_value)
                break
        diagnostic_fields = {
            "host": host,
            "status": status,
            "reason": "http_503_service_unavailable",
        }
        if retry_after is not None:
            diagnostic_fields["retry_after_seconds"] = retry_after
        _LOCAL.classification_reason = "http_503_service_unavailable"
        _diagnostic("service_unavailable", **diagnostic_fields)
        return None
    # Common origin/gateway failures are operational errors, not login or
    # browser challenges. Keep the response untouched and never retry here.
    if status in (500, 502, 504):
        reason_by_status = {
            500: "http_500_internal_server_error",
            502: "http_502_bad_gateway",
            504: "http_504_gateway_timeout",
        }
        reason = reason_by_status[status]
        _LOCAL.classification_reason = reason
        _diagnostic(
            "server_error",
            host=host,
            status=status,
            reason=reason,
        )
        return None
    if login_form and not requested_is_login and status in (200, 302, 303, 401, 403):
        _LOCAL.classification_reason = "login_form_marker"
        if status == 403:
            _diagnostic(
                "login_required_observed",
                host=host,
                status=status,
                reason="login_form_marker",
            )
        return "網站回傳登入表單或登入失效頁面"
    if login_form and status == 404:
        _LOCAL.classification_reason = "http_404_login_form_ignored"
    elif status == 404:
        _LOCAL.classification_reason = "http_404_not_found"
        _diagnostic(
            "not_found",
            host=host,
            status=status,
            reason="http_404_not_found",
        )
    if status == 403:
        denial_reason = (
            "http_403_access_denied"
            if any(marker in body for marker in _FORBIDDEN_MARKERS)
            else "http_403_forbidden_unclassified"
        )
        _LOCAL.classification_reason = denial_reason
        _diagnostic(
            "access_denied_observed",
            host=host,
            status=status,
            reason=denial_reason,
        )
    return None


def _verify_retried_response(response, request_url=None, adapter=""):
    """Verify that a post-handoff retry is not still a known login/block page.

    This confirms only that no known access challenge was detected. It does not
    claim that the requested business content (for example, product reviews)
    was present; the caller must validate that content separately.
    """
    status = _response_status(response)
    url = _response_url(response)
    _classify(response, inspect_body=True, request_url=request_url)
    reason = getattr(_LOCAL, "classification_reason", "no_match")
    host = _host(url)
    # A retry that still lands on /blocked remains an access block even when
    # its body also contains an explicit challenge marker. Keep the challenge
    # reason for verification diagnostics, but preserve the blocked-page event.
    if ((urlsplit(url).path or "").rstrip("/").lower() == "/blocked"
            and reason == "challenge_marker"):
        _diagnostic(
            "access_denied_observed",
            host=host,
            status=status,
            reason="blocked_path",
        )
    if reason != "no_match" or status < 200 or status >= 300:
        _diagnostic(
            "access_verification_failed",
            host=host,
            status=status,
            reason=reason if reason != "no_match" else "http_status_not_success",
            adapter=adapter,
        )
        return False
    _diagnostic(
        "session_access_verified",
        host=host,
        status=status,
        reason="no_known_challenge_detected",
        adapter=adapter,
    )
    return True


def _request_browser_session(url, reason, status):
    if not _BRIDGE or not _TOKEN:
        return None
    host = _host(url)
    payload = json.dumps({
        "url": url, "host": host, "reason": reason, "status": int(status or 0)
    }).encode("utf-8")
    request = urllib.request.Request(
        _BRIDGE + "/crawler/intervention", data=payload,
        headers={"Content-Type": "application/json; charset=utf-8", "X-DroidPy-Token": _TOKEN},
        method="POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=610) as response:
            result = json.loads(response.read().decode("utf-8"))
            return result if isinstance(result, dict) else None
    except Exception:
        return None


def browser_session(url):
    """Return browser state valid for this exact URL.

    Web storage is origin-scoped. Cookies are requested from Android CookieManager
    for the exact URL so path, Secure, domain, and expiry rules remain authoritative.
    The encrypted host snapshot is never used as a flattened Cookie fallback here.
    """
    host = _host(url)
    if not host:
        return {}
    state = _browser_state(host)
    if not state:
        return {}

    requested_origin = _origin(url)
    saved_origin = _origin(state.get("origin") or "")
    same_origin = requested_origin is not None and requested_origin == saved_origin

    cookie_header = _fetch_browser_cookie_header(url, state)
    cookies = {}
    for part in cookie_header.split(";"):
        name, separator, value = part.strip().partition("=")
        if separator and name:
            cookies[name.strip()] = value.strip()

    return {
        "cookies": cookies,
        "cookie_header": cookie_header,
        "user_agent": state.get("user_agent") if same_origin else None,
        "origin": state.get("origin") if same_origin else "",
        "local_storage": dict(state.get("local_storage") or {}) if same_origin else {},
        "session_storage": dict(state.get("session_storage") or {}) if same_origin else {},
    }


def browser_storage(url, area="local"):
    """Return localStorage or sessionStorage captured from the manual browser."""
    if area not in ("local", "session"):
        raise ValueError("area must be 'local' or 'session'")
    return browser_session(url).get(area + "_storage", {})


def _clear_injected_requests_cookies(session, host):
    """Remove only cookies this monitor previously injected for this host."""
    tracked = getattr(session, "_droidpy_browser_cookie_keys", {})
    keys = tracked.pop(host, set()) if isinstance(tracked, dict) else set()
    for domain, path, name in keys:
        try:
            session.cookies.clear(domain=domain, path=path, name=name)
        except Exception:
            pass


def _apply_browser_state(session, request, create_cookie, include_cookies=True):
    host = _host(getattr(request, "url", ""))
    if not host:
        return
    state = _browser_state(host)
    if not state:
        return
    if include_cookies:
        _clear_injected_requests_cookies(session, host)
        # Browser cookies are injected only from Android's URL-scoped
        # CookieManager result. If the bridge is unavailable, preserve the
        # script's own cookies and never broaden the encrypted host snapshot.
        browser_cookie_header = _fetch_browser_cookie_header(
            getattr(request, "url", ""), state
        )
        if browser_cookie_header:
            request.headers["Cookie"] = _merge_cookie_headers(
                request.headers.get("Cookie"), browser_cookie_header
            )
        # An empty native result intentionally leaves the script's Cookie
        # header and cookie jar untouched.
    user_agent = state.get("user_agent")
    if user_agent:
        session.headers["User-Agent"] = str(user_agent)
        request.headers["User-Agent"] = str(user_agent)


def _response_status(response):
    for name in ("status_code", "code", "status"):
        value = getattr(response, name, None)
        if value is not None:
            try:
                return int(value)
            except (TypeError, ValueError):
                continue
    return 0


def _response_url(response):
    value = getattr(response, "url", None)
    if value:
        return str(value)
    geturl = getattr(response, "geturl", None)
    if callable(geturl):
        try:
            return str(geturl() or "")
        except Exception:
            return ""
    return ""


class _ReplayReader:
    """Replay inspected decoded bytes before continuing the original response API."""
    def __init__(self, prefix, read, readline, read1=None):
        self._prefix = io.BytesIO(prefix)
        self._read = read
        self._readline = readline
        self._read1 = read1 if callable(read1) else read

    def read(self, size=-1):
        if size is None or size < 0:
            return self._prefix.read() + self._read()
        head = self._prefix.read(size)
        return head if len(head) == size else head + self._read(size - len(head))

    def read1(self, size=-1):
        if size is None or size < 0:
            return self._prefix.read() + self._read1()
        head = self._prefix.read(size)
        return head if len(head) == size else head + self._read1(size - len(head))

    def readinto1(self, buffer):
        data = self.read1(len(buffer))
        buffer[:len(data)] = data
        return len(data)

    def readline(self, size=-1):
        if size == 0:
            return b""
        if size is None or size < 0:
            head = self._prefix.readline()
            return head if head.endswith(b"\n") else head + self._readline()
        head = self._prefix.readline(size)
        return head if len(head) == size or head.endswith(b"\n") else head + self._readline(size - len(head))

    def readinto(self, buffer):
        data = self.read(len(buffer))
        buffer[:len(data)] = data
        return len(data)

    def readlines(self, hint=-1):
        lines = []
        total = 0
        while hint < 0 or total < hint:
            line = self.readline()
            if not line:
                break
            lines.append(line)
            total += len(line)
        return lines

    def __iter__(self):
        return self

    def __next__(self):
        line = self.readline()
        if not line:
            raise StopIteration
        return line


def _peek_urllib_body(response, limit=_CHALLENGE_BODY_SCAN_LIMIT):
    # Read through urllib's public response API. Reading response.fp directly
    # bypasses HTTPResponse's chunked-transfer decoder and exposes wire framing
    # (for example, hexadecimal chunk lengths) to the user's script.
    read = getattr(response, "read", None)
    readline = getattr(response, "readline", None)
    read1 = getattr(response, "read1", None)
    if not callable(read) or not callable(readline):
        return b""
    try:
        prefix = read(limit)
    except Exception:
        return b""
    if isinstance(prefix, str):
        prefix = prefix.encode("utf-8", errors="replace")
    replay = _ReplayReader(prefix or b"", read, readline, read1=read1)
    # Keep response.fp untouched so urllib retains ownership of the original
    # stream, chunk decoder, close semantics, and other response internals.
    replay_methods = ("read", "readline", "readinto", "readlines")
    if callable(read1):
        replay_methods += ("read1", "readinto1")
    for name in replay_methods:
        try:
            setattr(response, name, getattr(replay, name))
        except Exception:
            pass
    return prefix or b""


def _urllib_response_decision(response, request_url=None, method="GET"):
    status = _response_status(response)
    url = _response_url(response)
    headers = getattr(response, "headers", {}) or {}
    content_type = str(headers.get("Content-Type", "") or "").lower()
    should_inspect = (
        status in (403, 404, 429, 503)
        or "text/html" in content_type
        or "application/xhtml+xml" in content_type
        or bool(_LOGIN_PATH.search(urlsplit(url).path or ""))
    )
    body = _peek_urllib_body(response) if should_inspect else b""
    view = type("UrllibResponseView", (), {})()
    view.status_code = status
    view.url = url
    view.headers = headers
    view.content = body
    view.encoding = "utf-8"
    view.history = ()
    decision = _classify(view, inspect_body=should_inspect, request_url=request_url)
    if should_inspect:
        _monitor_urllib_stream(
            response,
            method=method,
            initial_bytes=len(body),
            initial_confidence=getattr(_LOCAL, "challenge_confidence", 0),
            initial_signals=getattr(_LOCAL, "challenge_signals", ()),
        )
    if should_inspect and not decision:
        _diagnostic("response_not_challenge", host=_host(url), status=status,
                    reason=getattr(_LOCAL, "classification_reason", "no_match"), adapter="urllib")
    return decision



def _monitor_urllib_stream(response, method="GET", initial_bytes=0,
                           initial_confidence=0, initial_signals=()):
    """Classify bytes as urllib callers consume them, without pre-reading more.

    The bounded prefix was already inspected before the response was returned.
    Subsequent bytes are scanned in overlapping windows as the caller reads;
    late discoveries are diagnostic-only because the caller already owns the
    response and its bytes must never be replaced or consumed by this monitor.
    """
    if getattr(response, "_droidpy_urllib_stream_metrics", False):
        return
    names = ("read", "read1", "readline", "readinto", "readinto1", "readlines")
    originals = {
        name: getattr(response, name, None)
        for name in names
    }
    if not callable(originals["read"]):
        return

    url = _response_url(response)
    host = _host(url)
    status = _response_status(response)
    headers = getattr(response, "headers", {}) or {}
    try:
        content_length = int(headers.get("Content-Length"))
        if content_length < 0:
            content_length = None
    except (TypeError, ValueError):
        content_length = None

    started = None
    received = max(0, int(initial_bytes or 0))
    # The replay reader serves the already-classified prefix to the caller.
    # Skip those replayed bytes in stream accounting/scanning; only newly
    # consumed bytes belong to this streaming pass.
    replayed_prefix_remaining = max(0, int(initial_bytes or 0))
    chunks = 0
    finished = False
    scan_window_size = 64 * 1024
    scan_overlap = 8 * 1024
    scan_step = scan_window_size - scan_overlap
    scan_buffer = bytearray()
    scan_windows = 0
    scan_best_confidence = max(0, min(int(initial_confidence or 0), 100))
    scan_best_signals = tuple(initial_signals or ())

    def start_stream():
        nonlocal started
        if started is not None:
            return
        started = time.monotonic()
        _diagnostic(
            "stream_read_started", host=host, method=method, status=status,
            adapter="urllib", content_length=content_length,
        )

    def inspect_window(window):
        nonlocal scan_windows, scan_best_confidence, scan_best_signals
        if not window:
            return
        scan_windows += 1
        try:
            text = bytes(window).decode("utf-8", errors="ignore").lower()
            confidence, signals, _ = _assess_challenge(
                {}, text, host=host, status=status
            )
        except Exception as exc:
            _diagnostic(
                "stream_body_scan_error", host=host, method=method,
                status=status, adapter="urllib",
                reason=exc.__class__.__name__,
            )
            return
        if confidence > scan_best_confidence:
            scan_best_confidence = confidence
            scan_best_signals = tuple(signals)
        if confidence >= 80:
            _diagnostic(
                "stream_challenge_body_detected",
                host=host, method=method, status=status, adapter="urllib",
                challenge_confidence=confidence,
                challenge_signal_count=len(signals),
                challenge_signals=",".join(signals),
            )

    def observe(data):
        nonlocal received, chunks, replayed_prefix_remaining
        if not data:
            return data
        original_data = data
        if isinstance(data, memoryview):
            data = data.tobytes()
        elif isinstance(data, bytearray):
            data = bytes(data)
        if not isinstance(data, bytes):
            return original_data
        if replayed_prefix_remaining:
            skipped = min(replayed_prefix_remaining, len(data))
            replayed_prefix_remaining -= skipped
            data = data[skipped:]
        if not data:
            return original_data
        received += len(data)
        chunks += 1
        offset = 0
        while offset < len(data):
            available = scan_window_size - len(scan_buffer)
            take = min(available, len(data) - offset)
            scan_buffer.extend(data[offset:offset + take])
            offset += take
            if len(scan_buffer) == scan_window_size:
                inspect_window(scan_buffer)
                del scan_buffer[:scan_step]
        return original_data

    def finish(reason):
        nonlocal finished
        if finished:
            return
        # A seed containing only the already-inspected prefix overlap is
        # context, not new stream content; don't count it as another window.
        if len(scan_buffer) > scan_overlap:
            inspect_window(scan_buffer)
        scan_buffer.clear()
        finished = True
        elapsed = int((time.monotonic() - started) * 1000) if started is not None else 0
        _diagnostic(
            "stream_body_scan_summary",
            host=host, method=method, status=status, adapter="urllib",
            reason="complete" if reason == "exhausted" else "partial",
            bytes_scanned=received, windows_scanned=scan_windows,
            challenge_confidence=scan_best_confidence,
            challenge_signal_count=len(scan_best_signals),
            challenge_signals=",".join(scan_best_signals),
            elapsed_ms=elapsed,
        )

    def make_reader(original):
        def monitored(*args, **kwargs):
            start_stream()
            try:
                data = original(*args, **kwargs)
            except Exception as exc:
                _diagnostic(
                    "stream_read_error", host=host, method=method,
                    status=status, adapter="urllib",
                    reason=exc.__class__.__name__,
                    bytes_received=received, chunk_count=chunks,
                    content_length=content_length,
                )
                finish("read_error")
                raise
            if isinstance(data, list):
                for item in data:
                    observe(item)
                if not data:
                    finish("exhausted")
                return data
            if isinstance(data, int):
                # readinto() returns a byte count; inspect only bytes written.
                if data > 0 and args:
                    observe(memoryview(args[0])[:data])
                elif data == 0:
                    finish("exhausted")
                return data
            observe(data)
            if not data:
                finish("exhausted")
            return data
        return monitored

    wrappers = {}
    for name, original in originals.items():
        if callable(original):
            wrappers[name] = make_reader(original)

    original_close = getattr(response, "close", None)
    def monitored_close(*args, **kwargs):
        try:
            if callable(original_close):
                return original_close(*args, **kwargs)
            return None
        finally:
            finish("consumer_stopped")

    # Seed only the overlap from the already-inspected prefix. This detects a
    # marker split exactly across the prefix/stream boundary without rescanning
    # or retaining the entire prefix a second time.
    if initial_bytes:
        # _peek_urllib_body keeps the inspected prefix on the replay reader.
        replay = getattr(response, "read", None)
        owner = getattr(replay, "__self__", None)
        prefix_stream = getattr(owner, "_prefix", None)
        if prefix_stream is not None:
            try:
                position = prefix_stream.tell()
                prefix_stream.seek(0, 2)
                prefix_length = prefix_stream.tell()
                prefix_stream.seek(max(0, prefix_length - scan_overlap))
                seed = prefix_stream.read(scan_overlap)
                prefix_stream.seek(position)
                scan_buffer.extend(seed)
            except Exception:
                pass

    try:
        for name, wrapper in wrappers.items():
            setattr(response, name, wrapper)
        if callable(original_close):
            response.close = monitored_close
        response._droidpy_urllib_stream_metrics = True
    except Exception:
        for name, original in originals.items():
            if callable(original):
                try:
                    setattr(response, name, original)
                except Exception:
                    pass
        if callable(original_close):
            try:
                response.close = original_close
            except Exception:
                pass

def _copy_urllib_request_with_browser_state(request):
    import urllib.request
    url = str(getattr(request, "full_url", "") or "")
    host = _host(url)
    if not host:
        return request
    state = _browser_state(host)
    if not state:
        return request
    clone = urllib.request.Request(
        request.full_url,
        data=getattr(request, "data", None),
        headers=dict(request.header_items()),
        origin_req_host=getattr(request, "origin_req_host", host),
        unverifiable=getattr(request, "unverifiable", False),
        method=request.get_method(),
    )
    clone._droidpy_browser_managed = True
    clone._droidpy_script_cookie_header = str(request.get_header("Cookie") or "")
    for name, value in getattr(request, "unredirected_hdrs", {}).items():
        clone.add_unredirected_header(name, value)
    browser_cookie_header = _fetch_browser_cookie_header(url, state)
    if browser_cookie_header:
        merged_cookie_header = _merge_cookie_headers(
            request.get_header("Cookie"), browser_cookie_header
        )
        if merged_cookie_header:
            clone.add_header("Cookie", merged_cookie_header)
    user_agent = state.get("user_agent")
    if user_agent:
        clone.add_header("User-Agent", str(user_agent))
    return clone

def _approved_browser_handoff(url, reason, status):
    handoff = None
    requested_host = _host(url)
    started_at = time.monotonic()
    with _INTERVENTION_LOCK:
        _PAUSE_EVENT.clear()
        previous_inside = getattr(_LOCAL, "inside", False)
        _LOCAL.inside = True
        _diagnostic("intervention_wait_started", host=requested_host, status=status,
                    reason=getattr(_LOCAL, "classification_reason", "unknown"))
        try:
            handoff = _request_browser_session(url, reason, status)
            approved = bool(handoff and handoff.get("approved"))
            _diagnostic("intervention_approved" if approved else "intervention_not_approved",
                        host=requested_host, approved=approved,
                        elapsed_ms=int((time.monotonic() - started_at) * 1000))
            if approved:
                session_data = handoff.get("session") or {}
                host, cookie_count = _publish_browser_session(session_data, url)
                if host:
                    _diagnostic("session_handoff_completed", host=host,
                                cookie_count=cookie_count, approved=True)
                    local_storage = session_data.get("local_storage") or {}
                    session_storage = session_data.get("session_storage") or {}
                    _diagnostic("session_received", host=host,
                                cookie_count=cookie_count,
                                local_storage_count=len(local_storage) if isinstance(local_storage, dict) else 0,
                                session_storage_count=len(session_storage) if isinstance(session_storage, dict) else 0)
                else:
                    _diagnostic("session_handoff_unusable", host=requested_host,
                                reason="session_host_missing")
        finally:
            _LOCAL.inside = previous_inside
            _PAUSE_EVENT.set()
    return handoff


def _scope_urllib_redirected_browser_cookies(request, redirected, new_url):
    """Apply only cookies valid for this redirect target to a copied request."""
    if redirected is None or not getattr(request, "_droidpy_browser_managed", False):
        return redirected

    # Keep caller-owned cookies, but never forward browser cookies from the
    # previous URL. Android CookieManager selects browser cookies for this URL.
    script_cookie = str(getattr(request, "_droidpy_script_cookie_header", "") or "")
    try:
        redirected.remove_header("Cookie")
    except Exception:
        pass
    target_url = str(getattr(redirected, "full_url", "") or new_url or "")
    target_host = _host(target_url)
    state = _browser_state(target_host) if target_host else None
    browser_cookie = _fetch_browser_cookie_header(target_url, state)
    merged = _merge_cookie_headers(script_cookie, browser_cookie)
    if merged:
        redirected.add_header("Cookie", merged)
    redirected._droidpy_browser_managed = True
    redirected._droidpy_script_cookie_header = script_cookie
    return redirected


def _install_urllib_redirect_cookie_scope():
    """Re-scope browser cookies for stdlib and yt-dlp urllib redirects.

    yt-dlp's RedirectHandler overrides redirect_request instead of inheriting
    the stdlib implementation, so patching only HTTPRedirectHandler is not
    sufficient for yt-dlp requests.
    """
    import urllib.request

    handler_types = [urllib.request.HTTPRedirectHandler]
    try:
        from yt_dlp.networking._urllib import RedirectHandler
        if RedirectHandler not in handler_types:
            handler_types.append(RedirectHandler)
    except Exception:
        pass

    for handler_type in handler_types:
        original_redirect = handler_type.redirect_request
        if getattr(original_redirect, "_droidpy_cookie_scoped", False):
            continue

        def make_scoped_redirect(original):
            def scoped_redirect(handler, request, fp, code, message, headers, new_url):
                redirected = original(handler, request, fp, code, message, headers, new_url)
                return _scope_urllib_redirected_browser_cookies(
                    request, redirected, new_url
                )
            scoped_redirect._droidpy_cookie_scoped = True
            return scoped_redirect

        handler_type.redirect_request = make_scoped_redirect(original_redirect)
    return True


def _yt_dlp_urllib_handler_types():
    """Return yt-dlp's exact urllib handler classes when that backend is installed."""
    try:
        from yt_dlp.networking._urllib import HTTPHandler, ProxyHandler
        return HTTPHandler, ProxyHandler
    except Exception:
        return None, None


def _apply_urllib_egress(opener, proxy_url):
    """Enforce the selected native proxy on stdlib and yt-dlp urllib openers.

    yt-dlp owns exact HTTP/Proxy handler classes to support its SOCKS transport.
    Permit only that known pair; arbitrary custom protocol handlers remain
    rejected so a selected native egress profile can never silently go direct.
    """
    import urllib.request

    yt_dlp_http_type, yt_dlp_proxy_type = _yt_dlp_urllib_handler_types()
    handlers = tuple(getattr(opener, "handlers", ()))
    has_yt_dlp_transport = (
        yt_dlp_http_type is not None
        and yt_dlp_proxy_type is not None
        and any(type(handler) is yt_dlp_http_type for handler in handlers)
        and any(type(handler) is yt_dlp_proxy_type for handler in handlers)
    )

    if proxy_url.startswith("socks5") and not has_yt_dlp_transport:
        raise RuntimeError(
            "DroidPy urllib SOCKS egress is not supported by this handler; only the supported yt-dlp urllib transport may use it; refusing direct connection"
        )

    allowed_protocol_handlers = {
        urllib.request.HTTPHandler,
        urllib.request.HTTPSHandler,
        urllib.request.ProxyHandler,
    }
    for handler in handlers:
        handler_type = type(handler)
        if handler_type in allowed_protocol_handlers:
            continue
        if has_yt_dlp_transport and handler_type in (
            yt_dlp_http_type, yt_dlp_proxy_type
        ):
            continue
        if callable(getattr(handler, "http_open", None)) or callable(
            getattr(handler, "https_open", None)
        ):
            raise RuntimeError(
                "DroidPy urllib egress cannot be enforced with a custom protocol handler; refusing direct connection"
            )

    proxy_map = {"http": proxy_url, "https": proxy_url}
    proxy_handlers = [
        handler for handler in handlers
        if type(handler) is urllib.request.ProxyHandler
        or (has_yt_dlp_transport and type(handler) is yt_dlp_proxy_type)
    ]
    if proxy_handlers:
        for handler in proxy_handlers:
            handler.proxies = dict(proxy_map)
    else:
        opener.add_handler(urllib.request.ProxyHandler(dict(proxy_map)))
    return True


def _install_urllib():
    """Monitor stdlib urllib so existing scripts need no DroidPy-specific changes."""
    import urllib.error
    import urllib.request
    _install_urllib_redirect_cookie_scope()
    opener_type = urllib.request.OpenerDirector
    original_open = opener_type.open
    if getattr(original_open, "_droidpy_crawler_wrapped", False):
        return True

    def monitored_open(opener, fullurl, data=None, timeout=urllib.request.socket._GLOBAL_DEFAULT_TIMEOUT):
        # urllib's redirect handler calls opener.open() recursively. Only the outer
        # call may classify the completed redirect chain or request a browser handoff.
        if (getattr(_LOCAL, "inside", False)
                or getattr(_LOCAL, "urllib_open_depth", 0) > 0):
            return original_open(opener, fullurl, data, timeout=timeout)
        _PAUSE_EVENT.wait()
        request = fullurl if isinstance(fullurl, urllib.request.Request) else urllib.request.Request(fullurl, data)
        proxy_url = _fetch_egress_proxy_url()
        if proxy_url:
            _apply_urllib_egress(opener, proxy_url)
        effective_request = _copy_urllib_request_with_browser_state(request)
        previous_depth = getattr(_LOCAL, "urllib_open_depth", 0)
        _LOCAL.urllib_open_depth = previous_depth + 1
        try:
            method = str(request.get_method() or "GET").upper()
            try:
                response = original_open(opener, effective_request, timeout=timeout)
            except urllib.error.HTTPError as error:
                if method not in ("GET", "HEAD", "OPTIONS") or getattr(request, "data", None) is not None:
                    raise
                decision = _urllib_response_decision(error, request_url=request.full_url, method=method)
                if not decision:
                    raise
                target_url = _response_url(error)
                _diagnostic("challenge_detected", host=_host(target_url), method=method,
                            status=_response_status(error),
                            reason=getattr(_LOCAL, "classification_reason", "unknown"), adapter="urllib")
                handoff = _approved_browser_handoff(target_url, decision, _response_status(error))
                if not handoff or not handoff.get("approved"):
                    raise
                error.close()
                retry_request = _copy_urllib_request_with_browser_state(request)
                _diagnostic("request_retry_started", host=_host(target_url), method=method, adapter="urllib")
                try:
                    retried = original_open(opener, retry_request, timeout=timeout)
                    _diagnostic("request_retry_completed", host=_host(_response_url(retried)),
                                method=method, retry_status=_response_status(retried), adapter="urllib")
                    _verify_retried_response(
                        retried, request_url=request.full_url, adapter="urllib"
                    )
                    return retried
                except Exception as retry_error:
                    _diagnostic("request_retry_failed", host=_host(target_url), method=method,
                                reason=retry_error.__class__.__name__, adapter="urllib")
                    raise

            if method not in ("GET", "HEAD", "OPTIONS") or getattr(request, "data", None) is not None:
                return response
            decision = _urllib_response_decision(response, request_url=request.full_url, method=method)
            if not decision:
                return response
            target_url = _response_url(response)
            _diagnostic("challenge_detected", host=_host(target_url), method=method,
                        status=_response_status(response),
                        reason=getattr(_LOCAL, "classification_reason", "unknown"), adapter="urllib")
            handoff = _approved_browser_handoff(target_url, decision, _response_status(response))
            if not handoff or not handoff.get("approved"):
                return response
            response.close()
            retry_request = _copy_urllib_request_with_browser_state(request)
            _diagnostic("request_retry_started", host=_host(target_url), method=method, adapter="urllib")
            try:
                retried = original_open(opener, retry_request, timeout=timeout)
                _diagnostic("request_retry_completed", host=_host(_response_url(retried)),
                            method=method, retry_status=_response_status(retried), adapter="urllib")
                _verify_retried_response(
                    retried, request_url=request.full_url, adapter="urllib"
                )
                return retried
            except Exception as retry_error:
                _diagnostic("request_retry_failed", host=_host(target_url), method=method,
                            reason=retry_error.__class__.__name__, adapter="urllib")
                raise
        finally:
            _LOCAL.urllib_open_depth = previous_depth

    monitored_open._droidpy_crawler_wrapped = True
    opener_type.open = monitored_open
    return True


def _monitor_requests_stream(response, method):
    """Observe Requests stream bytes incrementally without changing caller reads.

    Only a bounded rolling window is retained. Strong body markers discovered
    after response delivery are diagnostic only; handoff cannot safely replace
    a response the caller may already be consuming.
    """
    raw = getattr(response, "raw", None)
    if raw is None or getattr(raw, "_droidpy_stream_metrics", False):
        return
    original_read = getattr(raw, "read", None)
    if not callable(original_read):
        return
    original_close = getattr(raw, "close", None)
    original_read1 = getattr(raw, "read1", None)
    response_url = str(getattr(response, "url", "") or "")
    host = _host(response_url)
    status = int(getattr(response, "status_code", 0) or 0)
    headers = getattr(response, "headers", {}) or {}
    encoding = str(getattr(response, "encoding", None) or "utf-8")
    try:
        content_length = int(headers.get("Content-Length"))
        if content_length < 0:
            content_length = None
    except (TypeError, ValueError):
        content_length = None

    started = None
    received = 0
    chunks = 0
    last_report_bytes = 0
    last_report_time = 0.0
    finished = False
    scan_buffer = bytearray()
    scan_window_size = 64 * 1024
    scan_overlap = 8 * 1024
    scan_step = scan_window_size - scan_overlap
    scan_windows = 0
    scan_best_confidence = 0
    scan_best_signals = ()

    def start_stream():
        nonlocal started, last_report_time
        if started is not None:
            return
        started = time.monotonic()
        last_report_time = started
        _diagnostic("stream_read_started", host=host, method=method,
                    status=status, adapter="requests",
                    content_length=content_length)

    def inspect_body_window(window):
        nonlocal scan_windows, scan_best_confidence, scan_best_signals
        if not window:
            return
        scan_windows += 1
        try:
            text = bytes(window).decode(encoding, errors="ignore").lower()
            confidence, signals, _ = _assess_challenge(
                {}, text, host=host, status=status
            )
        except Exception as exc:
            _diagnostic("stream_body_scan_error", host=host, method=method,
                        status=status, adapter="requests",
                        reason=exc.__class__.__name__)
            return
        if confidence > scan_best_confidence:
            scan_best_confidence = confidence
            scan_best_signals = tuple(signals)
        if confidence >= 80:
            _diagnostic(
                "stream_challenge_body_detected",
                host=host, method=method, status=status, adapter="requests",
                challenge_confidence=confidence,
                challenge_signal_count=len(signals),
                challenge_signals=",".join(signals),
            )

    def observe_body(data):
        if not isinstance(data, (bytes, bytearray, memoryview)):
            return
        view = memoryview(data)
        offset = 0
        while offset < len(view):
            available = scan_window_size - len(scan_buffer)
            take = min(available, len(view) - offset)
            scan_buffer.extend(view[offset:offset + take])
            offset += take
            if len(scan_buffer) == scan_window_size:
                inspect_body_window(scan_buffer)
                del scan_buffer[:scan_step]

    def finish_stream(stage, reason):
        nonlocal finished
        if finished or started is None:
            return
        if scan_buffer:
            inspect_body_window(scan_buffer)
            scan_buffer.clear()
        finished = True
        now = time.monotonic()
        _diagnostic(
            stage, host=host, method=method, status=status,
            adapter="requests", reason=reason,
            bytes_received=received, chunk_count=chunks,
            content_length=content_length,
            elapsed_ms=int((now - started) * 1000),
        )
        _diagnostic(
            "stream_body_scan_summary",
            host=host, method=method, status=status, adapter="requests",
            reason="complete" if reason == "exhausted" else "partial",
            bytes_scanned=received, windows_scanned=scan_windows,
            challenge_confidence=scan_best_confidence,
            challenge_signal_count=len(scan_best_signals),
            challenge_signals=",".join(scan_best_signals),
        )

    def observe_progress():
        nonlocal last_report_bytes, last_report_time
        now = time.monotonic()
        if (received - last_report_bytes >= 1024 * 1024
                or now - last_report_time >= 5):
            _diagnostic("stream_read_progress", host=host, method=method,
                        status=status, adapter="requests",
                        bytes_received=received, chunk_count=chunks,
                        content_length=content_length,
                        elapsed_ms=int((now - started) * 1000))
            last_report_bytes = received
            last_report_time = now

    def record_read_result(data):
        nonlocal received, chunks
        if data:
            received += len(data)
            chunks += 1
            try:
                observe_body(data)
            except Exception as exc:
                # Scanner failures must never alter the caller's stream.
                _diagnostic("stream_body_scan_error", host=host, method=method,
                            status=status, adapter="requests",
                            reason=exc.__class__.__name__)
            observe_progress()
        if not data or bool(getattr(raw, "closed", False)):
            finish_stream("stream_read_completed", "exhausted")
        return data

    def monitored_read(*args, **kwargs):
        start_stream()
        try:
            data = original_read(*args, **kwargs)
        except Exception as exc:
            _diagnostic("stream_read_error", host=host, method=method,
                        status=status, adapter="requests",
                        reason=exc.__class__.__name__,
                        bytes_received=received, chunk_count=chunks,
                        content_length=content_length,
                        elapsed_ms=int((time.monotonic() - started) * 1000))
            finish_stream("stream_read_closed", "read_error")
            raise
        return record_read_result(data)

    def monitored_read1(*args, **kwargs):
        start_stream()
        try:
            data = original_read1(*args, **kwargs)
        except Exception as exc:
            _diagnostic("stream_read_error", host=host, method=method,
                        status=status, adapter="requests",
                        reason=exc.__class__.__name__,
                        bytes_received=received, chunk_count=chunks,
                        content_length=content_length,
                        elapsed_ms=int((time.monotonic() - started) * 1000))
            finish_stream("stream_read_closed", "read_error")
            raise
        return record_read_result(data)

    def monitored_close(*args, **kwargs):
        try:
            if callable(original_close):
                return original_close(*args, **kwargs)
            return None
        finally:
            finish_stream("stream_read_closed", "consumer_stopped")

    try:
        raw.read = monitored_read
        if callable(original_read1):
            raw.read1 = monitored_read1
        if callable(original_close):
            raw.close = monitored_close
        raw._droidpy_stream_metrics = True
    except Exception:
        try:
            raw.read = original_read
            if callable(original_read1):
                raw.read1 = original_read1
            if callable(original_close):
                raw.close = original_close
        except Exception:
            pass

def _install_requests():
    try:
        import requests
        from requests.cookies import create_cookie
    except Exception:
        return False
    # Requests follows redirects by recursively calling Session.send. Its
    # prepared request is copied from the caller's request, so inject browser
    # cookies only into a transport copy: each redirect hop starts clean and
    # receives cookies selected for that exact URL.
    adapter_type = requests.adapters.HTTPAdapter
    original_adapter_send = adapter_type.send

    def send_without_urllib3_instrumentation(*args, **kwargs):
        # Requests already applies URL-scoped cookies at its adapter boundary.
        # Prevent the lower-level urllib3 hook from treating an injected Cookie
        # as script-owned and carrying it into the next redirect hop.
        previous_skip = getattr(_LOCAL, "urllib3_skip", False)
        _LOCAL.urllib3_skip = True
        try:
            return original_adapter_send(*args, **kwargs)
        finally:
            _LOCAL.urllib3_skip = previous_skip

    def send_with_script_cookie_context(session, request, kwargs, script_cookie):
        previous_context = getattr(_LOCAL, "requests_cookie_context", None)
        _LOCAL.requests_cookie_context = {
            "script_cookie": str(script_cookie or "")
        }
        try:
            return original_send(session, request, **kwargs)
        finally:
            if previous_context is None:
                try:
                    delattr(_LOCAL, "requests_cookie_context")
                except AttributeError:
                    pass
            else:
                _LOCAL.requests_cookie_context = previous_context

    if not getattr(original_adapter_send, "_droidpy_cookie_scoped", False):
        def scoped_adapter_send(adapter, request, **kwargs):
            if getattr(_LOCAL, "inside", False):
                return send_without_urllib3_instrumentation(adapter, request, **kwargs)
            url = str(getattr(request, "url", "") or "")
            host = _host(url)
            context = getattr(_LOCAL, "requests_cookie_context", None)
            if context is None:
                script_cookie = str(getattr(request, "headers", {}).get("Cookie", "") or "")
            else:
                script_cookie = str(context.get("script_cookie", "") or "")
            proxy_url = _fetch_egress_proxy_url()
            if proxy_url:
                # The selected DroidPy profile is authoritative for both
                # destination schemes. Never fall back to direct transport.
                kwargs["proxies"] = {"http": proxy_url, "https": proxy_url}
            outgoing = request.copy()
            # A Requests redirect can copy the previous transport request,
            # including monitor-injected cookies. Rebuild Cookie from the
            # original script header before applying this URL's browser state.
            outgoing.headers.pop("Cookie", None)
            if script_cookie:
                outgoing.headers["Cookie"] = script_cookie
            state = _browser_state(host) if host else None
            if state:
                browser_cookie_header = _fetch_browser_cookie_header(url, state)
                if browser_cookie_header:
                    merged = _merge_cookie_headers(
                        outgoing.headers.get("Cookie"), browser_cookie_header
                    )
                    if merged:
                        outgoing.headers["Cookie"] = merged
                user_agent = state.get("user_agent")
                if user_agent:
                    outgoing.headers["User-Agent"] = str(user_agent)
            return send_without_urllib3_instrumentation(adapter, outgoing, **kwargs)

        scoped_adapter_send._droidpy_cookie_scoped = True
        adapter_type.send = scoped_adapter_send

    session_type = requests.sessions.Session
    original_send = session_type.send
    if getattr(original_send, "_droidpy_crawler_wrapped", False):
        return True

    def monitored_send(session, request, **kwargs):
        # Other request threads wait while one challenge is handed to the user.
        if getattr(_LOCAL, "inside", False):
            return original_send(session, request, **kwargs)
        _PAUSE_EVENT.wait()
        request_cookie = str(getattr(request, "headers", {}).get("Cookie", "") or "")
        previous_cookie_context = getattr(_LOCAL, "requests_cookie_context", None)
        if previous_cookie_context is None:
            script_cookie = request_cookie
        else:
            # Requests recursively calls Session.send for redirects. It strips
            # a manually supplied Cookie header, then rebuilds its own jar from
            # Set-Cookie responses. Preserve both the original script header and
            # any legitimate jar cookies created along the redirect chain.
            script_cookie = _merge_cookie_headers(
                request_cookie, previous_cookie_context.get("script_cookie", "")
            )
        if not getattr(_LOCAL, "inside", False):
            _apply_browser_state(session, request, create_cookie, include_cookies=False)
        response = send_with_script_cookie_context(
            session, request, kwargs, script_cookie
        )
        if (getattr(_LOCAL, "inside", False)
                or kwargs.get("allow_redirects", True) is False):
            return response
        method = str(getattr(request, "method", "GET") or "GET").upper()
        if method not in ("GET", "HEAD", "OPTIONS"):
            return response
        streaming = bool(kwargs.get("stream", False))
        if streaming:
            _monitor_requests_stream(response, method)
        decision = _classify(response, inspect_body=not streaming, request_url=getattr(request, 'url', None))
        if not decision:
            content_type = str(getattr(response, "headers", {}).get("Content-Type", "") or "").lower()
            if not streaming and ("text/html" in content_type or "application/xhtml+xml" in content_type):
                _diagnostic("response_not_challenge",
                            host=_host(str(getattr(response, "url", "") or "")),
                            method=method, status=getattr(response, "status_code", 0),
                            reason=getattr(_LOCAL, "classification_reason", "no_match"), adapter="requests")
            elif streaming:
                status = int(getattr(response, "status_code", 0) or 0)
                stage = (
                    "streaming_http_error_uninspected"
                    if status >= 400 else "response_body_not_inspected"
                )
                _diagnostic(stage,
                            host=_host(str(getattr(response, "url", "") or "")),
                            method=method, status=status,
                            reason="streaming_response_preserved", adapter="requests")
            return response
        _diagnostic("challenge_detected", host=_host(str(getattr(response, "url", "") or "")),
                    method=method, status=getattr(response, "status_code", 0),
                    reason=getattr(_LOCAL, "classification_reason", "unknown"), adapter="requests")

        handoff = None
        with _INTERVENTION_LOCK:
            _PAUSE_EVENT.clear()
            previous_inside = getattr(_LOCAL, "inside", False)
            _LOCAL.inside = True
            try:
                handoff = _request_browser_session(
                    str(getattr(response, "url", "") or ""), decision,
                    getattr(response, "status_code", 0),
                )
                # Publish cookies before releasing other request threads from the gate.
                if handoff and handoff.get("approved"):
                    session_data = handoff.get("session") or {}
                    session_host, session_cookie_count = _publish_browser_session(
                        session_data, str(getattr(response, "url", "") or "")
                    )
                    if session_host:
                        _diagnostic("session_handoff_completed", host=session_host,
                                    cookie_count=session_cookie_count, approved=True)
                    else:
                        _diagnostic("session_handoff_unusable",
                                    host=_host(str(getattr(response, "url", "") or "")),
                                    reason="session_host_missing")
            finally:
                _LOCAL.inside = previous_inside
                _PAUSE_EVENT.set()

        if not handoff or not handoff.get("approved"):
            return response

        # Apply the new browser session to this request and future Requests sessions.
        retry = request.copy()
        retry.headers.pop("Cookie", None)
        _apply_browser_state(session, retry, create_cookie, include_cookies=False)
        try:
            response.close()
        except Exception:
            pass
        retried = send_with_script_cookie_context(
            session, retry, kwargs, script_cookie
        )
        _diagnostic("request_retry_completed",
                    host=_host(str(getattr(retried, "url", "") or "")),
                    method=method, retry_status=_response_status(retried),
                    adapter="requests")
        _verify_retried_response(
            retried, request_url=getattr(request, "url", None), adapter="requests"
        )
        return retried

    monitored_send._droidpy_crawler_wrapped = True
    session_type.send = monitored_send
    return True



def _copy_httpx_request_with_browser_state(request, httpx, include_cookies=True):
    """Shallow-copy an HTTPX request so its original body stream stays intact."""
    try:
        import copy
        clone = copy.copy(request)
        headers = dict(request.headers)
    except Exception:
        return None
    url = str(getattr(request, "url", "") or "")
    host = _host(url)
    if not host:
        return clone
    state = _browser_state(host)
    if not state:
        return clone
    if include_cookies:
        browser_cookie_header = _fetch_browser_cookie_header(url, state)
        existing_cookie = headers.get("Cookie") or headers.get("cookie") or ""
        if browser_cookie_header:
            merged = _merge_cookie_headers(existing_cookie, browser_cookie_header)
            if merged:
                headers["Cookie"] = merged
                headers.pop("cookie", None)
    user_agent = state.get("user_agent")
    if user_agent:
        headers["User-Agent"] = str(user_agent)
        headers.pop("user-agent", None)
    try:
        clone.headers = httpx.Headers(headers)
    except Exception:
        clone.headers = headers
    return clone



class _ObservedHTTPXStreamBase:
    """Shared bounded scanner for lazily observed HTTPX response chunks."""

    def __init__(self, source, adapter, host, method, status):
        self._source = source
        self._adapter = adapter
        self._host = host
        self._method = method
        self._status = status
        self._received = 0
        self._chunks = 0
        self._windows = 0
        self._buffer = bytearray()
        self._best_confidence = 0
        self._best_signals = ()
        self._started = False
        self._finished = False
        self._window_size = 64 * 1024
        self._overlap = 8 * 1024
        self._step = self._window_size - self._overlap

    def _start(self):
        if self._started:
            return
        self._started = True
        _diagnostic("stream_read_started", host=self._host,
                    method=self._method, status=self._status,
                    adapter=self._adapter)

    def _observe(self, chunk):
        if not isinstance(chunk, (bytes, bytearray, memoryview)) or not chunk:
            return
        self._start()
        view = memoryview(chunk)
        self._received += len(view)
        self._chunks += 1
        offset = 0
        while offset < len(view):
            take = min(self._window_size - len(self._buffer), len(view) - offset)
            self._buffer.extend(view[offset:offset + take])
            offset += take
            if len(self._buffer) == self._window_size:
                self._inspect(bytes(self._buffer))
                del self._buffer[:self._step]

    def _inspect(self, data):
        if not data:
            return
        self._windows += 1
        try:
            confidence, signals, _ = _assess_challenge(
                {}, data.decode("utf-8", errors="ignore").lower(),
                host=self._host, status=self._status,
            )
        except Exception as exc:
            _diagnostic("stream_body_scan_error", host=self._host,
                        method=self._method, status=self._status,
                        adapter=self._adapter, reason=exc.__class__.__name__)
            return
        if confidence > self._best_confidence:
            self._best_confidence = confidence
            self._best_signals = tuple(signals)
        if confidence >= 80:
            _diagnostic("stream_challenge_body_detected", host=self._host,
                        method=self._method, status=self._status,
                        adapter=self._adapter,
                        challenge_confidence=confidence,
                        challenge_signal_count=len(signals),
                        challenge_signals=",".join(signals))

    def _finish(self, reason):
        if self._finished:
            return
        self._finished = True
        if self._started and self._buffer:
            self._inspect(bytes(self._buffer))
            self._buffer.clear()
        if self._started:
            _diagnostic("stream_body_scan_summary", host=self._host,
                        method=self._method, status=self._status,
                        adapter=self._adapter,
                        reason="complete" if reason == "exhausted" else "partial",
                        bytes_scanned=self._received,
                        windows_scanned=self._windows,
                        challenge_confidence=self._best_confidence,
                        challenge_signal_count=len(self._best_signals),
                        challenge_signals=",".join(self._best_signals))


class _ObservedHTTPXSyncStream(_ObservedHTTPXStreamBase):
    """HTTPX sync stream wrapper; intentionally exposes no async protocol."""

    def __iter__(self):
        self._start()
        try:
            for chunk in self._source:
                self._observe(chunk)
                yield chunk
            self._finish("exhausted")
        except Exception as exc:
            _diagnostic("stream_read_error", host=self._host,
                        method=self._method, status=self._status,
                        adapter=self._adapter, reason=exc.__class__.__name__)
            self._finish("read_error")
            raise

    def close(self):
        try:
            close = getattr(self._source, "close", None)
            if callable(close):
                return close()
            return None
        finally:
            self._finish("consumer_stopped")


class _ObservedHTTPXAsyncStream(_ObservedHTTPXStreamBase):
    """HTTPX async stream wrapper; intentionally exposes no sync protocol."""

    async def __aiter__(self):
        import asyncio

        self._start()
        try:
            async for chunk in self._source:
                self._observe(chunk)
                yield chunk
            self._finish("exhausted")
        except (GeneratorExit, asyncio.CancelledError):
            self._finish("consumer_stopped")
            raise
        except Exception as exc:
            _diagnostic("stream_read_error", host=self._host,
                        method=self._method, status=self._status,
                        adapter=self._adapter, reason=exc.__class__.__name__)
            self._finish("read_error")
            raise

    async def aclose(self):
        try:
            close = getattr(self._source, "aclose", None)
            if callable(close):
                return await close()
            return None
        finally:
            self._finish("consumer_stopped")


def _monitor_httpx_stream(response, method, adapter, httpx):
    """Wrap a live HTTPX stream while preserving its runtime stream protocol."""
    source = getattr(response, "stream", None)
    if source is None or getattr(source, "_droidpy_observed_stream", False):
        return False
    is_async = callable(getattr(source, "__aiter__", None))
    wrapper_type = (
        _ObservedHTTPXAsyncStream if is_async else _ObservedHTTPXSyncStream
    )
    protocol_type = getattr(
        httpx, "AsyncByteStream" if is_async else "SyncByteStream", None
    )
    if protocol_type is not None and not issubclass(wrapper_type, protocol_type):
        # HTTPX Response.close/aclose validates stream protocol with isinstance,
        # not structural checks. Keep the scanner wrapper a real protocol subtype.
        wrapper_type = type(
            "_DroidPyObservedHTTPX%sStream" % ("Async" if is_async else "Sync"),
            (wrapper_type, protocol_type),
            {},
        )
    wrapped = wrapper_type(
        source, adapter, _host(str(getattr(response, "url", "") or "")),
        method, int(getattr(response, "status_code", 0) or 0),
    )
    wrapped._droidpy_observed_stream = True
    try:
        response.stream = wrapped
    except Exception:
        return False
    return True


def _install_httpx():
    """Monitor optional HTTPX clients without changing existing script call sites."""
    try:
        import httpx
    except Exception:
        return False

    installed_any = False

    def install_egress_init(client_class):
        """Apply the selected native proxy before HTTPX creates its transport."""
        original_init = getattr(client_class, "__init__", None)
        if original_init is None or getattr(original_init, "_droidpy_egress_wrapped", False):
            return
        def egress_init(client, *args, **kwargs):
            proxy_url = _fetch_egress_proxy_url()
            if proxy_url:
                # A custom transport or mount can bypass the selected proxy.
                # Refuse it rather than silently allowing a direct connection.
                if kwargs.get("transport") is not None or kwargs.get("mounts"):
                    raise RuntimeError(
                        "DroidPy egress profile cannot be enforced with custom HTTPX transports or mounts"
                    )
                # Requests uses socks5h:// for remote DNS; HTTPX accepts socks5://.
                if proxy_url.startswith("socks5h://"):
                    proxy_url = "socks5://" + proxy_url[len("socks5h://"):]
                kwargs["proxy"] = proxy_url
            return original_init(client, *args, **kwargs)
        egress_init._droidpy_egress_wrapped = True
        client_class.__init__ = egress_init

    client_type = getattr(httpx, "Client", None)
    if client_type is not None:
        install_egress_init(client_type)
        # HTTPX resolves redirects inside _send_handling_redirects and calls
        # _send_single_request once per hop. Scope cookies here, not only at
        # Client.send, so a redirected path/host gets its own WebView cookies.
        original_single_request = getattr(client_type, "_send_single_request", None)
        if original_single_request is not None and not getattr(
                original_single_request, "_droidpy_cookie_scoped", False):
            def scoped_single_request(client, request):
                if getattr(_LOCAL, "inside", False):
                    return original_single_request(client, request)
                _PAUSE_EVENT.wait()
                outgoing = _copy_httpx_request_with_browser_state(request, httpx)
                if outgoing is None:
                    return original_single_request(client, request)
                # Keep HTTPX's original Request/stream object for redirect replay.
                # A shallow-copied Request shares its one-shot stream; sending that
                # clone can leave HTTPX's redirect request with a closed stream.
                original_headers = request.headers
                try:
                    request.headers = outgoing.headers
                    return original_single_request(client, request)
                finally:
                    request.headers = original_headers
            scoped_single_request._droidpy_cookie_scoped = True
            client_type._send_single_request = scoped_single_request

        original_send = client_type.send
        if not getattr(original_send, "_droidpy_crawler_wrapped", False):
            def monitored_send(client, request, **kwargs):
                if getattr(_LOCAL, "inside", False):
                    return original_send(client, request, **kwargs)
                _PAUSE_EVENT.wait()
                method = str(getattr(request, "method", "GET") or "GET").upper()
                stream = bool(kwargs.get("stream", False))
                try:
                    request_has_body = bool(request.content)
                except Exception:
                    request_has_body = True
                per_hop_scoping = callable(getattr(client_type, "_send_single_request", None))
                effective_request = (
                    request if per_hop_scoping
                    else _copy_httpx_request_with_browser_state(request, httpx)
                )
                response = original_send(client, effective_request or request, **kwargs)
                if method not in ("GET", "HEAD", "OPTIONS") or request_has_body:
                    return response
                if stream:
                    _monitor_httpx_stream(response, method, "httpx", httpx)
                    return response
                if effective_request is None:
                    return response
                decision = _classify(response, inspect_body=True, request_url=str(request.url))
                if not decision:
                    content_type = str(getattr(response, "headers", {}).get("Content-Type", "") or "").lower()
                    if "text/html" in content_type or "application/xhtml+xml" in content_type:
                        _diagnostic("response_not_challenge", host=_host(str(response.url)),
                                    method=method, status=response.status_code,
                                    reason=getattr(_LOCAL, "classification_reason", "no_match"),
                                    adapter="httpx")
                    return response
                target_url = str(response.url)
                _diagnostic("challenge_detected", host=_host(target_url), method=method,
                            status=response.status_code,
                            reason=getattr(_LOCAL, "classification_reason", "unknown"), adapter="httpx")
                handoff = _approved_browser_handoff(target_url, decision, response.status_code)
                if not handoff or not handoff.get("approved"):
                    return response
                retry = (
                    request if per_hop_scoping
                    else _copy_httpx_request_with_browser_state(request, httpx)
                )
                if retry is None:
                    return response
                try:
                    response.close()
                except Exception:
                    pass
                _diagnostic("request_retry_started", host=_host(target_url), method=method, adapter="httpx")
                try:
                    retried = original_send(client, retry, **kwargs)
                    _diagnostic("request_retry_completed", host=_host(str(retried.url)),
                                method=method, retry_status=retried.status_code, adapter="httpx")
                    return retried
                except Exception as retry_error:
                    _diagnostic("request_retry_failed", host=_host(target_url), method=method,
                                reason=retry_error.__class__.__name__, adapter="httpx")
                    raise

            monitored_send._droidpy_crawler_wrapped = True
            client_type.send = monitored_send
        installed_any = True

    async_client_type = getattr(httpx, "AsyncClient", None)
    if async_client_type is not None:
        install_egress_init(async_client_type)
        original_async_single_request = getattr(
            async_client_type, "_send_single_request", None
        )
        if original_async_single_request is not None and not getattr(
                original_async_single_request, "_droidpy_cookie_scoped", False):
            async def scoped_async_single_request(client, request):
                import asyncio
                if getattr(_LOCAL, "inside", False):
                    return await original_async_single_request(client, request)
                await asyncio.to_thread(_PAUSE_EVENT.wait)
                outgoing = await asyncio.to_thread(
                    _copy_httpx_request_with_browser_state, request, httpx
                )
                if outgoing is None:
                    return await original_async_single_request(client, request)
                # Preserve HTTPX's original stream so real redirects can replay it.
                original_headers = request.headers
                try:
                    request.headers = outgoing.headers
                    return await original_async_single_request(client, request)
                finally:
                    request.headers = original_headers
            scoped_async_single_request._droidpy_cookie_scoped = True
            async_client_type._send_single_request = scoped_async_single_request

        original_async_send = async_client_type.send
        if not getattr(original_async_send, "_droidpy_crawler_wrapped", False):
            async def monitored_async_send(client, request, **kwargs):
                import asyncio
                if getattr(_LOCAL, "inside", False):
                    return await original_async_send(client, request, **kwargs)
                await asyncio.to_thread(_PAUSE_EVENT.wait)
                method = str(getattr(request, "method", "GET") or "GET").upper()
                stream = bool(kwargs.get("stream", False))
                try:
                    request_has_body = bool(request.content)
                except Exception:
                    request_has_body = True
                per_hop_scoping = callable(getattr(async_client_type, "_send_single_request", None))
                effective_request = (
                    request if per_hop_scoping
                    else await asyncio.to_thread(
                        _copy_httpx_request_with_browser_state, request, httpx
                    )
                )
                response = await original_async_send(client, effective_request or request, **kwargs)
                if method not in ("GET", "HEAD", "OPTIONS") or request_has_body:
                    return response
                if stream:
                    _monitor_httpx_stream(response, method, "httpx", httpx)
                    return response
                if effective_request is None:
                    return response
                decision = _classify(response, inspect_body=True, request_url=str(request.url))
                if not decision:
                    content_type = str(getattr(response, "headers", {}).get("Content-Type", "") or "").lower()
                    if "text/html" in content_type or "application/xhtml+xml" in content_type:
                        _diagnostic("response_not_challenge", host=_host(str(response.url)),
                                    method=method, status=response.status_code,
                                    reason=getattr(_LOCAL, "classification_reason", "no_match"),
                                    adapter="httpx")
                    return response
                target_url = str(response.url)
                _diagnostic("challenge_detected", host=_host(target_url), method=method,
                            status=response.status_code,
                            reason=getattr(_LOCAL, "classification_reason", "unknown"), adapter="httpx")
                handoff = await asyncio.to_thread(
                    _approved_browser_handoff, target_url, decision, response.status_code
                )
                if not handoff or not handoff.get("approved"):
                    return response
                retry = (
                    request if per_hop_scoping
                    else await asyncio.to_thread(
                        _copy_httpx_request_with_browser_state, request, httpx
                    )
                )
                if retry is None:
                    return response
                try:
                    await response.aclose()
                except Exception:
                    pass
                _diagnostic("request_retry_started", host=_host(target_url), method=method, adapter="httpx")
                try:
                    retried = await original_async_send(client, retry, **kwargs)
                    _diagnostic("request_retry_completed", host=_host(str(retried.url)),
                                method=method, retry_status=retried.status_code, adapter="httpx")
                    return retried
                except Exception as retry_error:
                    _diagnostic("request_retry_failed", host=_host(target_url), method=method,
                                reason=retry_error.__class__.__name__, adapter="httpx")
                    raise

            monitored_async_send._droidpy_crawler_wrapped = True
            async_client_type.send = monitored_async_send
        installed_any = True
    return installed_any


class _ObservedAiohttpContent:
    """Observe only bytes consumed through aiohttp's public StreamReader API."""

    def __init__(self, source, host, method, status):
        self._source = source
        self._scanner = _ObservedHTTPXStreamBase(
            source, "aiohttp", host, method, status
        )

    def __getattr__(self, name):
        return getattr(self._source, name)

    def _record(self, result):
        data = result[0] if isinstance(result, tuple) else result
        self._scanner._observe(data)
        at_eof = getattr(self._source, "at_eof", None)
        if callable(at_eof) and at_eof():
            self._scanner._finish("exhausted")
        return result

    async def _read(self, name, *args):
        import asyncio

        try:
            result = await getattr(self._source, name)(*args)
        except asyncio.CancelledError:
            self._scanner._finish("consumer_stopped")
            raise
        except Exception as exc:
            partial = getattr(exc, "partial", None)
            if isinstance(partial, (bytes, bytearray, memoryview)):
                self._scanner._observe(partial)
            _diagnostic(
                "stream_read_error", host=self._scanner._host,
                method=self._scanner._method, status=self._scanner._status,
                adapter="aiohttp", reason=exc.__class__.__name__,
            )
            self._scanner._finish("read_error")
            raise
        return self._record(result)

    async def read(self, n=-1):
        return await self._read("read", n)

    async def readany(self):
        return await self._read("readany")

    async def readexactly(self, n):
        return await self._read("readexactly", n)

    async def readline(self):
        return await self._read("readline")

    async def readuntil(self, separator=b"\n"):
        return await self._read("readuntil", separator)

    def __aiter__(self):
        self._scanner._start()

        async def generate():
            try:
                async for chunk in self._source:
                    self._scanner._observe(chunk)
                    yield chunk
                self._scanner._finish("exhausted")
            except Exception as exc:
                _diagnostic(
                    "stream_read_error", host=self._scanner._host,
                    method=self._scanner._method, status=self._scanner._status,
                    adapter="aiohttp", reason=exc.__class__.__name__,
                )
                self._scanner._finish("read_error")
                raise
            finally:
                self._scanner._finish("consumer_stopped")

        return generate()

    async def iter_chunked(self, n):
        self._scanner._start()
        try:
            async for chunk in self._source.iter_chunked(n):
                self._scanner._observe(chunk)
                yield chunk
            self._scanner._finish("exhausted")
        except Exception as exc:
            _diagnostic(
                "stream_read_error", host=self._scanner._host,
                method=self._scanner._method, status=self._scanner._status,
                adapter="aiohttp", reason=exc.__class__.__name__,
            )
            self._scanner._finish("read_error")
            raise
        finally:
            self._scanner._finish("consumer_stopped")

    async def iter_any(self):
        self._scanner._start()
        try:
            async for chunk in self._source.iter_any():
                self._scanner._observe(chunk)
                yield chunk
            self._scanner._finish("exhausted")
        except Exception as exc:
            _diagnostic(
                "stream_read_error", host=self._scanner._host,
                method=self._scanner._method, status=self._scanner._status,
                adapter="aiohttp", reason=exc.__class__.__name__,
            )
            self._scanner._finish("read_error")
            raise
        finally:
            self._scanner._finish("consumer_stopped")

    async def iter_chunks(self):
        self._scanner._start()
        try:
            async for chunk, end_of_http_chunk in self._source.iter_chunks():
                self._scanner._observe(chunk)
                yield chunk, end_of_http_chunk
            self._scanner._finish("exhausted")
        except Exception as exc:
            _diagnostic(
                "stream_read_error", host=self._scanner._host,
                method=self._scanner._method, status=self._scanner._status,
                adapter="aiohttp", reason=exc.__class__.__name__,
            )
            self._scanner._finish("read_error")
            raise
        finally:
            self._scanner._finish("consumer_stopped")


def _observe_aiohttp_response_lifecycle(response, observed_content):
    """Finalize a partial scan when the owning ClientResponse is released."""
    if getattr(response, "_droidpy_stream_lifecycle_wrapped", False):
        return False
    try:
        original_release = response.release
        original_close = response.close
    except Exception:
        return False

    def observed_release():
        observed_content._scanner._finish("consumer_stopped")
        return original_release()

    def observed_close():
        observed_content._scanner._finish("consumer_stopped")
        return original_close()

    try:
        # Wrap only this response; avoid process-wide aiohttp monkey-patching.
        response.release = observed_release
        response.close = observed_close
        response._droidpy_stream_lifecycle_wrapped = True
    except Exception:
        return False
    return True


def _install_aiohttp():
    """Integrate aiohttp cookies and safe, header-detectable browser handoffs."""
    try:
        import aiohttp
    except Exception:
        return False

    installed_any = False
    request_type = getattr(aiohttp, "ClientRequest", None)
    original_send = getattr(request_type, "send", None) if request_type else None
    if original_send is not None:
        if not getattr(original_send, "_droidpy_cookie_scoped", False):
            async def scoped_send(request, conn):
                import asyncio
                if getattr(_LOCAL, "inside", False):
                    return await original_send(request, conn)
                await asyncio.to_thread(_PAUSE_EVENT.wait)
                url = str(getattr(request, "url", "") or "")
                host = _host(url)
                if host and urlsplit(url).scheme in ("http", "https"):
                    state = await asyncio.to_thread(_browser_state, host)
                    if state:
                        browser_cookie = await asyncio.to_thread(
                            _fetch_browser_cookie_header, url, state
                        )
                        if browser_cookie:
                            headers = getattr(request, "headers", None)
                            if headers is not None:
                                merged = _merge_cookie_headers(
                                    headers.get("Cookie"), browser_cookie
                                )
                                if merged:
                                    headers["Cookie"] = merged
                        user_agent = state.get("user_agent")
                        if user_agent:
                            headers = getattr(request, "headers", None)
                            if headers is not None:
                                headers["User-Agent"] = str(user_agent)
                return await original_send(request, conn)

            scoped_send._droidpy_cookie_scoped = True
            request_type.send = scoped_send
        installed_any = True

    # ClientSession._request returns a live ClientResponse. We deliberately
    # classify only status, redirect history/path, and explicit challenge
    # headers here; never consume response.content or interfere with streaming.
    session_type = getattr(aiohttp, "ClientSession", None)
    original_request = getattr(session_type, "_request", None) if session_type else None
    if original_request is not None:
        if not getattr(original_request, "_droidpy_crawler_wrapped", False):
            async def monitored_request(session, method, str_or_url, **kwargs):
                import asyncio
                if getattr(_LOCAL, "inside", False):
                    return await original_request(session, method, str_or_url, **kwargs)
                await asyncio.to_thread(_PAUSE_EVENT.wait)

                # Enforce the selected native egress profile at the aiohttp
                # request boundary. Unsupported SOCKS and custom connectors
                # fail closed instead of silently using the system route.
                proxy_url = _fetch_egress_proxy_url()
                if proxy_url:
                    if proxy_url.startswith("socks5h://"):
                        raise RuntimeError(
                            "DroidPy aiohttp SOCKS egress requires aiohttp-socks; refusing direct connection"
                        )
                    connector = getattr(session, "connector", None)
                    tcp_connector = getattr(aiohttp, "TCPConnector", None)
                    if (
                        connector is None
                        or tcp_connector is None
                        or type(connector) is not tcp_connector
                    ):
                        raise RuntimeError(
                            "DroidPy aiohttp egress cannot be enforced with a custom connector; refusing direct connection"
                        )
                    if kwargs.get("proxy_auth") is not None or kwargs.get("proxy_headers") is not None:
                        raise RuntimeError(
                            "DroidPy aiohttp egress profile does not allow request-level proxy credentials or headers"
                        )
                    kwargs["proxy"] = proxy_url

                response = await original_request(session, method, str_or_url, **kwargs)
                request_method = str(method or "GET").upper()
                has_body = kwargs.get("data") is not None or kwargs.get("json") is not None
                if request_method not in ("GET", "HEAD", "OPTIONS") or has_body:
                    return response

                request_url = str(str_or_url or "")
                decision = _classify(
                    response, inspect_body=False, request_url=request_url
                )
                target_url = str(getattr(response, "url", "") or "")
                status = int(getattr(response, "status", 0) or 0)
                if not decision:
                    content_type = str(
                        getattr(response, "headers", {}).get("Content-Type", "") or ""
                    ).lower()
                    if "text/html" in content_type or "application/xhtml+xml" in content_type:
                        content = getattr(response, "content", None)
                        if (
                            content is not None
                            and not isinstance(content, _ObservedAiohttpContent)
                        ):
                            observed_content = _ObservedAiohttpContent(
                                content, _host(target_url), request_method, status
                            )
                            response.content = observed_content
                            _observe_aiohttp_response_lifecycle(
                                response, observed_content
                            )
                            _diagnostic(
                                "stream_body_observer_installed",
                                host=_host(target_url), method=request_method,
                                status=status, adapter="aiohttp",
                            )
                    return response

                classification_reason = getattr(
                    _LOCAL, "classification_reason", "unknown"
                )
                _diagnostic(
                    "challenge_detected", host=_host(target_url),
                    method=request_method, status=status,
                    reason=classification_reason, adapter="aiohttp",
                )

                def run_handoff():
                    _LOCAL.classification_reason = classification_reason
                    return _approved_browser_handoff(target_url, decision, status)

                handoff = await asyncio.to_thread(run_handoff)
                if not handoff or not handoff.get("approved"):
                    return response

                try:
                    response.release()
                except Exception:
                    try:
                        response.close()
                    except Exception:
                        pass

                _diagnostic(
                    "request_retry_started", host=_host(target_url),
                    method=request_method, adapter="aiohttp",
                )
                try:
                    retried = await original_request(
                        session, method, str_or_url, **kwargs
                    )
                    _diagnostic(
                        "request_retry_completed",
                        host=_host(str(getattr(retried, "url", "") or "")),
                        method=request_method,
                        retry_status=getattr(retried, "status", 0),
                        adapter="aiohttp",
                    )
                    return retried
                except Exception as retry_error:
                    _diagnostic(
                        "request_retry_failed", host=_host(target_url),
                        method=request_method,
                        reason=retry_error.__class__.__name__, adapter="aiohttp",
                    )
                    raise

            monitored_request._droidpy_crawler_wrapped = True
            session_type._request = monitored_request
        installed_any = True

    return installed_any



def _apply_scrapy_twisted_egress(request, proxy_url):
    """Apply the selected HTTP proxy to Scrapy's default Twisted HTTP/1.1 path.

    Twisted's Scrapy agent supports HTTP proxies, including CONNECT for HTTPS
    destinations. HTTPS-proxy and SOCKS transports are not supported here and
    must fail closed rather than falling back to a direct connection.
    """
    import base64
    from urllib.parse import unquote, urlsplit

    try:
        parsed = urlsplit(str(proxy_url or ""))
        if parsed.scheme.lower() != "http":
            raise ValueError("unsupported proxy scheme")
        host = parsed.hostname
        port = parsed.port
        if (not host or not port or parsed.path not in ("", "/")
                or parsed.query or parsed.fragment):
            raise ValueError("invalid proxy endpoint")
    except Exception as error:
        raise RuntimeError(
            "DroidPy Scrapy Twisted egress requires a valid HTTP proxy; refusing direct connection"
        ) from error

    if ":" in host and not host.startswith("["):
        host = "[" + host + "]"
    proxy_endpoint = "http://%s:%d" % (host, port)
    expected_auth = None
    if parsed.username is not None or parsed.password is not None:
        username = unquote(parsed.username or "")
        password = unquote(parsed.password or "")
        token = base64.b64encode(
            (username + ":" + password).encode("utf-8")
        )
        expected_auth = b"Basic " + token

    meta = dict(request.meta)
    existing_native_proxy = meta.get("_droidpy_native_egress_proxy")
    existing_proxy = meta.get("proxy")
    if existing_proxy and not (
        existing_native_proxy == proxy_endpoint and existing_proxy == proxy_endpoint
    ):
        raise RuntimeError(
            "DroidPy Scrapy custom proxy overrides are disabled while a native egress proxy is active"
        )

    headers = request.headers.copy()
    existing_auth = headers.get(b"Proxy-Authorization")
    if existing_auth and not (
        existing_native_proxy == proxy_endpoint and existing_auth == expected_auth
    ):
        raise RuntimeError(
            "DroidPy Scrapy custom proxy authentication is disabled while a native egress proxy is active"
        )
    if expected_auth:
        headers[b"Proxy-Authorization"] = expected_auth

    # RedirectMiddleware copies request.meta and headers to each hop. Mark the
    # injected values so subsequent hops can safely re-apply the same profile.
    meta["_droidpy_native_egress_proxy"] = proxy_endpoint
    prepared = request.replace(meta=meta, headers=headers)
    prepared.meta["proxy"] = proxy_endpoint
    return prepared




def _monitor_scrapy_twisted_stream(response, method):
    """Observe Twisted response bytes as the Scrapy consumer receives them."""
    deliver_body = getattr(response, "deliverBody", None)
    if not callable(deliver_body) or getattr(response, "_droidpy_stream_observed", False):
        return False
    headers = getattr(response, "headers", {})
    get_raw_headers = getattr(headers, "getRawHeaders", None)
    raw_values = get_raw_headers("Content-Type") if callable(get_raw_headers) else None
    if not raw_values:
        raw_value = headers.get("Content-Type", headers.get(b"Content-Type", b""))
        raw_values = raw_value if isinstance(raw_value, (list, tuple)) else [raw_value]
    raw_value = raw_values[0] if raw_values else b""
    if isinstance(raw_value, bytes):
        content_type = raw_value.decode("latin-1", errors="replace")
    else:
        content_type = str(raw_value or "")
    content_type = content_type.lower()
    if not (content_type.startswith("text/html")
            or content_type.startswith("application/xhtml+xml")):
        return False

    from types import MethodType

    scanner = _ObservedHTTPXStreamBase(
        response, "scrapy_twisted", _host(str(getattr(response, "url", "") or "")),
        str(method or "GET").upper(),
        int(getattr(response, "code", getattr(response, "status", 0)) or 0),
    )

    class ObservedProtocol:
        def __init__(self, protocol):
            self._protocol = protocol

        def __getattr__(self, name):
            return getattr(self._protocol, name)

        def makeConnection(self, transport):
            return self._protocol.makeConnection(transport)

        def dataReceived(self, data):
            scanner._observe(data)
            return self._protocol.dataReceived(data)

        def connectionLost(self, reason):
            try:
                return self._protocol.connectionLost(reason)
            finally:
                completed = reason is None
                if not completed:
                    try:
                        from twisted.internet.error import ConnectionDone
                        from twisted.web.client import ResponseDone

                        checker = getattr(reason, "check", None)
                        if callable(checker):
                            completed = bool(checker(ResponseDone, ConnectionDone))
                        else:
                            reason_value = getattr(reason, "value", reason)
                            completed = isinstance(
                                reason_value, (ResponseDone, ConnectionDone)
                            )
                    except Exception:
                        completed = False
                scanner._finish("exhausted" if completed else "consumer_stopped")

    def observed_deliver_body(_response, protocol):
        scanner._start()
        try:
            return deliver_body(ObservedProtocol(protocol))
        except BaseException as exc:
            _diagnostic(
                "stream_read_error", host=scanner._host,
                method=scanner._method, status=scanner._status,
                adapter="scrapy_twisted", reason=exc.__class__.__name__,
            )
            scanner._finish("read_error")
            raise

    try:
        response.deliverBody = MethodType(observed_deliver_body, response)
        response._droidpy_stream_observed = True
    except Exception as exc:
        _diagnostic(
            "stream_body_observer_unavailable", host=scanner._host,
            method=scanner._method, status=scanner._status,
            adapter="scrapy_twisted", reason=exc.__class__.__name__,
        )
        return False
    _diagnostic(
        "stream_body_observer_installed", host=scanner._host,
        method=scanner._method, status=scanner._status,
        adapter="scrapy_twisted",
    )
    return True


def _install_scrapy_twisted():
    """Monitor Scrapy's default Twisted HTTP/1.1 downloader without script changes."""
    try:
        from types import SimpleNamespace
        from urllib.parse import urljoin
        from scrapy.core.downloader.handlers.http11 import _ScrapyAgent
        from scrapy.downloadermiddlewares.cookies import CookiesMiddleware
    except Exception:
        return False

    original_download_request = getattr(_ScrapyAgent, "download_request", None)
    if original_download_request is None:
        return False

    def header_text(value):
        if isinstance(value, bytes):
            return value.decode("latin-1", errors="replace")
        return str(value or "")

    def cookie_names(header):
        names = set()
        for part in str(header or "").split(";"):
            name, separator, _value = part.strip().partition("=")
            if separator and name:
                names.add(name.strip())
        return names

    def without_cookie_names(header, names):
        if not names:
            return str(header or "")
        kept = []
        for part in str(header or "").split(";"):
            name, separator, _value = part.strip().partition("=")
            if not separator or name.strip() not in names:
                if part.strip():
                    kept.append(part.strip())
        return "; ".join(kept)

    def request_origin(url):
        try:
            parsed = urlsplit(str(url or ""))
            scheme = parsed.scheme.lower()
            host = (parsed.hostname or "").lower()
            port = parsed.port or (443 if scheme == "https" else 80)
            return scheme, host, port
        except Exception:
            return None

    original_cookies_process = getattr(CookiesMiddleware, "process_request", None)
    if original_cookies_process is not None and not getattr(
        original_cookies_process, "_droidpy_script_cookie_capture", False
    ):
        def capture_script_cookie(middleware, request, spider=None):
            if not request.meta.get("dont_merge_cookies", False):
                if "_droidpy_script_cookie" not in request.meta:
                    request.meta["_droidpy_script_cookie"] = header_text(
                        request.headers.get("Cookie", "")
                    )
                    request.meta["_droidpy_script_cookie_origin"] = request_origin(
                        request.url
                    )
                # CookiesMiddleware removes and rebuilds Cookie on every hop.
                # Its jar cookies must not be mistaken for our previous injection.
                request.meta["_droidpy_browser_cookie_names"] = []
            return original_cookies_process(middleware, request, spider)

        capture_script_cookie._droidpy_script_cookie_capture = True
        CookiesMiddleware.process_request = capture_script_cookie

    def prepare_request(request):
        outgoing = request.replace(meta=dict(request.meta))
        meta = outgoing.meta
        previous_injected = set(meta.get("_droidpy_browser_cookie_names") or ())
        current_cookie = header_text(request.headers.get("Cookie", ""))
        cleaned_cookie = without_cookie_names(current_cookie, previous_injected)

        script_cookie = meta.get("_droidpy_script_cookie")
        if script_cookie is None:
            script_cookie = cleaned_cookie
            meta["_droidpy_script_cookie"] = script_cookie
            meta["_droidpy_script_cookie_origin"] = request_origin(request.url)
        else:
            script_cookie = header_text(script_cookie)

        initial_origin = meta.get("_droidpy_script_cookie_origin")
        allow_script = request_origin(request.url) == initial_origin
        if allow_script:
            outgoing_cookie = _merge_cookie_headers(cleaned_cookie, script_cookie)
        else:
            outgoing_cookie = without_cookie_names(
                cleaned_cookie, cookie_names(script_cookie)
            )

        outgoing.headers.pop("Cookie", None)
        if outgoing_cookie:
            outgoing.headers["Cookie"] = outgoing_cookie

        host = _host(request.url)
        state = _browser_state(host) if host else None
        browser_cookie = _fetch_browser_cookie_header(request.url, state) if state else ""
        merged_cookie = _merge_cookie_headers(
            outgoing.headers.get("Cookie"), browser_cookie
        )
        if merged_cookie:
            outgoing.headers["Cookie"] = merged_cookie
        meta["_droidpy_browser_cookie_names"] = list(cookie_names(browser_cookie))

        user_agent = state.get("user_agent") if state else None
        if user_agent:
            outgoing.headers["User-Agent"] = str(user_agent)
        return outgoing

    if getattr(original_download_request, "_droidpy_crawler_wrapped", False):
        return True

    def monitored_download_request(agent, request):
        if getattr(_LOCAL, "inside", False):
            return original_download_request(agent, request)

        # Import only after Scrapy has installed its configured reactor.
        from twisted.internet.threads import deferToThread

        method = header_text(request.method).upper()
        safe_method = method in ("GET", "HEAD", "OPTIONS") and not bool(request.body)

        def prepare_after_pause():
            _PAUSE_EVENT.wait()
            # Resolve native credentials off the Twisted reactor thread. The
            # request is then pinned to this proxy for its full transport path.
            proxy_url = _fetch_egress_proxy_url()
            prepared_request = prepare_request(request)
            if proxy_url:
                if type(agent) is not _ScrapyAgent:
                    raise RuntimeError(
                        "DroidPy Scrapy custom agents are disabled while a native egress proxy is active"
                    )
                prepared_request = _apply_scrapy_twisted_egress(
                    prepared_request, proxy_url
                )
            return prepared_request

        prepared = deferToThread(prepare_after_pause)

        def send(prepared_request):
            deferred = original_download_request(agent, prepared_request)
            if not safe_method:
                return deferred

            def inspect_response(response):
                response_headers = {
                    "cf-mitigated": header_text(
                        response.headers.get("cf-mitigated", "")
                    ).lower()
                }
                _monitor_scrapy_twisted_stream(response, method)
                location = header_text(response.headers.get("Location", ""))
                redirect_history = []
                if location:
                    redirect_history.append(
                        SimpleNamespace(url=urljoin(str(response.url), location))
                    )
                response_view = SimpleNamespace(
                    status_code=int(getattr(response, "status", 0) or 0),
                    status=int(getattr(response, "status", 0) or 0),
                    url=str(getattr(response, "url", "") or ""),
                    headers=response_headers,
                    content=getattr(response, "body", b"") or b"",
                    encoding=getattr(response, "encoding", None) or "utf-8",
                    history=redirect_history,
                )
                # Twisted delivers the body later through deliverBody; only
                # headers may influence handoff before the consumer reads it.
                decision = _classify(
                    response_view, inspect_body=False, request_url=request.url
                )
                if not decision:
                    return response

                target_url = (
                    redirect_history[-1].url if redirect_history else response_view.url
                )
                status = response_view.status_code
                _diagnostic(
                    "challenge_detected", host=_host(target_url), method=method,
                    status=status,
                    reason=getattr(_LOCAL, "classification_reason", "unknown"),
                    adapter="scrapy_twisted",
                )
                handoff_deferred = deferToThread(
                    _approved_browser_handoff, target_url, decision, status
                )

                def retry_after_handoff(handoff):
                    if not handoff or not handoff.get("approved"):
                        return response
                    _diagnostic(
                        "request_retry_started", host=_host(target_url),
                        method=method, adapter="scrapy_twisted",
                    )
                    retry_prepared = deferToThread(prepare_request, prepared_request)

                    def retry(retry_request):
                        retried = original_download_request(agent, retry_request)

                        def completed(retry_response):
                            _diagnostic(
                                "request_retry_completed",
                                host=_host(str(getattr(retry_response, "url", "") or target_url)),
                                method=method,
                                retry_status=int(getattr(retry_response, "status", 0) or 0),
                                adapter="scrapy_twisted",
                            )
                            return retry_response

                        def failed(failure):
                            _diagnostic(
                                "request_retry_failed", host=_host(target_url),
                                method=method,
                                reason=getattr(failure, "type", Exception).__name__,
                                adapter="scrapy_twisted",
                            )
                            return failure

                        retried.addCallbacks(completed, failed)
                        return retried

                    retry_prepared.addCallback(retry)
                    return retry_prepared

                handoff_deferred.addCallback(retry_after_handoff)
                return handoff_deferred

            deferred.addCallback(inspect_response)
            return deferred

        prepared.addCallback(send)
        return prepared

    monitored_download_request._droidpy_crawler_wrapped = True
    _ScrapyAgent.download_request = monitored_download_request
    return True


def _monitor_urllib3_stream(response, method):
    """Observe decoded urllib3 response bytes as the caller reads them."""
    if getattr(response, "_droidpy_stream_observed", False):
        return False
    headers = getattr(response, "headers", {})
    content_type = _header_value(headers, "content-type")
    if not (content_type.startswith("text/html")
            or content_type.startswith("application/xhtml+xml")):
        return False

    from types import MethodType

    original_read = getattr(response, "read", None)
    if not callable(original_read):
        return False
    scanner = _ObservedHTTPXStreamBase(
        response, "urllib3", _host(str(getattr(response, "url", "") or "")),
        str(method or "GET").upper(),
        int(getattr(response, "status", 0) or 0),
    )

    def observed_read(_response, *args, **kwargs):
        scanner._start()
        try:
            data = original_read(*args, **kwargs)
            if data:
                scanner._observe(data)
            else:
                scanner._finish("exhausted")
            return data
        except BaseException as exc:
            _diagnostic(
                "stream_read_error", host=scanner._host,
                method=scanner._method, status=scanner._status,
                adapter="urllib3", reason=exc.__class__.__name__,
            )
            scanner._finish("read_error")
            raise

    original_read1 = getattr(response, "read1", None)
    if callable(original_read1):
        def observed_read1(_response, *args, **kwargs):
            scanner._start()
            try:
                data = original_read1(*args, **kwargs)
                if data:
                    scanner._observe(data)
                else:
                    scanner._finish("exhausted")
                return data
            except BaseException as exc:
                _diagnostic(
                    "stream_read_error", host=scanner._host,
                    method=scanner._method, status=scanner._status,
                    adapter="urllib3", reason=exc.__class__.__name__,
                )
                scanner._finish("read_error")
                raise

        try:
            response.read1 = MethodType(observed_read1, response)
        except Exception:
            pass

    try:
        response.read = MethodType(observed_read, response)
        response._droidpy_stream_observed = True
    except Exception as exc:
        _diagnostic(
            "stream_body_observer_unavailable", host=scanner._host,
            method=scanner._method, status=scanner._status,
            adapter="urllib3", reason=exc.__class__.__name__,
        )
        return False

    original_stream = getattr(response, "stream", None)
    if callable(original_stream):
        def observed_stream(_response, *args, **kwargs):
            try:
                for chunk in original_stream(*args, **kwargs):
                    yield chunk
                scanner._finish("exhausted")
            except GeneratorExit:
                scanner._finish("consumer_stopped")
                raise
            except BaseException as exc:
                _diagnostic(
                    "stream_read_error", host=scanner._host,
                    method=scanner._method, status=scanner._status,
                    adapter="urllib3", reason=exc.__class__.__name__,
                )
                scanner._finish("read_error")
                raise

        try:
            response.stream = MethodType(observed_stream, response)
        except Exception:
            pass

    original_close = getattr(response, "close", None)
    if callable(original_close):
        def observed_close(_response, *args, **kwargs):
            try:
                return original_close(*args, **kwargs)
            finally:
                scanner._finish("consumer_stopped")

        try:
            response.close = MethodType(observed_close, response)
        except Exception:
            pass

    _diagnostic(
        "stream_body_observer_installed", host=scanner._host,
        method=scanner._method, status=scanner._status,
        adapter="urllib3",
    )
    return True


def _install_urllib3():
    """Scope Android WebView cookies to each urllib3 URL/redirect hop.

    Both PoolManager and direct HTTPConnectionPool calls are supported. A
    per-thread request context preserves the caller's Cookie header while
    discarding browser cookies injected for the previous redirect URL.
    """
    try:
        import urllib3
        from types import SimpleNamespace
        from urllib3._collections import HTTPHeaderDict
    except Exception:
        return False

    local_name = "urllib3_cookie_context"
    pool_type = getattr(urllib3, "HTTPConnectionPool", None)
    manager_type = getattr(urllib3, "PoolManager", None)
    if pool_type is None:
        return False

    def absolute_url(pool, url):
        value = str(url or "")
        if urlsplit(value).scheme:
            return value
        scheme = str(getattr(pool, "scheme", "https") or "https")
        host = str(getattr(pool, "host", "") or "")
        if ":" in host and not host.startswith("["):
            host = "[" + host + "]"
        return scheme + "://" + host + (value if value.startswith("/") else "/" + value)

    def scoped_headers(pool, url, headers, context):
        target = absolute_url(pool, url)
        host = _host(target)
        try:
            outgoing = headers.copy() if headers is not None else HTTPHeaderDict()
        except Exception:
            outgoing = HTTPHeaderDict(headers or {})
        # Never forward the monitor's previous-hop Cookie header. Restore only
        # the original script-supplied value before asking Android for this URL.
        try:
            outgoing.pop("Cookie", None)
        except Exception:
            try:
                del outgoing["Cookie"]
            except Exception:
                pass
        script_cookie = context.get("script_cookie", "")
        if script_cookie:
            outgoing["Cookie"] = script_cookie
        state = _browser_state(host) if host else None
        if state and urlsplit(target).scheme in ("http", "https"):
            browser_cookie = _fetch_browser_cookie_header(target, state)
            merged = _merge_cookie_headers(script_cookie, browser_cookie)
            if merged:
                outgoing["Cookie"] = merged
            user_agent = state.get("user_agent")
            if user_agent:
                outgoing["User-Agent"] = str(user_agent)
        return outgoing

    def wrap_urlopen(owner_type, method_name, pool_mode):
        original = getattr(owner_type, method_name, None)
        if original is None or getattr(original, "_droidpy_cookie_scoped", False):
            return False

        def scoped_urlopen(owner, method, url, *args, **kwargs):
            if getattr(_LOCAL, "inside", False) or getattr(_LOCAL, "urllib3_skip", False):
                return original(owner, method, url, *args, **kwargs)
            proxy_url = _fetch_egress_proxy_url()
            if proxy_url:
                if proxy_url.startswith("socks5h://"):
                    raise RuntimeError("DroidPy urllib3 SOCKS egress is not supported")
                proxy_manager_type = getattr(urllib3, "ProxyManager", None)
                if pool_mode:
                    # Only urllib3's standard proxy-aware pools may proceed;
                    # custom pool subclasses can override transport behavior.
                    allowed_pool_types = tuple(
                        pool for pool in (
                            getattr(urllib3, "HTTPConnectionPool", None),
                            getattr(urllib3, "HTTPSConnectionPool", None),
                        ) if pool is not None
                    )
                    if type(owner) not in allowed_pool_types:
                        raise RuntimeError(
                            "DroidPy urllib3 custom connection pools are disabled while an egress proxy is active"
                        )
                    pool_proxy = getattr(owner, "proxy", None)
                    configured_proxy = str(getattr(pool_proxy, "url", "") or "")
                    if not pool_proxy or configured_proxy != proxy_url:
                        raise RuntimeError(
                            "DroidPy urllib3 direct connection pools are disabled while an egress proxy is active"
                        )
                elif proxy_manager_type and type(owner) is proxy_manager_type:
                    configured_proxy = str(getattr(getattr(owner, "proxy", None), "url", "") or "")
                    if configured_proxy != proxy_url:
                        raise RuntimeError(
                            "DroidPy urllib3 ProxyManager does not match the selected egress profile"
                        )
                else:
                    if type(owner) is not manager_type:
                        raise RuntimeError(
                            "DroidPy urllib3 custom managers are disabled while an egress proxy is active"
                        )
                    if proxy_manager_type is None:
                        raise RuntimeError("DroidPy urllib3 proxy transport is unavailable")
                    proxy_manager = getattr(owner, "_droidpy_proxy_manager", None)
                    if (proxy_manager is None
                            or str(getattr(getattr(proxy_manager, "proxy", None), "url", "") or "") != proxy_url):
                        # Preserve standard PoolManager sizing, headers and pool
                        # options. Custom manager subclasses are rejected above.
                        pool_count = int(getattr(getattr(owner, "pools", None), "_maxsize", 10))
                        proxy_manager = proxy_manager_type(
                            proxy_url,
                            num_pools=pool_count,
                            headers=getattr(owner, "headers", None),
                            **dict(getattr(owner, "connection_pool_kw", {}) or {}),
                        )
                        owner._droidpy_proxy_manager = proxy_manager
                    return scoped_urlopen(proxy_manager, method, url, *args, **kwargs)
            context = getattr(_LOCAL, local_name, None)
            owns_context = context is None
            if owns_context:
                supplied = kwargs.get("headers")
                try:
                    script_cookie = str((supplied or {}).get("Cookie", "") or "")
                except Exception:
                    script_cookie = ""
                context = {"script_cookie": script_cookie}
                setattr(_LOCAL, local_name, context)
            try:
                if pool_mode:
                    outgoing = scoped_headers(owner, url, kwargs.get("headers"), context)
                    kwargs["headers"] = outgoing
                response = original(owner, method, url, *args, **kwargs)
                if not bool(kwargs.get("preload_content", True)):
                    _monitor_urllib3_stream(response, method)

                body = kwargs.get("body")
                if body is None and args:
                    body = args[0]
                method_name = str(method or "GET").upper()
                if owns_context and method_name in ("GET", "HEAD", "OPTIONS") and body is None:
                    status = int(getattr(response, "status", 0) or 0)
                    target_url = str(getattr(response, "url", "") or "")
                    if not target_url:
                        try:
                            target_url = str(response.geturl() or "")
                        except Exception:
                            target_url = ""
                    if not _host(target_url):
                        pool_for_url = getattr(response, "_pool", None)
                        target_url = absolute_url(pool_for_url or owner, url)
                    retry_state = getattr(response, "retries", None)
                    redirect_history = [
                        SimpleNamespace(url=str(getattr(item, "url", "") or ""))
                        for item in (getattr(retry_state, "history", ()) or ())
                    ]
                    response_view = SimpleNamespace(
                        status_code=status,
                        status=status,
                        url=target_url,
                        headers=getattr(response, "headers", {}) or {},
                        # Accessing HTTPResponse.data consumes an un-preloaded
                        # urllib3 stream. Keep the classification view body-free
                        # until the caller has consumed the response.
                        content=(
                            (getattr(response, "data", b"") or b"")
                            if bool(kwargs.get("preload_content", True))
                            else b""
                        ),
                        encoding="utf-8",
                        history=redirect_history,
                    )
                    decision = _classify(
                        response_view,
                        inspect_body=bool(kwargs.get("preload_content", True)),
                        request_url=target_url,
                    )
                    if decision:
                        _diagnostic(
                            "challenge_detected", host=_host(target_url), method=method_name,
                            status=status,
                            reason=getattr(_LOCAL, "classification_reason", "unknown"),
                            adapter="urllib3",
                        )
                        handoff = _approved_browser_handoff(target_url, decision, status)
                        if handoff and handoff.get("approved"):
                            if bool(kwargs.get("preload_content", True)):
                                try:
                                    response.release_conn()
                                except Exception:
                                    try:
                                        response.close()
                                    except Exception:
                                        pass
                            else:
                                try:
                                    response.close()
                                except Exception:
                                    pass
                            _diagnostic(
                                "request_retry_started", host=_host(target_url),
                                method=method_name, adapter="urllib3",
                            )
                            try:
                                retried = scoped_urlopen(owner, method, url, *args, **kwargs)
                                _diagnostic(
                                    "request_retry_completed",
                                    host=_host(str(getattr(retried, "url", "") or target_url)),
                                    method=method_name,
                                    retry_status=int(getattr(retried, "status", 0) or 0),
                                    adapter="urllib3",
                                )
                                return retried
                            except Exception as retry_error:
                                _diagnostic(
                                    "request_retry_failed", host=_host(target_url),
                                    method=method_name,
                                    reason=retry_error.__class__.__name__,
                                    adapter="urllib3",
                                )
                                raise
                return response
            finally:
                if owns_context:
                    try:
                        delattr(_LOCAL, local_name)
                    except AttributeError:
                        pass

        scoped_urlopen._droidpy_cookie_scoped = True
        setattr(owner_type, method_name, scoped_urlopen)
        return True

    # The manager wrapper keeps the original caller Cookie across its recursive
    # redirect loop. The pool wrapper also supports direct pool use and handles
    # each redirect recursion performed inside HTTPConnectionPool.urlopen.
    manager_ready = wrap_urlopen(manager_type, "urlopen", False) if manager_type else False
    pool_ready = wrap_urlopen(pool_type, "urlopen", True)
    if manager_ready:
        # Manager requests enter a pool with a context already established, so
        # the pool wrapper performs per-hop URL scoping. Manager context creation
        # must retain the caller Cookie without modifying the caller's mapping.
        pass
    return bool(manager_ready or pool_ready)




def _monitor_curl_cffi_stream(response, method):
    """Observe curl_cffi HTML streams only as the caller consumes their chunks."""
    stream = getattr(response, "_stream", None)
    if stream is None or getattr(response, "_droidpy_stream_observed", False):
        return False
    headers = getattr(response, "headers", {})
    content_type = _header_value(headers, "content-type")
    if not (content_type.startswith("text/html")
            or content_type.startswith("application/xhtml+xml")):
        return False

    from types import MethodType

    scanner = _ObservedHTTPXStreamBase(
        stream, "curl_cffi", _host(str(getattr(response, "url", "") or "")),
        str(method or "GET").upper(),
        int(getattr(response, "status_code", 0) or 0),
    )
    installed = False
    original_iter = getattr(response, "iter_content", None)
    if callable(original_iter):
        def observed_iter_content(_response, *args, **kwargs):
            scanner._start()
            try:
                for chunk in original_iter(*args, **kwargs):
                    scanner._observe(chunk)
                    yield chunk
                scanner._finish("exhausted")
            except GeneratorExit:
                scanner._finish("consumer_stopped")
                raise
            except BaseException as exc:
                _diagnostic(
                    "stream_read_error", host=scanner._host,
                    method=scanner._method, status=scanner._status,
                    adapter="curl_cffi", reason=exc.__class__.__name__,
                )
                scanner._finish("read_error")
                raise

        try:
            response.iter_content = MethodType(observed_iter_content, response)
            installed = True
        except Exception:
            pass

    original_async_iter = getattr(response, "aiter_content", None)
    if callable(original_async_iter):
        async def observed_aiter_content(_response, *args, **kwargs):
            import asyncio
            scanner._start()
            try:
                async for chunk in original_async_iter(*args, **kwargs):
                    scanner._observe(chunk)
                    yield chunk
                scanner._finish("exhausted")
            except (GeneratorExit, asyncio.CancelledError):
                scanner._finish("consumer_stopped")
                raise
            except BaseException as exc:
                _diagnostic(
                    "stream_read_error", host=scanner._host,
                    method=scanner._method, status=scanner._status,
                    adapter="curl_cffi", reason=exc.__class__.__name__,
                )
                scanner._finish("read_error")
                raise

        try:
            response.aiter_content = MethodType(observed_aiter_content, response)
            installed = True
        except Exception:
            pass

    if installed:
        original_close = getattr(response, "close", None)
        if callable(original_close):
            def observed_close(_response, *args, **kwargs):
                try:
                    return original_close(*args, **kwargs)
                finally:
                    scanner._finish("consumer_stopped")

            try:
                response.close = MethodType(observed_close, response)
            except Exception:
                pass

        original_aclose = getattr(response, "aclose", None)
        if callable(original_aclose):
            async def observed_aclose(_response, *args, **kwargs):
                try:
                    return await original_aclose(*args, **kwargs)
                finally:
                    scanner._finish("consumer_stopped")

            try:
                response.aclose = MethodType(observed_aclose, response)
            except Exception:
                pass

        response._droidpy_stream_observed = True
        _diagnostic(
            "stream_body_observer_installed", host=scanner._host,
            method=scanner._method, status=scanner._status,
            adapter="curl_cffi",
        )
    return installed


def _install_curl_cffi():
    """Apply URL-scoped WebView cookies to curl_cffi sync and async sessions.

    curl_cffi delegates redirects to libcurl. We disable automatic redirects
    inside _request_once and follow HTTP redirects one hop at a time so each
    target URL receives its own Android CookieManager result.
    """
    try:
        import copy
        import asyncio
        import contextvars
        from http.cookiejar import CookieJar
        from urllib.parse import urljoin
        from curl_cffi.requests import Session as CurlSession
        from curl_cffi.requests import AsyncSession as CurlAsyncSession
        from curl_cffi.requests.cookies import Cookies as CurlCookies
        from curl_cffi.requests.headers import Headers as CurlHeaders
        from curl_cffi.requests.exceptions import TooManyRedirects
    except Exception:
        return False

    def origin(url):
        try:
            parsed = urlsplit(str(url or ""))
            scheme = parsed.scheme.lower()
            host = (parsed.hostname or "").lower()
            port = parsed.port or (443 if scheme == "https" else 80)
            return scheme, host, port
        except Exception:
            return None

    def clone_request_cookies(source):
        if source is None:
            return CurlCookies()
        if isinstance(source, CurlCookies):
            return CurlCookies(source)
        if isinstance(source, CookieJar) or hasattr(source, "jar"):
            source_jar = source.jar if hasattr(source, "jar") else source
            result = CurlCookies()
            lock = getattr(source_jar, "_cookies_lock", None)
            if lock is not None:
                lock.acquire()
                try:
                    items = [copy.copy(cookie) for cookie in source_jar]
                finally:
                    lock.release()
            else:
                items = [copy.copy(cookie) for cookie in source_jar]
            for cookie in items:
                result.jar.set_cookie(cookie)
            return result
        return CurlCookies(source)

    def add_cookie_header_to_jar(cookie_jar, header, url):
        host = _host(url)
        if not host or not header:
            return
        parsed = urlsplit(str(url))
        path = parsed.path or "/"
        secure = parsed.scheme.lower() == "https"
        for part in str(header).split(";"):
            name, separator, value = part.strip().partition("=")
            if separator and name:
                cookie_jar.set(
                    name.strip(), value.strip(), domain="", path=path, secure=secure
                )

    def script_cookie_header(session, request_headers):
        session_cookie = ""
        try:
            session_cookie = str(getattr(session, "headers", {}).get("Cookie", "") or "")
        except Exception:
            pass
        request_cookie = ""
        try:
            request_cookie = str(request_headers.get("Cookie", "") or "")
        except Exception:
            pass
        return _merge_cookie_headers(session_cookie, request_cookie)

    def make_hop_headers(base_headers, allow_script, state):
        outgoing = CurlHeaders(base_headers or {})
        # Let libcurl's cookie engine merge session, request, and browser
        # cookies. A custom Cookie header would override that engine.
        outgoing["Cookie"] = None
        if not allow_script:
            outgoing["Authorization"] = None
        user_agent = state.get("user_agent") if state else None
        if user_agent:
            outgoing["User-Agent"] = str(user_agent)
        return outgoing

    def make_hop_cookies(url, request_cookies, script_cookie,
                         allow_script, browser_cookie):
        cookies = clone_request_cookies(request_cookies if allow_script else None)
        if allow_script:
            add_cookie_header_to_jar(cookies, script_cookie, url)
        add_cookie_header_to_jar(cookies, browser_cookie, url)
        return cookies

    def redirect_limit(session, kwargs):
        value = kwargs.get("max_redirects")
        if value is None:
            value = getattr(session, "max_redirects", 30)
        try:
            value = int(value)
        except Exception:
            value = 30
        return 30 if value < 0 else value

    def redirect_method(status, method, kwargs, headers):
        current = str(method or "GET").upper()
        rewrite = (status == 303 and current != "HEAD") or (
            status in (301, 302) and current == "POST"
        )
        if not rewrite:
            return current, kwargs, headers
        current = "GET"
        for name in ("data", "content", "json", "multipart", "files"):
            kwargs.pop(name, None)
        for name in ("Content-Length", "Content-Type", "Transfer-Encoding"):
            try:
                headers.pop(name, None)
            except Exception:
                pass
        return current, kwargs, headers

    def apply_curl_egress(session, kwargs, expected_type):
        proxy_url = _fetch_egress_proxy_url()
        if not proxy_url:
            return
        if type(session) is not expected_type:
            raise RuntimeError(
                "DroidPy curl_cffi custom sessions are disabled while an egress proxy is active"
            )
        if proxy_url.startswith("socks"):
            raise RuntimeError(
                "DroidPy curl_cffi SOCKS egress is not enabled until transport validation completes"
            )
        if kwargs.get("proxies"):
            raise RuntimeError(
                "DroidPy curl_cffi custom proxy maps are disabled while an egress proxy is active"
            )
        if kwargs.get("proxy_auth") or kwargs.get("proxy_headers"):
            raise RuntimeError(
                "DroidPy curl_cffi proxy authentication overrides are disabled while an egress proxy is active"
            )
        curl_options = kwargs.get("curl_options") or {}
        if isinstance(curl_options, dict):
            proxy_options = {
                "PROXY", "PROXYTYPE", "PROXYUSERPWD", "PROXYUSERNAME",
                "PROXYPASSWORD", "NOPROXY", 10004, 101, 10006, 10077,
            }
            if any(key in proxy_options for key in curl_options):
                raise RuntimeError(
                    "DroidPy curl_cffi custom proxy transport options are disabled while an egress proxy is active"
                )
        session_proxies = getattr(session, "proxies", None)
        if isinstance(session_proxies, dict) and session_proxies:
            raise RuntimeError(
                "DroidPy curl_cffi session proxy maps are disabled while an egress proxy is active"
            )
        kwargs["proxy"] = proxy_url

    def prepare_hop_sync(session, target, base_headers, request_cookies,
                         script_cookie, allow_script, previous_url):
        host = _host(target)
        state = _browser_state(host) if host and urlsplit(target).scheme in ("http", "https") else None
        browser_cookie = _fetch_browser_cookie_header(target, state) if state else ""
        outgoing = make_hop_headers(base_headers, allow_script, state)
        cookies = make_hop_cookies(
            target, request_cookies, script_cookie, allow_script, browser_cookie
        )
        return outgoing, cookies

    async def prepare_hop_async(session, target, base_headers, request_cookies,
                                script_cookie, allow_script, previous_url):
        host = _host(target)
        state = None
        browser_cookie = ""
        if host and urlsplit(target).scheme in ("http", "https"):
            state = await asyncio.to_thread(_browser_state, host)
            if state:
                browser_cookie = await asyncio.to_thread(
                    _fetch_browser_cookie_header, target, state
                )
        outgoing = make_hop_headers(base_headers, allow_script, state)
        cookies = make_hop_cookies(
            target, request_cookies, script_cookie, allow_script, browser_cookie
        )
        return outgoing, cookies

    async_retry_guard = contextvars.ContextVar(
        "droidpy_curl_cffi_async_retry", default=False
    )

    sync_type = CurlSession
    original_sync_once = getattr(sync_type, "_request_once", None)
    installed_any = False
    if original_sync_once is not None and not getattr(
        original_sync_once, "_droidpy_cookie_scoped", False
    ):
        def scoped_sync_request_once(session, method, url, *args, **kwargs):
            if getattr(_LOCAL, "inside", False):
                return original_sync_once(session, method, url, *args, **kwargs)
            _PAUSE_EVENT.wait()
            redirect_option = kwargs.get("allow_redirects")
            if redirect_option is None:
                redirect_option = getattr(session, "allow_redirects", True)
            if redirect_option is not True and redirect_option is not False:
                return original_sync_once(session, method, url, *args, **kwargs)

            base_headers = CurlHeaders(kwargs.get("headers") or {})
            script_cookie = script_cookie_header(session, base_headers)
            request_cookies = kwargs.get("cookies")
            initial_origin = origin(url)
            max_redirects = redirect_limit(session, kwargs)
            current_method = method
            current_kwargs = dict(kwargs)
            positional_args = list(args)
            request_has_body = any(
                current_kwargs.get(name) is not None
                for name in ("data", "content", "json", "multipart")
            )
            stream = bool(current_kwargs.get("stream", False))

            def run_chain():
                hop_base_headers = CurlHeaders(base_headers)
                history = []
                current_url = str(url)
                hop_method = current_method
                hop_kwargs_base = dict(current_kwargs)
                hop_args = list(positional_args)
                previous_url = None

                while True:
                    same_origin = origin(current_url) == initial_origin
                    hop_kwargs = dict(hop_kwargs_base)
                    hop_kwargs["allow_redirects"] = False
                    hop_headers, hop_cookies = prepare_hop_sync(
                        session, current_url, hop_base_headers, request_cookies,
                        script_cookie, same_origin, previous_url,
                    )
                    hop_kwargs["headers"] = hop_headers
                    hop_kwargs["cookies"] = hop_cookies
                    apply_curl_egress(session, hop_kwargs, sync_type)
                    if previous_url:
                        previous_parts = urlsplit(previous_url)
                        current_parts = urlsplit(current_url)
                        if not (previous_parts.scheme == "https" and current_parts.scheme == "http"):
                            hop_kwargs["referer"] = previous_url
                        else:
                            hop_kwargs["referer"] = None
                    response = original_sync_once(
                        session, hop_method, current_url, *hop_args, **hop_kwargs
                    )
                    status = int(getattr(response, "status_code", 0) or 0)
                    location = str(getattr(response, "headers", {}).get("Location", "") or "")
                    if (not redirect_option or status not in (301, 302, 303, 307, 308)
                            or not location):
                        response.history = history
                        response.redirect_count = len(history)
                        if history:
                            response.redirect_url = current_url
                        return response
                    if max_redirects == 0:
                        response.history = history
                        response.redirect_count = len(history)
                        return response
                    if len(history) >= max_redirects:
                        raise TooManyRedirects("Exceeded max redirects.", response=response)

                    target_url = urljoin(str(getattr(response, "url", "") or current_url), location)
                    if urlsplit(target_url).scheme not in ("http", "https"):
                        response.history = history
                        response.redirect_count = len(history)
                        return response

                    body = hop_kwargs_base.get("content")
                    if body is None:
                        body = hop_kwargs_base.get("data")
                    body_position = None
                    if hasattr(body, "tell") and hasattr(body, "seek"):
                        try:
                            body_position = body.tell()
                        except Exception:
                            body_position = None
                    replayable = body is None or isinstance(
                        body, (bytes, bytearray, str, dict, list, tuple)
                    ) or body_position is not None
                    if status in (307, 308) and not replayable:
                        response.history = history
                        response.redirect_count = len(history)
                        return response

                    history.append(response)
                    if getattr(response, "_stream", None) is not None:
                        response.close()
                    previous_url = current_url
                    hop_method, hop_kwargs_base, hop_base_headers = redirect_method(
                        status, hop_method, dict(hop_kwargs_base), CurlHeaders(hop_base_headers)
                    )
                    if body_position is not None and body is not None:
                        try:
                            body.seek(body_position)
                        except Exception:
                            response.history = history[:-1]
                            response.redirect_count = len(response.history)
                            return response
                    current_url = target_url
                    hop_kwargs_base["params"] = None
                    hop_kwargs_base["allow_redirects"] = False
                    hop_kwargs_base["headers"] = hop_base_headers
                    hop_kwargs_base["cookies"] = request_cookies if origin(current_url) == initial_origin else None
                    if hop_args:
                        hop_args[0] = None

            response = run_chain()
            if stream:
                _monitor_curl_cffi_stream(response, method)
            if getattr(_LOCAL, "curl_cffi_handoff_retry", False):
                return response
            if str(method or "GET").upper() not in ("GET", "HEAD", "OPTIONS") or request_has_body:
                return response

            decision = _classify(
                response, inspect_body=not stream, request_url=str(url)
            )
            if not decision:
                if stream:
                    _diagnostic("response_body_not_inspected", host=_host(str(response.url)),
                                method=method, status=response.status_code,
                                reason="streaming_response_preserved", adapter="curl_cffi")
                return response

            target_url = str(getattr(response, "url", "") or url)
            status = int(getattr(response, "status_code", 0) or 0)
            _diagnostic("challenge_detected", host=_host(target_url), method=method,
                        status=status,
                        reason=getattr(_LOCAL, "classification_reason", "unknown"),
                        adapter="curl_cffi")
            handoff = _approved_browser_handoff(target_url, decision, status)
            if not handoff or not handoff.get("approved"):
                return response

            try:
                response.close()
            except Exception:
                pass
            _diagnostic("request_retry_started", host=_host(target_url),
                        method=method, adapter="curl_cffi")
            previous_retry = getattr(_LOCAL, "curl_cffi_handoff_retry", False)
            _LOCAL.curl_cffi_handoff_retry = True
            try:
                retried = scoped_sync_request_once(session, method, url, *args, **kwargs)
                _diagnostic("request_retry_completed", host=_host(str(retried.url)),
                            method=method, retry_status=retried.status_code,
                            adapter="curl_cffi")
                return retried
            except Exception as retry_error:
                _diagnostic("request_retry_failed", host=_host(target_url), method=method,
                            reason=retry_error.__class__.__name__, adapter="curl_cffi")
                raise
            finally:
                _LOCAL.curl_cffi_handoff_retry = previous_retry

        scoped_sync_request_once._droidpy_cookie_scoped = True
        sync_type._request_once = scoped_sync_request_once
        installed_any = True

    async_type = CurlAsyncSession
    original_async_once = getattr(async_type, "_request_once", None)
    if original_async_once is not None and not getattr(
        original_async_once, "_droidpy_cookie_scoped", False
    ):
        async def scoped_async_request_once(session, method, url, *args, **kwargs):
            if getattr(_LOCAL, "inside", False):
                return await original_async_once(session, method, url, *args, **kwargs)
            await asyncio.to_thread(_PAUSE_EVENT.wait)
            redirect_option = kwargs.get("allow_redirects")
            if redirect_option is None:
                redirect_option = getattr(session, "allow_redirects", True)
            if redirect_option is not True and redirect_option is not False:
                return await original_async_once(session, method, url, *args, **kwargs)

            base_headers = CurlHeaders(kwargs.get("headers") or {})
            script_cookie = script_cookie_header(session, base_headers)
            request_cookies = kwargs.get("cookies")
            initial_origin = origin(url)
            max_redirects = redirect_limit(session, kwargs)
            current_method = method
            current_kwargs = dict(kwargs)
            positional_args = list(args)
            request_has_body = any(
                current_kwargs.get(name) is not None
                for name in ("data", "content", "json", "multipart")
            )
            stream = bool(current_kwargs.get("stream", False))

            async def run_chain():
                hop_base_headers = CurlHeaders(base_headers)
                history = []
                current_url = str(url)
                hop_method = current_method
                hop_kwargs_base = dict(current_kwargs)
                hop_args = list(positional_args)
                previous_url = None

                while True:
                    await asyncio.to_thread(_PAUSE_EVENT.wait)
                    same_origin = origin(current_url) == initial_origin
                    hop_kwargs = dict(hop_kwargs_base)
                    hop_kwargs["allow_redirects"] = False
                    hop_headers, hop_cookies = await prepare_hop_async(
                        session, current_url, hop_base_headers, request_cookies,
                        script_cookie, same_origin, previous_url,
                    )
                    hop_kwargs["headers"] = hop_headers
                    hop_kwargs["cookies"] = hop_cookies
                    apply_curl_egress(session, hop_kwargs, async_type)
                    if previous_url:
                        previous_parts = urlsplit(previous_url)
                        current_parts = urlsplit(current_url)
                        if not (previous_parts.scheme == "https" and current_parts.scheme == "http"):
                            hop_kwargs["referer"] = previous_url
                        else:
                            hop_kwargs["referer"] = None
                    response = await original_async_once(
                        session, hop_method, current_url, *hop_args, **hop_kwargs
                    )
                    status = int(getattr(response, "status_code", 0) or 0)
                    location = str(getattr(response, "headers", {}).get("Location", "") or "")
                    if (not redirect_option or status not in (301, 302, 303, 307, 308)
                            or not location):
                        response.history = history
                        response.redirect_count = len(history)
                        if history:
                            response.redirect_url = current_url
                        return response
                    if max_redirects == 0:
                        response.history = history
                        response.redirect_count = len(history)
                        return response
                    if len(history) >= max_redirects:
                        raise TooManyRedirects("Exceeded max redirects.", response=response)

                    target_url = urljoin(str(getattr(response, "url", "") or current_url), location)
                    if urlsplit(target_url).scheme not in ("http", "https"):
                        response.history = history
                        response.redirect_count = len(history)
                        return response

                    body = hop_kwargs_base.get("content")
                    if body is None:
                        body = hop_kwargs_base.get("data")
                    body_position = None
                    if hasattr(body, "tell") and hasattr(body, "seek"):
                        try:
                            body_position = body.tell()
                        except Exception:
                            body_position = None
                    replayable = body is None or isinstance(
                        body, (bytes, bytearray, str, dict, list, tuple)
                    ) or body_position is not None
                    if status in (307, 308) and not replayable:
                        response.history = history
                        response.redirect_count = len(history)
                        return response

                    history.append(response)
                    if getattr(response, "_stream", None) is not None:
                        await response.aclose()
                    previous_url = current_url
                    hop_method, hop_kwargs_base, hop_base_headers = redirect_method(
                        status, hop_method, dict(hop_kwargs_base), CurlHeaders(hop_base_headers)
                    )
                    if body_position is not None and body is not None:
                        try:
                            body.seek(body_position)
                        except Exception:
                            response.history = history[:-1]
                            response.redirect_count = len(response.history)
                            return response
                    current_url = target_url
                    hop_kwargs_base["params"] = None
                    hop_kwargs_base["allow_redirects"] = False
                    hop_kwargs_base["headers"] = hop_base_headers
                    hop_kwargs_base["cookies"] = request_cookies if origin(current_url) == initial_origin else None
                    if hop_args:
                        hop_args[0] = None

            response = await run_chain()
            if stream:
                _monitor_curl_cffi_stream(response, method)
            if async_retry_guard.get():
                return response
            if str(method or "GET").upper() not in ("GET", "HEAD", "OPTIONS") or request_has_body:
                return response

            decision = _classify(
                response, inspect_body=not stream, request_url=str(url)
            )
            if not decision:
                if stream:
                    _diagnostic("response_body_not_inspected", host=_host(str(response.url)),
                                method=method, status=response.status_code,
                                reason="streaming_response_preserved", adapter="curl_cffi")
                return response

            target_url = str(getattr(response, "url", "") or url)
            status = int(getattr(response, "status_code", 0) or 0)
            classification_reason = getattr(_LOCAL, "classification_reason", "unknown")
            _diagnostic("challenge_detected", host=_host(target_url), method=method,
                        status=status, reason=classification_reason, adapter="curl_cffi")

            def run_handoff():
                _LOCAL.classification_reason = classification_reason
                return _approved_browser_handoff(target_url, decision, status)

            handoff = await asyncio.to_thread(run_handoff)
            if not handoff or not handoff.get("approved"):
                return response

            try:
                await response.aclose()
            except Exception:
                pass
            _diagnostic("request_retry_started", host=_host(target_url),
                        method=method, adapter="curl_cffi")
            token = async_retry_guard.set(True)
            try:
                retried = await scoped_async_request_once(session, method, url, *args, **kwargs)
                _diagnostic("request_retry_completed", host=_host(str(retried.url)),
                            method=method, retry_status=retried.status_code,
                            adapter="curl_cffi")
                return retried
            except Exception as retry_error:
                _diagnostic("request_retry_failed", host=_host(target_url), method=method,
                            reason=retry_error.__class__.__name__, adapter="curl_cffi")
                raise
            finally:
                async_retry_guard.reset(token)

        scoped_async_request_once._droidpy_cookie_scoped = True
        async_type._request_once = scoped_async_request_once
        installed_any = True

    return installed_any

def _diagnose_yt_dlp_capabilities():
    """Report yt-dlp's installed impersonation support without changing transport policy.

    This is a compatibility probe only. It does not select a browser target,
    retry a denied request, or infer that an HTTP 403 is a challenge.
    """
    try:
        import yt_dlp
        from yt_dlp import YoutubeDL
        from yt_dlp.version import __version__ as yt_dlp_version
    except Exception:
        _diagnostic(
            "yt_dlp_capabilities", adapter="yt_dlp",
            reason="yt_dlp_unavailable", target_count=0,
            yt_dlp_version="missing", curl_cffi_version="not_checked",
            target_probe="unavailable",
        )
        return

    try:
        import curl_cffi
        curl_version = str(getattr(curl_cffi, "__version__", "unknown"))
        curl_available = True
    except Exception:
        curl_version = "missing"
        curl_available = False

    target_count = 0
    probe_state = "unavailable"
    try:
        ydl = YoutubeDL({"quiet": True, "no_warnings": True})
        get_targets = getattr(ydl, "_get_available_impersonate_targets", None)
        if callable(get_targets):
            targets = get_targets()
            target_count = len(targets or ())
            probe_state = "ok"
    except Exception as exc:
        probe_state = "failed_" + exc.__class__.__name__

    adapter = "urllib,curl_cffi" if curl_available else "urllib"
    reason = (
        "yt_dlp=%s curl_cffi=%s target_probe=%s"
        % (str(yt_dlp_version), curl_version, probe_state)
    )
    _diagnostic(
        "yt_dlp_capabilities",
        adapter=adapter,
        reason=reason,
        target_count=target_count,
        yt_dlp_version=str(yt_dlp_version),
        curl_cffi_version=curl_version,
        target_probe=probe_state,
    )


def install():
    global _INSTALLED
    if _INSTALLED or not _ENABLED:
        return
    _INSTALLED = True
    urllib_ready = _install_urllib()
    requests_ready = _install_requests()
    httpx_ready = _install_httpx()
    aiohttp_ready = _install_aiohttp()
    scrapy_twisted_ready = _install_scrapy_twisted()
    urllib3_ready = _install_urllib3()
    curl_cffi_ready = _install_curl_cffi()
    _diagnose_yt_dlp_capabilities()
    _diagnostic("monitor_started",
                adapter=",".join(name for name, ready in (("urllib", urllib_ready), ("requests", requests_ready), ("httpx", httpx_ready), ("aiohttp", aiohttp_ready), ("scrapy_twisted", scrapy_twisted_ready), ("urllib3", urllib3_ready), ("curl_cffi", curl_cffi_ready)) if ready))