"""ByteHole bridge runner for qBittorrent-compatible Python search plugins."""

import importlib.util
import inspect
import json
import os
import sys
import urllib.parse


def _load_plugin_class(plugin_path):
    plugin_dir = os.path.dirname(os.path.abspath(plugin_path))
    nova_dir = os.path.dirname(os.path.abspath(__file__))
    for path in (nova_dir, plugin_dir):
        if path not in sys.path:
            sys.path.insert(0, path)

    module_name = 'bh_plugin_' + os.path.splitext(os.path.basename(plugin_path))[0]
    spec = importlib.util.spec_from_file_location(module_name, plugin_path)
    if spec is None or spec.loader is None:
        raise RuntimeError('Could not load Python plugin file.')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)

    for _, obj in inspect.getmembers(module, inspect.isclass):
        if obj.__module__ != module.__name__:
            continue
        if hasattr(obj, 'search') and hasattr(obj, 'url') and hasattr(obj, 'name'):
            return obj
    raise RuntimeError('Not a valid qBittorrent search plugin (missing class with url, name, and search method).')


def _inspect(plugin_path):
    cls = _load_plugin_class(plugin_path)
    cats = getattr(cls, 'supported_categories', None)
    if isinstance(cats, dict):
        categories = sorted(str(k) for k in cats.keys())
    else:
        categories = ['all']
    info = {
        'name': str(getattr(cls, 'name', '')).strip(),
        'url': str(getattr(cls, 'url', '')).strip(),
        'categories': categories,
        'hasDownload': callable(getattr(cls, 'download_torrent', None)),
    }
    if not info['name']:
        raise RuntimeError('Plugin class has an empty name.')
    print(json.dumps(info))


def _search(plugin_path, category, query):
    cls = _load_plugin_class(plugin_path)
    engine = cls()
    supported = getattr(engine, 'supported_categories', None)
    cat = category if isinstance(supported, dict) and category in supported else 'all'
    # qBittorrent's nova2.py passes URL-quoted query strings into engine.search(what, cat).
    what = urllib.parse.quote(query)
    engine.search(what, cat)


def _download(plugin_path, url):
    cls = _load_plugin_class(plugin_path)
    engine = cls()
    fn = getattr(engine, 'download_torrent', None)
    if callable(fn):
        fn(url)
    else:
        import helpers
        print(helpers.download_file(url))


def main():
    if hasattr(sys.stdout, 'reconfigure'):
        try:
            sys.stdout.reconfigure(encoding='utf-8', errors='replace')
            sys.stderr.reconfigure(encoding='utf-8', errors='replace')
        except Exception:
            pass

    if len(sys.argv) < 3:
        sys.stderr.write('usage: runner.py <inspect|search|download> <plugin_path> [args...]\n')
        sys.exit(2)

    cmd = sys.argv[1]
    plugin_path = sys.argv[2]
    if cmd == 'inspect':
        _inspect(plugin_path)
    elif cmd == 'search':
        cat = sys.argv[3] if len(sys.argv) > 3 else 'all'
        query = sys.argv[4] if len(sys.argv) > 4 else ''
        _search(plugin_path, cat, query)
    elif cmd == 'download':
        url = sys.argv[3] if len(sys.argv) > 3 else ''
        _download(plugin_path, url)
    else:
        sys.stderr.write('unknown command: ' + cmd + '\n')
        sys.exit(2)


if __name__ == '__main__':
    main()
