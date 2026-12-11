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

// ---- The registered promise scorer, tools/eval/promise_eval.py v2 (with ko_cer.normalize and difflib's ratio), ported
// line for line so the page reports the numbers that scorer would (v5.3 A6; tools/review/test_review_parity.py runs both
// on the same made-up calls). Change it only together with promise_eval.py: its rules are fixed with the gold set.
export const EVAL_VERSION = 2;
const THRESHOLD = 0.6;
const SINO = { 영: 0, 공: 0, 일: 1, 이: 2, 삼: 3, 사: 4, 오: 5, 육: 6, 륙: 6, 칠: 7, 팔: 8, 구: 9 };
const SMALL = { 십: 10, 백: 100, 천: 1000 };
const BIG = { 만: 10 ** 4, 억: 10 ** 8, 조: 10 ** 12 };
const NATIVE = { 한: 1, 두: 2, 세: 3, 네: 4, 다섯: 5, 여섯: 6, 일곱: 7, 여덟: 8, 아홉: 9, 열: 10 };
const NUMCH = "영공일이삼사오육륙칠팔구십백천만억조";
const KO_UNIT = "원|만|억|조|시|분|초|일|월|년|개|명|번|층|호|퍼센트|프로|%|km|kg|살|장|대|권|달|주|회|차";
// \p{Nd} with the u flag: Python's \d and int() take any Unicode decimal digit ("３만원", "٣개"), JS's \d only 0-9.
const TOK = `(?:\\p{Nd}[\\p{Nd},]*|[${NUMCH}])`;
const SPAN = new RegExp(`(?<![가-힣\\p{Nd}])${TOK}(?:\\s?${TOK})*(?=\\s*(?:${KO_UNIT}))`, "gu");
const NATIVE_RE = /(?<![가-힣])(다섯|여섯|일곱|여덟|아홉|한|두|세|네|열)\s*(?=(시|개|명|번|살|장|대|권|달|병|잔|통))/g;
const UNIT_AFTER = new RegExp(`\\s*(?:${KO_UNIT})+`, "y");

// Each Unicode decimal digit block is a run of ten starting at zero, so a digit's value is its place in its run, mod 10.
function asciiDigits(t) {
  return [...t].map(c => {
    let cp = c.codePointAt(0), k = 0;
    while (k < 60 && /\p{Nd}/u.test(String.fromCodePoint(cp - k - 1))) k++;
    return String(k % 10);
  }).join("");
}

function parseNum(span) {
  let total = 0, chunk = 0, num = null;
  for (const t of span.match(new RegExp(`\\p{Nd}[\\p{Nd},]*|[${NUMCH}]`, "gu")) || []) {
    if (/\p{Nd}/u.test(t[0])) num = parseInt(asciiDigits(t.replace(/,/g, "")), 10);
    else if (t in SINO) num = SINO[t];
    else if (t in SMALL) { chunk += (num === null ? 1 : num) * SMALL[t]; num = null; }
    else if (t in BIG) { total += ((chunk + (num || 0)) || 1) * BIG[t]; chunk = 0; num = null; }
  }
  return total + chunk + (num || 0);
}

/** ko_cer.normalize: spoken numbers to digits ("삼십만 원" = "30만원" -> "300000원"), no marks or spaces, lower case. */
export function koNorm(t) {
  t = (t || "").normalize("NFC");
  t = t.replace(SPAN, m => String(parseNum(m)));
  t = t.replace(NATIVE_RE, (_, w) => String(NATIVE[w]));
  t = t.replaceAll("퍼센트", "%").replaceAll("프로", "%");
  return t.replace(/[^\p{L}\p{N}_%]/gu, "").toLowerCase();
}

/** promise_eval.numbers_in: numbers with a unit in a title, as written ("철근 30만원 입금" -> ["30만원"]). */
export function numbersIn(text) {
  text = text || "";
  const out = [];
  for (const m of text.matchAll(SPAN)) {
    const end = m.index + m[0].length;
    UNIT_AFTER.lastIndex = end;
    const unit = UNIT_AFTER.exec(text);
    out.push(text.slice(m.index, unit ? UNIT_AFTER.lastIndex : end));
  }
  return out;
}

const numSet = p => new Set((p.numbers || []).map(koNorm).filter(Boolean));

