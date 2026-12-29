"""PC assistant with a fake server link and fake AI (no network, no Claude, no real phone)."""
import json
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

from phonelink import assistant


class FakeLink:
    def __init__(self):
        self.inbox_msgs, self.sent, self.n = [], [], 100

    def add(self, body, reply_to=None, age=0):
        self.n += 1
        self.inbox_msgs.append({"id": self.n, "body": body, "reply_to": reply_to, "ts": time.time() - age,
                                "project": "pc"})
        return self.n

    def inbox(self, project, after=0, wait=0):
        return [m for m in self.inbox_msgs if m["id"] > after]

    def send(self, project, title, text="", choices=None, high=False):
        self.n += 1
        self.sent.append({"id": self.n, "title": title, "body": text, "choices": choices or []})
        return self.n

    def up(self):
        return True


class Reply:
    def __init__(self, text):
        self.text = text


class FakeVoices:
    def __init__(self, answers):
        self.answers, self.calls = list(answers), []

    def ask_first(self, names, prompt, **kw):
        self.calls.append((names, prompt, kw))
        a = self.answers.pop(0)
        if isinstance(a, Exception):
            raise a
        return Reply(a)


class AllVoicesOut(Exception):
    pass


BOTS = json.dumps({"bots": [{"name": "Trading bot (LIVE MONEY)", "state": "paused", "last_activity": "2026-12-17T17:50",
                             "logs": [{"lines": ["ok"]}]},
                            {"name": "PhoneLink", "state": "on", "logs": []}]}).encode()


REAL_BOT_STATUS = assistant.bot_status


class AssistantTest(unittest.TestCase):
    def setUp(self):
        self.d = Path(tempfile.mkdtemp())
        self.link = FakeLink()
        p = mock.patch.object(assistant, "bot_status", lambda fetch=None: self._bots())
        p.start()
        self.addCleanup(p.stop)

    def _bots(self):
        return [{"name": "Trading bot (LIVE MONEY)", "state": "paused", "last": "2026-12-17 17:50", "line": "ok"},
                {"name": "PhoneLink", "state": "on", "last": "", "line": ""}]

    def make(self, answers=()):
        self.voices = FakeVoices(answers)
        return assistant.Assistant(self.link, self.voices, state=self.d / "s.json")

    def test_status_is_instant_and_needs_no_ai(self):
        a = self.make()
        self.link.add("status")
        a.once(0)
        self.assertEqual(self.voices.calls, [])
        self.assertIn("Trading bot (LIVE MONEY): paused", self.link.sent[-1]["body"])

    def test_real_console_format_is_parsed(self):
        bots = REAL_BOT_STATUS(lambda: BOTS)
        self.assertEqual(bots[0], {"name": "Trading bot (LIVE MONEY)", "state": "paused", "last": "2026-12-17 17:50",
                                   "line": "ok"})
        self.assertEqual(REAL_BOT_STATUS(lambda: b"not json"), [])

    def test_question_goes_to_claude_read_only_with_bot_status(self):
        a = self.make(["Bot3 is paused since Dec 17."])
        self.link.add("how is mybot doing?")
        a.once(0)
        names, prompt, kw = self.voices.calls[0]
        self.assertEqual(names[:4], ["sonnet", "opus", "haiku", "grok"])  # Grok when Claude is out
        self.assertFalse([n for n in names if n.startswith("local")])  # never the local model alone
        self.assertEqual(kw["mode"], "read")
        self.assertIn("Trading bot (LIVE MONEY): paused", prompt)
        self.assertEqual(self.link.sent[-1]["body"], "Bot3 is paused since Dec 17.")

    def test_action_needs_do_it_button(self):
        a = self.make(["I can restart it.\nACTION: restart the phonelink service", "Restarted, all good."])
        self.link.add("restart phonelink")
        a.once(0)
        q = self.link.sent[-1]
        self.assertEqual((q["title"], q["choices"]), ("Do this?", ["Do it", "Cancel"]))
        self.assertEqual(len(self.voices.calls), 1)                      # nothing done yet
        self.link.add("Do it", reply_to=q["id"])
        a.once(0)
        names, prompt, kw = self.voices.calls[1]
        self.assertEqual((names[:3], kw["mode"]), (["opus", "sonnet", "grok"], "build"))
        self.assertIn("restart the phonelink service", prompt)
        self.assertEqual(self.link.sent[-1]["title"], "Done")

    def test_cancel_and_typed_yes(self):
        a = self.make(["ACTION: pause the job seeker", "ACTION: pause the grader", "Paused."])
        self.link.add("pause job seeker")
        a.once(0)
        self.link.add("cancel")
        a.once(0)
        self.assertEqual(self.link.sent[-1]["title"], "Cancelled")
        self.link.add("pause grader")
        a.once(0)
        self.link.add("yes")                                             # typed, not the button
        a.once(0)
        self.assertEqual(self.link.sent[-1]["title"], "Done")

    def test_no_claude_reachable_means_no_team_and_nothing_done(self):
        a = self.make([AllVoicesOut("all out")])
        self.link.add("what's up?")
        a.once(0)
        self.assertIn("No team right now", self.link.sent[-1]["body"])

    def test_team_prefix_uses_newest_team_and_no_team_exit_stops(self):
        runs = []

        def run(cmd, **kw):
            runs.append(cmd)
            return mock.Mock(returncode=3, stdout="", stderr="NO TEAM: only the local model is left")
        a = self.make()
        a.team_run = run
        with mock.patch("sharedlib.team.latest", return_value=["team"]):
            self.link.add("team: should mybot deploy?")
            a.once(0)
        self.assertIn("should mybot deploy?", runs[0][runs[0].index("--ask") + 1])
        self.assertIn("No team right now", self.link.sent[-1]["body"])

    def test_never_answers_twice_and_skips_old_messages_on_first_start(self):
        self.link.add("old question", age=3600)
        a = self.make(["fresh answer"])
        a.start()
        self.link.add("new question")
        a.once(0)
        a2 = assistant.Assistant(self.link, FakeVoices([]), state=self.d / "s.json")   # restart
        a2.once(0)
        self.assertEqual([m["body"] for m in self.link.sent], ["fresh answer"])

    def test_one_bad_message_does_not_stop_it(self):
        a = self.make([RuntimeError("boom"), "second ok"])
        self.link.add("q1")
        self.link.add("q2")
        a.once(0)
        self.assertEqual(self.link.sent[0]["title"], "Something went wrong")
        self.assertEqual(self.link.sent[1]["body"], "second ok")


if __name__ == "__main__":
    unittest.main()
