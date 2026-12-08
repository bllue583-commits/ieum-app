// 확인 요청 page logic. See index.html for what this page may touch (GitHub API only) and crypto.js for the clip format.
import { newKeyPair, publicKeyB64, openSealed, unpack, fingerprint, keyState, KEY_NONE, KEY_REGISTERED, KEY_UNREGISTERED, KEY_OLD } from "./crypto.js";
import { REGISTERED } from "./registered.js";
import { outcomeOf, aggregate, answerRate } from "./score.js";

const REPO = "bllue583-commits/ieum-inbox";
const BRANCH = "review";
const API = "https://api.github.com";
const OUTCOMES = "review/outcomes.json";
const $ = id => document.getElementById(id);

// ---- storage: the key pair in IndexedDB (a CryptoKey survives structured clone, still not extractable); the token in
// localStorage. Both wrapped: a blocked store means setup again, never a broken page.
function db() {
  return new Promise((ok, no) => {
    const r = indexedDB.open("ieum-review", 1);
    r.onupgradeneeded = () => r.result.createObjectStore("k");
    r.onsuccess = () => ok(r.result); r.onerror = () => no(r.error);
  });
}
async function idb(mode, f) {
  const d = await db();
  return new Promise((ok, no) => { const t = d.transaction("k", mode); const req = f(t.objectStore("k"));
    t.oncomplete = () => ok(req?.result); t.onerror = () => no(t.error); });
}
const loadKeys = () => idb("readonly", s => s.get("pair")).catch(() => null);
// add, not put: a key this browser already has is never overwritten (the request fails instead).
const saveKeys = pair => idb("readwrite", s => s.add(pair, "pair"));
// When this browser's key was made (12/7; keys made before have none). The key itself is only ever read as "pair".
const loadCreated = () => idb("readonly", s => s.get("created")).catch(() => null);
const saveCreated = ms => idb("readwrite", s => s.put(ms, "created"));

// ---- where the page runs (12/7: the reviewer answers on an iPhone, from the home-screen app only)
const IOS = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === "MacIntel" && navigator.maxTouchPoints > 1);
const STANDALONE = navigator.standalone === true || !!window.matchMedia?.("(display-mode: standalone)").matches;
const IOS_TAB = IOS && !STANDALONE;
const IOS_APP = IOS && STANDALONE;
// In the iPhone home-screen app the words say "this app", not "this browser" (12/7 review of the iPhone flow).
const W = t => IOS_APP ? t.replaceAll("이 브라우저", "이 앱") : t;
function appWords() {
  if (!IOS_APP) return;
  const walk = document.createTreeWalker($("setup"), NodeFilter.SHOW_TEXT);
  for (let n; (n = walk.nextNode());) if (n.nodeValue.includes("이 브라우저")) n.nodeValue = W(n.nodeValue);
  $("keyLine").textContent = W($("keyLine").textContent);
  $("makeKey").textContent = "이 아이폰에 키 만들기";
  $("otherPlace").hidden = true;
  $("keepNote").textContent = "개인 키는 이 앱 안에만 있고 꺼낼 수 없어요.";
}
const getToken = () => { try { return localStorage.getItem("ieum-review-token") || ""; } catch { return ""; } };
const setToken = t => { try { t ? localStorage.setItem("ieum-review-token", t) : localStorage.removeItem("ieum-review-token"); } catch {} };

// ---- GitHub contents API
async function gh(path, opts = {}) {
  const r = await fetch(API + path, { ...opts, headers: { Authorization: `Bearer ${getToken()}`, "X-GitHub-Api-Version": "2022-11-28",
    Accept: "application/vnd.github+json", ...(opts.headers || {}) } });
  if (!r.ok && r.status !== 404) throw new Error(`GitHub ${r.status}`);
  return r;
}
const b64 = bytes => { let s = ""; for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode(...bytes.subarray(i, i + 0x8000)); return btoa(s); };
const utf8b64 = text => b64(new TextEncoder().encode(text));
const fromB64 = s => new TextDecoder().decode(Uint8Array.from(atob(s.replace(/\n/g, "")), c => c.charCodeAt(0)));

