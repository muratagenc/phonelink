"""PC assistant: answers what the user types or says in PhoneLink "To: pc" ("who am i talking to on the
server side? can i ask about my running bots etc?" -> "yes, build the pc assistant"; may replace Jessica).

- "status" / "bots" / "report"            -> instant list of every bot from the All Bots console (no AI).
- any question                            -> Claude (else Grok, Gemini, ChatGPT) via claude_cli (read-only), with the live bot status attached.
- "team: <question>" / "ask the team ..." -> the newest RELEASED debate team (sharedlib.team), read-only, ~2-5 min.
- If a request needs a change, the answer ends with "ACTION: ..." -> the phone gets [Do it] [Cancel] buttons; only
  "Do it" runs it (Claude with build tools in ~/swhouse). Never trades, moves money or turns off safety checks.
- No outside AI reachable (only the local model or nothing) -> "no team", nothing is done (project rule).

Runs as the service phonelink-assistant.service. Talks to the server only through sharedlib.phonelink.
"""
from __future__ import annotations

import json
import re
import time
import urllib.request
from pathlib import Path

from sharedlib.logs import Logger

ROOT = Path(__file__).resolve().parents[1]
WORK = Path.home() / "swhouse"
PROJECT = "pc"
STATE = ROOT / "state" / "assistant.json"
STATUS_URL = "http://127.0.0.1:8765/api/status"
# Outside models answer, best
# first; the local model never answers alone (alone = no team = nothing is done).
ASK_ORDER = ["sonnet", "opus", "haiku", "grok", "gemini", "chatgpt"]
DO_ORDER = ["opus", "sonnet", "grok", "gemini"]
SHORT_ORDER = ["haiku", "sonnet", "grok", "gemini"]
log = Logger(ROOT / "logs" / "assistant.log")

SYSTEM = """You are the user's PC assistant, answering in the PhoneLink chat app on their phone (they may have spoken the
message; speech recognition can mishear - if it makes no sense, say what you understood and ask).
- Short, plain answers: at most 6 short sentences or a few short lines. No markdown tables or code unless asked.
- the user's bots and projects are in ~/swhouse (WORKLOG.md has the latest notes; each project has README, logs/, state/).
  A live status block of every bot comes with the question: answer from it when it is enough. Open files only when
  it is not; never guess.
- This turn you can only READ. If the request needs changing files, running commands, starting/pausing bots, sending
  messages or anything else that changes something, do not do it: end with ONE line that starts with "ACTION:"
  saying exactly what will be done (the user then gets Do it / Cancel buttons).
- Never place trades, move money, buy or sell anything, or turn off a safety check, even if asked: say the user has to
  do that in person. Follow ~/swhouse/CLAUDE.md.
- Answer in the language the user wrote (English or Turkish)."""

DO_SYSTEM = """You are the user's PC assistant carrying out an action they CONFIRMED by tapping "Do it" in PhoneLink.
Do exactly the confirmed action in ~/swhouse, following ~/swhouse/CLAUDE.md, each project's rules and the memory
rules. Make backups before changing files. Never place trades, move money or turn off safety checks. Then report the
result in at most 4 short plain sentences."""

STATUS_RE = re.compile(r"^\s*(status|bots?|report|all bots|how are (the |my )?bots|durum|botlar|rapor)\W*$", re.I)
TEAM_RE = re.compile(r"^\s*(team\s*[:,-]|ask the team\b|debate team\b|ekibe sor\b)\s*", re.I)
YES_RE = re.compile(r"^\s*(do it|yes|yes do it|go ahead|confirm|evet|yap|onayla)\W*$", re.I)
NO_RE = re.compile(r"^\s*(cancel|no|stop|never mind|iptal|hayır|vazgeç)\W*$", re.I)
ACTION_RE = re.compile(r"^\s*ACTION:\s*(.+)$", re.M)


# ---------------------------------------------------------------- bot status (All Bots console)
def bot_status(fetch=None) -> list[dict]:
    try:
        raw = fetch() if fetch else urllib.request.urlopen(STATUS_URL, timeout=8).read()
        bots = json.loads(raw)["bots"]
    except Exception:          # noqa: BLE001 - the AI can still read the files
        return []
    out = []
    for b in bots:
        lines = [ln for lg in b.get("logs") or [] for ln in lg.get("lines") or []]
        out.append({"name": b.get("name", b.get("id", "?")), "state": b.get("state", "?"),
                    "last": (b.get("last_activity") or "")[:16].replace("T", " "),
                    "line": (lines[-1] if lines else "")[:160]})
    return out


