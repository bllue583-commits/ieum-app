#!/usr/bin/env python3
"""자막 그림자 판정 (설계 v6.5 2-4, 구현 계획 v6.1~v6.4 7절). 표준 라이브러리만.

입력: 우편함 status/shadow.json (폰 Shadow.status: 숫자·코드·무작위 id만, 자막 글 없음).
판정은 사람이 정한 시점에 한 번. 그 전에는 --counts-only 로 답 수만 본다(승패를 미리 보면 판정 시점을 고르게 된다).

    python3 -I tools/eval/shadow_verdict.py shadow.json [--key loud015] [--counts-only]

규칙
- 주 지표(채택): 주 층(main)의 결판쌍(win/loss) 중 앞의 30쌍에서 후보 21승 이상 → 채택. 30쌍이 안 차면 보류.
- 비열등(v6.3 메모 분리처럼 "지지 않으면 채택"): 결판쌍 승률의 Clopper–Pearson 단측 95% 하한 ≥ 0.40.
- A/A(key aa): 승률이 0.5와 다르면(양측 이항 p<0.05) 판정 장치 자체가 치우친 것 → 후보 판정 보류.
- 숫자 층(num): 후보 패 > 승 이면 기각.
- 지어낸 말: 한쪽 구간 판정에서 candInvented − curInvented > 2 이면 기각.
- 말 없는 창(정답 없이 전량): 통화 단위 짝 부트스트랩으로 (후보 nsw 합 / 현행 nsw 합) 95% 상한이 1.20 을 넘으면 기각.
  설계는 "말 없는 창의 글자 수"였으나 폰은 창 수만 낸다(글을 남기지 않기 위해) — 창 수로 대신한다.
- 추출 그림자(v6.2, --key x:nomemo): 같은 규칙을 층 "task"에, 미끼는 x:aa. v6.3 메모 분리는 비열등(noninf)으로 본다.
- 반복(좌우 바꿔 한 번 더): 처음 답과 같은 결과 비율 = 판정자 자기 일치도. 0.7 미만이면 판정 신뢰를 따로 적는다.
- 숫자 빠른 확인: Horvitz–Thompson 가중 오류율 Σ(wrong/π) / Σ(답한 것/π).
"""
from __future__ import annotations

import argparse
import json
import math
import random
import sys

WIN_N, WIN_K = 30, 21
NONINF = 0.40


def binom_cdf(k: int, n: int, p: float) -> float:
    return sum(math.comb(n, i) * p**i * (1 - p) ** (n - i) for i in range(0, k + 1))


def binom_two_sided(k: int, n: int) -> float:
    if n == 0:
        return 1.0
    lo = binom_cdf(min(k, n - k), n, 0.5)
    return min(1.0, 2 * lo)


def cp_lower(k: int, n: int, alpha: float = 0.05) -> float:
    """Clopper–Pearson 단측 하한: P(X ≥ k | p) = alpha 인 p (이분법)."""
    if k == 0 or n == 0:
        return 0.0
    lo, hi = 0.0, 1.0
    for _ in range(80):
        mid = (lo + hi) / 2
        tail = 1 - binom_cdf(k - 1, n, mid)
        if tail < alpha:
            lo = mid
        else:
            hi = mid
    return (lo + hi) / 2


def pairs_of(doc: dict, key: str, layer: str) -> list[list]:
    return [p for p in doc.get("pairs", []) if len(p) >= 3 and p[0] == key and p[1] == layer]


def decided(rows: list[list]) -> list[str]:
    return [r[2] for r in rows if r[2] in ("win", "loss")]


def main_rule(results: list[str]) -> dict:
    first = results[:WIN_N]
    wins = first.count("win")
    out = {"decided": len(results), "used": len(first), "wins": wins}
    if len(first) < WIN_N:
        out["verdict"] = "보류(30쌍 안 참)"
    else:
        out["verdict"] = "채택" if wins >= WIN_K else "기각(21승 미만)"
    n_all, w_all = len(results), results.count("win")
    out["noninf_lower95"] = round(cp_lower(w_all, n_all), 3) if n_all else None
    out["noninf"] = None if not n_all else ("통과" if cp_lower(w_all, n_all) >= NONINF else "미달")
    return out


