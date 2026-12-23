#!/usr/bin/env python3
"""Check of the morning report file report/YYYY-MM-DD.json (DESIGN_V5 1절, 2.2절) before the tidy routine commits it.

The routine (docs/routines/tidy.md 9-1) writes the report; the phone sends it as it is to KakaoTalk at 05:30. This check
fails (exit code 1) on: a broken format or field, too many lines, a line over 60 characters, a banned word or sign
(middle dot, ellipsis, an English status value, "기한", "지남", a due expression ending in "까지", the "~해요" style) and
anything that looks like a Korean phone number. It prints the reasons only (field path and rule), never the text itself,
so the routine's log carries no names or numbers. Standard library only (the inbox repository has nothing else).

Usage: python3 tools/report_check.py report/2026-11-07.json [more files] [--state tidy/state.json]

v3.9 r20 (tidy.md v10): with --state, a today[] line whose id is in the state's wrong[] (check items the wife marked
[틀렸어요]; ids or {id, ...} objects) fails too. A missing or unreadable state file is no failure (an old phone sends none).
v4.0 r21-1 (tidy.md v11): head.failedCalls (yesterday's calls whose text could not be made; optional, so a v10 report passes).
With --state, a head.failedCalls that is not the state's pending.yesterdayFailed (0 when the state has none) fails too.
v4.4 r25-1 (tidy.md v12): the briefing's sections as structure, all optional (a v11 report passes): calls[] (10), waiting[] (20,
oldest first by days), week[] ({date, items[]} from the report's day on for 7 days, 6 lines a day, in date order), doneCheck[]
(10), changed[] (strings, 6); inProgress[] up to 20 (the ledger's issues) with status and days. A doubtful line carries
unsure:true instead of a "(숫자 확인 필요)" tail in its text. r25 review: since may be "" (unknown; the line stays), a wait's days
is the report day minus the promised day (0 the same day) and a promise still ahead is no wait; week lines may say "기한".
"""
import json, os, re, sys

LINE_MAX = 60
LIMITS = {"yesterday": 8, "today": 10, "inProgress": 20, "check": 3, "late": 5, "calls": 10, "waiting": 20, "doneCheck": 10}
# v4.4 r25-1: the sections that are not a list of objects.
WEEK_DAYS, WEEK_ITEMS, CHANGED_MAX = 7, 6, 6
HEAD_KEYS = ("calls", "newChecks", "todayChecks", "issues")
TOP_KEYS = ("day", "generatedMs", "tidyRev", "head", "yesterday", "today", "inProgress", "check")
# v3.7 (DESIGN_V7 3.2 M3, M4; tidy.md v8): head.pendingCalls and late[]. Optional, so a v7 report (before the routine moves to
# v8 on the release day) still passes; when present they are checked like the rest.
HEAD_OPTIONAL = ("pendingCalls", "failedCalls")
TOP_OPTIONAL = ("late", "calls", "waiting", "week", "doneCheck", "changed")
# v6.7 (tidy.md v18): doneCheck[] went; a report of the version before still passes, for this version only.
# r18 (tidy.md v9, user 11/13): today[].tag, one of five in this order (the KakaoTalk list's thumbnails). Optional, so a v8
# report (before the routine moves to v9 on the release day) still passes; the phone reads a missing tag as confirm or request.
TAGS = ("important", "confirm", "request", "regular", "optional")
MAX_IMPORTANT = 3
ITEM_OPTIONAL = {"today": {"tag": str}, "inProgress": {"status": str, "days": int, "unsure": bool},
                 "calls": {"company": str, "unsure": bool}, "waiting": {"company": str, "unsure": bool}}
ITEM_KEYS = {
    "yesterday": {"who": str, "what": str},
    "today": {"id": str, "what": str, "who": str, "since": str, "status": str, "check": bool},
    "inProgress": {"what": str},
    "check": {"what": str, "who": str},
    "late": {"who": str, "what": str},
    "calls": {"who": str, "what": str, "since": str},
    "waiting": {"who": str, "what": str, "since": str, "days": int},
    "doneCheck": {"what": str, "who": str},
}
# Fields that must not be empty (the rest may be "").
REQUIRED_TEXT = {"yesterday": ("who", "what"), "today": ("id", "what", "since"), "inProgress": ("what",), "check": ("what",), "late": ("who", "what"),
                 "calls": ("what",), "waiting": ("what",), "doneCheck": ("what",)}
