// Node check of docs/review/score.js, run by test_review_score.py. Made-up lines only.
import { outcomeOf, aggregate, edits, numbers, norm, goldOf, marksOf, wilson, answerRate } from "../../docs/review/score.js";
import assert from "node:assert/strict";

assert.equal(edits("철근", "철근"), 0);
assert.equal(edits("kitten", "sitting"), 3);
assert.equal(edits("", "abc"), 3);
assert.equal(norm("네, 안녕하세요!"), "네안녕하세요");
assert.deepEqual(numbers("D13 이 톤, 1,200원"), ["13", "이", "1200"]);

const whole = { id: "c_1", kind: "whole", schema: "ieum.review.v2", pi: 0.05, call: { durationS: 120 },
  lines: ["철근 D13 이 톤 월요일에 넣어 드릴게요", "견적서는 금요일까지 보내 주세요", "단단 이엔씨 쪽에 물어볼게요", "음"],
  tasks: [{ itemId: "w1", title: "철근 2톤 납품", owner: "me", quote: "이 톤 월요일에" }, { itemId: "w2", title: "견적서", owner: "them", quote: "견적서는" },
          { itemId: "w3", title: "물어보기", owner: "me", quote: "물어볼게요" }] };
const ans = { lines: [{ status: "fixed", text: "철근 D13 십이 톤 월요일에 넣어 드릴게요" }, { status: "ok" }, { status: "ok" }, { status: "unclear" }],
  tasks: [{ status: "number" }, { status: "ok" }, { status: "notPromise" }], missed: ["도면 보내기"], names: ["단단 이엔씨", "없는회사"] };
const o = outcomeOf(whole, ans, 5);
assert.equal(o.random, true);
assert.equal(o.text.unclear, 1);
assert.equal(o.text.edits, 1); // "이" -> "십이": one insertion (spaces do not count)
// promise_eval's rules (v5.3 A6): "number" pairs but is a mismatch (fp and fn); "notPromise" is a false positive; a missed
// line is a miss. "2톤": the registered scorer's units have no 톤, so the title has no number and the gold gets one that matches none.
assert.deepEqual(o.commit, { eval: 2, tp: 1, fp: 2, fn: 2, numberMismatch: 1, unknownOwner: 0, both: 0, either: 1, dueSeen: 0, dueSame: 0, goldNumbers: 1 });
assert.deepEqual(o.names, { total: 2, hit: 1 });
assert.equal(o.text.numTotal, 2); assert.equal(o.text.numHit, 1); // 13 heard, 십이 not

const line = { id: "c_2", kind: "owner", call: { durationS: 600 }, lines: ["a", "b"], focus: 1, task: { itemId: "w9" } };
const lo = outcomeOf(line, { lines: [null, { status: "ok" }], task: { itemId: "w9", status: "owner" } }, 6);
assert.equal(lo.random, false); assert.equal(lo.flagHit, true);
assert.equal(outcomeOf(line, { lines: [null, { status: "ok" }], task: { status: "ok" } }, 7).flagHit, false);

