"""phonelink server: two-way messages between the bots on this PC and the user's phone .

Bots  -> phone : POST /api/send      {project, title, body, priority, choices}      -> {id}
Phone <- server: GET  /api/poll?after=ID&wait=S  (long poll, token)               -> {messages, now}
Phone -> bots  : POST /api/reply     {project, text, reply_to}  (token)            -> {id}
Bots  <- phone : GET  /api/inbox?project=P&after=ID&wait=S                        -> {messages}
App history    : GET  /api/history?limit=N  (token);  GET /api/projects;  GET /api/health

Every message is stored (SQLite) until read, so nothing is lost while the phone is offline.
Auth: the phone sends "Authorization: Bearer <token>" (token in ~/.config/phonelink/keys.txt). Programs on this PC
(127.0.0.1 / ::1) may send and read the inbox without it; everything else needs the token. HTTPS with a self-signed
certificate that the app pins (it trusts only this certificate's SHA-256), so nobody can read or fake messages.
"""
from __future__ import annotations

import hmac
import json
import socket
import sqlite3
import ssl
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

MAX_BODY = 64 * 1024
MAX_WAIT = 55
PRIORITIES = ("low", "default", "high")
LOCAL = ("127.0.0.1", "::1", "::ffff:127.0.0.1")


class Store:
    def __init__(self, path: Path):
        self.path = str(path)
        self.lock = threading.Lock()
        self.changed = threading.Condition(self.lock)
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self.db = sqlite3.connect(self.path, check_same_thread=False)
        self.db.row_factory = sqlite3.Row
        self.db.executescript("""
            PRAGMA journal_mode=WAL;
            CREATE TABLE IF NOT EXISTS msg (
                id INTEGER PRIMARY KEY AUTOINCREMENT, ts REAL NOT NULL,
                dir TEXT NOT NULL CHECK (dir IN ('out','in')),   -- out = to the phone, in = from the phone
                project TEXT NOT NULL, title TEXT NOT NULL DEFAULT '', body TEXT NOT NULL DEFAULT '',
                priority TEXT NOT NULL DEFAULT 'default', choices TEXT NOT NULL DEFAULT '[]',
                reply_to INTEGER, delivered REAL, answer TEXT);
            CREATE INDEX IF NOT EXISTS msg_dir ON msg(dir, id);""")

    @staticmethod
    def row(r: sqlite3.Row) -> dict:
        d = dict(r)
        d["choices"] = json.loads(d["choices"] or "[]")
        return d

    def add(self, direction: str, project: str, title: str, body: str, priority: str = "default",
            choices: list | None = None, reply_to: int | None = None) -> int:
        with self.changed:
            cur = self.db.execute(
                "INSERT INTO msg (ts, dir, project, title, body, priority, choices, reply_to) VALUES (?,?,?,?,?,?,?,?)",
                (time.time(), direction, project, title, body, priority, json.dumps(choices or []), reply_to))
            if direction == "in" and reply_to:
                self.db.execute("UPDATE msg SET answer=? WHERE id=? AND dir='out'", (body, reply_to))
            self.db.commit()
            self.changed.notify_all()
            return int(cur.lastrowid or 0)

    def _query(self, sql: str, args: tuple) -> list[dict]:
        return [self.row(r) for r in self.db.execute(sql, args).fetchall()]

    def wait_for(self, sql: str, args: tuple, wait: float) -> list[dict]:
        """Run the query; if empty, wait (up to `wait` s) for a new message and run it again."""
        end = time.time() + max(0.0, min(wait, MAX_WAIT))
        with self.changed:
            while True:
                rows = self._query(sql, args)
                left = end - time.time()
                if rows or left <= 0:
                    return rows
                self.changed.wait(left)

    def poll(self, after: int, wait: float) -> list[dict]:
        rows = self.wait_for("SELECT * FROM msg WHERE dir='out' AND id>? ORDER BY id LIMIT 100", (after,), wait)
        if rows:
            with self.lock:
                self.db.execute(f"UPDATE msg SET delivered=? WHERE delivered IS NULL AND id IN "
                                f"({','.join('?' * len(rows))})", (time.time(), *[r["id"] for r in rows]))
                self.db.commit()
        return rows

    def inbox(self, project: str | None, after: int, wait: float) -> list[dict]:
        if project:
            return self.wait_for("SELECT * FROM msg WHERE dir='in' AND id>? AND project=? ORDER BY id LIMIT 100",
                                 (after, project), wait)
        return self.wait_for("SELECT * FROM msg WHERE dir='in' AND id>? ORDER BY id LIMIT 100", (after,), wait)

    def get(self, mid: int) -> dict | None:
        with self.lock:
            r = self._query("SELECT * FROM msg WHERE id=?", (mid,))
        return r[0] if r else None

    def history(self, limit: int) -> list[dict]:
        with self.lock:
            rows = self._query("SELECT * FROM msg ORDER BY id DESC LIMIT ?", (max(1, min(limit, 1000)),))
        return rows[::-1]

    def projects(self) -> list[str]:
        with self.lock:
            return [r[0] for r in self.db.execute("SELECT DISTINCT project FROM msg ORDER BY project")]

    def last_poll_seen(self) -> float | None:
        with self.lock:
            r = self.db.execute("SELECT MAX(delivered) FROM msg").fetchone()
        return r[0]


