"""qBittorrent-compatible novaprinter module for ByteHole Python search plugins."""

import re
import sys

_SIZE_UNITS = {
    'B': 1,
    'K': 1024, 'KB': 1024, 'KIB': 1024,
    'M': 1024 ** 2, 'MB': 1024 ** 2, 'MIB': 1024 ** 2,
    'G': 1024 ** 3, 'GB': 1024 ** 3, 'GIB': 1024 ** 3,
    'T': 1024 ** 4, 'TB': 1024 ** 4, 'TIB': 1024 ** 4,
    'P': 1024 ** 5, 'PB': 1024 ** 5, 'PIB': 1024 ** 5,
}
_SIZE_RE = re.compile(r'^\s*([0-9]+(?:[.,][0-9]+)?)\s*([a-zA-Z]*)\s*$')


def anySizeToBytes(size_string):
    """Converts human-readable size strings like '1.5 GB' or '700 MiB' to bytes."""
    if isinstance(size_string, (int, float)):
        return int(size_string) if size_string >= 0 else -1
    text = str(size_string or '').strip().replace('\xa0', ' ')
    if not text or text == '-1':
        return -1
    if text.isdigit():
        return int(text)
    m = _SIZE_RE.match(text)
    if not m:
        return -1
    number = float(m.group(1).replace(',', '.'))
    unit = (m.group(2) or 'B').upper()
    factor = _SIZE_UNITS.get(unit)
    if factor is None:
        return -1
    return int(round(number * factor))


def _clean(value):
    return str(value if value is not None else '').replace('|', ' ').replace('\r', ' ').replace('\n', ' ').strip()


def prettyPrinter(dictionary):
    """Prints a search result dictionary in qBittorrent's pipe-delimited wire format."""
    if not isinstance(dictionary, dict):
        return
    out = dict(dictionary)
    out['size'] = str(anySizeToBytes(out.get('size', -1)))
    for key in ('seeds', 'leech'):
        try:
            out[key] = str(int(str(out.get(key, -1)).replace(',', '').strip()))
        except Exception:
            out[key] = '-1'
    pub = out.get('pub_date', -1)
    try:
        out['pub_date'] = str(int(float(pub))) if pub not in (None, '') else '-1'
    except Exception:
        out['pub_date'] = '-1'
    fields = (
        _clean(out.get('link', '')),
        _clean(out.get('name', '')),
        _clean(out.get('size', '-1')),
        _clean(out.get('seeds', '-1')),
        _clean(out.get('leech', '-1')),
        _clean(out.get('engine_url', '')),
        _clean(out.get('desc_link', '')),
        _clean(out.get('pub_date', '-1')),
    )
    if not fields[0] or not fields[1]:
        return
    line = '|'.join(fields) + '\n'
    try:
        sys.stdout.write(line)
        sys.stdout.flush()
    except UnicodeEncodeError:
        sys.stdout.buffer.write(line.encode('utf-8', errors='replace'))
        sys.stdout.buffer.flush()
