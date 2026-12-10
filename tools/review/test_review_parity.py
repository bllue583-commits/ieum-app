"""v5.3 A6 / roadmap N9: the review page's commitment numbers (docs/review/score.js) are the registered scorer's
(tools/eval/promise_eval.py). The same made-up calls go through both; every number must be the same. Made-up lines only."""
import importlib.util, json, os, pathlib, shutil, subprocess, unittest

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parent.parent


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


pe = load('promise_eval_parity', ROOT / 'tools' / 'eval' / 'promise_eval.py')

TEXTS = ["계약금 삼십만 원 송금", "계약금 30만원 송금", "샘플 다섯 개, 두 장", "3억 5천만 원 입금", "천이백 원", "1,200원",
         "이사 갈 때 사과", "내일 오전 10시 반", "5퍼센트 할인", "3층 2개 13호", "철근 2톤 납품", "Ｄ13 Abc_x!", "오 분 뒤 전화",
         "  공백   많은   제목 ", "", "십 년", "세 시에 두 번", "３만원", "٣개", "１,２００원 입금"]


def _fuzz(n=500, seed=5):
    """Seeded made-up strings from numerals, Unicode digits, units, spaces and marks: the hand-picked list missed
    non-ASCII digits once (review of N9), so the cheap broad sweep stays."""
    import random
    rnd = random.Random(seed)
    parts = list("0123456789") + list("０１２３٣٤") + list("영공일이삼사오육칠팔구십백천만억") + \
        ["원", "개", "명", "층", "호", "시", "분", "퍼센트", "프로", "%", "km", "톤", "다섯", "두", "세", "열"] + \
        [" ", " ", ",", ".", "!", "가", "나", "사과", "이사", "Ab", "_"]
    return ["".join(rnd.choice(parts) for _ in range(rnd.randint(1, 12))) for _ in range(n)]


TEXTS += _fuzz()
PAIRS = [("견적", "견적서 보내기"), ("계약금 30만원 송금", "계약금 삼십만 원 송금하기"), ("카탈로그 보내기", "카탈로그 발송"),
         ("도면 회신", "3층 도면 회신 드리기"), ("abcabcabc", "cabcab"), ("샘플 5개 발송", "샘플 50개 발송"),
         ("가" * 230 + "나다라" * 5, "가" * 240 + "나다"), ("", "무엇"), ("전혀 다른 말", "철근 입고 확인"),
         ("아아아아아아나", "아나아나아나아아")]
RATIOS = [1 / 32, 3 / 32, 5 / 32, 1 / 3, 2 / 3, 0.5, 1.0, 0.0, 7 / 64, 0.12345, 1 / 7, 99999 / 100000]

P = lambda who, what, numbers=(), due=None: {"who": who, "what": what, "numbers": list(numbers), "due": due}
LISTS = [
    {"gold": {"r_a": [P("me", "계약금 30만원 송금", ["30만원"], "2026-11-20"), P("them", "카탈로그 보내기")],
              "r_b": [P("them", "샘플 5개 발송", ["5개"])], "r_c": [P("me", "3층 도면 회신", ["3층"])]},
     "pred": {"r_a": [P("me", "계약금 삼십만 원 송금하기", ["삼십만 원"], "2026-11-20"), P("me", "카탈로그 보내기")],
              "r_b": [P("them", "샘플 50개 발송", ["50개"])], "r_x": [P("me", "다른 통화의 일")]}},
    {"gold": {"r_1": [P("me", "견적서 보내기", due="2026-12-01"), P("me", "견적 다시 보내기", due="2026-12-02"),
                      P("them", "시멘트 20포대 입고", ["20포대"])]},
     "pred": {"r_1": [P("me", "견적", due="2026-12-02"), P("me", "견적서 보내기", due="2026-12-01"), P("unknown", "시멘트 입고"),
                      P("them", "시멘트 20개 입고", ["20개"])]}},
    {"gold": {"r_e": []}, "pred": {"r_e": []}},
    {"gold": {"r_e": []}, "pred": {"r_e": [P("me", "약속 아님")]}},
    {"gold": {"r_n": [P("me", "30만원과 5개", ["30만원", "5개", "2층"])]}, "pred": {"r_n": [P("me", "30만원과 5개", ["삼십만 원", "6개"])]}},
]