def bootstrap_ratio_upper(calls: list[list], iters: int = 4000, seed: int = 7) -> float | None:
    """[key, samePlan, number, aOnly, bOnly, differ, nswCur, nswOther, fbCur, fbOther, id] 통화 단위 짝 부트스트랩."""
    xs = [(c[6], c[7]) for c in calls if len(c) >= 8]
    if not xs:
        return None
    rnd = random.Random(seed)
    ratios = []
    for _ in range(iters):
        s = [xs[rnd.randrange(len(xs))] for _ in xs]
        cur = sum(a for a, _ in s)
        oth = sum(b for _, b in s)
        ratios.append(oth / cur if cur else (1.0 if oth == 0 else float("inf")))
    ratios.sort()
    return ratios[int(0.95 * (len(ratios) - 1))]


def repeats_agreement(doc: dict) -> dict:
    first = {p[6]: p[2] for p in doc.get("pairs", []) if len(p) >= 7}
    same = total = 0
    for of, res in doc.get("repeats", []):
        if of in first:
            total += 1
            same += first[of] == res
    return {"n": total, "agree": round(same / total, 3) if total else None}


def numbers_ht(doc: dict) -> dict:
    num = den = 0.0
    n = 0
    for row in doc.get("numbers", []):
        pi, r = float(row[0] or 1.0), int(row[1])
        if r not in (0, 1) or pi <= 0:
            continue
        n += 1
        den += 1 / pi
        num += (1 - r) / pi
    return {"answered": n, "wrongRateHT": round(num / den, 4) if den else None}


def tally_one_sided(doc: dict, key: str, layer: str = "main") -> dict:
    o = doc.get("tally", {}).get(key, {}).get(layer, {}).get("oneSided", {})
    return {k: o.get(k, 0) for k in ("candKept", "candInvented", "curKept", "curInvented")}


def verdict(doc: dict, key: str) -> dict:
    out: dict = {"key": key}
    # v6.2 추출 그림자: 키 "x:<후보>", 층 "task", 미끼는 "x:aa". 숫자 층·말 없는 창은 자막에만 있다.
    extract = key.startswith("x:")
    layer, aa_key = ("task", "x:aa") if extract else ("main", "aa")
    main = decided(pairs_of(doc, key, layer))
    out["main"] = main_rule(main)
    aa = decided(pairs_of(doc, aa_key, layer))
    out["aa"] = {"decided": len(aa), "wins": aa.count("win"), "p_two_sided": round(binom_two_sided(aa.count("win"), len(aa)), 4)}
    num = decided(pairs_of(doc, key, "num"))
    out["num"] = {"wins": num.count("win"), "losses": num.count("loss"), "reject": num.count("loss") > num.count("win")}
    os_ = tally_one_sided(doc, key, layer)
    out["invented"] = {**os_, "reject": os_["candInvented"] - os_["curInvented"] > 2}
    up = None if extract else bootstrap_ratio_upper([c for c in doc.get("calls", []) if c and c[0] == key])
    out["noSpeech"] = {"ratioUpper95": None if up is None else round(up, 3), "reject": up is not None and up > 1.20}
    out["repeats"] = repeats_agreement(doc)
    out["numbers"] = numbers_ht(doc)
    reasons = []
    if key != aa_key and out["aa"]["decided"] >= 10 and out["aa"]["p_two_sided"] < 0.05:
        reasons.append("A/A 치우침")
    for k in ("num", "invented", "noSpeech"):
        if out[k]["reject"]:
            reasons.append(k)
    out["final"] = ("기각: " + ", ".join(reasons)) if reasons and "A/A 치우침" not in reasons else (
        "보류: A/A 치우침" if "A/A 치우침" in reasons else out["main"]["verdict"])
    return out


def counts_only(doc: dict) -> dict:
    c: dict = {}
    for p in doc.get("pairs", []):
        k = f"{p[0]}/{p[1]}"
        c[k] = c.get(k, 0) + 1
    return {"answered": c, "repeats": len(doc.get("repeats", [])), "numbers": len(doc.get("numbers", []))}


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("file")
    ap.add_argument("--key")
    ap.add_argument("--counts-only", action="store_true")
    a = ap.parse_args(argv)
    with open(a.file, encoding="utf-8") as f:
        doc = json.load(f)
    if doc.get("schema") != "ieum.shadow.v1":
        print("schema 가 ieum.shadow.v1 이 아님", file=sys.stderr)
        return 2
    if a.counts_only:
        print(json.dumps(counts_only(doc), ensure_ascii=False, indent=1))
        return 0
    key = a.key or doc.get("cfg", {}).get("cand", "aa")
    print(json.dumps(verdict(doc, key), ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