// difflib.SequenceMatcher(None, a, b).ratio(), autojunk included (only bites when b has 200 letters or more).
function ratio(a, b) {
  a = [...a]; b = [...b];
  const b2j = new Map();
  b.forEach((c, j) => { if (!b2j.has(c)) b2j.set(c, []); b2j.get(c).push(j); });
  if (b.length >= 200) { const ntest = Math.floor(b.length / 100) + 1; for (const [c, js] of [...b2j]) if (js.length > ntest) b2j.delete(c); }
  const longest = (alo, ahi, blo, bhi) => {
    let bi = alo, bj = blo, k = 0, j2len = new Map();
    for (let i = alo; i < ahi; i++) {
      const next = new Map();
      for (const j of b2j.get(a[i]) || []) {
        if (j < blo) continue;
        if (j >= bhi) break;
        const n = (j2len.get(j - 1) || 0) + 1;
        next.set(j, n);
        if (n > k) { bi = i - n + 1; bj = j - n + 1; k = n; }
      }
      j2len = next;
    }
    while (bi > alo && bj > blo && a[bi - 1] === b[bj - 1]) { bi--; bj--; k++; }
    while (bi + k < ahi && bj + k < bhi && a[bi + k] === b[bj + k]) k++;
    return [bi, bj, k];
  };
  let matched = 0;
  const queue = [[0, a.length, 0, b.length]];
  while (queue.length) {
    const [alo, ahi, blo, bhi] = queue.pop();
    const [i, j, k] = longest(alo, ahi, blo, bhi);
    if (!k) continue;
    matched += k;
    if (alo < i && blo < j) queue.push([alo, i, blo, j]);
    if (i + k < ahi && j + k < bhi) queue.push([i + k, ahi, j + k, bhi]);
  }
  const n = a.length + b.length;
  return n ? 2 * matched / n : 1;
}

/** promise_eval.partial: the shorter text against its best window of the same length in the longer one (0..1). */
export function partial(a, b) {
  a = [...koNorm(a)]; b = [...koNorm(b)];
  if (!a.length || !b.length) return 0;
  const [s, l] = a.length <= b.length ? [a, b] : [b, a];
  let best = 0;
  for (let i = 0; i <= l.length - s.length; i++) {
    best = Math.max(best, ratio(s, l.slice(i, i + s.length)));
    if (best === 1) break;
  }
  return best;
}

export const similarity = (g, p) => (g.who ?? null) === (p.who ?? null) ? partial(g.what, p.what) : 0;

/** promise_eval.evaluate's loop body for one call: raw counts, summed over calls before any ratio. */
export function countCall(G, P) {
  const c = { tp: 0, fp: 0, fn: 0, numberMismatch: 0, unknownOwner: 0, both: 0, either: 0, dueSeen: 0, dueSame: 0,
    goldNumbers: G.reduce((a, g) => a + numSet(g).size, 0) };
  c.unknownOwner = P.filter(p => p.who !== "me" && p.who !== "them").length;
  const pairs = [];
  G.forEach((g, i) => P.forEach((p, j) => pairs.push([similarity(g, p), i, j])));
  pairs.sort((x, y) => y[0] - x[0] || x[1] - y[1] || x[2] - y[2]);
  const usedG = new Set(), usedP = new Set();
  for (const [s, i, j] of pairs) {
    if (s < THRESHOLD || usedG.has(i) || usedP.has(j)) continue;
    usedG.add(i); usedP.add(j);
    const gn = numSet(G[i]), pn = numSet(P[j]);
    const shared = [...gn].filter(x => pn.has(x)).length;
    if (gn.size) { c.both += shared; c.either += gn.size + pn.size - shared; }
    if (G[i].due) { c.dueSeen++; if (G[i].due === (P[j].due ?? null)) c.dueSame++; }
    if (shared === gn.size && shared === pn.size) c.tp++;
    else { c.numberMismatch++; c.fp++; c.fn++; }
  }
  c.fp += P.length - usedP.size; c.fn += G.length - usedG.size;
  return c;
}

// Python's round(x, 4) for x >= 0: the exact binary value, ties to even (Math.round would give 1/32 -> 0.0313, Python 0.0312).
export function r4(x) {
  const [ip, fp] = x.toFixed(100).split(".");
  let n = BigInt(ip + fp.slice(0, 4));
  const d = fp[4], rest = fp.slice(5);
  if (d > "5" || (d === "5" && (/[1-9]/.test(rest) || n % 2n === 1n))) n += 1n;
  return Number(n) / 10000;
}