def digest(bots: list[dict]) -> str:
    if not bots:
        return "(All Bots console not reachable: look in ~/swhouse if needed.)\n\n"
    return ("Live status of the user's bots right now (All Bots console):\n" +
            "\n".join(f"- {b['name']}: {b['state']}, last activity {b['last'] or 'unknown'}; last log: {b['line']}"
                      for b in bots) + "\n\n")


def status_report(bots: list[dict]) -> str:
    if not bots:
        return "I can't reach the All Bots console right now. Ask me a question and I'll look in the files."
    icon = {"on": "🟢", "running": "🟢", "paused": "⏸", "stopped": "⚪", "not scheduled": "⚪"}
    rows = [f"{icon.get(b['state'], '•')} {b['name']}: {b['state']}" + (f" (last {b['last']})" if b["last"] else "")
            for b in bots]
    return "\n".join(rows) + "\n\nAsk about any bot for details."


# ---------------------------------------------------------------- AI
def _history_block(history: list[list[str]]) -> str:
    if not history:
        return ""
    return "Earlier in this chat:\n" + "\n".join(f"User: {q}\nYou: {a[:600]}" for q, a in history[-5:]) + "\n\n"


def ask_claude(text: str, history: list[list[str]], voices=None) -> str:
    if voices is None:
        from claude_cli import voices
    r = voices.ask_first(ASK_ORDER, digest(bot_status()) + _history_block(history) + f"User: {text}",
                         system=SYSTEM, mode="read", cwd=str(WORK), timeout=300, seat="phonelink")
    return getattr(r, "text", str(r)).strip()


def ask_team(text: str, history: list[list[str]], run=None, voices=None) -> str:
    import subprocess
    from sharedlib import team
    cmd = team.latest(WORK / "projects")
    if not cmd:
        raise team.NoTeam("no debate team installed")
    prompt = (digest(bot_status()) + _history_block(history) + f"The user asks from their phone: {text}\n"
              "READ-ONLY: answer the question; change nothing. If doing it needs changes, say exactly what.")
    r = (run or subprocess.run)(cmd + [str(WORK), "--ask", prompt, "--json", "--effort", "small", "--consensus"],
                                capture_output=True, text=True, timeout=900, cwd=str(WORK))
    try:
        out = json.loads(r.stdout)
    except ValueError:
        if team.is_no_team(r.returncode, r.stderr or ""):
            raise team.NoTeam("NO TEAM") from None
        raise RuntimeError(f"debate team gave no result (exit {r.returncode})") from None
    if team.is_no_team(r.returncode, str(out.get("error") or "")):
        raise team.NoTeam(str(out.get("error") or "NO TEAM"))
    if not out.get("ok"):
        raise RuntimeError(str(out.get("error") or "debate team failed"))
    body = (out.get("consensus") or "")[-6000:]
    if voices is None:
        from claude_cli import voices
    s = voices.ask_first(SHORT_ORDER, f"The user asked: {text}\n\nDebate team answer:\n{body}",
                         system="Shorten the debate team's answer for a phone chat: at most 6 short plain sentences. "
                                "Keep any 'ACTION: ...' line as the last line.", mode="read", cwd=str(WORK),
                         timeout=120, seat="phonelink")
    return getattr(s, "text", str(s)).strip()


def do_action(request: str, action: str, voices=None) -> str:
    if voices is None:
        from claude_cli import voices
    r = voices.ask_first(DO_ORDER, f"The user asked: {request}\nThe user confirmed this action: {action}", system=DO_SYSTEM,
                         mode="build", cwd=str(WORK), timeout=1200, seat="phonelink")
    return getattr(r, "text", str(r)).strip()


