"""v6.6: the routines' lock against real git repositories (a bare one as the server, one clone per run)."""
import json, os, subprocess, tempfile, threading, unittest
from unittest import mock

import run_lock

NOW = 1_800_000_000_000
MIN = 60_000


def sh(cwd, *args):
    return subprocess.run(["git", "-C", cwd, *args], check=True, capture_output=True, text=True).stdout.strip()


class RunLockTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        env = {"GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_SYSTEM": os.devnull}
        for r in ("AUTHOR", "COMMITTER"):
            env.update({f"GIT_{r}_NAME": "t", f"GIT_{r}_EMAIL": "t@localhost"})
        p = mock.patch.dict(os.environ, env)
        p.start()
        self.addCleanup(p.stop)
        self.server = os.path.join(self.tmp.name, "server.git")
        subprocess.run(["git", "init", "-q", "--bare", "-b", "main", self.server], check=True)
        first = self.clone("first", empty=True)
        self.write(first, "inbox/r1.json", "{}")
        self.write(first, "status/phone.json", "{}")
        self.commit(first, "start")

    def clone(self, name, empty=False):
        d = os.path.join(self.tmp.name, name)
        subprocess.run(["git", "clone", "-q", self.server, d], check=True, capture_output=True)
        if empty:
            sh(d, "checkout", "-q", "-B", "main")
        return d

    def write(self, d, path, text):
        p = os.path.join(d, path)
        os.makedirs(os.path.dirname(p), exist_ok=True)
        with open(p, "w", encoding="utf-8") as f:
            f.write(text)

    def commit(self, d, message):
        sh(d, "add", "-A")
        sh(d, "commit", "-q", "-m", message)
        sh(d, "push", "-q", "origin", "HEAD:refs/heads/main")

    def lock(self, name="hourly"):
        try:
            return json.loads(sh(self.server, "show", f"main:status/{name}.lock"))
        except subprocess.CalledProcessError:
            return None

    def take(self, d, name="hourly", now=NOW):
        return run_lock.take(d, name, now=now, wait=lambda s: None)

    def drop(self, d, name="hourly"):
        return run_lock.drop(d, name, wait=lambda s: None)

    def test_the_second_run_is_told_to_stop_and_leaves_nothing(self):
        a, b = self.clone("a"), self.clone("b")
        self.assertEqual("taken", self.take(a))
        self.assertEqual(NOW, self.lock()["startedMs"])
        self.assertTrue(os.path.exists(os.path.join(a, "status/hourly.lock")), "pulled up to it")
        self.assertEqual("busy", self.take(b, now=NOW + 29 * MIN))
        self.assertEqual("", sh(b, "status", "--porcelain"))
        self.assertEqual("not ours", self.drop(b))
        self.assertIsNotNone(self.lock())
        # The first goes on: results, then the lock off; the status commit after it needs no rebase.
        os.remove(os.path.join(a, "inbox/r1.json"))
        self.write(a, "results/r1.json", "{}")
        self.commit(a, "analyze 1 calls")
        self.assertEqual("dropped", self.drop(a))
        self.assertIsNone(self.lock())
        self.write(a, "status/last-run-hourly.json", "{}")
        self.commit(a, "status")
        # The requests are gone: a late run has nothing to lock.
        self.assertEqual("nothing", self.take(b))
        self.assertEqual("taken", self.take(b, "tidy"), "the tidy has work whatever inbox/ holds")

    def test_of_two_at_once_one_wins(self):
        clones = [self.clone(f"c{i}") for i in range(4)]
        gate, out = threading.Barrier(4), {}
        real = run_lock.push_change

        def together(root, *a):
            if root not in out:
                out[root] = None
                gate.wait()  # all have read "no lock" before the first push
            return real(root, *a)

        def run(d):
            out[d + ":r"] = self.take(d)

        with mock.patch.object(run_lock, "push_change", together):
            ts = [threading.Thread(target=run, args=(d,)) for d in clones]
            [t.start() for t in ts]
            [t.join() for t in ts]
        self.assertEqual(["busy"] * 3 + ["taken"], sorted(out[d + ":r"] for d in clones))

    def test_another_push_in_between_is_not_a_lost_race(self):
        a, phone = self.clone("a"), self.clone("phone")
        real, seen = run_lock.push_change, []

        def pushed(*args):
            if not seen:
                seen.append(1)
                self.write(phone, "inbox/r2.json", "{}")
                self.commit(phone, "phone")
            return real(*args)

        with mock.patch.object(run_lock, "push_change", pushed):
            self.assertEqual("taken", self.take(a))
        self.assertTrue(os.path.exists(os.path.join(a, "inbox/r2.json")), "the phone's file is there")

    def test_a_dead_runs_lock_is_taken_over_and_never_dropped_by_it(self):
        a, b = self.clone("a"), self.clone("b")
        self.take(a)
        self.assertEqual("taken", self.take(b, now=NOW + 30 * MIN))
        self.assertEqual("not ours", self.drop(a), "the late first run leaves the second's lock")
        self.assertIsNotNone(self.lock())
        for bad in ("", "[]", '{"startedMs":"x"}', json.dumps({"startedMs": NOW + 6 * MIN, "token": "t"})):
            sh(a, "pull", "-q", "origin", "main")
            self.write(a, "status/hourly.lock", bad)
            self.commit(a, "bad " + str(len(bad)))
            self.assertEqual("taken", self.take(a), repr(bad))

    def test_the_two_routines_do_not_stop_each_other(self):
        a, b = self.clone("a"), self.clone("b")
        self.assertEqual("taken", self.take(a))
        self.assertEqual("taken", self.take(b, "tidy"))
        self.assertEqual("dropped", self.drop(a))
        self.assertIsNotNone(self.lock("tidy"))

    def test_no_lock_never_stops_a_run(self):
        a = self.clone("a")
        with mock.patch.object(run_lock, "push_change", return_value=False):
            self.assertEqual("none", self.take(a))
        sh(a, "remote", "set-url", "origin", os.path.join(self.tmp.name, "gone.git"))
        with mock.patch("builtins.print") as p:
            self.assertEqual(0, run_lock.main(["take", "hourly", "--root", a]))
            self.assertEqual("lock: none", p.call_args[0][0])

    def test_files_being_worked_on_are_not_touched(self):
        a = self.clone("a")
        self.write(a, "ledger/ledger.json", "{\"rev\":2}")
        self.write(a, "status/phone.json", "changed")
        self.take(a)
        with open(os.path.join(a, "status/phone.json"), encoding="utf-8") as f:
            self.assertEqual("changed", f.read())
        self.assertEqual("{}", sh(self.server, "show", "main:status/phone.json"))
        self.assertEqual("dropped", self.drop(a))

    def test_the_commits_do_not_read_as_a_tidy(self):
        a = self.clone("a")
        self.take(a, "tidy")
        self.drop(a, "tidy")
        self.assertEqual(["lock off", "lock on", "start"], sh(self.server, "log", "--format=%s", "main").splitlines())


if __name__ == "__main__":
    unittest.main()
