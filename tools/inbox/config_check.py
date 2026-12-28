#!/usr/bin/env python3
"""Checks ops/inbox-config.json before it is copied to the mailbox as app/config.json.

The phone reads app/config.json once per heartbeat (docs/OPERATIONS.md, "우편함 설정"). A typo there
silently means "off", so the copy step refuses anything the phone would not understand.
Usage: config_check.py <file> [--previous <file>]   (exit 0 and one summary line when fine, exit 1 with the reasons otherwise)

--previous (roadmap N8, rule 6): the file the phone reads now (the mailbox's app/config.json) or the base branch's copy. A
block in STICKY that it has must still be there: ops/inbox-config.json is one line, two branches editing it collide, and a
merge that drops the db/update/tasks block would leave the file saying less than the phone holds.
Dropping one of these blocks on purpose is a hand edit of the mailbox file, never a push.
"""
import json
import re
import sys

# v5.6: the same sets as DbRetire.DAYS and DbRetire.KEEPS on the phone.
RETIRE_DAYS = (0, 30, 45, 60, 90)
REQUEST_KEEP_DAYS = (3, 14)
# v5.8: the same set as DbLimit.SIZES on the phone.
LIMIT_MIB = (16, 24, 32)
# v5.9: the same words as AutoClose.OFF and AutoClose.COUNT on the phone.
AUTO_CLOSE = ("off", "count", "on")
# v6.0: the same sets as AutoClose.QUIET, AutoClose.PAST and AutoHide.rules on the phone.
# v6.8: r1b, guard60 and now; a phone before v6.8 ignores the whole list when it holds one of these.
HIDE_RULES = ("r1", "r1b", "r2", "r3", "guard60", "now")
QUIET_DAYS = (14, 21)
PAST_DAYS = (3, 7, 14)
# v6.4: the same words and set as Remind.of and Remind.LEADS on the phone.
REMIND_MODES = ("off", "count", "on")
LEAD_MIN = (30, 60, 90)
MORNING_MODES = ("old", "new")
# v6.1: the engine bench, its samples and 확인 요청 are gone from the app.
GONE = ("bench", "samples", "review")


def _int(v, lo, hi):
    return isinstance(v, int) and not isinstance(v, bool) and lo <= v <= hi


