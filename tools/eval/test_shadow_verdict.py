import math, os, sys
sys.path.insert(0, os.path.dirname(__file__))
import shadow_verdict as v


def doc(main, aa=(), num=(), one=None, calls=()):
    pairs = [["k", "main", r, "c", "differ", 1.0, "p%d" % i] for i, r in enumerate(main)]
    pairs += [["aa", "main", r, "c", "differ", 1.0, "a%d" % i] for i, r in enumerate(aa)]
    pairs += [["k", "num", r, "c", "differ", 1.0, "n%d" % i] for i, r in enumerate(num)]
    return {"schema": "ieum.shadow.v1", "pairs": pairs, "calls": list(calls),
            "tally": {"k": {"main": {"oneSided": one or {}}}}}


def test_rule_alpha_matches_design():
    assert round(sum(math.comb(30, i) for i in range(21, 31)) / 2**30, 3) == 0.021


def test_main_uses_first_30_decided_only():
    res = ["both"] * 5 + ["win"] * 21 + ["loss"] * 9 + ["loss"] * 10
    out = v.verdict(doc(res), "k")
    assert out["main"]["used"] == 30 and out["main"]["wins"] == 21 and out["final"] == "채택"


def test_hold_under_30_and_rejects():
    assert v.verdict(doc(["win"] * 29), "k")["final"].startswith("보류")
    assert v.verdict(doc(["win"] * 30, num=["loss"]), "k")["final"] == "기각: num"
    out = v.verdict(doc(["win"] * 30, one={"candInvented": 3, "curInvented": 0}), "k")
    assert out["final"] == "기각: invented"


def test_biased_aa_holds_candidate():
    out = v.verdict(doc(["win"] * 30, aa=["win"] * 12), "k")
    assert out["final"] == "보류: A/A 치우침"


def test_noninferiority_bound():
    assert v.cp_lower(0, 10) == 0.0
    assert abs(v.cp_lower(21, 30) - 0.535) < 0.01
    assert v.main_rule(["win"] * 12 + ["loss"] * 18)["noninf"] == "미달"


def test_no_speech_bootstrap_rejects_big_rise():
    calls = [["k", 0, 0, 0, 0, 0, 2, 4, 0, 0, "c%d" % i] for i in range(10)]
    assert v.verdict(doc(["win"] * 30, calls=calls), "k")["noSpeech"]["reject"]


def test_extract_layer_uses_task_pairs_and_x_aa():
    pairs = [["x:nomemo", "task", "win" if i < 14 else "loss", "c", "aOnly", 1.0, "t%d" % i] for i in range(30)]
    pairs += [["x:aa", "task", "win", "c", "differ", 1.0, "u%d" % i] for i in range(12)]
    out = v.verdict({"schema": "ieum.shadow.v1", "pairs": pairs, "tally": {}}, "x:nomemo")
    assert out["main"]["used"] == 30 and out["aa"]["decided"] == 12 and out["final"] == "보류: A/A 치우침"
    assert out["noSpeech"]["ratioUpper95"] is None
