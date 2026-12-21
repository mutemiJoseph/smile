#!/usr/bin/env python3
"""Serves the FX Lab with caching OFF.

`python3 -m http.server` lets Chrome cache the lab's JavaScript modules. The modules
import from each other, so after an update a stale cached file next to fresh ones
breaks the whole page (empty panels, nothing on the stage). This server tells the
browser never to cache.

    python3 tools/fxlab-serve.py            # http://localhost:8765
"""
import functools
import http.server
import os
import sys


class NoCache(http.server.SimpleHTTPRequestHandler):
    def end_headers(self):
        self.send_header('Cache-Control', 'no-store, must-revalidate')
        self.send_header('Expires', '0')
        super().end_headers()


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
    root = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'fxlab')
    handler = functools.partial(NoCache, directory=os.path.normpath(root))
    with http.server.ThreadingHTTPServer(('127.0.0.1', port), handler) as srv:
        print(f'FX Lab on http://localhost:{port}  (Ctrl+C to stop)')
        srv.serve_forever()


if __name__ == '__main__':
    main()
