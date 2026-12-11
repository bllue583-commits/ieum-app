"""The review page's weighted totals (docs/review/score.js aggregate, 12/8 review A1/A2) in Python, so the step that
combines answers has a second, independent reading. Per-call counts are the registered scorer's (promise_eval rules,
checked elsewhere); only the combining is here: Hájek ratios sum(x/pi)/sum(y/pi), weights scaled by the smallest pi.

Input: the page's outcomes (review/outcomes.json "outcomes"). Numbers only."""
from __future__ import annotations

import math

EVAL_VERSION = 2
COUNTS = ["tp", "fp", "fn", "numberMismatch", "unknownOwner", "both", "either", "dueSeen", "dueSame", "goldNumbers"]


def estimable(o):
    pi = o.get("pi")
    return (o.get("random") and not o.get("retest") and o.get("schema") == "ieum.review.v2"
            and isinstance(pi, (int, float)) and not isinstance(pi, bool) and 0 < pi <= 1)


def drawn_pi(o):
    """The chance at the draw, before thinning (outcome pi0, score.js outcomeOf), or None. Carried for a later reading;
    the weights use pi, the chance after thinning."""
    pi0 = o.get("pi0")
    return pi0 if isinstance(pi0, (int, float)) and not isinstance(pi0, bool) else None


def weights(outs):
    if not outs:
        return []
    lo = min(o["pi"] for o in outs)
    return [lo / o["pi"] for o in outs]


def _wsum(outs, w, f):
    a = 0
    for o, x in zip(outs, w):
        a = a + x * (f(o) or 0)
    return a


def _ratio(a, b):
    return round(a / b, 4) if b else None


def kish(w):
    s = 0
    for x in w:
        s = s + x
    s2 = 0
    for x in w:
        s2 = s2 + x * x
    return round(s * s / s2, 4) if s2 else 0


Z95 = 1.96


def wilson(p, n):
    """Wilson's 95 % interval on n units (the calls' Kish size: one call, one unit)."""
    if p is None or not n > 0:
        return None
    z2 = Z95 * Z95
    d = 1 + z2 / n
    c = (p + z2 / (2 * n)) / d
    h = Z95 * math.sqrt(p * (1 - p) / n + z2 / (4 * n * n)) / d
    return [round(max(0, c - h), 4), round(min(1, c + h), 4)]


def _kish_of(outs, w, f):
    ws = [x for o, x in zip(outs, w) if (f(o) or 0) > 0]
    return kish(ws) if ws else 0


def _rates(c):
    tp, fp, fn = c["tp"], c["fp"], c["fn"]
    precision = tp / (tp + fp) if tp + fp else 0
    recall = tp / (tp + fn) if tp + fn else 0
    return {
        "commitRecall": round(recall, 4), "commitPrecision": round(precision, 4),
        "numberExact": round(c["both"] / c["either"], 4) if c["either"] else None,
        "dueExact": round(c["dueSame"] / c["dueSeen"], 4) if c["dueSeen"] else None,
        "f1": round(2 * precision * recall / (precision + recall), 4) if precision + recall else 0,
    }


def aggregate(outcomes):
    """The estimate fields of score.js aggregate (no stamps): {"transcript": {...} | None, "commit": {...} | None}."""
    all_whole = [o for o in outcomes if o.get("random") and not o.get("retest")]
    whole = [o for o in all_whole if estimable(o)]
    older_meta = len(all_whole) - len(whole)
    w = weights(whole)
    t = lambda k: (lambda o: (o.get("text") or {}).get(k))
    n = lambda k: (lambda o: (o.get("names") or {}).get(k))
    transcript = commit = None
    if whole and sum((o.get("text") or {}).get("refChars") or 0 for o in whole) > 0:
        cer = _ratio(_wsum(whole, w, t("edits")), _wsum(whole, w, t("refChars")))
        number_acc = _ratio(_wsum(whole, w, t("numHit")), _wsum(whole, w, t("numTotal")))
        name_acc = _ratio(_wsum(whole, w, n("hit")), _wsum(whole, w, n("total")))
        worst = lambda k: (lambda o: ((o.get("text") or {}).get(k) or 0) + ((o.get("text") or {}).get("unclearChars") or 0))
        transcript = {
            "cer": cer, "numberAcc": number_acc, "nameAcc": name_acc,
            "cerWorst": _ratio(_wsum(whole, w, worst("edits")), _wsum(whole, w, worst("refChars"))),
            "cerCI": wilson(cer, _kish_of(whole, w, t("refChars"))),
            "numberAccCI": wilson(number_acc, _kish_of(whole, w, t("numTotal"))),
            "nameAccCI": wilson(name_acc, _kish_of(whole, w, n("total"))),
            "calls": len(whole), "effN": kish(w), "olderMeta": older_meta,
        }
    elif all_whole:
        transcript = {"cer": None, "numberAcc": None, "nameAcc": None, "calls": 0, "effN": 0, "olderMeta": older_meta}
    counted = lambda o: (o.get("commit") or {}).get("eval") == EVAL_VERSION
    pairs = [(o, x) for o, x in zip(whole, w) if counted(o) and not (o.get("unsure") or 0) > 0]
    unsure_calls = sum(1 for o in whole if counted(o) and (o.get("unsure") or 0) > 0)
    scored, sw = [o for o, _ in pairs], [x for _, x in pairs]
    if all_whole:
        weighted = {k: _wsum(scored, sw, lambda o, k=k: o["commit"].get(k)) for k in COUNTS}
        r = _rates(weighted)
        c = lambda *ks: (lambda o: sum(o["commit"].get(k) or 0 for k in ks))
        commit = {**r, "commitCalls": len(scored), "olderAnswers": len(whole) - len(scored) - unsure_calls,
                  "unsureCalls": unsure_calls, "olderMeta": older_meta, "effN": kish(sw),
                  "recallCI": wilson(r["commitRecall"], _kish_of(scored, sw, c("tp", "fn"))),
                  "precisionCI": wilson(r["commitPrecision"], _kish_of(scored, sw, c("tp", "fp"))),
                  "numberExactCI": wilson(r["numberExact"], _kish_of(scored, sw, c("either")))}
    return {"transcript": transcript, "commit": commit}