async function listClips() {
  const r = await gh(`/repos/${REPO}/contents/clips?ref=${BRANCH}`);
  if (r.status === 404) return []; // no branch or no clips: nothing waits
  return (await r.json()).filter(f => f.type === "file" && f.name.endsWith(".bin")).map(f => ({ name: f.name, sha: f.sha }));
}
async function rawClip(name) {
  const r = await gh(`/repos/${REPO}/contents/clips/${name}?ref=${BRANCH}`, { headers: { Accept: "application/vnd.github.raw" } });
  if (r.status === 404) return null;
  return r.arrayBuffer();
}
async function readJson(path, ref) {
  const r = await gh(`/repos/${REPO}/contents/${path}${ref ? `?ref=${ref}` : ""}`);
  if (r.status === 404) return { sha: null, data: null };
  const j = await r.json();
  return { sha: j.sha, data: JSON.parse(fromB64(j.content)) };
}
async function putJson(path, data, sha, message, branch) {
  const body = { message, content: utf8b64(JSON.stringify(data, null, 1) + "\n") };
  if (sha) body.sha = sha; if (branch) body.branch = branch;
  const r = await fetch(`${API}/repos/${REPO}/contents/${path}`, { method: "PUT", body: JSON.stringify(body),
    headers: { Authorization: `Bearer ${getToken()}`, Accept: "application/vnd.github+json", "X-GitHub-Api-Version": "2022-11-28" } });
  if (!r.ok) { const e = new Error(`GitHub ${r.status}`); e.status = r.status; throw e; }
}
async function deleteFile(path, sha, branch) {
  await gh(`/repos/${REPO}/contents/${path}`, { method: "DELETE", body: JSON.stringify({ message: "확인 끝: 녹음 지움", sha, branch }) });
}
// Read, change, write; again when someone else wrote in between (409/422 on a stale sha).
async function updateJson(path, change, message) {
  for (let i = 0; i < 4; i++) {
    const { sha, data } = await readJson(path);
    try { await putJson(path, change(data), sha, message); return; }
    catch (e) { if (e.status !== 409 && e.status !== 422) throw e; }
  }
  throw new Error("동시에 고쳐져서 저장하지 못했어요");
}

// ---- view
const OWNER = { me: "우리가 할 일", them: "상대가 할 일" };
const LINE_CHOICES = [["ok", "맞아요"], ["fixed", "고쳐 적기"], ["unclear", "잘 안 들려요"]];
// v5.3 (design A3, bundle 6): a date can be judged (meta v2 shows it), and the faults can be picked together (number and date
// both wrong is not lost). "맞아요" and "약속이 아니에요" stand alone.
const TASK_CHOICES = [["ok", "맞아요"], ["number", "숫자가 틀려요"], ["date", "날짜가 틀려요"], ["owner", "맡는 쪽이 반대"], ["notPromise", "약속이 아니에요"], ["wrong", "다른 게 틀려요"],
  ["unsure", "판단할 수 없어요"]];
// A3 (12/8 review): "판단할 수 없어요" stands alone too; the phone does nothing with it, the numbers leave that call's
// promises out.
const ALONE = new Set(["ok", "notPromise", "unsure"]);
// The one status older readers (the phone's Review.effects) act on: the strongest mark.
const PRIMARY = ["notPromise", "owner", "number", "date", "wrong", "ok", "unsure"];
const primaryOf = marks => PRIMARY.find(m => marks.includes(m)) || null;

function el(tag, attrs = {}, ...kids) {
  const e = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs)) k === "text" ? (e.textContent = v) : e.setAttribute(k, v);
  for (const k of kids) if (k) e.append(k);
  return e;
}
function choiceGroup(choices, onPick, withText) {
  const box = el("div");
  const row = el("div", { class: "choices", role: "group" });
  const fix = withText ? el("textarea", { class: "fix", hidden: "" }) : null;
  const state = { status: null, get text() { return fix ? fix.value.trim() : ""; } };
  for (const [code, label] of choices) {
    const b = el("button", { type: "button", "aria-pressed": "false", text: label });
    b.onclick = () => {
      state.status = code;
      for (const o of row.children) o.setAttribute("aria-pressed", String(o === b));
      if (fix) fix.hidden = !withText.includes(code);
      onPick();
    };
    row.append(b);
  }
  box.append(row); if (fix) box.append(fix);
  return { box, state, fix };
}