const g = aggregate([o, lo], 9);
assert.equal(g.transcript.transcriptMinutes, 2);
assert.equal(g.commit.commitRecall, 0.3333); assert.equal(g.commit.commitPrecision, 0.3333);
assert.equal(g.commit.numberExact, 0); assert.equal(g.commit.commitCalls, 1);
assert.deepEqual(g.flags, { asked: 1, hit: 1, unsure: 0 });
// A v1 clip (v5.2, no pi) is counted apart and never in the estimates (12/8 review A1).
const v1o = outcomeOf({ ...whole, schema: undefined, pi: undefined }, ans, 5);
assert.equal(v1o.schema, "ieum.review.v1"); assert.equal(v1o.pi, null);
// Written with no numbers (12/8 review), so a gold-transcript.json counted from v1 answers does not stay in the mailbox.
assert.equal(aggregate([v1o], 9).transcript.cer, null); assert.equal(aggregate([v1o], 9).transcript.calls, 0);
assert.equal(aggregate([v1o], 9).commit.commitCalls, 0); assert.equal(aggregate([v1o], 9).commit.olderMeta, 1);
assert.equal(aggregate([v1o, o], 9).commit.commitCalls, 1); assert.equal(aggregate([v1o, o], 9).transcript.olderMeta, 1);
// Flagged lines never reach the scorecard numbers.
assert.equal(aggregate([lo], 9).transcript, null); assert.equal(aggregate([lo], 9).commit, null);
// Speech missing from the transcript counts as reference and as error; a non-number fault is not a number miss.
const o2 = outcomeOf(whole, { ...ans, unheard: "삼 층 먼저요", tasks: [{ status: "wrong" }, { status: "ok" }, { status: "ok" }] }, 8);
assert.equal(o2.text.unheard, 5); assert.equal(o2.text.edits, 6); assert.equal(o2.text.refChars, o.text.refChars + 5);
assert.equal(o2.text.numTotal, 3);
// "wrong" (content) pairs with nothing: the item is a false positive and its promise a miss.
assert.deepEqual([o2.commit.tp, o2.commit.fp, o2.commit.fn, o2.commit.either], [2, 1, 2, 0]);
// An owner mix-up does not pair (promise_eval similarity is 0 across owners): one false positive and one miss, not a hit.
const o3 = outcomeOf(whole, { ...ans, tasks: [{ status: "ok" }, { status: "owner" }, { status: "ok" }], missed: [] }, 8);
assert.deepEqual([o3.commit.tp, o3.commit.fp, o3.commit.fn], [2, 1, 1]);
// Answers from before the rule change are left out of the commitment numbers (their counts are not the scorer's).
const old = { ...o, commit: { tp: 2, fp: 1, fn: 1, numPromise: 1, numExact: 0 } };
// Written anyway with no calls (fails min_calls), so the mailbox never keeps numbers counted by the old rules.
assert.equal(aggregate([old], 9).commit.commitCalls, 0); assert.equal(aggregate([old], 9).commit.olderAnswers, 1); assert.equal(aggregate([old, o], 9).commit.olderAnswers, 1);

// ---- v5.3 bundle 6 -------------------------------------------------------------------------------------------------
// Meta v2: the outcome carries h, c, pi, sample, retest, stage1 false, per-line and per-task records; no text.
const v2 = { ...whole, schema: "ieum.review.v2", h: "h1", c: "c1", pi: 0.05, sample: "whole", retest: false,
  lineN: [true, false, false, false],
  tasks: [{ ...whole.tasks[0], due: "2026-12-10", flag: { tentative: true, guard: ["number"], fuzzy: false }, applied: true, line: 0 },
          { ...whole.tasks[1], due: null, flag: { tentative: false, guard: [], fuzzy: true }, applied: false, line: 1 }, { ...whole.tasks[2], line: -1 }] };
const ans2 = { ...ans, tasks: [{ status: "number", marks: ["number", "date"] }, { status: "date", marks: ["date"] }, { status: "ok", marks: ["ok"] }] };
const p = outcomeOf(v2, ans2, 10);
assert.equal(p.v, 2); assert.equal(p.schema, "ieum.review.v2"); assert.equal(p.h, "h1"); assert.equal(p.c, "c1"); assert.equal(p.pi, 0.05);
assert.equal(p.sample, "whole"); assert.equal(p.retest, false); assert.equal(p.stage1, false);
assert.deepEqual(p.lines, [{ st: "fixed", n: true, numOk: false }, { st: "ok", n: false, numOk: null }, { st: "ok", n: false, numOk: null },
  { st: "unclear", n: false, numOk: null }]);
