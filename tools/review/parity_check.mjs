// Runs docs/review/score.js's port of the registered promise scorer on the cases given on stdin and prints what it
// computes, for test_review_parity.py to compare with tools/eval/promise_eval.py (v5.3 A6, roadmap N9). Made-up lines only.
import { readFileSync } from "node:fs";
import { koNorm, numbersIn, partial, r4, evaluate, predOf, goldOf, outcomeOf, aggregate } from "../../docs/review/score.js";

const c = JSON.parse(readFileSync(0, "utf-8"));
const answers = c.answers.map(({ meta, answer }) => ({ gold: goldOf(meta, answer), pred: predOf(meta), outcome: outcomeOf(meta, answer, 1) }));
const { transcript, ...agg } = aggregate(answers.map(a => a.outcome), 1);
process.stdout.write(JSON.stringify({
  norm: c.texts.map(koNorm),
  numbersIn: c.texts.map(numbersIn),
  partial: c.pairs.map(([a, b]) => partial(a, b)),
  r4: c.ratios.map(r4),
  evaluate: c.lists.map(({ gold, pred }) => evaluate(gold, pred)),
  answers: answers.map(({ gold, pred, outcome }) => ({ gold, pred, commit: outcome.commit })),
  commit: agg.commit,
}));