class Server(ThreadingHTTPServer):
    daemon_threads = True
    address_family = socket.AF_INET6

    def __init__(self, port: int, store: Store, token: str, cert: Path | None = None, key: Path | None = None,
                 host: str = "::"):
        self.store, self.token = store, token
        self.last_phone = 0.0          # last time the phone polled (shown by /api/health)
        self.bad: dict[str, list[float]] = {}
        self.addresses = lambda: []   # current ways to reach the PC, sent to the phone (Wi-Fi addresses change)
        super().__init__((host, port), Handler, bind_and_activate=False)
        if host == "::":
            self.socket.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)   # IPv4 + IPv6
        self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.server_bind()
        self.server_activate()
        if cert:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.minimum_version = ssl.TLSVersion.TLSv1_3
            ctx.load_cert_chain(str(cert), str(key))
            self.socket = ctx.wrap_socket(self.socket, server_side=True, do_handshake_on_connect=False)


class Handler(BaseHTTPRequestHandler):
    server: Server  # type: ignore[assignment]
    protocol_version = "HTTP/1.1"
    timeout = MAX_WAIT + 20

    def log_message(self, format, *args):   # noqa: A002 - quiet; errors are logged by __main__
        del format, args

    # ---------------------------------------------------------------- helpers
    def _send(self, code: int, obj: dict) -> None:
        data = json.dumps(obj).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _local(self) -> bool:
        return self.client_address[0] in LOCAL

    def _token_ok(self) -> bool:
        got = self.headers.get("Authorization", "")
        return bool(self.server.token) and hmac.compare_digest(got.encode(), f"Bearer {self.server.token}".encode())

    def _auth(self, local_ok: bool) -> bool:
        # Token on every route, also from 127.0.0.1 (2026-12-29): with `adb reverse` the phone's own apps reach this
        # port as 127.0.0.1. Local clients read the token from keys.txt. (local_ok is kept for the call sites.)
        if self._token_ok():
            return True
        ip = self.client_address[0]
        now = time.time()
        hits = [t for t in self.server.bad.get(ip, []) if now - t < 600] + [now]
        self.server.bad[ip] = hits
        if len(hits) > 5:
            time.sleep(min(10, len(hits)))   # slow down guessing
        self._send(401, {"error": "token needed"})
        return False

    def _json(self) -> dict | None:
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > MAX_BODY:
            self._send(400, {"error": "body missing or too big"})
            return None
        try:
            d = json.loads(self.rfile.read(n))
            if not isinstance(d, dict):
                raise ValueError
            return d
        except ValueError:
            self._send(400, {"error": "bad json"})
            return None

    @staticmethod
    def _int(q: dict, k: str, default: int = 0) -> int:
        try:
            return int(q.get(k, [default])[0])
        except (TypeError, ValueError):
            return default

    # ---------------------------------------------------------------- routes
    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        st = self.server.store
        if u.path == "/api/health":
            return self._send(200, {"ok": True, "time": time.time(), "phone_seen": self.server.last_phone or None})
        if u.path == "/api/poll":
            if not self._auth(local_ok=False):
                return
            self.server.last_phone = time.time()
            rows = st.poll(self._int(q, "after"), self._int(q, "wait"))
            self.server.last_phone = time.time()
            return self._send(200, {"messages": rows, "now": time.time(), "addresses": self.server.addresses()})
        if u.path == "/api/inbox":
            if not self._auth(local_ok=True):
                return
            return self._send(200, {"messages": st.inbox(q.get("project", [None])[0], self._int(q, "after"),
                                                         self._int(q, "wait"))})
        if u.path == "/api/message":
            if not self._auth(local_ok=True):
                return
            m = st.get(self._int(q, "id"))
            return self._send(200 if m else 404, {"message": m})
        if u.path == "/api/history":
            if not self._auth(local_ok=True):
                return
            return self._send(200, {"messages": st.history(self._int(q, "limit", 200))})
        if u.path == "/api/projects":
            if not self._auth(local_ok=True):
                return
            return self._send(200, {"projects": st.projects()})
        self._send(404, {"error": "no such path"})

    def do_POST(self):
        u = urlparse(self.path)
        st = self.server.store
        if u.path == "/api/send":
            if not self._auth(local_ok=True):
                return
            d = self._json()
            if d is None:
                return
            title, body = str(d.get("title", ""))[:200], str(d.get("body", ""))[:8000]
            if not (title or body):
                return self._send(400, {"error": "title or body needed"})
            pr = d.get("priority", "default")
            pr = pr if pr in PRIORITIES else "default"
            choices = [str(c)[:40] for c in (d.get("choices") or [])][:3]   # Android shows at most 3 buttons
            mid = st.add("out", str(d.get("project") or "pc")[:40], title, body, pr, choices)
            return self._send(200, {"id": mid})
        if u.path == "/api/reply":
            if not self._auth(local_ok=False):
                return
            d = self._json()
            if d is None:
                return
            text = str(d.get("text", "")).strip()[:4000]
            if not text:
                return self._send(400, {"error": "text needed"})
            rt = d.get("reply_to")
            orig = st.get(int(rt)) if isinstance(rt, int) else None
            project = (orig or {}).get("project") or str(d.get("project") or "pc")[:40]
            mid = st.add("in", project, "", text, reply_to=orig["id"] if orig else None)
            self.server.last_phone = time.time()
            return self._send(200, {"id": mid, "project": project})
        self._send(404, {"error": "no such path"})