# v4.4 r25-1: when it was last talked about, or when it was promised ("11/18", "어제").
CONTACT_RE = re.compile(r"^(오늘|어제|그제|\d{1,2}/\d{1,2})$")
# A doubt goes in unsure:true, not as a tail of the text ("(숫자 확인 필요)", "(확인 필요)").
UNSURE_TAIL_RE = re.compile(r"\(\s*(숫자|금액|날짜|대상|수량)?\s*확인\s*필요\s*\)\s*$")
UNSURE_SECTIONS = ("calls", "waiting", "inProgress")
TYPE_WORDS = {str: "문자열이", bool: "참/거짓이", int: "정수가"}

DAY_RE = re.compile(r"^\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\d|3[01])$")
SINCE_RE = re.compile(r"^(오늘|어제|그제|\d{1,3}일 전|\d{1,2}주 전|\d{1,2}/\d{1,2}) 요청$")
SIGNS = ("·", "･", "・", "…", "...")
BANNED = ("기한", "지남", "지났")
# A due expression: a field, or a clause of it, that ends in "까지" ("금요일까지", "견적서 11/7까지,"); "금요일까지 보내기로" is a
# promise said in a call and stays.
DUE_RE = re.compile(r"까지\s*([,)]|$)")
# The "~해요" style of the screens; a report line ends like a report ("보내기로", "입회 요청", "확인 필요").
HAEYO_RE = re.compile(r"(해요|어요|아요|에요|예요|세요|네요|게요|래요|대요|죠)[.!]?$")
# The screen rule's list (tools/check_ui_rules.py) in capitals, plus the check items' own status values as the state file
# carries them (lower case). Case-sensitive, so an English company name ("Ready Mix") is no status value.
STATE_WORDS = ("QUEUED", "FAILED", "FAILURE", "READY", "PENDING", "RUNNING", "SKIPPED", "TRANSCRIBED", "DOWNLOADING", "NOT_DOWNLOADED",
               "UNSUPPORTED", "ARCHIVED", "ANALYZED", "ERROR", "TIMEOUT", "STOPPED", "MORE", "FIRM", "TENTATIVE",
               "OPEN", "DONE", "WAITING", "MERGED", "NEEDS_CONFIRMATION", "TODO", "DONE_SUGGESTED")
TASK_STATES = ("open", "done", "waiting", "merged", "needs_confirmation", "done_suggested", "tentative", "firm", "todo")
STATE_RE = re.compile(r"(?<![A-Za-z_])(" + "|".join(STATE_WORDS + TASK_STATES) + r")(?![A-Za-z_])")
# r15-4 (L10): up to three separator signs ("010 - 1234 - 5678", "(031) 123-4567").
SEP = r"[-.\s)]{0,3}"
PHONE_RES = (
    # Mobile, Seoul, area codes and 070, with or without separators; +82 drops the leading 0.
    re.compile(r"(?<![\d])(?:\+?82[-.\s]?\(?0?|\(?0)(?:1[016789]|2|[3-6][1-5]|70|50\d)" + SEP + r"\d{3,4}" + SEP + r"\d{4}(?!\d)"),
    # Nationwide numbers (1588-1234, 1600 1234).
    re.compile(r"(?<![\d])1[5-9]\d{2}[-.\s]\d{4}(?!\d)"),
)


# r15-4 (L10): a mail address is personal too (name@company.co.kr).
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}")


def has_phone(text):
    return any(p.search(text) for p in PHONE_RES)


def has_email(text):
    return EMAIL_RE.search(text) is not None


def text_problems(path, value, style=True, banned=True):
    """Rule breaks inside one string value, as reasons without the value. style: check the "~해요" ending (not for names).
    banned: the banned words and the "까지" due ending (r25 review: not for a schedule line of week[])."""
    out = []
    if any(s in value for s in SIGNS):
        out.append(f"{path}: 가운데 점이나 말줄임표")
    for w in BANNED if banned else ():
        if w in value:
            out.append(f"{path}: 금지어 '{w}'")
    if banned and DUE_RE.search(value):
        out.append(f"{path}: '까지'로 끝나는 기한 표현")
    m = STATE_RE.search(value)
    if m:
        out.append(f"{path}: 영어 상태값 {m.group(1).upper()}")
    if style and HAEYO_RE.search(value.strip()):
        out.append(f"{path}: 해요체 대신 보고체(명사형 종결)")
    if has_phone(value):
        out.append(f"{path}: 전화번호로 보이는 숫자")
    if has_email(value):
        out.append(f"{path}: 메일 주소")
    return out