// Several marks at once (a check item); ALONE ones clear the others.
function marksGroup(choices, onPick, withText) {
  const box = el("div");
  const row = el("div", { class: "choices", role: "group" });
  const fix = el("textarea", { class: "fix", hidden: "" });
  const picked = new Set();
  const state = { get marks() { return PRIMARY.filter(m => picked.has(m)); }, get status() { return primaryOf(this.marks); },
    get text() { return fix.value.trim(); } };
  const buttons = [];
  for (const [code, label] of choices) {
    const b = el("button", { type: "button", "aria-pressed": "false", text: label });
    b.onclick = () => {
      if (picked.has(code)) picked.delete(code);
      else { if (ALONE.has(code)) picked.clear(); else for (const a of ALONE) picked.delete(a); picked.add(code); }
      for (const [c, x] of buttons) x.setAttribute("aria-pressed", String(picked.has(c)));
      fix.hidden = ![...picked].some(m => withText.includes(m));
      onPick();
    };
    buttons.push([code, b]); row.append(b);
  }
  box.append(row, fix);
  return { box, state, fix };
}

let queue = [], current = null, keys = null;

function show(id) { for (const s of ["setup", "work", "done"]) $(s).hidden = s !== id; }

async function render(item) {
  const { meta, wav } = item;
  const whole = meta.kind === "whole";
  $("itemHead").textContent = whole ? "통화 전체" : "이 부분";
  $("head").textContent = `확인할 것 ${queue.length + 1}건`;
  $("itemWhen").textContent = `${meta.call?.at || ""} · ${meta.call?.who || ""} · ${Math.round((meta.call?.durationS || 0))}초`;
  if ($("player").src) URL.revokeObjectURL($("player").src);
  $("player").src = URL.createObjectURL(new Blob([wav], { type: "audio/wav" }));
  $("clipNote").textContent = meta.clip?.silenceRemoved ? "말 없는 부분을 빼고 이어 붙인 녹음이에요." : "";
  const lines = $("lines"); lines.replaceChildren();
  const tasks = $("tasks"); tasks.replaceChildren();
  const ui = { lines: [], task: null, tasks: [] };
  (meta.lines || []).forEach((text, i) => {
    const asked = whole || i === meta.focus;
    const row = el("div", { class: `line ${asked ? (whole ? "" : "focus") : "ctx"}` }, el("div", { class: "said", text }));
    if (asked) {
      const g = choiceGroup(LINE_CHOICES, check, ["fixed"]);
      g.fix.value = text;
      row.append(g.box); ui.lines[i] = g.state;
    }
    lines.append(row);
  });
  const taskBox = t => {
    const box = el("div", { class: "task" }, el("div", { class: "who", text: OWNER[t.owner] || "누가 할지 모름" }),
      el("div", { text: t.title }), "due" in t ? el("div", { class: "sub", text: t.due ? `기한: ${t.due}` : "기한: 없음" }) : null,
      t.quote ? el("div", { class: "quote", text: `“${t.quote}”` }) : null);
    const g = marksGroup(TASK_CHOICES, check, ["number", "date", "owner", "wrong"]);
    g.fix.placeholder = "맞는 내용 (예: 2톤이 아니라 12톤, 10일이 아니라 11일)";
    box.append(g.box); tasks.append(box);
    return { state: g.state, itemId: t.itemId };
  };
  if (meta.task) ui.task = taskBox(meta.task);
  if (whole) for (const t of meta.tasks || []) ui.tasks.push(taskBox(t));
  if (whole && !(meta.tasks || []).length) tasks.append(el("p", { class: "sub", text: "이 통화에서 앱이 찾은 약속은 없어요." }));
  $("wholeExtra").hidden = !whole;
  $("missed").value = ""; $("names").value = ""; $("unheard").value = "";
  $("workErr").textContent = "";
  current = { ...item, ui };
  check();
  show("work");
}

function check() {
  if (!current) return;
  const { ui } = current;
  const all = [...ui.lines.filter(Boolean), ...(ui.task ? [ui.task.state] : []), ...ui.tasks.map(t => t.state)];
  const left = all.filter(s => !s.status).length;
  $("send").disabled = left > 0;
  $("left").textContent = left ? `판정할 것 ${left}개 남았어요` : "모두 골랐어요";
}