assert.deepEqual(p.tasks[0], { marks: ["number", "date"], flag: { tentative: true, guard: ["number"], fuzzy: false }, applied: true, num: false, hasDue: true, line: 0 });
assert.deepEqual(p.tasks[1].marks, ["date"]); assert.equal(p.tasks[1].hasDue, false); assert.equal(p.tasks[2].applied, null);
// Nothing of the call's words reaches the outcome.
for (const l of v2.lines) assert.ok(!JSON.stringify(p).includes(l.slice(0, 4)), l);
for (const t of v2.tasks) assert.ok(!JSON.stringify(p).includes(t.title), t.title);
// Dates are judged now: an unmarked item keeps the app's date (right), a marked one gets one that matches none, also when
// the app had none; several marks all apply.
const g2 = goldOf(v2, ans2);
assert.equal(g2[0].due, "모름"); assert.deepEqual(g2[0].numbers.slice(-1), ["모름"]); assert.equal(g2[1].due, "모름");
assert.equal(goldOf(v2, { ...ans2, tasks: [{ status: "ok" }, { status: "ok" }, { status: "ok" }] })[0].due, "2026-12-10");
assert.equal(p.commit.dueSeen, 2); assert.equal(p.commit.dueSame, 0);
assert.deepEqual(marksOf({ status: "owner" }), ["owner"]); assert.deepEqual(marksOf(null), []);
// A v1 clip still gives an outcome (no hashes).
assert.equal(v1o.v, 2); assert.equal(v1o.h, null); assert.equal(v1o.pi, null); assert.equal(v1o.schema, "ieum.review.v1");
// A retest answer never reaches the numbers (it measures agreement only).
const rt = { ...p, retest: true };
assert.equal(aggregate([rt], 9).commit, null); assert.equal(aggregate([rt], 9).transcript, null);
assert.equal(aggregate([p, rt], 9).commit.commitCalls, 1); assert.equal(aggregate([p, rt], 9).transcript.calls, 1);
assert.deepEqual(aggregate([{ ...lo, retest: true }], 9).flags, { asked: 0, hit: 0, unsure: 0 });
// A flagged line judged with marks.
assert.equal(outcomeOf(line, { lines: [null, { status: "ok" }], task: { status: "date", marks: ["date"] } }, 7).flagHit, true);
assert.equal(outcomeOf(line, { lines: [null, { status: "ok" }], task: { status: "ok", marks: ["ok"] } }, 7).flagHit, false);
console.log("ok");

// ---- A3 (12/8 review) ------------------------------------------------------------------------------------------------
assert.deepEqual(wilson(0.8, 10), [0.4902, 0.9433]); assert.equal(wilson(null, 3), null); assert.equal(wilson(0.5, 0), null);
// An unheard line's letters are kept apart; the worst case counts them wrong.
assert.equal(o.text.unclearChars, 1); // "음"
assert.ok(aggregate([o], 9).transcript.cerWorst > aggregate([o], 9).transcript.cer);
// "판단할 수 없어요" keeps the call out of the commitment numbers, not the transcript ones; a flagged line judged so is no hit.
const un = outcomeOf(whole, { ...ans, tasks: [{ status: "unsure", marks: ["unsure"] }, { status: "ok" }, { status: "ok" }] }, 8);
assert.equal(un.unsure, 1);
const ug = aggregate([un, o], 9);
assert.equal(ug.commit.commitCalls, 1); assert.equal(ug.commit.unsureCalls, 1); assert.equal(ug.commit.olderAnswers, 0); assert.equal(ug.transcript.calls, 2);
assert.equal(outcomeOf(line, { lines: [null, { status: "ok" }], task: { status: "unsure", marks: ["unsure"] } }, 7).flagHit, false);
// Answered of those that went out, from the published ledger.
assert.deepEqual(answerRate({ items: [{ st: "answered" }, { st: "sent" }, { st: "expired", why: "noAnswer" }, { st: "expired", why: "textGone" }, { st: "queued" }, { st: "thinned" }] }),
  { out: 3, answered: 1, waiting: 1, rate: 0.3333 });
assert.equal(answerRate(null).rate, null);