def line_of(section, item):
    """The one line the phone shows for an item (tidy.md 9-1: the 60-character rule)."""
    if section in ("yesterday", "late"):
        return f"{item.get('who', '')}: {item.get('what', '')}"
    if section == "today":
        extra = [x for x in (item.get("who"), item.get("since"), item.get("status")) if isinstance(x, str) and x]
        return item.get("what", "") + (f" ({', '.join(extra)})" if extra else "")
    if section in ("calls", "waiting"):
        name = " ".join(x for x in (item.get("company"), item.get("who")) if isinstance(x, str) and x)
        since = item.get("since")
        return (f"{name}: " if name else "") + item.get("what", "") + (f" ({since})" if isinstance(since, str) and since else "")
    if section == "inProgress":
        status = item.get("status")
        return item.get("what", "") + (f": {status}" if isinstance(status, str) and status else "")
    if section in ("check", "doneCheck"):
        who = item.get("who")
        return item.get("what", "") + (f" ({who})" if isinstance(who, str) and who else "")
    return item.get("what", "")


def is_int(v):
    return isinstance(v, int) and not isinstance(v, bool)


def of_type(v, t):
    return is_int(v) if t is int else isinstance(v, t)


def check_week(report, day):
    """week[] (v4.4 r25-1): [{date, items[]}] from the report's day on for WEEK_DAYS days, in date order, 1 to WEEK_ITEMS lines."""
    import datetime
    out = []
    week = report["week"]
    if not isinstance(week, list):
        return ["week: 배열이 아님"]
    if len(week) > WEEK_DAYS:
        out.append(f"week: {len(week)}일 (최대 {WEEK_DAYS}일)")
    start = None
    if isinstance(day, str) and DAY_RE.match(day):
        try:
            start = datetime.date.fromisoformat(day)
        except ValueError:
            start = None
    last = None
    for i, d in enumerate(week):
        p = f"week[{i}]"
        if not isinstance(d, dict):
            out.append(f"{p}: 객체가 아님")
            continue
        for k in d:
            if k not in ("date", "items"):
                out.append(f"{p}.{k}: 모르는 키")
        date = d.get("date")
        when = None
        if not isinstance(date, str) or not DAY_RE.match(date):
            out.append(f"{p}.date: YYYY-MM-DD 형식이 아님")
        else:
            try:
                when = datetime.date.fromisoformat(date)
            except ValueError:
                out.append(f"{p}.date: 없는 날짜")
        if when is not None:
            if start is not None and not (start <= when < start + datetime.timedelta(days=WEEK_DAYS)):
                out.append(f"{p}.date: 보고 날짜부터 {WEEK_DAYS}일 안이 아님")
            if last is not None and when <= last:
                out.append(f"{p}.date: 날짜순이 아님(같은 날은 한 묶음)")
            last = when
        items = d.get("items")
        if not isinstance(items, list):
            out.append(f"{p}.items: 배열이 아님")
            continue
        if not items:
            out.append(f"{p}.items: 비어 있음(일정이 없는 날은 넣지 않음)")
        if len(items) > WEEK_ITEMS:
            out.append(f"{p}.items: {len(items)}줄 (최대 {WEEK_ITEMS}줄)")
        for j, line in enumerate(items):
            q = f"{p}.items[{j}]"
            if not isinstance(line, str):
                out.append(f"{q}: 문자열이 아님")
                continue
            if not line.strip():
                out.append(f"{q}: 비어 있음")
            out += text_problems(q, line, banned=False)
            if len(line) > LINE_MAX:
                out.append(f"{q}: 한 줄 {len(line)}자 (최대 {LINE_MAX}자)")
    return out


def month_day(text, day):
    """"11/18" on or before the report's [day] (a later month/day is last year's); None for any other word."""
    import datetime
    m = re.match(r"^(\d{1,2})/(\d{1,2})$", text or "")
    if not m or not isinstance(day, str) or not DAY_RE.match(day):
        return None
    try:
        today = datetime.date.fromisoformat(day)
        d = datetime.date(today.year, int(m.group(1)), int(m.group(2)))
    except ValueError:
        return None
    return d, today