function answerOf() {
  const { meta, ui } = current;
  const line = s => s ? { status: s.status, ...(s.status === "fixed" ? { text: s.text } : {}) } : null;
  const task = t => ({ itemId: t.itemId, status: t.state.status, marks: t.state.marks,
    ...(t.state.text && t.state.marks.some(m => ["number", "date", "owner", "wrong"].includes(m)) ? { text: t.state.text } : {}) });
  const a = { schema: "ieum.review.answer.v1", id: meta.id, kind: meta.kind, atMs: Date.now(),
    lines: (meta.lines || []).map((_, i) => line(ui.lines[i])) };
  if (ui.task) a.task = task(ui.task);
  if (meta.kind === "whole") {
    a.tasks = ui.tasks.map(task);
    a.missed = $("missed").value.split("\n").map(s => s.trim()).filter(Boolean);
    a.names = $("names").value.split(/[,，]/).map(s => s.trim()).filter(Boolean);
    a.unheard = $("unheard").value;
  }
  return a;
}

// What goes to the mailbox: the item judgments only (the phone reads nothing else), notes cut to 80 letters. Corrected
// lines, missed promises and names stay in this page: they only feed the numbers (review M1: the token carries no text).
function wireOf(a) {
  const t = x => x && { itemId: x.itemId, status: x.status, ...(x.marks ? { marks: x.marks } : {}), ...(x.text ? { text: x.text.slice(0, 80) } : {}) };
  return { schema: a.schema, id: a.id, kind: a.kind, atMs: a.atMs, ...(a.task ? { task: t(a.task) } : {}), ...(a.tasks ? { tasks: a.tasks.map(t) } : {}) };
}

async function send() {
  $("send").disabled = true; $("workErr").textContent = "";
  try {
    const answer = answerOf();
    const { meta } = current;
    // 1. the answer (the phone applies it, then deletes it and the clip); 2. the clip, at once; 3. numbers only, on main.
    const path = `answers/${meta.id}.json`;
    const wire = wireOf(answer);
    try { await putJson(path, wire, null, "확인 답", BRANCH); }
    catch (e) { if (e.status !== 422) throw e; // sent before, then something after it failed: replace it
      await putJson(path, wire, (await readJson(path, BRANCH)).sha, "확인 답", BRANCH); }
    await deleteFile(`clips/${current.name}`, current.sha, BRANCH).catch(() => {});
    const outcome = outcomeOf(meta, answer, answer.atMs);
    let all = [];
    await updateJson(OUTCOMES, d => { all = [...((d && d.outcomes) || []).filter(o => o.id !== outcome.id), outcome];
      return { schema: "ieum.review.outcomes.v2", note: "숫자만. 글자·이름·녹음은 없음. v1 항목도 그대로 읽음.", outcomes: all }; }, "확인 결과 숫자");
    await writeScores(all);
    await next();
  } catch (e) {
    $("workErr").textContent = `보내지 못했어요 (${e.message}). 잠시 뒤 다시 눌러 주세요.`;
    $("send").disabled = false;
  }
}

async function writeScores(outcomes) {
  const g = aggregate(outcomes, Date.now());
  if (g.transcript) await updateJson("status/gold-transcript.json", () => g.transcript, "자막 정확도(무작위 확인)");
  if (g.commit) await updateJson("status/gold-commit.json", () => g.commit, "약속 정확도(무작위 확인)");
  showScores(g);
}

// A3 (12/8 review): each number with its 95 % range (few calls: a wide range is the honest answer), the CER with every
// unheard letter taken as wrong beside it, and how many of the requests sent got an answer (the phone's ledger).
let rate = null;
function showScores(g) {
  const row = $("statRow"); row.replaceChildren();
  const pc = v => `${Math.round(v * 1000) / 10}`;
  const pct = v => v == null ? "–" : `${pc(v)}%`;
  const range = ci => ci ? ` · 범위 ${pc(ci[0])}~${pc(ci[1])}%` : "";
  const stat = (v, label) => row.append(el("div", { class: "stat" }, el("b", { text: v }), el("span", { text: label })));
  const t = g.transcript, c = g.commit;
  if (t && t.calls) {
    stat(pct(t.cer), "글자 오류율" + range(t.cerCI)); stat(pct(t.cerWorst), "안 들린 줄을 모두 틀림으로 보면");
    stat(pct(t.numberAcc), "숫자" + range(t.numberAccCI)); stat(pct(t.nameAcc), "이름·업체" + range(t.nameAccCI));
    stat(`${t.transcriptMinutes}분`, "들은 분량");
  }
  if (c && c.commitCalls) {
    stat(pct(c.commitRecall), "약속 재현율" + range(c.recallCI)); stat(pct(c.commitPrecision), "약속 정밀도" + range(c.precisionCI));
    stat(`${c.commitCalls}건`, "무작위 통화" + (c.unsureCalls ? ` · 판단 불가 ${c.unsureCalls}건 뺌` : ""));
  }
  if (g.flags.asked) stat(`${g.flags.hit}/${g.flags.asked}`, "표시된 줄 중 실제 문제");
  if (rate && rate.out) stat(`${rate.answered}/${rate.out}`, `보낸 요청 중 답한 것${rate.waiting ? ` · 기다리는 중 ${rate.waiting}` : ""}`);
  $("scores").hidden = !row.children.length;
}

