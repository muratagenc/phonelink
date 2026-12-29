"""phonelink server: real server on a random port with a temp certificate and temp database. No real phone."""
import json
import ssl
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from pathlib import Path

from phonelink import server

TMP = Path(tempfile.mkdtemp())
TOKEN = "test-token-123"


def make_cert():
    subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                    "-days", "2", "-subj", "/CN=phonelink", "-addext", "subjectAltName=DNS:phonelink,IP:127.0.0.1",
                    "-keyout", str(TMP / "key.pem"), "-out", str(TMP / "cert.pem")], check=True, capture_output=True)


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        make_cert()
        cls.store = server.Store(TMP / "t.db")
        cls.srv = server.Server(0, cls.store, TOKEN, TMP / "cert.pem", TMP / "key.pem")
        cls.srv.addresses = lambda: ["https://127.0.0.1:1"]
        cls.port = cls.srv.server_address[1]
        threading.Thread(target=cls.srv.serve_forever, daemon=True).start()
        cls.ctx = ssl.create_default_context(cafile=str(TMP / "cert.pem"))

    @classmethod
    def tearDownClass(cls):
        cls.srv.shutdown()
        cls.srv.server_close()

    def call(self, method, path, body=None, token=TOKEN, host="127.0.0.1"):
        h = {"Content-Type": "application/json"}
        if token:
            h["Authorization"] = f"Bearer {token}"
        req = urllib.request.Request(f"https://{host}:{self.port}{path}", method=method, headers=h,
                                     data=json.dumps(body).encode() if body is not None else None)
        try:
            with urllib.request.urlopen(req, timeout=30, context=self.ctx) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read() or b"{}")

    def test_round_trip_both_ways(self):
        _, r = self.call("POST", "/api/send", {"project": "mybot", "title": "Deploy?", "body": "shadow ok",
                                               "priority": "high", "choices": ["Yes", "No", "Later", "Extra"]})
        mid = r["id"]
        code, p = self.call("GET", "/api/poll?after=0&wait=0", token=TOKEN)
        self.assertEqual(code, 200)
        m = [x for x in p["messages"] if x["id"] == mid][0]
        self.assertEqual((m["project"], m["priority"], m["choices"]), ("mybot", "high", ["Yes", "No", "Later"]))
        self.assertEqual(p["addresses"], ["https://127.0.0.1:1"])
        code, r = self.call("POST", "/api/reply", {"text": "Yes", "reply_to": mid}, token=TOKEN)
        self.assertEqual((code, r["project"]), (200, "mybot"))
        _, r = self.call("GET", f"/api/message?id={mid}")
        self.assertEqual(r["message"]["answer"], "Yes")
        _, r = self.call("GET", "/api/inbox?project=mybot&after=0")
        self.assertEqual(r["messages"][-1]["body"], "Yes")
        _, r = self.call("POST", "/api/reply", {"text": "status", "project": "jessica"}, token=TOKEN)   # a command
        _, r = self.call("GET", "/api/inbox?project=jessica")
        self.assertEqual([x["body"] for x in r["messages"]], ["status"])

    def test_long_poll_wakes_on_new_message(self):
        _, p = self.call("GET", "/api/poll?after=0&wait=0", token=TOKEN)
        last = max([0] + [m["id"] for m in p["messages"]])
        threading.Timer(0.5, lambda: self.call("POST", "/api/send", {"title": "late"})).start()
        t = time.time()
        _, p = self.call("GET", f"/api/poll?after={last}&wait=20", token=TOKEN)
        self.assertLess(time.time() - t, 5)
        self.assertEqual([m["title"] for m in p["messages"]], ["late"])

    def test_phone_routes_need_the_token_even_from_this_pc(self):
        self.assertEqual(self.call("GET", "/api/poll?wait=0", token=None)[0], 401)
        self.assertEqual(self.call("GET", "/api/poll?wait=0", token="wrong")[0], 401)
        # 2026-12-29: no tokenless access from 127.0.0.1 either (adb reverse makes phone apps look local)
        self.assertEqual(self.call("POST", "/api/send", {"title": "x"}, token=None)[0], 401)
        self.assertEqual(self.call("GET", "/api/inbox?after=0", token=None)[0], 401)
        self.assertEqual(self.call("POST", "/api/reply", {"text": "x"}, token=None)[0], 401)

    def test_other_computers_need_the_token_for_everything(self):
        import socket
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            s.connect(("192.0.2.1", 9))
            lan = s.getsockname()[0]
        finally:
            s.close()
        if lan.startswith("127."):
            self.skipTest("no LAN address")
        ctx = ssl.create_default_context(cafile=str(TMP / "cert.pem"))
        ctx.check_hostname = False   # test only: the test cert names 127.0.0.1, we connect by LAN address
        req = urllib.request.Request(f"https://{lan}:{self.port}/api/send", method="POST",
                                     data=b'{"title":"x"}', headers={"Content-Type": "application/json"})
        with self.assertRaises(urllib.error.HTTPError) as e:
            urllib.request.urlopen(req, timeout=10, context=ctx)
        self.assertEqual(e.exception.code, 401)

    def test_bad_input(self):
        self.assertEqual(self.call("POST", "/api/send", {"title": "", "body": ""})[0], 400)
        self.assertEqual(self.call("POST", "/api/reply", {"text": "  "}, token=TOKEN)[0], 400)
        self.assertEqual(self.call("GET", "/nope")[0], 404)

    def test_old_tls_refused(self):
        ctx = ssl.create_default_context(cafile=str(TMP / "cert.pem"))
        ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        with self.assertRaises((ssl.SSLError, urllib.error.URLError)):
            urllib.request.urlopen(f"https://127.0.0.1:{self.port}/api/health", timeout=10, context=ctx)

    def test_messages_survive_a_restart(self):
        self.call("POST", "/api/send", {"title": "kept"})
        s2 = server.Store(TMP / "t.db")
        self.assertIn("kept", [m["title"] for m in s2.history(500)])


if __name__ == "__main__":
    unittest.main()