def check_wait_days(report):
    """waiting[].days against since (r25 review): the report day minus the promised day; a promise still ahead is no wait.
    "11/18" after the report day reads as this year's (ahead) when it is within 7 days, else as last year's."""
    import datetime
    out = []
    for i, w in enumerate(report.get("waiting") or []):
        if not isinstance(w, dict) or not isinstance(w.get("since"), str):
            continue
        since = w["since"].strip()
        got = month_day(since, report.get("day"))
        if got:
            d, today = got
            if d > today and (d - today).days > 7:
                d = d.replace(year=d.year - 1)
            if d > today:
                out.append(f"waiting[{i}].since: 약속한 날이 아직 오지 않음(이번 주 일정으로)")
                continue
            want = (today - d).days
        elif since in ("오늘", "어제", "그제"):
            want = ("오늘", "어제", "그제").index(since)
        else:
            continue
        if is_int(w.get("days")) and w["days"] != want:
            out.append(f"waiting[{i}].days: 보고 날짜에서 약속한 날짜를 뺀 날 수({want})와 다름")
    return out


def check_changed(report):
    """changed[] (v4.4 r25-1): up to CHANGED_MAX lines of text."""
    out = []
    changed = report["changed"]
    if not isinstance(changed, list):
        return ["changed: 배열이 아님"]
    if len(changed) > CHANGED_MAX:
        out.append(f"changed: {len(changed)}줄 (최대 {CHANGED_MAX}줄)")
    for i, line in enumerate(changed):
        p = f"changed[{i}]"
        if not isinstance(line, str):
            out.append(f"{p}: 문자열이 아님")
            continue
        if not line.strip():
            out.append(f"{p}: 비어 있음")
        out += text_problems(p, line)
        if len(line) > LINE_MAX:
            out.append(f"{p}: 한 줄 {len(line)}자 (최대 {LINE_MAX}자)")
    return out