T = lambda title, owner="me", quote="", **kw: {"itemId": None, "title": title, "owner": owner, "quote": quote, **kw}
# Meta v2 with one chance for every call: only such answers enter the estimates (12/8 review A1), and with equal chances
# the weighted numbers are promise_eval's own.
WHOLE = lambda cid, tasks, pi=0.05: {"id": cid, "kind": "whole", "schema": "ieum.review.v2", "pi": pi, "call": {"durationS": 60},
                                     "lines": ["음"], "tasks": tasks}
ANS = lambda statuses, missed=(): {"lines": [{"status": "ok"}], "tasks": [{"status": s} for s in statuses], "missed": list(missed)}
ANSWERS = [
    {"meta": WHOLE("c_1", [T("계약금 30만원 송금"), T("카탈로그 보내기", "them"), T("샘플 5개 발송", "them"), T("물어보기")]),
     "answer": ANS(["ok", "owner", "number", "notPromise"], ["도면 회신하기", "삼층 열쇠 두 개 맡기기"])},
    {"meta": WHOLE("c_2", [T("견적서 보내기"), T("견적"), T("시멘트 3억 5천만 원 결제", "unknown"), T("  ", "me")]),
     "answer": ANS(["ok", "wrong", "ok", "ok"])},
    {"meta": WHOLE("c_3", []), "answer": ANS([], ["다음 주 화요일 현장 방문"])},
    {"meta": WHOLE("c_4", [T("2층 10개 3층 5개 납품", due="2026-12-09"), T("계약서 보내기", "them", due="2026-12-10")]),
     "answer": ANS(["number", "ok"])},
    {"meta": WHOLE("c_5", [T("철근 2톤 납품"), T("견적서 보내기", "them")]), "answer": ANS(["owner", "owner"])},
    {"meta": WHOLE("c_6", [T("아무 일")]), "answer": ANS(["notPromise"])},
    # v5.3 bundle 6: dates are judged (meta v2 carries the app's due), and one item may carry several marks.
    {"meta": WHOLE("c_7", [T("자재 반입", due="2026-12-11"), T("계약서 3부 보내기", "them", due="2026-12-12"), T("현장 확인"),
                           T("도면 회신", due="2026-12-14")]),
     "answer": {"lines": [{"status": "ok"}], "tasks": [{"status": "date", "marks": ["date"]}, {"status": "number", "marks": ["number", "date"]},
                                                       {"status": "date", "marks": ["date"]}, {"status": "ok", "marks": ["ok"]}], "missed": []}},
]

STAMP = {"source", "tool", "atMs", "olderAnswers", "olderMeta", "effN", "weights", "unsureCalls", "recallCI", "precisionCI", "numberExactCI"}