// v5.3 (design 10, bundle 6): numbers only, on the main branch, so "never opened / opened but cannot open the clips /
// opened and did not answer" can be told apart. No clip id, no text.
const OPEN = "status/review-open.json";
const today = () => { const d = new Date(Date.now() + 9 * 3600e3); return d.toISOString().slice(0, 10); }; // KST date
async function noteOpen(change) {
  try {
    await updateJson(OPEN, d => {
      const o = d && d.schema === "ieum.review.open.v1" ? d : { schema: "ieum.review.open.v1", opens: 0, failedTotal: 0 };
      change(o); return o;
    }, "확인 페이지 열람(숫자만)");
  } catch { /* a failed note never blocks the page */ }
}
let failedHere = 0;

async function next() {
  current = null;
  while (queue.length) {
    const f = queue.shift();
    try {
      const buf = await rawClip(f.name);
      if (!buf) continue; // the phone took it down meanwhile
      const { meta, wav } = unpack(await openSealed(keys.privateKey, buf));
      return render({ ...f, meta, wav });
    } catch (e) {
      $("head").textContent = `열 수 없는 녹음이 있어요(${f.name}). ${W("이 브라우저")}의 키로 잠긴 것이 아니거나 손상됐어요.`;
      failedHere++;
      noteOpen(o => { o.lastFailed = failedHere; o.failedTotal = (o.failedTotal || 0) + 1; });
    }
  }
  // What is true (docs/routines/tidy.md): the 05:05 tidy report's first line ends with the waiting count and this page's link.
  $("doneNote").textContent = "새 확인 요청이 있으면 새벽 정리 보고 첫 줄 끝에 “확인 요청 n건”과 이 페이지 주소가 붙어요.";
  show("done");
}

// ---- the key: where this browser's key stands against the one the app is built with (registered.js)
const short = p => p ? p.slice(0, 8) : "";
const STATE_TEXT = {
  [KEY_REGISTERED]: "이 브라우저의 키가 폰의 이음 앱에 등록된 키예요. 확인 요청을 열 수 있어요.",
  [KEY_UNREGISTERED]: "이 브라우저의 키는 아직 폰의 이음 앱에 등록되지 않았어요. 공개 키를 Claude에게 주고 새 빌드가 폰에 깔리면 그 뒤 요청부터 열려요.",
  [KEY_OLD]: "이 브라우저의 키는 옛 키예요. 앱은 지금 다른 키로 보내요. 그 키가 있는 브라우저에서 여세요.",
};
let keyNow = KEY_NONE;

async function showKey() {
  $("regPrint").textContent = short(REGISTERED.current);
  if (!keys) {
    keyNow = KEY_NONE;
    $("noKeyBox").hidden = false; $("pubBox").hidden = true; $("confirmBox").hidden = true;
    $("keyLine").textContent = `이 브라우저에는 키가 없어요 (폰의 이음 앱에 등록된 키: ${short(REGISTERED.current)}).`;
    $("keyLine").hidden = false;
    return;
  }
  const pub = await publicKeyB64(keys.publicKey);
  const print = await fingerprint(pub);
  keyNow = keyState(print, REGISTERED);
  $("noKeyBox").hidden = true; $("pubBox").hidden = false;
  $("pub").textContent = pub; $("pubText").value = pub;
  const created = await loadCreated();
  $("keyFacts").textContent = `이 브라우저의 키: ${short(print)} · 만든 날: ${created ? new Date(created + 9 * 3600e3).toISOString().slice(0, 10) : "모름(12/7 이전에 만든 키)"}`;
  $("appWarn").hidden = !IOS_APP;
  if (IOS) $("pubText").removeAttribute("readonly"); // iOS may not select inside a read-only box
  $("keyStateText").textContent = `${STATE_TEXT[keyNow]} (이 브라우저: ${short(print)}, 앱: ${short(REGISTERED.current)})`;
  $("keyLine").textContent = keyNow === KEY_REGISTERED ? "" : STATE_TEXT[keyNow];
  $("keyLine").hidden = keyNow === KEY_REGISTERED;
}

