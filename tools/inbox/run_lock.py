#!/usr/bin/env python3
"""v6.6: one run at a time for the scheduled routines (copied to the mailbox as tools/run_lock.py by release-apk.yml).

    python3 tools/run_lock.py take hourly     at the start, when there is something to do
    python3 tools/run_lock.py drop hourly     after the results are pushed, and when the run ends early

`take` puts status/<name>.lock ({"startedMs", "token"}) on the mailbox's branch and prints one line:
    lock: taken     go on (the local branch is pulled up to it when that is a fast-forward)
    lock: busy      another run took it less than 30 minutes ago: do nothing at all
    lock: nothing   hourly only: the requests are gone by now, another run has just finished them
    lock: none      no lock could be put (network, a refused push, git): go on as before v6.6
Only `busy` stops a run. A lock older than 30 minutes, from the future or unreadable is taken over, so a run that died never
blocks the next one. The exit code is always 0; the line is the answer.

The commit is made with git's plumbing on top of the fetched branch, in an index of its own: a refused push leaves nothing to
undo, and files the run is working on are never touched. The race is decided by the server: of two pushes on the same parent only
one is a fast-forward. Standard library only; prints no file content.
"""
import argparse, json, os, random, secrets, subprocess, sys, tempfile, time

FRESH_MS = 30 * 60_000
AHEAD_MS = 5 * 60_000
TRIES = 3
NAMES = ("hourly", "tidy")
WORK = {"hourly": ("inbox/", "ledger/edits/")}


class GitError(Exception):
    pass


def git(root, *args, stdin=None, env=None):
    p = subprocess.run(["git", "-C", root, *args], input=stdin, capture_output=True, text=True,
                       env={**os.environ, "GIT_TERMINAL_PROMPT": "0", **(env or {})}, timeout=120)
    if p.returncode != 0:
        raise GitError(args[0])
    return p.stdout.strip()


def fetched(root, branch):
    git(root, "fetch", "-q", "origin", branch)
    return git(root, "rev-parse", "FETCH_HEAD")


def lock_path(name):
    return f"status/{name}.lock"


def read_lock(root, base, name):
    """The lock on the branch: None when there is none, {} when it cannot be read."""
    try:
        raw = git(root, "show", f"{base}:{lock_path(name)}")
    except GitError:
        return None
    try:
        o = json.loads(raw)
        return o if isinstance(o, dict) else {}
    except ValueError:
        return {}


def is_fresh(lock, now):
    at = (lock or {}).get("startedMs")
    if isinstance(at, bool) or not isinstance(at, (int, float)):
        return False
    return -AHEAD_MS <= now - at < FRESH_MS


def has_work(root, base, name):
    """False only when this routine's folders hold no .json on the branch."""
    if name not in WORK:
        return True
    names = git(root, "ls-tree", "-r", "--name-only", base, "--", *WORK[name]).splitlines()
    return any(n.endswith(".json") for n in names)


def identity(root):
    try:
        git(root, "var", "GIT_COMMITTER_IDENT")
        git(root, "var", "GIT_AUTHOR_IDENT")
        return {}
    except GitError:
        who = {"NAME": "ieum routine", "EMAIL": "routine@localhost"}
        return {f"GIT_{r}_{k}": v for r in ("AUTHOR", "COMMITTER") for k, v in who.items()}


def push_change(root, base, branch, name, content):
    """One commit on [base] that writes the lock ([content]) or removes it (None), pushed. False when the server refused it."""
    with tempfile.TemporaryDirectory() as tmp:
        env = {"GIT_INDEX_FILE": os.path.join(tmp, "index")}
        git(root, "read-tree", base, env=env)
        if content is None:
            # --index-info needs no work tree file; mode 0 removes the path.
            git(root, "update-index", "--index-info", stdin=f"0 {'0' * 40}\t{lock_path(name)}\n", env=env)
        else:
            blob = git(root, "hash-object", "-w", "--stdin", stdin=content)
            git(root, "update-index", "--add", "--cacheinfo", f"100644,{blob},{lock_path(name)}", env=env)
        tree = git(root, "write-tree", env=env)
    # The message names no routine: the tidy looks for a commit "tidy" to see whether today's is done.
    commit = git(root, "commit-tree", tree, "-p", base, "-m", "lock on" if content else "lock off", env=identity(root))
    try:
        git(root, "push", "-q", "origin", f"{commit}:refs/heads/{branch}")
        return True
    except GitError:
        return False


def token_file(root, name):
    d = git(root, "rev-parse", "--absolute-git-dir")
    return os.path.join(d, f"ieum-{name}.lock-token")


def catch_up(root, branch):
    """The local branch up to the server's when that is a plain fast-forward; else the run's own pull does it."""
    try:
        fetched(root, branch)
        git(root, "merge", "-q", "--ff-only", "FETCH_HEAD")
    except (GitError, subprocess.TimeoutExpired):
        pass


def take(root, name, branch="main", now=None, wait=time.sleep):
    token = secrets.token_hex(8)
    for n in range(TRIES):
        if n:
            wait(random.uniform(1, 3))
        at = int(time.time() * 1000) if now is None else now
        base = fetched(root, branch)
        lock = read_lock(root, base, name)
        if lock and lock.get("token") == token:  # the push went through but its answer was lost
            break
        if is_fresh(lock, at):
            return "busy"
        if not has_work(root, base, name):
            return "nothing"
        if push_change(root, base, branch, name, json.dumps({"startedMs": at, "token": token}) + "\n"):
            break
    else:
        # The last push may have been the one whose answer was lost, or another run's may have won it.
        lock = read_lock(root, fetched(root, branch), name)
        if not lock or lock.get("token") != token:
            return "busy" if is_fresh(lock, int(time.time() * 1000) if now is None else now) else "none"
    with open(token_file(root, name), "w", encoding="utf-8") as f:
        f.write(token)
    catch_up(root, branch)
    return "taken"


def drop(root, name, branch="main", wait=time.sleep):
    path = token_file(root, name)
    try:
        with open(path, encoding="utf-8") as f:
            token = f.read().strip()
    except OSError:
        return "not ours"
    result = "left"  # it ends by itself after 30 minutes
    for n in range(TRIES):
        if n:
            wait(random.uniform(1, 3))
        base = fetched(root, branch)
        lock = read_lock(root, base, name)
        if not lock or lock.get("token") != token:
            result = "dropped" if lock is None else "not ours"
            break
        if push_change(root, base, branch, name, None):
            result = "dropped"
            break
    if result != "left":
        os.remove(path)
    catch_up(root, branch)
    return result


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("action", choices=("take", "drop"))
    ap.add_argument("name", choices=NAMES)
    ap.add_argument("--root", default=".")
    ap.add_argument("--branch", default="main")
    a = ap.parse_args(argv)
    try:
        r = (take if a.action == "take" else drop)(os.path.abspath(a.root), a.name, a.branch)
    except (GitError, OSError, subprocess.TimeoutExpired) as e:
        r = "none" if a.action == "take" else "left"
        print(f"run_lock: {type(e).__name__} {e if isinstance(e, GitError) else ''}".rstrip(), file=sys.stderr)
    print(f"lock: {r}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