# 12/8 review A2: chances that differ (whole calls drawn at 0.02..0.2, a thinned one, flagged lines at q(1-w)), a v1 clip
# and a retest. The same outcomes go through score.js aggregate and tools/review/hajek.py.
LINES2 = ["철근 D13 이 톤 월요일에 넣어 드릴게요", "견적서는 금요일까지 보내 주세요", "단단 이엔씨 쪽에 물어볼게요"]
W2 = lambda cid, pi, tasks, **kw: {**WHOLE(cid, tasks, pi), "lines": LINES2, "call": {"durationS": 90}, **kw}
A2 = lambda lines, statuses, missed=(), **kw: {"lines": lines, "tasks": [{"status": s} for s in statuses], "missed": list(missed), **kw}
WEIGHTED = [
    {"meta": W2("w_1", 0.02, [T("철근 2톤 납품"), T("견적서 보내기", "them")]),
     "answer": A2([{"status": "fixed", "text": "철근 D13 십이 톤 월요일에 넣어 드릴게요"}, {"status": "ok"}, {"status": "ok"}], ["number", "ok"],
                  ["도면 보내기"], names=["단단 이엔씨"])},
    {"meta": W2("w_2", 0.05, [T("물어보기")]),
     "answer": A2([{"status": "ok"}, {"status": "unclear"}, {"status": "ok"}], ["notPromise"], unheard="삼 층 먼저요", names=["없는회사"])},
    {"meta": W2("w_3", 0.2, [T("견적서 보내기", "them", due="2026-12-12"), T("자재 반입", due="2026-12-11")]),
     "answer": A2([{"status": "ok"}, {"status": "fixed", "text": "견적서는 목요일까지 보내 주세요"}, {"status": "ok"}],
                  ["ok", "date"], ["현장 방문 3시"])},
    {"meta": W2("w_4", 0.1 * 0.37, [T("계약금 30만원 송금")], pi0=0.1),  # a thinned whole call: pi times the kept share
     "answer": A2([{"status": "ok"}, {"status": "ok"}, {"status": "fixed", "text": "단단 이엔씨에 오늘 물어볼게요"}], ["owner"])},
    {"meta": {**W2("w_5", 0.05, [T("샘플 5개 발송", "them")]), "schema": "ieum.review.v1", "pi": None},  # v5.2: apart
     "answer": A2([{"status": "ok"}, {"status": "ok"}, {"status": "ok"}], ["ok"])},
    {"meta": {**W2("w_6", 0.2, [T("철근 2톤 납품")]), "retest": True},  # a retest: never in the numbers
     "answer": A2([{"status": "ok"}, {"status": "ok"}, {"status": "ok"}], ["wrong"])},
    # A3: "판단할 수 없어요" on one item: the call stays in the transcript numbers, out of the commitment numbers.
    {"meta": W2("w_7", 0.1, [T("견적서 보내기", "them"), T("자재 반입")]),
     "answer": {"lines": [{"status": "ok"}, {"status": "ok"}, {"status": "unclear"}],
                "tasks": [{"status": "unsure", "marks": ["unsure"]}, {"status": "ok", "marks": ["ok"]}], "missed": []}},
]