def check(report, file_day=None):
    """Reasons the report breaks the format or the rules; [] when it passes. file_day: the date in the file name, if any."""
    if not isinstance(report, dict):
        return ["맨 위가 JSON 객체가 아님"]
    out = []
    for k in TOP_KEYS:
        if k not in report:
            out.append(f"{k}: 빠짐")
    for k in report:
        if k not in TOP_KEYS and k not in TOP_OPTIONAL:
            out.append(f"{k}: 모르는 키")
    day = report.get("day")
    if "day" in report:
        if not isinstance(day, str) or not DAY_RE.match(day):
            out.append("day: YYYY-MM-DD 형식이 아님")
        elif file_day and day != file_day:
            out.append("day: 파일 이름의 날짜와 다름")
    for k in ("generatedMs", "tidyRev"):
        if k in report and (not is_int(report[k]) or report[k] < 0):
            out.append(f"{k}: 0 이상의 정수가 아님")
    head = report.get("head")
    if "head" in report:
        if not isinstance(head, dict):
            out.append("head: 객체가 아님")
        else:
            for k in HEAD_KEYS:
                if not is_int(head.get(k)) or head[k] < 0:
                    out.append(f"head.{k}: 0 이상의 정수가 아님")
            for k in HEAD_OPTIONAL:
                if k in head and (not is_int(head[k]) or head[k] < 0):
                    out.append(f"head.{k}: 0 이상의 정수가 아님")
            for k in head:
                if k not in HEAD_KEYS and k not in HEAD_OPTIONAL:
                    out.append(f"head.{k}: 모르는 키")
    for section, limit in LIMITS.items():
        items = report.get(section)
        if section not in report:
            continue
        if not isinstance(items, list):
            out.append(f"{section}: 배열이 아님")
            continue
        if len(items) > limit:
            out.append(f"{section}: {len(items)}줄 (최대 {limit}줄)")
        for i, item in enumerate(items):
            p = f"{section}[{i}]"
            if not isinstance(item, dict):
                out.append(f"{p}: 객체가 아님")
                continue
            shape = ITEM_KEYS[section]
            ok = True
            for k, t in shape.items():
                if k not in item:
                    out.append(f"{p}.{k}: 빠짐")
                    ok = False
                elif not of_type(item[k], t):
                    out.append(f"{p}.{k}: {TYPE_WORDS[t]} 아님")
                    ok = False
            optional = ITEM_OPTIONAL.get(section, {})
            for k in item:
                if k not in shape and k not in optional:
                    out.append(f"{p}.{k}: 모르는 키")
                elif k in optional and not of_type(item[k], optional[k]):
                    out.append(f"{p}.{k}: {TYPE_WORDS[optional[k]]} 아님")
                    ok = False
            if "days" in item and is_int(item["days"]) and item["days"] < 0:
                out.append(f"{p}.days: 0 이상의 정수가 아님")
            if section in ("calls", "waiting") and isinstance(item.get("since"), str) and item["since"].strip() \
                    and not CONTACT_RE.match(item["since"]):
                out.append(f"{p}.since: 날짜 표현이 아님('11/18', '어제', '오늘')")
            if section in UNSURE_SECTIONS:
                for k in ("what", "status"):
                    if isinstance(item.get(k), str) and UNSURE_TAIL_RE.search(item[k]):
                        out.append(f"{p}.{k}: 확인 필요 꼬리 대신 unsure:true")
            if section == "today" and "tag" in item:
                if item["tag"] not in TAGS:
                    out.append(f"{p}.tag: 분류 부호가 아님({', '.join(TAGS)})")
                    ok = False
            for k in REQUIRED_TEXT[section]:
                if isinstance(item.get(k), str) and not item[k].strip():
                    out.append(f"{p}.{k}: 비어 있음")
            for k, v in item.items():
                if isinstance(v, str) and k not in ("id", "tag"):
                    out += text_problems(f"{p}.{k}", v, style=k not in ("who", "company"))
            if section == "today" and isinstance(item.get("id"), str) and has_phone(item["id"]):
                out.append(f"{p}.id: 전화번호로 보이는 숫자")
            if section == "today" and isinstance(item.get("since"), str) and item["since"].strip() and not SINCE_RE.match(item["since"]):
                out.append(f"{p}.since: 요청 날짜 표현이 아님('오늘 요청', '어제 요청', '3일 전 요청')")
            if ok:
                n = len(line_of(section, item))
                if n > LINE_MAX:
                    out.append(f"{p}: 한 줄 {n}자 (최대 {LINE_MAX}자)")
    if "week" in report:
        out += check_week(report, day)
    if "changed" in report:
        out += check_changed(report)
    waiting = report.get("waiting")
    if isinstance(waiting, list):
        out += check_wait_days(report)
        days = [w["days"] for w in waiting if isinstance(w, dict) and is_int(w.get("days"))]
        if any(a < b for a, b in zip(days, days[1:])):
            out.append("waiting: 오래된 것부터가 아님(days가 큰 것부터)")
    today = report.get("today")
    if isinstance(today, list):
        ranks = [TAGS.index(t["tag"]) for t in today if isinstance(t, dict) and t.get("tag") in TAGS]
        if any(a > b for a, b in zip(ranks, ranks[1:])):
            out.append("today: tag 순서가 아님(" + ", ".join(TAGS) + ")")
        # 11/13: the first v9 report tagged 8 of 10 lines important; when everything is, nothing is.
        if sum(1 for t in today if isinstance(t, dict) and t.get("tag") == "important") > MAX_IMPORTANT:
            out.append(f"today: important가 {MAX_IMPORTANT}줄을 넘음(기한이 급한 것, 금액이 큰 것 순으로 {MAX_IMPORTANT}개만, 나머지는 request)")
    if isinstance(head, dict) and isinstance(report.get("today"), list) and is_int(head.get("todayChecks")) \
            and head["todayChecks"] != len(report["today"]):
        out.append("head.todayChecks: today 줄 수와 다름")
    return out


def wrong_ids(state):
    """The ids in the tidy state's wrong[] (v3.9: objects with an id; plain ids are read too)."""
    out = set()
    for w in (state or {}).get("wrong") or [] if isinstance(state, dict) else []:
        if isinstance(w, dict) and isinstance(w.get("id"), str):
            out.add(w["id"])
        elif isinstance(w, str):
            out.add(w)
    return out


def quiet_ids(state):
    """The ids in the tidy state's quiet[] (v6.0: items the phone hides, objects with an id)."""
    q = state.get("quiet") if isinstance(state, dict) else None
    return {w["id"] for w in q if isinstance(w, dict) and isinstance(w.get("id"), str)} if isinstance(q, list) else set()


