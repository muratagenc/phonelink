"""phonelink: own two-way phone messaging (PC server + Android app "PhoneLink"). 

    python3 -m phonelink serve              # the server (systemd user service phonelink.service)
    python3 -m phonelink assistant          # PC assistant answering "To: pc" (phonelink-assistant.service)
    python3 -m phonelink setup [--phone]    # make token + certificate; --phone also configures the app over USB
    python3 -m phonelink send "Title" "Text" [--project P] [--choices Yes,No] [--high]
    python3 -m phonelink inbox [--project P]
    python3 -m phonelink status

Bots use sharedlib.phonelink (send / ask / inbox), which talks to this server on 127.0.0.1:8790.
This project never reads another project's files.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import re
import secrets as pysecrets
import socket
import ssl
import subprocess
import sys
import time
from pathlib import Path

from sharedlib.logs import Logger

from phonelink import server

ROOT = Path(__file__).resolve().parents[1]
CONF = Path(os.environ.get("PHONELINK_CONFIG") or Path.home() / ".config" / "phonelink")
PORT = 8790
log = Logger(ROOT / "logs" / "phonelink.log")


def token() -> str:
    for line in (CONF / "keys.txt").read_text().splitlines():
        if line.startswith("token="):
            return line.split("=", 1)[1].strip()
    raise SystemExit("no token: run python3 -m phonelink setup")


def cert_pin(cert: Path) -> str:
    """SHA-256 of the certificate (DER), base64 - the app trusts only this certificate."""
    der = ssl.PEM_cert_to_DER_cert(cert.read_text())
    return base64.b64encode(hashlib.sha256(der).digest()).decode()


_LAST_TS: list[str] = []


def addresses() -> list[str]:
    """Ways the phone can reach this PC, best first: Tailscale (fixed, works anywhere), USB (adb reverse), home Wi-Fi."""
    urls = []
    try:
        ts = subprocess.run(["tailscale", "ip", "-4"], capture_output=True, text=True, timeout=5).stdout.split()
        urls += [f"https://{ip}:{PORT}" for ip in ts if re.match(r"^\d+\.\d+\.\d+\.\d+$", ip)]
    except (OSError, subprocess.SubprocessError):
        pass
    # The phone replaces its saved list with this one on every poll: a single failed Tailscale lookup would drop
    # the only address that works away from home Wi-Fi (2026-12-29). Keep the last known Tailscale address.
    if urls:
        _LAST_TS[:] = urls
    else:
        urls += _LAST_TS
    urls.append(f"https://127.0.0.1:{PORT}")
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("192.0.2.1", 9))          # no packet is sent; just picks the LAN address
        lan = s.getsockname()[0]
        s.close()
        if not lan.startswith("127."):
            urls.append(f"https://{lan}:{PORT}")
    except OSError:
        pass
    return urls


def setup(phone: bool) -> int:
    CONF.mkdir(parents=True, exist_ok=True)
    os.chmod(CONF, 0o700)
    keys = CONF / "keys.txt"
    if not keys.exists() or "token=" not in keys.read_text():
        keys.write_text(f"token={pysecrets.token_urlsafe(32)}\n")
        os.chmod(keys, 0o600)
        print("made a new token")
    cert, key = CONF / "cert.pem", CONF / "key.pem"
    if not cert.exists():
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                        "-nodes", "-days", "3650", "-subj", "/CN=phonelink",
                        "-addext", "subjectAltName=DNS:phonelink,IP:127.0.0.1", "-keyout", str(key), "-out", str(cert)],
                       check=True, capture_output=True)
        os.chmod(key, 0o600)
        print("made a new certificate")
    if phone:
        cfg = {"urls": addresses(), "token": token(), "pin": cert_pin(cert)}
        blob = base64.urlsafe_b64encode(json.dumps(cfg).encode()).decode()
        subprocess.run(["adb", "reverse", f"tcp:{PORT}", f"tcp:{PORT}"], check=False, capture_output=True)
        r = subprocess.run(["adb", "shell", "am", "start", "-n", "com.murat.phonelink/.SetupActivity",
                            "--es", "setup", blob], capture_output=True, text=True)
        print("phone configured" if r.returncode == 0 and "Error" not in r.stdout + r.stderr
              else f"phone setup failed: {r.stdout}{r.stderr}")
        print("addresses:", ", ".join(cfg["urls"]))
    return 0


def serve() -> int:
    store = server.Store(ROOT / "state" / "phonelink.db")
    srv = server.Server(PORT, store, token(), CONF / "cert.pem", CONF / "key.pem")
    cache = {"t": 0.0, "v": []}

    def cached() -> list[str]:          # asked on every phone poll; Tailscale/Wi-Fi rarely change
        if time.time() - cache["t"] > 60:
            cache.update(t=time.time(), v=addresses())
        return cache["v"]
    srv.addresses = cached
    log(f"serving on port {PORT}: {', '.join(addresses())}")
    try:
        srv.serve_forever()
    finally:
        srv.server_close()
    return 0


def _local(method: str, path: str, body: dict | None = None, timeout: float = 70) -> dict:
    import urllib.request
    ctx = ssl.create_default_context(cafile=str(CONF / "cert.pem"))   # trusts only our own certificate
    req = urllib.request.Request(f"https://127.0.0.1:{PORT}{path}", method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={"Content-Type": "application/json", "Authorization": f"Bearer {token()}"})
    with urllib.request.urlopen(req, timeout=timeout, context=ctx) as r:
        return json.loads(r.read())


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(prog="phonelink")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("serve")
    sub.add_parser("assistant")
    p = sub.add_parser("setup")
    p.add_argument("--phone", action="store_true")
    p = sub.add_parser("send")
    p.add_argument("title")
    p.add_argument("text", nargs="?", default="")
    p.add_argument("--project", default="pc")
    p.add_argument("--choices", default="")
    p.add_argument("--high", action="store_true")
    p = sub.add_parser("inbox")
    p.add_argument("--project")
    sub.add_parser("status")
    a = ap.parse_args(argv)
    if a.cmd == "serve":
        return serve()
    if a.cmd == "assistant":
        from phonelink import assistant
        return assistant.main()
    if a.cmd == "setup":
        return setup(a.phone)
    if a.cmd == "send":
        r = _local("POST", "/api/send", {"project": a.project, "title": a.title, "body": a.text,
                                         "priority": "high" if a.high else "default",
                                         "choices": [c for c in a.choices.split(",") if c]})
        print("queued, id", r["id"])
        return 0
    if a.cmd == "inbox":
        q = f"?project={a.project}" if a.project else ""
        for m in _local("GET", f"/api/inbox{q}")["messages"]:
            print(f"{time.strftime('%m-%d %H:%M', time.localtime(m['ts']))} [{m['project']}] {m['body']}")
        return 0
    h = _local("GET", "/api/health")
    seen = h.get("phone_seen")
    print("server: running")
    print("phone: " + (f"last connected {time.strftime('%m-%d %H:%M:%S', time.localtime(seen))}" if seen
                       else "not connected since the server started"))
    print("addresses:", ", ".join(addresses()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
