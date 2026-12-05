#!/usr/bin/env python3
"""Checks ops/inbox-config.json before it is copied to the mailbox as app/config.json.

The phone reads app/config.json once per heartbeat (docs/OPERATIONS.md, "엔진 측정대와 측정 표본"). A typo there
silently means "off", so the copy step refuses anything the phone would not understand.
Usage: config_check.py <file>   (exit 0 and one summary line when fine, exit 1 with the reasons otherwise)
"""
import json
import re
import sys

CANDIDATES = {"a", "b", "c"}


SHADOW_CANDIDATES = ("aa", "base", "loud015", "noise2")


def _int(v, lo, hi):
    return isinstance(v, int) and not isinstance(v, bool) and lo <= v <= hi


def problems(cfg):
    out = []
    if not isinstance(cfg, dict):
        return ["top level must be an object"]
    for k in cfg:
        if k not in ("bench", "samples", "power", "kakao", "site", "review", "db", "shadow", "quick"):
            out.append(f"unknown block: {k}")
    b = cfg.get("bench")
    if b is not None:
        if not isinstance(b, dict):
            out.append("bench must be an object")
        else:
            for k in b:
                if k not in ("on", "candidates", "calls", "run", "threads", "fgMinutes"):
                    out.append(f"bench: unknown key {k}")
            if not isinstance(b.get("on"), bool):
                out.append("bench.on must be true or false (not a string)")
            c = b.get("candidates")
            if c is not None and not (isinstance(c, list) and c and all(x in CANDIDATES for x in c)
                                      and len(set(c)) == len(c)):
                out.append("bench.candidates must be a list out of a, b, c")
            if "calls" in b and not _int(b["calls"], 1, 40):
                out.append("bench.calls must be 1..40")
            if "run" in b and not _int(b["run"], 0, 1_000_000):
                out.append("bench.run must be a whole number")
            t = b.get("threads")
            if t is not None and not (isinstance(t, dict) and all(k in CANDIDATES and _int(v, 1, 8)
                                                                   for k, v in t.items())):
                out.append("bench.threads must map a/b/c to 1..8")
            if "fgMinutes" in b and not _int(b["fgMinutes"], 1, 360):
                out.append("bench.fgMinutes must be 1..360")
    s = cfg.get("samples")
    if s is not None:
        if not isinstance(s, dict):
            out.append("samples must be an object")
        else:
            for k in s:
                if k not in ("on", "calls", "maxMinutes"):
                    out.append(f"samples: unknown key {k}")
            if not isinstance(s.get("on"), bool):
                out.append("samples.on must be true or false (not a string)")
            if "calls" in s and not _int(s["calls"], 1, 30):
                out.append("samples.calls must be 1..30")
            if "maxMinutes" in s and not _int(s["maxMinutes"], 1, 120):
                out.append("samples.maxMinutes must be 1..120")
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
                if k != "format":
                    out.append(f"db: unknown key {k}")
            if "format" in d and not _int(d["format"], 1, 2):
                out.append("db.format must be 1 or 2")
    # 확인 요청 (12/4): clips for the reviewer (DESIGN_V8 10). The phone reads on only as a real true; perDay 1..20.
    rv = cfg.get("review")
    if rv is not None:
        if not isinstance(rv, dict):
            out.append("review must be an object")
        else:
            for k in rv:
                if k not in ("on", "perDay", "randomShare"):
                    out.append(f"review: unknown key {k}")
            if not isinstance(rv.get("on"), bool):
                out.append("review.on must be true or false (not a string)")
            if "perDay" in rv and not _int(rv["perDay"], 1, 20):
                out.append("review.perDay must be a whole number 1..20")
            rs = rv.get("randomShare")
            if rs is not None and not (isinstance(rs, (int, float)) and not isinstance(rs, bool) and 0.1 <= rs <= 1):
                out.append("review.randomShare must be 0.1..1 (the random share is what the scorecard counts)")
    # v6.1 (DESIGN v6.5 2): the shadow transcription and the quick checks. The candidate is a name from the phone's own table
    # (ShadowCandidates.kt); the phone turns the shadow off for any other name. Needs review.on (the clips go the same way).
    sh = cfg.get("shadow")
    if sh is not None:
        if not isinstance(sh, dict):
            out.append("shadow must be an object")
        else:
            for k in sh:
                if k not in ("on", "cand", "min", "minFull"):
                    out.append(f"shadow: unknown key {k}")
            if not isinstance(sh.get("on"), bool):
                out.append("shadow.on must be true or false (not a string)")
            if "cand" in sh and sh["cand"] not in SHADOW_CANDIDATES:
                out.append("shadow.cand must be one of " + ", ".join(SHADOW_CANDIDATES))
            if "min" in sh and not _int(sh["min"], 0, 60):
                out.append("shadow.min must be a whole number 0..60 (computing minutes a night)")
            if "minFull" in sh and not _int(sh["minFull"], 0, 90):
                out.append("shadow.minFull must be a whole number 0..90")
            if sh.get("on") is True and not (isinstance(cfg.get("review"), dict) and cfg["review"].get("on") is True):
                out.append("shadow.on needs review.on (the shadow's clips go to the reviewer the same way)")
    qk = cfg.get("quick")
    if qk is not None:
        if not isinstance(qk, dict):
            out.append("quick must be an object")
        else:
            for k in qk:
                if k not in ("perDay", "numbers", "numC", "tasks"):
                    out.append(f"quick: unknown key {k}")
            if "perDay" in qk and not _int(qk["perDay"], 0, 20):
                out.append("quick.perDay must be a whole number 0..20")
            if "numbers" in qk and not isinstance(qk["numbers"], bool):
                out.append("quick.numbers must be true or false")
            if "tasks" in qk and not isinstance(qk["tasks"], bool):
                out.append("quick.tasks must be true or false")
            nc = qk.get("numC")
            if nc is not None and not (isinstance(nc, (int, float)) and not isinstance(nc, bool) and 0 <= nc <= 1):
                out.append("quick.numC must be 0..1")
    # v4.4 r25 review: the web view's fragment cap in characters (absent: 2000). The phone takes anything else as the default.
    kk = cfg.get("kakao")
    if kk is not None:
        if not isinstance(kk, dict):
            out.append("kakao must be an object")
        else:
            for k in kk:
                if k != "webMax":
                    out.append(f"kakao: unknown key {k}")
            if "webMax" in kk and not _int(kk["webMax"], 1000, 6000):
                out.append("kakao.webMax must be a whole number 1000..6000")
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
    b, s = cfg.get("bench") or {}, cfg.get("samples") or {}
    budget = (cfg.get("power") or {}).get("budgetMin", DEFAULT_BUDGET_MIN)
    pct = (cfg.get("power") or {}).get("budgetPct", DEFAULT_BUDGET_PCT)
    web = (cfg.get("kakao") or {}).get("webMax", DEFAULT_WEB_MAX)
    site = cfg.get("site")
    where = "default" if not site else "%s,%s" % (site.get("lat"), site.get("lon"))
    return "bench=%s samples=%s budgetMin=%d budgetPct=%d webMax=%d site=%s" % ("on" if b.get("on") is True else "off", "on" if s.get("on") is True else "off", budget, pct, web, where)


def main(argv):
    if len(argv) != 2:
        print(__doc__)
        return 2
    try:
        with open(argv[1], encoding="utf-8") as f:
            cfg = json.load(f)
    except (OSError, ValueError) as e:
        print(f"cannot read {argv[1]}: {e}")
        return 1
    bad = problems(cfg)
    for p in bad:
        print(p)
    if bad:
        return 1
    print(summary(cfg))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
