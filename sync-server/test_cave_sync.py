#  SPDX-License-Identifier: AGPL-3.0-or-later
"""Run: python3 -I sync-server/test_cave_sync.py  (from the repo root)"""
import json
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import cave_sync  # noqa: E402

TOKEN = "t" * 32


class CaveSyncTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        store = cave_sync.Store(str(Path(self.tmp.name) / "s.db"))
        self.srv = cave_sync.ThreadingHTTPServer(
            ("127.0.0.1", 0), cave_sync.make_handler(store, TOKEN)
        )
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()
        self.base = f"http://127.0.0.1:{self.srv.server_address[1]}"

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        self.tmp.cleanup()

    def call(self, path, body=None, token=TOKEN):
        req = urllib.request.Request(self.base + path, method="POST" if body is not None else "GET")
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        data = json.dumps(body).encode() if body is not None else None
        try:
            with urllib.request.urlopen(req, data=data) as r:
                return r.status, r.read()
        except urllib.error.HTTPError as e:
            return e.code, e.read()

    def push(self, device, *changes):
        code, raw = self.call("/api/push", {"device": device, "changes": list(changes)})
        self.assertEqual(code, 200, raw)
        return json.loads(raw)

    def pull(self, since=0, limit=500):
        code, raw = self.call(f"/api/pull?since={since}&limit={limit}")
        self.assertEqual(code, 200, raw)
        return json.loads(raw)

    def test_auth_required(self):
        self.assertEqual(self.call("/api/hello", token=None)[0], 401)
        self.assertEqual(self.call("/api/hello", token="wrong" * 8)[0], 401)
        code, raw = self.call("/api/hello")
        self.assertEqual(code, 200)
        self.assertEqual(json.loads(raw)["v"], 1)

    def test_salt_is_stable(self):
        a = json.loads(self.call("/api/hello")[1])["salt"]
        b = json.loads(self.call("/api/hello")[1])["salt"]
        self.assertEqual(a, b)

    def test_last_writer_wins_and_tombstones(self):
        u = lambda at, d: {"t": "tasks", "k": '["a"]', "op": "u", "at": at, "d": d}
        self.assertEqual(self.push("phone", u(10, "v1"))["accepted"], 1)
        r = self.push("laptop", u(5, "older"))  # older edit loses
        self.assertEqual((r["accepted"], r["rejected"]), (0, 1))
        self.push("laptop", u(20, "v2"))
        self.push("phone", {"t": "tasks", "k": '["a"]', "op": "d", "at": 30})
        rows = self.pull()["changes"]
        self.assertEqual(len(rows), 1)  # only the newest version is kept
        self.assertEqual((rows[0]["op"], rows[0]["d"], rows[0]["dev"]), ("d", None, "phone"))

    def test_tie_broken_by_device(self):
        c = lambda d: {"t": "notes", "k": '["n"]', "op": "u", "at": 7, "d": d}
        self.push("bbb", c("from-b"))
        self.assertEqual(self.push("aaa", c("from-a"))["rejected"], 1)
        self.assertEqual(self.push("ccc", c("from-c"))["accepted"], 1)
        self.assertEqual(self.pull()["changes"][0]["d"], "from-c")

    def test_pull_pages_by_seq(self):
        self.push("p", *[{"t": "tags", "k": f'["{i}"]', "op": "u", "at": i, "d": "x"} for i in range(5)])
        first = self.pull(limit=2)
        self.assertTrue(first["more"])
        rest = self.pull(since=first["changes"][-1]["seq"], limit=10)
        self.assertFalse(rest["more"])
        self.assertEqual(len(first["changes"]) + len(rest["changes"]), 5)

    def test_rejects_malformed_push(self):
        bad = [
            {"device": "x y", "changes": []},
            {"device": "p", "changes": [{"t": "Tasks;drop", "k": "k", "op": "u", "at": 1, "d": "x"}]},
            {"device": "p", "changes": [{"t": "tasks", "k": "k", "op": "x", "at": 1, "d": "x"}]},
            {"device": "p", "changes": [{"t": "tasks", "k": "k", "op": "u", "at": True, "d": "x"}]},
            {"device": "p", "changes": [{"t": "tasks", "k": "k", "op": "u", "at": 1}]},
            {"device": "p", "changes": [{"t": "tasks", "k": "k", "op": "d", "at": 1, "d": "x"}]},
        ]
        for body in bad:
            self.assertEqual(self.call("/api/push", body)[0], 400, body)
        self.assertEqual(self.pull()["changes"], [])

    def test_static_blocks_traversal(self):
        for path in ("/../cave_sync.py", "/%2e%2e/cave_sync.py", "/..%2fsync-server/cave_sync.py"):
            self.assertEqual(self.call(path, token=None)[0], 404, path)


if __name__ == "__main__":
    unittest.main()