def check_quiet(report, quiet):
    """today[] lines that are items gone quiet, by line number only."""
    today = report.get("today") if isinstance(report, dict) else None
    if not quiet or not isinstance(today, list):
        return []
    return [f"today[{i}].id: 조용해진 일(state quiet)" for i, t in enumerate(today) if isinstance(t, dict) and isinstance(t.get("id"), str) and t["id"] in quiet]


def check_wrong(report, wrong):
    """today[] lines that are items marked wrong, by line number only."""
    today = report.get("today") if isinstance(report, dict) else None
    if not wrong or not isinstance(today, list):
        return []
    return [f"today[{i}].id: 틀린 일로 뺀 일(state wrong)" for i, t in enumerate(today) if isinstance(t, dict) and t.get("id") in wrong]


def state_failed(state):
    """The state's pending.yesterdayFailed (r21-1), 0 when there is none; None without a state."""
    if not isinstance(state, dict):
        return None
    v = (state.get("pending") or {}).get("yesterdayFailed", 0) if isinstance(state.get("pending"), dict) else 0
    return v if is_int(v) and v >= 0 else 0


def check_failed(report, failed):
    """head.failedCalls against the state's count (by key only)."""
    head = report.get("head") if isinstance(report, dict) else None
    if failed is None or not isinstance(head, dict) or "failedCalls" not in head or not is_int(head["failedCalls"]):
        return []
    return [] if head["failedCalls"] == failed else ["head.failedCalls: state의 pending.yesterdayFailed와 다름"]


# v6.7: a today[] line whose item was due more than this many days before the report's day (the tidy's self-report staleToday).
STALE_DAYS = 8


def stale_today(report, state):
    """How many today[] lines were due more than STALE_DAYS days before the report's day, by the state's due dates."""
    import datetime

    def date(v):
        try:
            return datetime.date.fromisoformat(v[:10]) if isinstance(v, str) else None
        except ValueError:
            return None
    tasks = state.get("tasks") if isinstance(state, dict) else None
    today = report.get("today") if isinstance(report, dict) else None
    day = date(report.get("day")) if isinstance(report, dict) else None
    if day is None or not isinstance(tasks, list) or not isinstance(today, list):
        return None
    due = {t["id"]: date(t.get("due")) for t in tasks if isinstance(t, dict) and isinstance(t.get("id"), str)}
    ids = [t.get("id") for t in today if isinstance(t, dict) and isinstance(t.get("id"), str)]
    return sum(1 for i in ids if due.get(i) and (day - due[i]).days > STALE_DAYS)


def read_state(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def check_file(path, wrong=None, failed=None, quiet=None):
    name = os.path.basename(path)
    file_day = name[:-5] if name.endswith(".json") and DAY_RE.match(name[:-5]) else None
    try:
        with open(path, encoding="utf-8") as f:
            report = json.load(f)
    except OSError:
        return ["파일을 읽지 못함"]
    except ValueError:
        return ["JSON 형식이 깨짐"]
    return check(report, file_day) + check_wrong(report, wrong or set()) + check_quiet(report, quiet or set()) + check_failed(report, failed)


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    wrong = set()
    quiet = set()
    state_failed_n = None
    state = None
    if "--state" in args:
        k = args.index("--state")
        if k + 1 >= len(args):
            print("사용법: python3 tools/report_check.py report/YYYY-MM-DD.json [--state tidy/state.json]")
            return 2
        state = read_state(args[k + 1])
        wrong = wrong_ids(state)
        quiet = quiet_ids(state)
        state_failed_n = state_failed(state)
        del args[k:k + 2]
    paths = args
    if not paths:
        print("사용법: python3 tools/report_check.py report/YYYY-MM-DD.json")
        return 2
    failed = False
    for path in paths:
        reasons = check_file(path, wrong, state_failed_n, quiet)
        name = os.path.basename(path)
        if reasons:
            failed = True
            print(f"report_check: {name} 실패 {len(reasons)}건")
            for r in reasons:
                print("- " + r)
        else:
            print(f"report_check: {name} 통과")
            stale = stale_today(read_state(path), state)
            if stale is not None:
                print(f"staleToday: {stale}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