/** promise_eval.evaluate's returned numbers from summed raw counts (calls = scored calls). */
export function finish(c, calls) {
  const precision = c.tp + c.fp ? c.tp / (c.tp + c.fp) : 0, recall = c.tp + c.fn ? c.tp / (c.tp + c.fn) : 0;
  return {
    commitRecall: r4(recall), commitPrecision: r4(precision), numberExact: c.either ? r4(c.both / c.either) : null,
    commitCalls: calls, commitNumbers: c.goldNumbers, tp: c.tp, fp: c.fp, fn: c.fn, numberMismatch: c.numberMismatch,
    unknownOwner: c.unknownOwner, dueExact: c.dueSeen ? r4(c.dueSame / c.dueSeen) : null,
    f1: precision + recall ? r4(2 * precision * recall / (precision + recall)) : 0,
  };
}

const COUNTS = ["tp", "fp", "fn", "numberMismatch", "unknownOwner", "both", "either", "dueSeen", "dueSame", "goldNumbers"];
function addCounts(list) {
  const s = Object.fromEntries(COUNTS.map(k => [k, 0]));
  for (const c of list) for (const k of COUNTS) s[k] += c[k] || 0;
  return s;
}

/** promise_eval.evaluate on {call id: [promise]} objects (calls with no pred entry left out as missingCalls). */
export function evaluate(gold, pred) {
  const ids = Object.keys(gold);
  const scored = ids.filter(id => id in pred);
  return { ...finish(addCounts(scored.map(id => countCall(gold[id], pred[id]))), scored.length),
    missingCalls: ids.length - scored.length, goldCalls: ids.length };
}

// ---- One whole-call answer as promise_eval's input. PRED = the app's check items as from_analysis reads them (meta.tasks
// are the analysis's create/update tasks). GOLD = what the person's answer says the promises are:
//   ok -> the item as it is; notPromise -> nothing; owner -> the item with the other owner (so, as in the scorer, it does
//   not pair: one false positive and one miss); number -> the item with a number that matches none (pairs, then counts as
//   numberMismatch; which number is wrong and the right one are only a free note, so one of the item's numbers is replaced
//   by one that matches none: numberExact counts one number neither shares);
//   wrong ("다른 게 틀려요": content) -> an empty text, which pairs with nothing; each missed line -> a promise of no known
//   owner (pairs with nothing: one miss).
//   date (v5.3 bundle 6, meta v2 carries the app's due): the gold's due becomes one that matches none, so dueExact counts it
//   wrong (also when the app gave no date and the person says there was one); not marked -> the app's date is taken as
//   right. Before v5.3 the gold copied the app's due unjudged, so dueExact was always 1.0.
// v5.3: a task may carry several marks (marks[]: number and date both wrong, say); each one applies. status alone (v1) is
// read as one mark.
const OTHER = { me: "them", them: "me" };
export const UNKNOWN_NUMBER = "모름"; // normalizes to itself; numbers_in never yields it (no digit or Sino-Korean numeral)
export const UNKNOWN_DUE = "모름"; // never a date the app writes (YYYY-MM-DD), so it equals no prediction's due
/** The marks of one task judgment: marks[] (v5.3) or the single status (v1). */
export function marksOf(j) {
  if (!j) return [];
  if (Array.isArray(j.marks) && j.marks.length) return j.marks;
  return j.status ? [j.status] : [];
}

export function predOf(meta) {
  return (meta.tasks || []).map(t => ({ who: String(t.owner || "unknown").toLowerCase(), what: String(t.title || "").trim(),
    evidence: String(t.quote || ""), numbers: numbersIn(String(t.title || "").trim()), due: t.due ?? null }))
    .filter(p => p.what);
}

