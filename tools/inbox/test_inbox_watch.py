"""v6.6: .github/workflows/inbox-watch.yml against a fake GitHub API: when it fails, the one issue, and a log without contents."""
import datetime as dt, http.server, json, os, re, subprocess, sys, textwrap, threading, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
FILE = os.path.join(HERE, "..", "..", ".github", "workflows", "inbox-watch.yml")
KST = dt.timezone(dt.timedelta(hours=9))
SECRET = "현장 이야기 010-0000-0000"


def text():
    with open(FILE, encoding="utf-8") as f:
        return f.read()


def script():
    return textwrap.dedent(re.search(r"<<'PY'\n(.*?)\n +PY\n", text(), re.S).group(1))


def kst(day, h, m=0):
    return dt.datetime(2026, 12, day, h, m, tzinfo=KST)


class Api(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def answer(self, status, value):
        data = json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def handle_any(self):
        s = self.server
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"null")
        path = self.path.split("?")[0]
        s.calls.append((self.command, path, body, self.headers.get("Authorization")))
        m = re.fullmatch(r"/repos/o/ieum-inbox/contents/status/last-run-(\w+)\.json", path)
        if m:
            v = s.files.get(m.group(1), 404)
            return self.answer(v, {"message": SECRET}) if isinstance(v, int) else self.answer(200, v)
        if (self.command, path) == ("GET", "/repos/o/app/issues"):
            return self.answer(s.list_status, s.issues)
        if (self.command, path) == ("POST", "/repos/o/app/issues"):
            s.issues.append({"number": 100 + len(s.issues), "state": "open", "title": body["title"], "body": body["body"]})
            return self.answer(201, {})
        if path == "/repos/o/app/issues/100/comments":
            if self.command == "GET":
                return self.answer(200, s.comments)
            s.comments.append(body)
            return self.answer(201, {})
        m = re.fullmatch(r"/repos/o/app/issues/(\d+)", path)
        if m and self.command == "PATCH":
            next(i for i in s.issues if i["number"] == int(m.group(1)))["state"] = body["state"]
            return self.answer(200, {})
        return self.answer(201, {})

    do_GET = do_POST = do_PATCH = handle_any