def problems(cfg):
    out = []
    if not isinstance(cfg, dict):
        return ["top level must be an object"]
    for k in cfg:
        if k not in GONE + ("power", "kakao", "site", "db", "tasks", "remind", "morning", "update"):
            out.append(f"unknown block: {k}")
    # v6.1: blocks of parts the app no longer has. The phone does not read them; they may stay or go.
    for k in GONE:
        if cfg.get(k) is not None and not isinstance(cfg[k], dict):
            out.append(f"{k} must be an object")
    # v5.5: the update check's switch. The phone only turns it on; false is what the file says while it is not asked for.
    u = cfg.get("update")
    if u is not None:
        if not isinstance(u, dict):
            out.append("update must be an object")
        else:
            for k in u:
                if k != "enforce":
                    out.append(f"update: unknown key {k}")
            if not isinstance(u.get("enforce"), bool):
                out.append("update.enforce must be true or false (not a string)")
    # v4.3 r24-3: the day's battery budget in minutes (absent: 20). The phone takes anything else as the default.
    p = cfg.get("power")
    if p is not None:
        if not isinstance(p, dict):
            out.append("power must be an object")
        else:
            for k in p:
                if k not in ("budgetMin", "budgetPct", "nightMin"):
                    out.append(f"power: unknown key {k}")
            if "budgetMin" in p and not _int(p["budgetMin"], 10, 60):
                out.append("power.budgetMin must be a whole number 10..60")
            # v4.6 r27-1: the share of the battery (%) a day's battery runs may take (absent: 5).
            if "budgetPct" in p and not _int(p["budgetPct"], 3, 15):
                out.append("power.budgetPct must be a whole number 3..15")
            # v5.0 r31-1 (DESIGN_V8 11-2): minutes of night catch-up runs on battery, 00:30-05:00 (absent: 150; 0 = off).
            if "nightMin" in p and not _int(p["nightMin"], 0, 180):
                out.append("power.nightMin must be a whole number 0..180")
    # v5.2 (DESIGN_V8 13): the sealed call store's write format, 1 or 2 (absent: 1). Every build from v5.2 reads both.
    d = cfg.get("db")
    if d is not None:
        if not isinstance(d, dict):
            out.append("db must be an object")
        else:
            for k in d:
                if k not in ("format", "retireDays", "requestKeepDays", "limitMiB"):
                    out.append(f"db: unknown key {k}")
            if "format" in d and not _int(d["format"], 1, 2):
                out.append("db.format must be 1 or 2")
            # v5.6 (design v5.7 R5, 9-3): days after which an old recording's discovery rows retire (0 = off), and how
            # long the request of a stored version is kept. The same sets as DbRetire.DAYS and DbRetire.KEEPS.
            if "retireDays" in d and not (_int(d["retireDays"], 0, 90) and d["retireDays"] in RETIRE_DAYS):
                out.append("db.retireDays must be one of 0, 30, 45, 60, 90")
            if "requestKeepDays" in d and not (_int(d["requestKeepDays"], 3, 14) and d["requestKeepDays"] in REQUEST_KEEP_DAYS):
                out.append("db.requestKeepDays must be 3 or 14")
            # v5.8 (design v5.7 10절): how large the call store may be when it is written (absent: 16).
            if "limitMiB" in d and not (_int(d["limitMiB"], 16, 32) and d["limitMiB"] in LIMIT_MIB):
                out.append("db.limitMiB must be 16, 24 or 32")
    # v5.9 (design v5.9 5절): the closing rules, off or count (absent: count). v6.0: on hides what the listed rules hold for.
    t = cfg.get("tasks")
    if t is not None:
        if not isinstance(t, dict):
            out.append("tasks must be an object")
        else:
            for k in t:
                if k not in ("autoClose", "rules", "quietDays", "pastDays", "skipNow"):
                    out.append(f"tasks: unknown key {k}")
            if "autoClose" in t and t["autoClose"] not in AUTO_CLOSE:
                out.append("tasks.autoClose must be off, count or on")
            # v6.5: jobs that end the same day (absent: count). v6.8: no "on"; the rule "now" hides them instead.
            if "skipNow" in t and t["skipNow"] not in ("off", "count"):
                out.append("tasks.skipNow must be off or count")
            r = t.get("rules")
            if "rules" in t and not (isinstance(r, list) and all(isinstance(x, str) and x in HIDE_RULES for x in r) and len(set(r)) == len(r)):
                out.append("tasks.rules must be a list out of " + ", ".join(HIDE_RULES) + " (empty: nothing is hidden)")
            if "quietDays" in t and not (_int(t["quietDays"], 14, 21) and t["quietDays"] in QUIET_DAYS):
                out.append("tasks.quietDays must be 14 or 21")
            if "pastDays" in t and not (_int(t["pastDays"], 3, 14) and t["pastDays"] in PAST_DAYS):
                out.append("tasks.pastDays must be 3, 7 or 14")
    # v6.4: the line before an agreed time (absent: count, 60 minutes).
    rm = cfg.get("remind")
    if rm is not None:
        if not isinstance(rm, dict):
            out.append("remind must be an object")
        else:
            for k in rm:
                if k not in ("mode", "leadMin"):
                    out.append(f"remind: unknown key {k}")
            if "mode" in rm and not (isinstance(rm["mode"], str) and rm["mode"] in REMIND_MODES):
                out.append("remind.mode must be off, count or on")
            if "leadMin" in rm and not (_int(rm["leadMin"], 30, 90) and rm["leadMin"] in LEAD_MIN):
                out.append("remind.leadMin must be 30, 60 or 90")
    # v6.9: the morning notice's sound and hour (absent: old, as before).
    mo = cfg.get("morning")
    if mo is not None:
        if not isinstance(mo, dict):
            out.append("morning must be an object")
        else:
            for k in mo:
                if k != "mode":
                    out.append(f"morning: unknown key {k}")
            if not (isinstance(mo.get("mode"), str) and mo["mode"] in MORNING_MODES):
                out.append("morning.mode must be old or new")
    # v4.4 r25 review: the web view's fragment cap in characters (absent: 2000). The phone takes anything else as the default.
    kk = cfg.get("kakao")
    if kk is not None:
        if not isinstance(kk, dict):
            out.append("kakao must be an object")
        else:
            for k in kk:
                if k not in ("webMax", "client"):
                    out.append(f"kakao: unknown key {k}")
            if "webMax" in kk and not _int(kk["webMax"], 1000, 6000):
                out.append("kakao.webMax must be a whole number 1000..6000")
            # v7.1: the draft for the client's meeting (absent: on). The phone takes anything else as on, so a typo would not stop it.
            if "client" in kk and kk["client"] not in ("on", "guide", "off"):
                out.append('kakao.client must be "on", "guide" or "off"')
    # v4.5 r26-1: the forecast's site (absent: near Incheon City Hall). The phone takes anything else as the default.
    st = cfg.get("site")
    if st is not None:
        if not isinstance(st, dict):
            out.append("site must be an object")
        else:
            for k in st:
                if k not in ("lat", "lon", "label"):
                    out.append(f"site: unknown key {k}")
            if not _num(st.get("lat"), 33, 39):
                out.append("site.lat must be a number 33..39")
            if not _num(st.get("lon"), 124, 132):
                out.append("site.lon must be a number 124..132")
            if st.get("label") is not None and not (isinstance(st["label"], str) and LABEL.fullmatch(st["label"].strip() or "-")):
                out.append("site.label must be 1..12 Korean or Latin letters")
    return out