# ---------------------------------------------------------------- the loop
class Assistant:
    def __init__(self, link=None, voices=None, team_run=None, state: Path = STATE):
        if link is None:
            from sharedlib import phonelink as link
        self.link, self.voices, self.team_run, self.state_file = link, voices, team_run, state
        try:
            self.state = json.loads(state.read_text())
        except (OSError, ValueError):
            self.state = {}
        self.state.setdefault("after", 0)
        self.state.setdefault("history", [])
        self.state.setdefault("pending", {})       # message id of a Do it/Cancel question -> {request, action}

    def save(self) -> None:
        self.state_file.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.state_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.state))
        tmp.replace(self.state_file)

    def reply(self, title: str, text: str = "", choices=None) -> int | None:
        return self.link.send(PROJECT, title, text, choices=choices)

    def start(self) -> None:
        """First start: skip what was typed before the assistant existed (except the newest minute)."""
        if self.state["after"] == 0:
            old = [m for m in self.link.inbox(PROJECT, 0) if time.time() - m["ts"] > 60]
            self.state["after"] = max([0] + [m["id"] for m in old])
            self.save()

    def once(self, wait: float = 50) -> int:
        msgs = self.link.inbox(PROJECT, self.state["after"], wait)
        for m in msgs:
            self.state["after"] = max(self.state["after"], m["id"])
            self.save()                       # never answer the same message twice, even after a crash
            try:
                self.handle(m)
            except Exception as e:            # noqa: BLE001 - one bad message must not stop the assistant
                log(f"error on message {m['id']}: {type(e).__name__}: {e}")
                self.reply("Something went wrong", f"{type(e).__name__}: {str(e)[:300]}")
        return len(msgs)

    def _pending_for(self, m: dict) -> tuple[str | None, dict | None]:
        p = self.state["pending"]
        key = str(m.get("reply_to") or "")
        if key in p:
            return key, p[key]
        if p and (YES_RE.match(m["body"]) or NO_RE.match(m["body"])):
            key = max(p, key=int)           # typed "yes"/"cancel": the newest open question
            return key, p[key]
        return None, None

    def handle(self, m: dict) -> None:
        text = m["body"].strip()
        log(f"<- {text[:200]}")
        key, pend = self._pending_for(m)
        if pend is not None and key is not None:
            del self.state["pending"][key]
            self.save()
            if YES_RE.match(text) or text.lower() == "do it":
                self.reply("Doing it now", pend["action"])
                out = self._guard(lambda: do_action(pend["request"], pend["action"], self.voices))
                self._remember(f"(confirmed) {pend['action']}", out)
                self.reply("Done", out)
            else:
                self.reply("Cancelled", pend["action"])
            return
        if STATUS_RE.match(text):
            self.reply("Bots right now", status_report(bot_status()))
            return
        team = TEAM_RE.match(text)
        if team:
            q = text[team.end():].strip() or text
            self.reply("Asking the debate team", "That takes a few minutes.")
            out = self._guard(lambda: ask_team(q, self.state["history"], self.team_run, self.voices))
        else:
            out = self._guard(lambda: ask_claude(text, self.state["history"], self.voices))
        self._remember(text, out)
        act = ACTION_RE.search(out)
        if act:
            answer = ACTION_RE.sub("", out).strip()
            mid = self.reply("Do this?", (answer + "\n\n" if answer else "") + "Action: " + act.group(1).strip(),
                             choices=["Do it", "Cancel"])
            if mid:
                self.state["pending"][str(mid)] = {"request": text, "action": act.group(1).strip()}
                self.save()
        else:
            self.reply("", out)

    def _guard(self, fn) -> str:
        from sharedlib import team
        try:
            return fn()
        except team.NoTeam:
            return "No team right now: every outside AI is unreachable, only the local model is left. Nothing was done."
        except Exception as e:            # noqa: BLE001
            if type(e).__name__ == "AllVoicesOut":
                return ("No team right now: no outside AI answered (Claude, Grok, Gemini, ChatGPT: limits or "
                        "offline), only the local model is left. Nothing was done. Try again later.")
            raise

    def _remember(self, q: str, a: str) -> None:
        self.state["history"] = (self.state["history"] + [[q, a]])[-8:]
        self.save()


def main() -> int:
    a = Assistant()
    a.start()
    log("assistant started")
    while True:
        try:
            if not a.link.up():
                time.sleep(10)
                continue
            a.once()
        except Exception as e:           # noqa: BLE001
            log(f"loop error: {type(e).__name__}: {e}")
            time.sleep(10)
