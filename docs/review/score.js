// 확인 요청: what one answer measures, and the scorecard numbers from all of them. Pure; no data in this file.
// Only randomly drawn whole calls ("whole") count toward status/gold-*.json: the flagged lines were chosen because the
// analysis or the recognizer was unsure, so they would make every number look worse than it is (selection bias). Flagged
// answers give the flag precision only (how often a flag found a real problem).

const MARKS = new Set([..." \t\r\n.,?!~'\"“”‘’…·-"]);
export function norm(s) { return [...(s || "")].filter(c => !MARKS.has(c) && !/\s/.test(c)).join(""); }

// Character edit distance (Levenshtein), on normalized text: Korean CER is usually reported without spaces, since
// spacing in spoken Korean is a writing convention, not something heard.
export function edits(a, b) {
  const x = [...a], y = [...b];
  if (!x.length) return y.length;
  if (!y.length) return x.length;
  let prev = Array.from({ length: y.length + 1 }, (_, j) => j);
  for (let i = 1; i <= x.length; i++) {
    const cur = [i];
    for (let j = 1; j <= y.length; j++)
      cur[j] = Math.min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (x[i - 1] === y[j - 1] ? 0 : 1));
    prev = cur;
  }
  return prev[y.length];
}

// Numbers as written or as Sino-Korean words before a unit ("2톤", "이 톤", "13층"). Approximate on purpose: the same
// rule on both sides, so a number counts as heard when the corrected line's number token appears in the phone's line.
const NUM = /[0-9]+(?:[.,][0-9]+)?|[일이삼사오육칠팔구십백천만]+(?=\s?(?:층|톤|개|장|대|원|시|분|일|호|동|미터|m|루베))/g;
export function numbers(s) { return ((s || "").match(NUM) || []).map(t => t.replace(/,/g, "")); }

function bagHits(ref, hyp) {
  const left = new Map();
  for (const t of hyp) left.set(t, (left.get(t) || 0) + 1);
  let hit = 0;
  for (const t of ref) { const n = left.get(t) || 0; if (n > 0) { hit++; left.set(t, n - 1); } }
  return hit;
}

const NUMBERISH = /[0-9]|[일이삼사오육칠팔구십백천만]\s?(?:층|톤|개|장|대|원|시|분|일|호|동|미터|m|루베)/;

/** The numbers one answer gives (no text). meta: the clip's JSON; answer: what the page writes to answers/<id>.json. */
export function outcomeOf(meta, answer, atMs) {
  // v6.1 shadow pairs and number checks: only the choice. The page never knows which side is the candidate (the phone does),
  // and these never feed the gold numbers or the flag precision.
  if (QUICK.has(meta.kind)) return { id: meta.id, kind: meta.kind, quick: true, choice: answer.choice ?? null, app: meta.app ?? null, atMs };
  const random = meta.kind === "whole";
  const out = { id: meta.id, random, kind: random ? "whole" : "line", app: meta.app ?? null, durationS: meta.call?.durationS ?? 0, atMs };
  const lines = meta.lines || [];
  const marks = answer.lines || [];
  let refChars = 0, ed = 0, numTotal = 0, numHit = 0, unclear = 0, fixed = 0;
  const hypAll = [];
  marks.forEach((m, i) => {
    if (!m || i >= lines.length) return;
    const hyp = lines[i];
    if (m.status === "unclear") { unclear++; return; }
    const ref = m.status === "fixed" ? (m.text || "") : hyp;
    if (m.status === "fixed") fixed++;
    const r = norm(ref), h = norm(hyp);
    refChars += [...r].length; ed += edits(r, h);
    const rn = numbers(ref), hn = numbers(hyp);
    numTotal += rn.length; numHit += bagHits(rn, hn);
    hypAll.push(h);
  });
  // Speech the recognizer left out entirely (review: otherwise deletions never count): every letter is both reference and error.
  const unheard = random ? [...norm(answer.unheard || "")].length : 0;
  refChars += unheard; ed += unheard;
  const un = random ? numbers(answer.unheard || "") : [];
  numTotal += un.length;
  out.text = { refChars, edits: ed, numTotal, numHit, fixed, unclear, unheard };
  if (random) {
    const names = (answer.names || []).map(norm).filter(n => n.length >= 2);
    const joined = hypAll.join("");
    out.names = { total: names.length, hit: names.filter(n => joined.includes(n)).length };
    const tasks = meta.tasks || [];
    const judged = answer.tasks || [];
    let tp = 0, fp = 0, numPromise = 0, numExact = 0;
    tasks.forEach((t, i) => {
      const st = judged[i]?.status;
      if (!st) return;
      if (st === "notPromise") { fp++; return; }
      tp++;
      if (NUMBERISH.test(`${t.title} ${t.quote}`)) { numPromise++; if (st !== "number") numExact++; }
    });
    const missed = (answer.missed || []).filter(s => (s || "").trim()).length;
    out.commit = { tp, fp, fn: missed, numPromise, numExact };
  } else {
    const st = answer.task?.status;
    out.flagHit = fixed > 0 || unclear > 0 || (!!st && st !== "ok");
  }
  return out;
}

export const QUICK = new Set(["quick", "quickNumber", "quickTask"]);
export const QUICK_CHOICES = { quick: ["left", "right", "both", "same", "cant"], quickNumber: ["ok", "wrong", "cant"],
  quickTask: ["left", "right", "both", "same", "cant"] };

const r4 = x => Math.round(x * 10000) / 10000;

/** status/gold-transcript.json and status/gold-commit.json (keys of tools/inbox/score.py item_gold) from the outcomes;
 * null for a file with nothing to show yet. flags: precision of the flagged lines (for the page, not the scorecard). */
export function aggregate(outcomes, nowMs) {
  const whole = outcomes.filter(o => o.random);
  const lines = outcomes.filter(o => !o.random && !o.quick);
  const sum = (arr, f) => arr.reduce((a, o) => a + (f(o) || 0), 0);
  let transcript = null, commit = null;
  const refChars = sum(whole, o => o.text?.refChars);
  if (whole.length && refChars > 0) {
    const nt = sum(whole, o => o.text?.numTotal), nh = sum(whole, o => o.text?.numHit);
    const mt = sum(whole, o => o.names?.total), mh = sum(whole, o => o.names?.hit);
    transcript = {
      cer: r4(sum(whole, o => o.text?.edits) / refChars),
      numberAcc: nt ? r4(nh / nt) : null,
      nameAcc: mt ? r4(mh / mt) : null,
      transcriptMinutes: Math.round(sum(whole, o => o.durationS) / 6) / 10,
      calls: whole.length, refChars, numbers: nt, names: mt,
      source: "review-random-whole", atMs: nowMs,
    };
  }
  if (whole.length) {
    const tp = sum(whole, o => o.commit?.tp), fp = sum(whole, o => o.commit?.fp), fn = sum(whole, o => o.commit?.fn);
    const np = sum(whole, o => o.commit?.numPromise), ne = sum(whole, o => o.commit?.numExact);
    commit = {
      commitRecall: tp + fn ? r4(tp / (tp + fn)) : null,
      commitPrecision: tp + fp ? r4(tp / (tp + fp)) : null,
      numberExact: np ? r4(ne / np) : null,
      commitCalls: whole.length, commitNumbers: np, tp, fp, fn,
      source: "review-random-whole", atMs: nowMs,
    };
  }
  const flags = { asked: lines.length, hit: lines.filter(o => o.flagHit).length };
  return { transcript, commit, flags };
}