LABEL = re.compile(r"[가-힣A-Za-z ]{1,12}")


def _num(v, lo, hi):
    return isinstance(v, (int, float)) and not isinstance(v, bool) and v == v and lo <= v <= hi


DEFAULT_BUDGET_MIN = 20
DEFAULT_BUDGET_PCT = 5
DEFAULT_WEB_MAX = 2000


def summary(cfg):
    budget = (cfg.get("power") or {}).get("budgetMin", DEFAULT_BUDGET_MIN)
    pct = (cfg.get("power") or {}).get("budgetPct", DEFAULT_BUDGET_PCT)
    web = (cfg.get("kakao") or {}).get("webMax", DEFAULT_WEB_MAX)
    site = cfg.get("site")
    where = "default" if not site else "%s,%s" % (site.get("lat"), site.get("lon"))
    return "budgetMin=%d budgetPct=%d webMax=%d site=%s" % (budget, pct, web, where)


STICKY = ("db", "update", "tasks", "remind", "morning")


def dropped(cfg, prev):
    """Blocks in STICKY that prev has and cfg lacks (cfg already passed problems(), so it is an object)."""
    if not isinstance(prev, dict):
        return []
    out = [f"block {k} was in the previous file and is missing now (keep it; see the module doc)"
           for k in STICKY if k in prev and k not in cfg]
    # v5.6 (review 12/13 H): a retirement switch the phone has stored stays in force when its key goes; the file would then
    # look switched off while the phone is not. Switching off is an explicit 0 (retireDays), 14 (requestKeepDays) or 16 (limitMiB, v5.8).
    p, c = prev.get("db"), cfg.get("db")
    if isinstance(p, dict) and isinstance(c, dict):
        out += [f"db.{k} was in the previous file and is missing now (the phone keeps its stored value; "
                f"switch off with {off} instead)" for k, off in STICKY_DB if k in p and k not in c]
    p, c = prev.get("tasks"), cfg.get("tasks")
    if isinstance(p, dict) and isinstance(c, dict):
        out += [f"tasks.{k} was in the previous file and is missing now (the phone keeps its stored value; write it out)"
                for k in ("autoClose", "rules", "quietDays", "pastDays", "skipNow") if k in p and k not in c]
    p, c = prev.get("remind"), cfg.get("remind")
    if isinstance(p, dict) and isinstance(c, dict):
        out += [f"remind.{k} was in the previous file and is missing now (the phone keeps its stored value; write it out)"
                for k in ("mode", "leadMin") if k in p and k not in c]
    return out


STICKY_DB = (("retireDays", 0), ("requestKeepDays", 14), ("limitMiB", 16))


def _load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def main(argv):
    args = argv[1:]
    prev_path = None
    if "--previous" in args:
        i = args.index("--previous")
        if i + 1 >= len(args):
            print(__doc__)
            return 2
        prev_path = args[i + 1]
        del args[i:i + 2]
    if len(args) != 1:
        print(__doc__)
        return 2
    try:
        cfg = _load(args[0])
    except (OSError, ValueError) as e:
        print(f"cannot read {args[0]}: {e}")
        return 1
    bad = problems(cfg)
    if not bad and prev_path:
        try:
            prev = _load(prev_path)
        except FileNotFoundError:
            prev = None  # no previous file (first copy, 404): nothing to keep
        except (OSError, ValueError) as e:
            print(f"cannot read the previous file {prev_path}: {e}")
            return 1
        bad = dropped(cfg, prev)
    for p in bad:
        print(p)
    if bad:
        return 1
    print(summary(cfg))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