@unittest.skipIf(shutil.which("node") is None and not os.environ.get("CI"), "node not installed")
class ReviewParityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cases = {"texts": TEXTS, "pairs": PAIRS, "ratios": RATIOS, "lists": LISTS, "answers": ANSWERS, "weighted": WEIGHTED}
        out = subprocess.run(["node", str(HERE / "parity_check.mjs")], input=json.dumps(cases, ensure_ascii=False),
                             capture_output=True, text=True, timeout=60, encoding="utf-8")
        assert out.returncode == 0, out.stderr
        cls.js = json.loads(out.stdout)

    def test_normalize_numbers_similarity_rounding(self):
        self.assertEqual(self.js["norm"], [pe.norm(t) for t in TEXTS])
        self.assertEqual(self.js["numbersIn"], [pe.numbers_in(t) for t in TEXTS])
        self.assertEqual(self.js["partial"], [pe.partial(a, b) for a, b in PAIRS])  # floats, exactly
        self.assertEqual(self.js["r4"], [round(x, 4) for x in RATIOS])

    def test_evaluate_on_gold_and_pred_lists(self):
        for case, got in zip(LISTS, self.js["evaluate"]):
            self.assertEqual(got, pe.evaluate(case["gold"], case["pred"]), case)

    def test_page_answers_scored_as_promise_eval_scores_their_gold(self):
        gold = {a["meta"]["id"]: j["gold"] for a, j in zip(ANSWERS, self.js["answers"])}
        pred = {a["meta"]["id"]: j["pred"] for a, j in zip(ANSWERS, self.js["answers"])}
        for a, j in zip(ANSWERS, self.js["answers"]):
            cid = a["meta"]["id"]
            # PRED is what promise_eval --results reads from the same tasks (op create/update, title, owner, quote, due).
            analysis = {"tasks": [{**t, "op": "create"} for t in a["meta"]["tasks"]]}
            self.assertEqual(pred[cid], pe.from_analysis(analysis), cid)
            want = pe.evaluate({cid: gold[cid]}, {cid: pred[cid]})
            c = j["commit"]
            self.assertEqual((c["tp"], c["fp"], c["fn"], c["numberMismatch"], c["unknownOwner"], c["goldNumbers"]),
                             (want["tp"], want["fp"], want["fn"], want["numberMismatch"], want["unknownOwner"], want["commitNumbers"]), cid)
        want = pe.evaluate(gold, pred)
        got = {k: v for k, v in self.js["commit"].items() if k not in STAMP}
        self.assertEqual(got, want)
        # The fixed set exercises every path: hits, owner mix-ups, number mismatches, misses, unknown owners, dates.
        # c_7 adds 3 hits and 1 number mismatch (a date mark alone does not unpair, as in promise_eval).
        self.assertEqual((want["tp"], want["fp"], want["fn"], want["numberMismatch"], want["unknownOwner"]), (6, 10, 11, 3, 1))
        # Dates: c_4's two (unjudged, taken as right) and c_7's four, three of them marked wrong (one where the app gave
        # none). Before v5.3 the page copied the app's date into the gold and this was always 1.0.
        self.assertIsNotNone(want["numberExact"]); self.assertEqual(want["dueExact"], 0.5)


    def test_weighted_totals_are_the_same_in_python(self):
        hj = load('hajek_parity', HERE / 'hajek.py')
        got = self.js["weighted"]
        want = hj.aggregate(got["outcomes"])
        for part in ("transcript", "commit"):
            js = {k: got[part][k] for k in want[part]}
            self.assertEqual(js, want[part], part)
        # The chances differ, so the estimate is not the plain ratio; the v1 clip and the retest stay out.
        self.assertEqual((want["commit"]["commitCalls"], want["commit"]["olderMeta"], want["transcript"]["calls"]), (4, 1, 5))
        self.assertEqual(want["commit"]["unsureCalls"], 1)
        self.assertLess(want["transcript"]["effN"], 5)
        # A3: the worst case counts the unheard letters as wrong; the intervals hold the estimates.
        t = want["transcript"]
        self.assertGreater(t["cerWorst"], t["cer"])
        for key in ("cer", "numberAcc", "nameAcc"):
            lo, hi = t[key + "CI"]
            self.assertTrue(lo <= t[key] <= hi, key)
        lo, hi = want["commit"]["recallCI"]
        self.assertTrue(lo <= want["commit"]["commitRecall"] <= hi)
        plain = got["plain"]
        self.assertNotEqual(want["transcript"]["cer"], plain["cer"])
        self.assertNotEqual(want["commit"]["commitRecall"], plain["commitRecall"])
        # Plain counts (what was seen) stay whole numbers next to the weighted rates.
        self.assertTrue(all(isinstance(got["commit"][k], int) for k in ("tp", "fp", "fn")))

    def test_the_draw_chance_is_carried_not_weighted(self):
        hj = load('hajek_parity', HERE / 'hajek.py')
        outs = {o["id"]: o for o in self.js["weighted"]["outcomes"]}
        self.assertEqual(outs["w_4"]["pi0"], 0.1)
        self.assertEqual(hj.drawn_pi(outs["w_4"]), 0.1)
        self.assertTrue(all("pi0" in o for o in outs.values()))
        self.assertIsNone(hj.drawn_pi(outs["w_5"]))
        # The weights stay on pi: changing pi0 alone changes no estimate.
        bumped = [{**o, "pi0": 0.9} for o in outs.values()]
        self.assertEqual(hj.aggregate(bumped), hj.aggregate(list(outs.values())))

    def test_equal_chances_give_the_plain_numbers(self):
        hj = load('hajek_parity', HERE / 'hajek.py')
        outs = self.js["weighted"]["outcomes"]
        same = [{**o, "pi": 0.05} if o.get("pi") is not None else o for o in outs]
        self.assertEqual(hj.weights([o for o in same if hj.estimable(o)]), [1.0] * 5)
        # Wilson's interval, a known value: 8 of 10 -> [0.4902, 0.9433].
        self.assertEqual(hj.wilson(0.8, 10), [0.4902, 0.9433])
        self.assertIsNone(hj.wilson(0.5, 0))

    def test_v1_answers_never_enter_the_estimates(self):
        hj = load('hajek_parity', HERE / 'hajek.py')
        v1 = [{**o, "schema": "ieum.review.v1", "pi": None} for o in self.js["weighted"]["outcomes"]]
        got = hj.aggregate(v1)
        self.assertEqual((got["transcript"]["cer"], got["transcript"]["calls"], got["transcript"]["olderMeta"]), (None, 0, 6))
        self.assertEqual((got["commit"]["commitCalls"], got["commit"]["olderMeta"]), (0, 6))


if __name__ == "__main__":
    unittest.main()