// Ask the browser to keep this site's data (the key) when it clears storage under pressure. It cannot stop a "clear site
// data when the browser closes" setting or a manual clear; the page says so when the answer is no.
// One line about keeping the key (12/7): persist() is asked only when a key is made; a visit only reads persisted().
// In the iPhone home-screen app a "no" is not a danger sign: that storage is outside Safari's automatic clearing.
async function persistLine(ask) {
  const l = $("persistLine");
  let ok = null;
  try {
    if (ask && navigator.storage?.persist) await navigator.storage.persist();
    if (navigator.storage?.persisted) ok = await navigator.storage.persisted();
  } catch { ok = null; }
  if (ok === true) { l.textContent = "데이터 보관: 브라우저가 이 사이트의 데이터(키)를 보관하기로 했어요."; l.className = "note okmsg"; }
  else if (IOS_APP) { l.textContent = "데이터 보관: 홈 화면 앱의 데이터는 Safari가 자동으로 지우지 않아요. 아이콘을 지우면 키도 지워져요."; l.className = "note"; }
  else if (ok === false) { l.textContent = "데이터 보관: 약속받지 못했어요. 브라우저를 닫을 때 사이트 데이터를 지우는 설정이면 키가 사라져요."; l.className = "note err"; }
  else { l.textContent = "데이터 보관: 이 브라우저는 알려 주지 않아요."; l.className = "note"; }
  l.hidden = !keys && !ask;
}

// A light call (the mailbox repository's own record) to tell whether the token works, without opening any clip.
async function checkToken() {
  const l = $("tokenLine"); l.hidden = false;
  try {
    const r = await fetch(`${API}/repos/${REPO}`, { headers: { Authorization: `Bearer ${getToken()}`, "X-GitHub-Api-Version": "2022-11-28", Accept: "application/vnd.github+json" } });
    if (r.ok) { l.textContent = "토큰 확인됨: 우편함에 닿아요."; l.className = "note okmsg"; return true; }
    l.textContent = r.status === 401 ? "토큰이 맞지 않아요(만료됐거나 잘못 붙여 넣었어요)." : r.status === 404 || r.status === 403
      ? "토큰으로 우편함 저장소를 볼 수 없어요(저장소 선택과 Contents 권한을 확인하세요)." : `토큰을 확인하지 못했어요(GitHub ${r.status}).`;
  } catch (e) { l.textContent = `토큰을 확인하지 못했어요(${e.message}).`; }
  l.className = "note err"; return false;
}

