// Node check of docs/review/score.js, run by test_review_score.py. Made-up lines only.
import { outcomeOf, aggregate, edits, numbers, norm } from "../../docs/review/score.js";
import assert from "node:assert/strict";

assert.equal(edits("철근", "철근"), 0);
assert.equal(edits("kitten", "sitting"), 3);
assert.equal(edits("", "abc"), 3);
assert.equal(norm("네, 안녕하세요!"), "네안녕하세요");
assert.deepEqual(numbers("D13 이 톤, 1,200원"), ["13", "이", "1200"]);

const whole = { id: "c_1", kind: "whole", call: { durationS: 120 },
  lines: ["철근 D13 이 톤 월요일에 넣어 드릴게요", "견적서는 금요일까지 보내 주세요", "단단 이엔씨 쪽에 물어볼게요", "음"],
  tasks: [{ itemId: "w1", title: "철근 2톤 납품", owner: "me", quote: "이 톤 월요일에" }, { itemId: "w2", title: "견적서", owner: "them", quote: "견적서는" },
          { itemId: "w3", title: "물어보기", owner: "me", quote: "물어볼게요" }] };
const ans = { lines: [{ status: "fixed", text: "철근 D13 십이 톤 월요일에 넣어 드릴게요" }, { status: "ok" }, { status: "ok" }, { status: "unclear" }],
  tasks: [{ status: "number" }, { status: "ok" }, { status: "notPromise" }], missed: ["도면 보내기"], names: ["단단 이엔씨", "없는회사"] };
const o = outcomeOf(whole, ans, 5);
assert.equal(o.random, true);
assert.equal(o.text.unclear, 1);
assert.equal(o.text.edits, 1); // "이" -> "십이": one insertion (spaces do not count)
assert.deepEqual(o.commit, { tp: 2, fp: 1, fn: 1, numPromise: 1, numExact: 0 });
assert.deepEqual(o.names, { total: 2, hit: 1 });
assert.equal(o.text.numTotal, 2); assert.equal(o.text.numHit, 1); // 13 heard, 십이 not

const line = { id: "c_2", kind: "owner", call: { durationS: 600 }, lines: ["a", "b"], focus: 1, task: { itemId: "w9" } };
const lo = outcomeOf(line, { lines: [null, { status: "ok" }], task: { itemId: "w9", status: "owner" } }, 6);
assert.equal(lo.random, false); assert.equal(lo.flagHit, true);
assert.equal(outcomeOf(line, { lines: [null, { status: "ok" }], task: { status: "ok" } }, 7).flagHit, false);

const g = aggregate([o, lo], 9);
assert.equal(g.transcript.transcriptMinutes, 2);
assert.equal(g.commit.commitRecall, 0.6667); assert.equal(g.commit.commitPrecision, 0.6667);
assert.equal(g.commit.numberExact, 0); assert.equal(g.commit.commitCalls, 1);
assert.deepEqual(g.flags, { asked: 1, hit: 1 });
// Flagged lines never reach the scorecard numbers.
assert.equal(aggregate([lo], 9).transcript, null); assert.equal(aggregate([lo], 9).commit, null);
// Speech missing from the transcript counts as reference and as error; a non-number fault is not a number miss.
const o2 = outcomeOf(whole, { ...ans, unheard: "삼 층 먼저요", tasks: [{ status: "wrong" }, { status: "ok" }, { status: "ok" }] }, 8);
assert.equal(o2.text.unheard, 5); assert.equal(o2.text.edits, 6); assert.equal(o2.text.refChars, o.text.refChars + 5);
assert.equal(o2.text.numTotal, 3); assert.equal(o2.commit.numExact, 1);
// v6.1 shadow pairs and number checks: the choice only, never in the gold numbers nor the flag precision.
const q = outcomeOf({ id: "c_3", kind: "quick", quick: { left: "a", right: "b" } }, { choice: "left", lines: [{ status: "fixed", text: "x" }] }, 10);
assert.deepEqual(q, { id: "c_3", kind: "quick", quick: true, choice: "left", app: null, atMs: 10 });
const qn = outcomeOf({ id: "c_4", kind: "quickNumber", lines: ["3천"] }, { choice: "wrong" }, 11);
assert.equal(qn.quick, true); assert.equal(qn.choice, "wrong");
const qt = outcomeOf({ id: "c_5", kind: "quickTask", quick: { left: "a", right: "" } }, { choice: "right" }, 12);
assert.equal(qt.quick, true); assert.equal(qt.choice, "right");
assert.deepEqual(aggregate([o, lo, q, qn], 9).flags, { asked: 1, hit: 1 });
assert.equal(aggregate([q, qn], 9).transcript, null);
console.log("ok");