class InboxWatchTest(unittest.TestCase):
    def setUp(self):
        self.api = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Api)
        self.api.calls, self.api.issues, self.api.list_status, self.api.comments = [], [], 200, []
        self.at(hourly=kst(23, 4, 38), tidy=kst(23, 5, 12))
        threading.Thread(target=self.api.serve_forever, daemon=True).start()
        self.addCleanup(self.api.server_close)
        self.addCleanup(self.api.shutdown)

    def at(self, hourly, tidy, written=True):
        def r(t, **more):
            return {"endedMs": int(t.timestamp() * 1000), "note": SECRET, **more}
        self.api.files = {"hourly": r(hourly), "tidy": r(tidy, reportWritten=written)}

    def run_at(self, now, event="schedule", once="off"):
        env = {"PATH": os.environ["PATH"], "GITHUB_API_URL": f"http://127.0.0.1:{self.api.server_port}", "GITHUB_REPOSITORY": "o/app",
               "GITHUB_REPOSITORY_OWNER": "o", "GITHUB_ACTOR": "o", "GITHUB_EVENT_NAME": event,
               "INBOX": "o/ieum-inbox", "INBOX_TOKEN": "inbox-tok", "ISSUE_TOKEN": "issue-tok", "FAIL_ONCE": once,
               "WATCH_NOW": now.isoformat(), "WATCH_PAUSE_S": "0", "no_proxy": "*", "PYTHONIOENCODING": "utf-8"}
        self.api.calls.clear()
        p = subprocess.run([sys.executable, "-"], input=script(), env=env, capture_output=True, text=True, encoding="utf-8")
        self.assertEqual("", p.stderr)
        # Whatever happens: nothing of what the mailbox answered is in the public log or in an issue.
        told = p.stdout + json.dumps([c[2] for c in self.api.calls], ensure_ascii=False)
        for hidden in (SECRET, "0000", "tok", "endedMs"):
            self.assertNotIn(hidden, told)
        return p.returncode, p.stdout

    def posted(self, path):
        return [c[2] for c in self.api.calls if c[0] == "POST" and c[1] == path]

    def test_a_good_morning(self):
        self.assertEqual(0, self.run_at(kst(23, 6, 41))[0])
        self.assertEqual(["GET"] * 3, [c[0] for c in self.api.calls])
        self.assertEqual({"Bearer inbox-tok"}, {c[3] for c in self.api.calls if "ieum-inbox" in c[1]})
        self.assertEqual({"Bearer issue-tok"}, {c[3] for c in self.api.calls if "/app/" in c[1]})

    def test_a_check_that_starts_late_judges_the_time_it_was_due(self):
        self.assertEqual(0, self.run_at(kst(23, 7, 50))[0], "no analysis between 04:34 and 07:34")
        self.at(hourly=kst(23, 20, 40), tidy=kst(23, 5, 12))
        self.assertEqual(0, self.run_at(kst(24, 0, 30))[0], "21:10's check at half past midnight")
        self.at(hourly=kst(23, 22, 40), tidy=kst(23, 5, 12))
        self.assertEqual(0, self.run_at(kst(24, 2, 0), event="workflow_dispatch")[0], "by hand at night")

    def test_one_missed_run_at_dawn_is_no_alarm(self):
        self.at(hourly=kst(23, 3, 36), tidy=kst(23, 5, 12))
        self.assertEqual(0, self.run_at(kst(23, 6, 41))[0])
        self.at(hourly=kst(22, 22, 38), tidy=kst(23, 5, 12))
        self.assertEqual(1, self.run_at(kst(23, 6, 41))[0], "both missed")

    def test_the_analysis_stopped(self):
        self.at(hourly=kst(23, 9, 38), tidy=kst(23, 5, 12))
        self.assertEqual(1, self.run_at(kst(23, 13, 12))[0])
        new, = self.posted("/repos/o/app/issues")
        self.assertIn("분석이 3시간째 없어요", new["body"])
        self.assertEqual((["inbox-watch"], ["o"]), (new["labels"], new["assignees"]))
        # Still: a comment on the same issue.
        self.assertEqual(1, self.run_at(kst(23, 17, 12))[0])
        self.assertEqual([], self.posted("/repos/o/app/issues"))
        said, = self.posted("/repos/o/app/issues/100/comments")
        self.assertTrue(said["body"].startswith("- 분석이 7시간째 없어요\n"))
        # Back: closed.
        self.at(hourly=kst(23, 20, 38), tidy=kst(23, 5, 12))
        self.assertEqual(0, self.run_at(kst(23, 21, 12))[0])
        self.assertEqual("closed", self.api.issues[0]["state"])

    def test_a_slot_is_told_once_however_often_it_is_looked_at(self):
        self.at(hourly=kst(23, 9, 38), tidy=kst(23, 5, 12))
        self.assertEqual(1, self.run_at(kst(23, 13, 23))[0])
        code, out = self.run_at(kst(23, 14, 23))
        self.assertEqual((0, True), (code, "told already" in out), "no second mail")
        self.assertEqual({"GET"}, {c[0] for c in self.api.calls})
        self.assertEqual("open", self.api.issues[0]["state"])
        self.assertEqual(1, self.run_at(kst(23, 17, 23))[0])
        self.assertEqual(0, self.run_at(kst(23, 18, 23))[0], "told in a comment")
        self.assertEqual(1, len(self.api.comments))

    def test_a_morning_check_that_starts_four_hours_late_still_tells_of_the_tidy(self):
        self.at(hourly=kst(26, 10, 38), tidy=kst(25, 5, 12))
        self.assertEqual(1, self.run_at(kst(26, 10, 50))[0], "the 06:40 one never started")
        self.assertIn("오늘 새벽 정리가 없어요", self.api.issues[0]["body"])

    def test_the_tidy_is_told_once_a_day_and_keeps_the_issue_open(self):
        self.at(hourly=kst(23, 4, 38), tidy=kst(22, 5, 12))
        self.assertEqual(1, self.run_at(kst(23, 6, 41))[0])
        self.assertIn("오늘 새벽 정리가 없어요", self.api.issues[0]["body"])
        self.at(hourly=kst(23, 8, 38), tidy=kst(22, 5, 12))
        self.assertEqual(0, self.run_at(kst(23, 9, 12))[0], "once a day is enough")
        self.assertEqual("open", self.api.issues[0]["state"], "but it is not over")
        self.at(hourly=kst(24, 4, 38), tidy=kst(24, 5, 12), written=False)
        self.assertEqual(1, self.run_at(kst(24, 6, 41))[0])
        self.assertIn("보고서를 쓰지 못했어요", self.posted("/repos/o/app/issues/100/comments")[0]["body"])

    def test_a_mailbox_that_cannot_be_read_is_a_failure(self):
        self.api.files["hourly"] = 401
        code, out = self.run_at(kst(23, 9, 12))
        self.assertEqual(1, code)
        self.assertIn("응답 401", self.api.issues[0]["body"])
        self.assertEqual(3, sum("last-run-hourly" in c[1] for c in self.api.calls), "tried again first")
        self.api.files["hourly"] = [1]
        self.assertEqual(1, self.run_at(kst(23, 13, 12))[0])

    def test_no_second_issue_when_the_list_fails(self):
        self.api.list_status = 500
        self.api.files["tidy"] = 404
        self.assertEqual(1, self.run_at(kst(23, 6, 41))[0])
        self.assertEqual({"GET"}, {c[0] for c in self.api.calls})

    def test_the_deliberate_failure_happens_once(self):
        self.assertEqual(0, self.run_at(kst(23, 6, 41), event="workflow_dispatch", once="v6.6")[0], "a run by hand proves nothing")
        self.assertEqual(1, self.run_at(kst(23, 6, 41), once="v6.6")[0])
        self.assertIn("일부러", self.api.issues[0]["body"])
        self.at(hourly=kst(23, 8, 38), tidy=kst(23, 5, 12))
        self.assertEqual(0, self.run_at(kst(23, 9, 12), once="v6.6")[0])
        self.assertEqual("closed", self.api.issues[0]["state"])
        self.assertEqual(0, self.run_at(kst(23, 9, 12), once="v6.6")[0], "remembered in the closed issue")
        self.assertEqual(0, self.run_at(kst(23, 9, 12), once="$(x) -->")[0], "an odd value is no value")
        self.assertEqual(1, self.run_at(kst(23, 9, 12), once="again")[0])

    def test_the_file(self):
        t = text()
        self.assertEqual(["23 * * * *"], re.findall(r"- cron: '(.*)'", t))
        self.assertIn("permissions:\n  contents: read\n  issues: write\n", t)
        self.assertNotIn("uses:", t, "nothing else runs next to the mailbox's token")
        self.assertEqual(1, t.count("secrets."))


if __name__ == "__main__":
    unittest.main()
