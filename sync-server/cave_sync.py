#!/usr/bin/env python3
#  SPDX-License-Identifier: AGPL-3.0-or-later
"""cave-sync: a dumb, end-to-end-encrypted relay for Payanam (see docs/sync/DESIGN.md).

Stores the newest version of each row as an opaque blob; never sees row content.
Also serves the PWA from ../web. Python stdlib only.

    PAYANAM_SYNC_TOKEN=... python3 cave_sync.py --db sync.db --port 8790 --host 127.0.0.1
"""
import argparse
import hmac
import json
import mimetypes
import os
import re
import secrets
import sqlite3
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

PROTOCOL = 1
MAX_BODY = 8 * 1024 * 1024
MAX_BLOB = 1024 * 1024
MAX_PULL = 1000
TABLE_RE = re.compile(r"^[a-z_]{1,64}$")
DEVICE_RE = re.compile(r"^[A-Za-z0-9_-]{1,64}$")
WEB_DIR = (Path(__file__).resolve().parent.parent / "web").resolve()

mimetypes.add_type("application/manifest+json", ".webmanifest")
mimetypes.add_type("text/javascript", ".js")


class Store:
    def __init__(self, path):
        self.lock = threading.Lock()
        self.db = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.executescript(
            """
            CREATE TABLE IF NOT EXISTS rows(
              t TEXT NOT NULL, k TEXT NOT NULL, op TEXT NOT NULL, at INTEGER NOT NULL,
              dev TEXT NOT NULL, d TEXT, seq INTEGER NOT NULL UNIQUE, PRIMARY KEY(t, k));
            CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL);
            """
        )
        self.db.execute(
            "INSERT OR IGNORE INTO meta VALUES('salt', ?)", (secrets.token_urlsafe(24),)
        )

    def salt(self):
        return self.db.execute("SELECT value FROM meta WHERE key='salt'").fetchone()[0]

    def push(self, device, changes):
        accepted = rejected = 0
        with self.lock:
            self.db.execute("BEGIN IMMEDIATE")
            try:
                seq = self.db.execute("SELECT COALESCE(MAX(seq), 0) FROM rows").fetchone()[0]
                for c in changes:
                    old = self.db.execute(
                        "SELECT at, dev FROM rows WHERE t=? AND k=?", (c["t"], c["k"])
                    ).fetchone()
                    # Last writer wins; ties broken by device id so every replica agrees.
                    if old is not None and (c["at"], device) <= (old[0], old[1]):
                        rejected += 1
                        continue
                    seq += 1
                    self.db.execute(
                        "INSERT INTO rows(t,k,op,at,dev,d,seq) VALUES(?,?,?,?,?,?,?) "
                        "ON CONFLICT(t,k) DO UPDATE SET op=excluded.op, at=excluded.at, "
                        "dev=excluded.dev, d=excluded.d, seq=excluded.seq",
                        (c["t"], c["k"], c["op"], c["at"], device, c.get("d"), seq),
                    )
                    accepted += 1
                self.db.execute("COMMIT")
            except BaseException:
                self.db.execute("ROLLBACK")
                raise
        return {"accepted": accepted, "rejected": rejected, "seq": seq}

    def pull(self, since, limit):
        rows = self.db.execute(
            "SELECT seq,t,k,op,at,dev,d FROM rows WHERE seq>? ORDER BY seq LIMIT ?",
            (since, limit + 1),
        ).fetchall()
        more = len(rows) > limit
        keys = ("seq", "t", "k", "op", "at", "dev", "d")
        return {"changes": [dict(zip(keys, r)) for r in rows[:limit]], "more": more}


def validate_push(body):
    """Trust boundary: reject anything malformed before it reaches the store."""
    if not isinstance(body, dict):
        raise ValueError("body must be an object")
    device = body.get("device")
    changes = body.get("changes")
    if not isinstance(device, str) or not DEVICE_RE.match(device):
        raise ValueError("bad device")
    if not isinstance(changes, list) or len(changes) > 5000:
        raise ValueError("bad changes")
    for c in changes:
        if not isinstance(c, dict):
            raise ValueError("change must be an object")
        if not isinstance(c.get("t"), str) or not TABLE_RE.match(c["t"]):
            raise ValueError("bad table")
        if not isinstance(c.get("k"), str) or not 0 < len(c["k"]) <= 512:
            raise ValueError("bad key")
        if c.get("op") not in ("u", "d"):
            raise ValueError("bad op")
        if not isinstance(c.get("at"), int) or isinstance(c["at"], bool) or c["at"] < 0:
            raise ValueError("bad at")
        d = c.get("d")
        if c["op"] == "u" and (not isinstance(d, str) or not 0 < len(d) <= MAX_BLOB):
            raise ValueError("upsert needs d")
        if c["op"] == "d" and d is not None:
            raise ValueError("delete carries no d")
    return device, changes


def make_handler(store, token):
    class Handler(BaseHTTPRequestHandler):
        server_version = "cave-sync"
        sys_version = ""

        def log_message(self, fmt, *args):  # no request bodies or tokens in logs
            pass

        def _send(self, code, obj=None, raw=None, ctype="application/json"):
            data = raw if raw is not None else json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store" if raw is None else "no-cache")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            self.wfile.write(data)

        def _authed(self):
            got = self.headers.get("Authorization", "")
            return hmac.compare_digest(got.encode(), f"Bearer {token}".encode())

        def do_GET(self):
            url = urlparse(self.path)
            if url.path.startswith("/api/"):
                if not self._authed():
                    return self._send(401, {"error": "unauthorized"})
                if url.path == "/api/hello":
                    return self._send(200, {"v": PROTOCOL, "salt": store.salt()})
                if url.path == "/api/pull":
                    q = parse_qs(url.query)
                    try:
                        since = int(q.get("since", ["0"])[0])
                        limit = min(max(int(q.get("limit", ["500"])[0]), 1), MAX_PULL)
                    except ValueError:
                        return self._send(400, {"error": "bad query"})
                    return self._send(200, store.pull(since, limit))
                return self._send(404, {"error": "not found"})
            return self._static(url.path)

        def do_POST(self):
            if urlparse(self.path).path != "/api/push":
                return self._send(404, {"error": "not found"})
            if not self._authed():
                return self._send(401, {"error": "unauthorized"})
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                return self._send(400, {"error": "bad length"})
            if not 0 < length <= MAX_BODY:
                return self._send(413, {"error": "body too large"})
            try:
                device, changes = validate_push(json.loads(self.rfile.read(length)))
            except (ValueError, json.JSONDecodeError) as e:
                return self._send(400, {"error": str(e)})
            return self._send(200, store.push(device, changes))

        def _static(self, path):
            rel = "index.html" if path in ("", "/") else path.lstrip("/")
            target = (WEB_DIR / rel).resolve()
            if not target.is_relative_to(WEB_DIR) or not target.is_file():
                return self._send(404, {"error": "not found"})
            ctype = mimetypes.guess_type(target.name)[0] or "application/octet-stream"
            return self._send(200, raw=target.read_bytes(), ctype=ctype)

    return Handler


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--db", default="cave-sync.db")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=8790)
    args = ap.parse_args()
    token = os.environ.get("PAYANAM_SYNC_TOKEN", "")
    if len(token) < 24:
        raise SystemExit("set PAYANAM_SYNC_TOKEN (24+ chars), e.g. from: openssl rand -hex 24")
    server = ThreadingHTTPServer((args.host, args.port), make_handler(Store(args.db), token))
    print(f"cave-sync on http://{args.host}:{args.port} db={args.db}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