export function goldOf(meta, answer) {
  const judged = answer.tasks || [];
  const gold = [];
  (meta.tasks || []).forEach((t, i) => {
    const what = String(t.title || "").trim();
    const marks = marksOf(judged[i]);
    if (!what || !marks.length || marks.includes("notPromise")) return;
    const p = predOf({ tasks: [t] })[0];
    const g = { who: p.who === "me" || p.who === "them" ? p.who : null, what: p.what, numbers: p.numbers, due: p.due };
    if (marks.includes("owner")) g.who = OTHER[p.who] ?? null;
    if (marks.includes("number")) g.numbers = [...p.numbers.slice(1), UNKNOWN_NUMBER];
    if (marks.includes("date")) g.due = UNKNOWN_DUE;
    if (marks.includes("wrong")) g.what = "";
    gold.push(g);
  });
  for (const m of answer.missed || []) if ((m || "").trim()) gold.push({ who: null, what: m.trim(), numbers: numbersIn(m.trim()), due: null });
  return gold;
}

/** The numbers one answer gives (no text). meta: the clip's JSON; answer: what the page writes to answers/<id>.json. */
export const OUTCOME_V = 2;
export function outcomeOf(meta, answer, atMs) {
  const random = meta.kind === "whole";
  const out = { id: meta.id, random, kind: random ? "whole" : "line", app: meta.app ?? null, durationS: meta.call?.durationS ?? 0, atMs };
  // v2 (design v5.3 A5, bundle 6): what lets the answer be counted again later under any definition. Numbers, codes and
  // hashes only. h/c/pi come from a v2 clip (null from a v1 clip); stage1 false: the person saw the app's answer first
  // (no "write first" step yet), so these answers are kept apart from later ones that have it.
  Object.assign(out, { v: OUTCOME_V, schema: meta.schema ?? "ieum.review.v1", h: meta.h ?? null, c: meta.c ?? null,
    pi: typeof meta.pi === "number" ? meta.pi : null,
    // 12/10: the chance at the draw, before thinning (clip meta pi0 since v5.3); kept for a later reading, not in the weights.
    pi0: typeof meta.pi0 === "number" ? meta.pi0 : null, sample: meta.sample ?? (random ? "whole" : "flag"), retest: meta.retest === true,
    stage1: false });
  const lines = meta.lines || [];
  const marks = answer.lines || [];
  let refChars = 0, ed = 0, numTotal = 0, numHit = 0, unclear = 0, fixed = 0, unclearChars = 0;
  const hypAll = [];
  marks.forEach((m, i) => {
    if (!m || i >= lines.length) return;
    const hyp = lines[i];
    // A3 (12/8 review): an unheard line is left out of the CER (no reference), which biases it low; its letters are kept
    // apart so the worst case (every one wrong) can be shown beside it.
    if (m.status === "unclear") { unclear++; unclearChars += [...norm(hyp)].length; return; }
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
  out.text = { refChars, edits: ed, numTotal, numHit, fixed, unclear, unheard, unclearChars };
  // Per line: its judgment, whether it has a number (the phone's mark, else the page's own rule), and whether the numbers
  // the person heard are the line's (null when unclear or no number).
  out.lines = lines.map((hyp, i) => {
    const m = marks[i];
    if (!m) return null;
    const n = Array.isArray(meta.lineN) ? meta.lineN[i] === true : numbers(hyp).length > 0;
    const ref = m.status === "fixed" ? (m.text || "") : hyp;
    const rn = numbers(ref);
    return { st: m.status, n, numOk: m.status === "unclear" || !rn.length ? null : bagHits(rn, numbers(hyp)) === rn.length };
  });
  // Per check item: the marks, what the phone had marked, applied or not, whether it has a number and a date, its line.
  const judgedTasks = random ? (answer.tasks || []) : (answer.task ? [answer.task] : []);
  const metaTasks = random ? (meta.tasks || []) : (meta.task ? [meta.task] : []);
  out.tasks = metaTasks.map((t, i) => ({ marks: marksOf(judgedTasks[i]), flag: t.flag ?? null, applied: t.applied ?? null,
    num: numbersIn(String(t.title || "")).length > 0, hasDue: !!t.due, line: typeof t.line === "number" ? t.line : null }));
  // A3: "판단할 수 없어요" on a check item. Such a call says nothing sure about its promises: it stays out of the commitment
  // numbers (counted as unsureCalls) instead of being read as right or wrong.
  out.unsure = judgedTasks.filter(j => marksOf(j).includes("unsure")).length;
  if (random) {
    const names = (answer.names || []).map(norm).filter(n => n.length >= 2);
    const joined = hypAll.join("");
    out.names = { total: names.length, hit: names.filter(n => joined.includes(n)).length };
    // Raw counts of the registered scorer on this call (no text): aggregate sums them over calls, as promise_eval does.
    out.commit = { eval: EVAL_VERSION, ...countCall(goldOf(meta, answer), predOf(meta)) };
  } else {
    const tm = marksOf(answer.task);
    out.flagHit = fixed > 0 || unclear > 0 || (tm.length > 0 && !(tm.length === 1 && (tm[0] === "ok" || tm[0] === "unsure")));
  }
  return out;
}

/** Whether an answer can enter the estimates (12/8 review A1): only a v2 clip says with what chance it was drawn. A v1
 * clip (v5.2's "random 20%") or one without pi is counted apart (olderMeta) and never weighs in. */
export const ESTIMABLE = o => o.random && !o.retest && o.schema === "ieum.review.v2" && typeof o.pi === "number" && o.pi > 0 && o.pi <= 1;

/** Hájek weights (12/8 review A2): 1/pi, scaled by the smallest pi so that equal chances give weight exactly 1 and the
 * numbers stay those of the plain sums. A ratio of weighted sums: Σ(x/π)/Σ(y/π). tools/review/hajek.py is the same in
 * Python (test_review_parity.py runs both on chances that differ). */
export function weightsOf(list) {
  const lo = Math.min(...list.map(o => o.pi));
  return list.map(o => lo / o.pi);
}
const wsum = (list, w, f) => list.reduce((a, o, i) => a + w[i] * (f(o) || 0), 0);
const wratio = (a, b) => b ? r4(a / b) : null;
/** Wilson's 95 % interval for a share [p] seen on [n] units; null when n is 0. Here n is the calls' Kish size (A3): each
 * call is one unit, because the letters or promises of one call go together (counting them one by one would make the
 * interval far too narrow). */
export const Z95 = 1.96;
export function wilson(p, n) {
  if (p == null || !(n > 0)) return null;
  const z2 = Z95 * Z95, d = 1 + z2 / n;
  const c = (p + z2 / (2 * n)) / d, h = Z95 * Math.sqrt(p * (1 - p) / n + z2 / (4 * n * n)) / d;
  return [r4(Math.max(0, c - h)), r4(Math.min(1, c + h))];
}
/** Kish's size of the calls that have something in [f] (a denominator), with their weights. */
function kishOf(list, w, f) {
  const ws = w.filter((_, i) => (f(list[i]) || 0) > 0);
  return ws.length ? kish(ws) : 0;
}

/** Kish's effective sample size, (Σw)²/Σw²: how many equal-chance calls the weighted ones are worth. */
export function kish(w) {
  const s = w.reduce((a, x) => a + x, 0), s2 = w.reduce((a, x) => a + x * x, 0);
  return s2 ? r4(s * s / s2) : 0;
}

/** status/gold-transcript.json and status/gold-commit.json (keys of tools/inbox/score.py item_gold) from the outcomes;
 * null for a file with nothing to show yet. flags: precision of the flagged lines (for the page, not the scorecard). */
export function aggregate(outcomes, nowMs) {
  // A retest answer (the same item asked again, v5.9) measures the reviewer's agreement only: never twice in the numbers.
  const allWhole = outcomes.filter(o => o.random && !o.retest);
  const whole = allWhole.filter(ESTIMABLE);
  const olderMeta = allWhole.length - whole.length;
  const lines = outcomes.filter(o => !o.random && !o.retest);
  const sum = (arr, f) => arr.reduce((a, o) => a + (f(o) || 0), 0);
  let transcript = null, commit = null;
  const w = weightsOf(whole);
  const refChars = sum(whole, o => o.text?.refChars);
  if (whole.length && refChars > 0) {
    const nt = sum(whole, o => o.text?.numTotal), mt = sum(whole, o => o.names?.total);
    const cer = wratio(wsum(whole, w, o => o.text?.edits), wsum(whole, w, o => o.text?.refChars));
    const numberAcc = wratio(wsum(whole, w, o => o.text?.numHit), wsum(whole, w, o => o.text?.numTotal));
    const nameAcc = wratio(wsum(whole, w, o => o.names?.hit), wsum(whole, w, o => o.names?.total));
    transcript = {
      cer,
      numberAcc, nameAcc,
      // A3: every unheard letter taken as wrong (the worst case), and 95 % intervals on the calls' Kish size.
      cerWorst: wratio(wsum(whole, w, o => (o.text?.edits || 0) + (o.text?.unclearChars || 0)),
        wsum(whole, w, o => (o.text?.refChars || 0) + (o.text?.unclearChars || 0))),
      cerCI: wilson(cer, kishOf(whole, w, o => o.text?.refChars)),
      numberAccCI: wilson(numberAcc, kishOf(whole, w, o => o.text?.numTotal)),
      nameAccCI: wilson(nameAcc, kishOf(whole, w, o => o.names?.total)),
      unclearChars: sum(whole, o => o.text?.unclearChars),
      transcriptMinutes: Math.round(sum(whole, o => o.durationS) / 6) / 10,
      calls: whole.length, refChars, numbers: nt, names: mt, effN: kish(w), olderMeta,
      source: "review-random-whole", weights: "hajek", atMs: nowMs,
    };
  } else if (allWhole.length) {
    // Whole answers but none to estimate from (all v1, 12/8 review): the file is still written with no numbers, so the
    // mailbox never keeps one counted from v1 answers and the scorecard says "cer 없음".
    transcript = { cer: null, numberAcc: null, nameAcc: null, transcriptMinutes: 0, calls: 0, refChars: 0, numbers: 0, names: 0,
      effN: 0, olderMeta, source: "review-random-whole", weights: "hajek", atMs: nowMs };
  }
  // Only answers counted by the registered scorer's rules: an older answer (before v5.3 A6) counted an owner mix-up as
  // right and its numbers per promise, and has no text left to count again; mixing the two would give neither number.
  const scoredAt = whole.map((o, i) => [o, w[i]]).filter(([o]) => o.commit?.eval === EVAL_VERSION && !(o.unsure > 0));
  const unsureCalls = whole.filter(o => o.commit?.eval === EVAL_VERSION && o.unsure > 0).length;
  const scored = scoredAt.map(([o]) => o), sw = scoredAt.map(([, x]) => x);
  // Written even when no answer can be counted (then commitCalls 0, which fails min_calls): otherwise the mailbox would
  // keep a status/gold-commit.json counted by the old rules and the scorecard would grade it.
  if (allWhole.length) {
    // The scorer's own counts per call, summed with weights; the rates are promise_eval's on those sums. tp/fp/fn and
    // the rest stay the plain counts (what was seen), the rates are the estimate.
    const W = Object.fromEntries(COUNTS.map(k => [k, wsum(scored, sw, o => o.commit[k])]));
    const plain = finish(addCounts(scored.map(o => o.commit)), scored.length);
    const rated = finish(W, scored.length);
    commit = {
      ...plain,
      commitRecall: rated.commitRecall, commitPrecision: rated.commitPrecision, numberExact: rated.numberExact,
      dueExact: rated.dueExact, f1: rated.f1,
      recallCI: wilson(rated.commitRecall, kishOf(scored, sw, o => o.commit.tp + o.commit.fn)),
      precisionCI: wilson(rated.commitPrecision, kishOf(scored, sw, o => o.commit.tp + o.commit.fp)),
      numberExactCI: wilson(rated.numberExact, kishOf(scored, sw, o => o.commit.either)),
      missingCalls: 0, goldCalls: scored.length, olderAnswers: whole.length - scored.length - unsureCalls, unsureCalls, olderMeta, effN: kish(sw),
      source: "review-random-whole", weights: "hajek", tool: `promise_eval v${EVAL_VERSION} (score.js)`, atMs: nowMs,
    };
  }
  const flags = { asked: lines.length, hit: lines.filter(o => o.flagHit).length, unsure: lines.filter(o => o.unsure > 0).length };
  return { transcript, commit, flags };
}

/** A3: of the requests that went out, how many got an answer, from the phone's published ledger (status/review-ledger.json,
 * hashes and states only). Out = sent and still waiting, answered, or taken down unanswered (noAnswer, off). */
export function answerRate(ledger) {
  const items = (ledger && ledger.items) || [];
  const out = items.filter(e => e.st === "sent" || e.st === "answered" || (e.st === "expired" && (e.why === "noAnswer" || e.why === "off")));
  const answered = out.filter(e => e.st === "answered").length;
  return { out: out.length, answered, waiting: out.filter(e => e.st === "sent").length, rate: out.length ? r4(answered / out.length) : null };
}
