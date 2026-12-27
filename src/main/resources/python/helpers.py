"""qBittorrent-compatible helpers module for ByteHole Python search plugins."""

import base64
import gzip
import html
import io
import json
import os
import re
import ssl
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zlib

USER_AGENT = (
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) '
    'AppleWebKit/537.36 (KHTML, like Gecko) '
    'Chrome/136.0.0.0 Safari/537.36 Edg/136.0.0.0'
)

headers = {'User-Agent': USER_AGENT}
_CHARSET_RE = re.compile(r'charset=[\"\']?([A-Za-z0-9._-]+)', re.IGNORECASE)


def getBrowserUserAgent():
    return USER_AGENT


def htmlentitydecode(text):
    return html.unescape(str(text or ''))


def _is_challenge(status, resp_headers, raw):
    lower_headers = {k.lower(): v for k, v in (resp_headers or {}).items()}
    if 'challenge' in lower_headers.get('cf-mitigated', '').lower():
        return True
    if status not in (403, 503):
        return False
    sample = raw[:32768].decode('latin-1', errors='ignore').lower()
    return (
        '<title>just a moment' in sample
        or 'challenge-error-text' in sample
        or 'enable javascript and cookies to continue' in sample
        or 'cf-browser-verification' in sample
        or '_cf_chl_opt' in sample
    )


def _fetch_via_bridge(url, req_headers=None, request_data=None, timeout=45):
    bridge_url = os.environ.get('BYTEHOLE_BRIDGE_URL', '').strip()
    bridge_token = os.environ.get('BYTEHOLE_BRIDGE_TOKEN', '').strip()
    if not bridge_url or not bridge_token:
        return None
    parsed = urllib.parse.urlparse(bridge_url)
    if parsed.scheme != 'http' or parsed.hostname not in ('127.0.0.1', 'localhost'):
        return None

    form = ''
    method = 'GET'
    if request_data is not None:
        method = 'POST'
        if isinstance(request_data, dict):
            form = urllib.parse.urlencode(request_data)
        elif isinstance(request_data, bytes):
            form = request_data.decode('utf-8', errors='replace')
        else:
            form = str(request_data)

    payload = json.dumps({
        'url': url,
        'method': method,
        'form': form,
        'headers': req_headers or {},
        'cookies': '',
        'timeoutMs': int(timeout * 1000),
    }).encode('utf-8')
    req = urllib.request.Request(
        bridge_url.rstrip('/') + '/fetch',
        data=payload,
        headers={
            'Authorization': 'Bearer ' + bridge_token,
            'Content-Type': 'application/json',
        },
        method='POST',
    )
    with urllib.request.urlopen(req, timeout=timeout + 10) as resp:
        data = json.loads(resp.read().decode('utf-8'))
    raw = base64.b64decode(data.get('bodyBase64', '') or '')
    return int(data.get('status', 200)), data.get('headers') or {}, raw


def _decompress(raw, content_encoding):
    enc = (content_encoding or '').lower()
    if 'gzip' in enc:
        try:
            return gzip.GzipFile(fileobj=io.BytesIO(raw)).read()
        except Exception:
            return raw
    if 'deflate' in enc:
        try:
            return zlib.decompress(raw)
        except Exception:
            try:
                return zlib.decompress(raw, -zlib.MAX_WBITS)
            except Exception:
                return raw
    return raw


def _detect_charset(resp_headers, raw):
    for k, v in (resp_headers or {}).items():
        if k.lower() == 'content-type':
            m = _CHARSET_RE.search(v)
            if m:
                return m.group(1)
    head = raw[:4096].decode('latin-1', errors='ignore')
    m = _CHARSET_RE.search(head)
    if m:
        return m.group(1)
    return 'utf-8'


def retrieve_url(url, custom_headers=None, request_data=None, ssl_context=None, unescape_html_entities=True):
    """Fetches a URL as decoded text, matching qBittorrent's helpers.retrieve_url signature."""
    req_headers = dict(headers)
    req_headers.setdefault('Accept', 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8')
    req_headers.setdefault('Accept-Language', 'en-US,en;q=0.9')
    req_headers.setdefault('Accept-Encoding', 'gzip, deflate')
    if custom_headers:
        req_headers.update(custom_headers)

    encoded_data = None
    if request_data is not None:
        if isinstance(request_data, dict):
            encoded_data = urllib.parse.urlencode(request_data).encode('utf-8')
        elif isinstance(request_data, str):
            encoded_data = request_data.encode('utf-8')
        else:
            encoded_data = request_data

    req = urllib.request.Request(url, data=encoded_data, headers=req_headers)
    status = 200
    resp_headers = {}
    raw = b''
    try:
        with urllib.request.urlopen(req, timeout=25, context=ssl_context) as resp:
            status = getattr(resp, 'status', 200)
            resp_headers = dict(resp.headers.items())
            raw = resp.read()
    except urllib.error.HTTPError as err:
        status = err.code
        resp_headers = dict(err.headers.items()) if err.headers else {}
        raw = err.read() if err.fp else b''
        if not _is_challenge(status, resp_headers, raw):
            return ''
    except Exception:
        bridged = _fetch_via_bridge(url, req_headers, request_data)
        if bridged is None:
            return ''
        status, resp_headers, raw = bridged

    raw = _decompress(raw, resp_headers.get('Content-Encoding') or resp_headers.get('content-encoding'))
    if _is_challenge(status, resp_headers, raw):
        try:
            bridged = _fetch_via_bridge(url, req_headers, request_data)
            if bridged is not None:
                status, resp_headers, raw = bridged
        except Exception:
            pass

    charset = _detect_charset(resp_headers, raw)
    try:
        text = raw.decode(charset, errors='replace')
    except LookupError:
        text = raw.decode('utf-8', errors='replace')
    return html.unescape(text) if unescape_html_entities else text


def download_file(url, referer=None, ssl_context=None):
    """Downloads a torrent file to a temporary path and returns '<path> <url>' like qBittorrent."""
    req_headers = dict(headers)
    if referer:
        req_headers['Referer'] = referer
    req = urllib.request.Request(url, headers=req_headers)
    raw = b''
    status = 200
    resp_headers = {}
    try:
        with urllib.request.urlopen(req, timeout=25, context=ssl_context) as resp:
            status = getattr(resp, 'status', 200)
            resp_headers = dict(resp.headers.items())
            raw = resp.read()
    except urllib.error.HTTPError as err:
        status = err.code
        resp_headers = dict(err.headers.items()) if err.headers else {}
        raw = err.read() if err.fp else b''
    except Exception:
        bridged = _fetch_via_bridge(url, req_headers)
        if bridged is not None:
            status, resp_headers, raw = bridged

    raw = _decompress(raw, resp_headers.get('Content-Encoding') or resp_headers.get('content-encoding'))
    if _is_challenge(status, resp_headers, raw) or not raw:
        try:
            bridged = _fetch_via_bridge(url, req_headers)
            if bridged is not None:
                status, resp_headers, raw = bridged
        except Exception:
            pass

    fd, path = tempfile.mkstemp(prefix='bytehole-py-', suffix='.torrent')
    with os.fdopen(fd, 'wb') as out:
        out.write(raw)
    return f'{path} {url}'