async function start() {
  // An iPhone's Safari tab: no key, no token here, only the way to the home-screen app (its storage is separate).
  $("iosTabBox").hidden = !IOS_TAB; $("keyArea").hidden = IOS_TAB; $("tokenBox").hidden = IOS_TAB;
  if (IOS_TAB) {
    $("head").textContent = "홈 화면에 추가한 앱에서 여세요."; $("keyLine").hidden = true;
    $("tabTokenNote").hidden = $("forgetTabToken").hidden = !getToken();
    show("setup"); return;
  }
  keys = await loadKeys();
  await showKey();
  appWords();
  persistLine(false);
  if (!keys || !getToken()) {
    // Told apart (12/7): a key without a token is a different fix from a lost key.
    $("head").textContent = keys ? "키는 있어요. 우편함 토큰만 넣으세요." : W("이 브라우저에는 확인용 키가 없어요.");
    // Opened with a token but no key (12/7): the record shows it (keyState 0), so "never opened" and "opened, key gone" differ.
    if (getToken()) noteOpen(o => { o.opens = (o.opens || 0) + 1; o.lastDay = today(); o.firstDay = o.firstDay || o.lastDay; o.keyState = keyNow; });
    show("setup"); return;
  }
  // A key the app does not send to yet (just made, or an old one): opening clips would only fail on clips sealed to
  // another key and look broken. Waiting is the normal state for a day or two; only the token is checked.
  if (keyNow !== KEY_REGISTERED) {
    $("head").textContent = keyNow === KEY_OLD ? W(STATE_TEXT[KEY_OLD])
      : "등록을 기다리는 중이에요. 정상이에요. 새 앱이 폰에 깔리면 그 뒤 요청부터 와요.";
    $("keyLine").hidden = true; show("setup");
    // Still recorded (12/7): the phone sees an opened page whose key is not the one it sends to (keyState 2 or 3).
    if (await checkToken()) noteOpen(o => { o.opens = (o.opens || 0) + 1; o.lastDay = today(); o.firstDay = o.firstDay || o.lastDay; o.keyState = keyNow; });
    return;
  }
  $("head").textContent = "확인 요청을 불러오는 중…";
  try {
    queue = await listClips();
    failedHere = 0;
    noteOpen(o => { o.opens = (o.opens || 0) + 1; o.lastDay = today(); o.firstDay = o.firstDay || o.lastDay; o.listed = queue.length; o.lastFailed = 0;
      // keyState: 0 no key in this browser, 1 the app's registered key, 2 not registered yet, 3 an old key (crypto.js).
      o.keyState = keyNow; });
    $("head").textContent = queue.length ? `확인할 것 ${queue.length}건` : "확인할 것이 없어요";
    readJson("status/review-ledger.json").then(({ data }) => { rate = answerRate(data); }).catch(() => {})
      .then(() => readJson(OUTCOMES)).then(({ data }) => showScores(aggregate((data && data.outcomes) || [], Date.now()))).catch(() => {});
    await next();
  } catch (e) {
    $("head").textContent = `우편함을 열지 못했어요 (${e.message}). 토큰을 확인해 주세요.`;
    show("setup");
  }
}

// A new key orphans every clip sealed to the old one: only after "키를 잃었어요" and a second confirm, and never over a key
// this browser already has.
$("lostKey").onclick = () => { $("confirmBox").hidden = false; };
$("cancelKey").onclick = () => { $("confirmBox").hidden = true; };
$("makeKey").onclick = async () => {
  if (IOS_TAB) return; // a key made in a Safari tab would live where Safari may clear it, apart from the home-screen app
  if (await loadKeys()) { $("head").textContent = IOS_APP ? "이미 키가 있어요. 새로 만들려면 홈 화면 아이콘을 지우고 다시 추가하세요." : "이미 키가 있어요. 새로 만들려면 브라우저 데이터를 지운 뒤 다시 하세요."; return; }
  const pair = await newKeyPair();
  await saveKeys(pair);
  await saveCreated(Date.now());
  keys = pair;
  $("justMade").hidden = false;
  if (IOS_APP) $("justMade").innerHTML = "<b>키를 만들었어요.</b> 확인 요청은 홈 화면의 이 앱에서만 열려요. Safari나 다른 앱에서는 열리지 않아요.";
  await persistLine(true);
  await start();
  show("setup"); // a new key is not registered yet: stay where its public key and the notes are
  $("head").textContent = "새 키를 만들었어요. 아래 공개 키를 Claude에게 주세요.";
};
// Copy; where the clipboard is refused (some home-screen apps), the key goes in a box, selected, to copy by hand.
$("copyPub").onclick = async () => {
  try {
    if (!navigator.clipboard?.writeText) throw new Error("no clipboard");
    await navigator.clipboard.writeText($("pub").textContent);
    $("copyPub").textContent = "복사됨";
  } catch {
    const t = $("pubText"); t.hidden = false; $("pub").hidden = true;
    t.focus(); t.select(); t.setSelectionRange(0, t.value.length);
    $("copyNote").textContent = "자동 복사가 막혔어요. 선택된 글을 길게 눌러 복사하세요."; $("copyNote").hidden = false;
  }
};
$("saveToken").onclick = async () => {
  const t = $("token").value.trim(); if (!t) return;
  setToken(t); $("token").value = "";
  $("tokenLine").textContent = "토큰 저장됨."; $("tokenLine").className = "note okmsg"; $("tokenLine").hidden = false;
  await start();
};
$("forgetTabToken").onclick = () => { setToken(""); $("tabTokenNote").hidden = $("forgetTabToken").hidden = true; $("head").textContent = "이 Safari 탭의 토큰을 지웠어요."; };
$("forgetToken").onclick = () => { setToken(""); $("head").textContent = "토큰을 지웠어요."; };
$("openSetup").onclick = () => show("setup");
$("send").onclick = send;
start();
