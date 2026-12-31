#!/usr/bin/env python3
"""Check of the morning report file report/YYYY-MM-DD.json (DESIGN_V5 1절, 2.2절) before the tidy routine commits it.

The routine (docs/routines/tidy.md 9-1) writes the report; the phone sends it as it is to KakaoTalk at 05:30. This check
fails (exit code 1) on: a broken format or field, too many lines, a line over 60 characters, a banned word or sign
(middle dot, ellipsis, an English status value, "기한", "지남", a due expression ending in "까지", the "~해요" style) and
anything that looks like a Korean phone number. It prints the reasons only (field path and rule), never the text itself,
so the routine's log carries no names or numbers. Standard library only (the inbox repository has nothing else).

Usage: python3 tools/report_check.py report/2026-11-07.json [more files] [--state tidy/state.json] [--ledger ledger/ledger.json] [--late-since <ms>]
       python3 tools/report_check.py report/2026-11-07.json --drop-client

v3.9 r20 (tidy.md v10): with --state, a today[] line whose id is in the state's wrong[] (check items the wife marked
[틀렸어요]; ids or {id, ...} objects) fails too. A missing or unreadable state file is no failure (an old phone sends none).
v4.0 r21-1 (tidy.md v11): head.failedCalls (yesterday's calls whose text could not be made; optional, so a v10 report passes).
With --state, a head.failedCalls that is not the state's pending.yesterdayFailed (0 when the state has none) fails too.
v4.4 r25-1 (tidy.md v12): the briefing's sections as structure, all optional (a v11 report passes): calls[] (10), waiting[] (20,
oldest first by days), week[] ({date, items[]} from the report's day on for 7 days, 6 lines a day, in date order), doneCheck[]
(10), changed[] (strings, 6); inProgress[] up to 20 (the ledger's issues) with status and days. A doubtful line carries
unsure:true instead of a "(숫자 확인 필요)" tail in its text. r25 review: since may be "" (unknown; the line stays), a wait's days
is the report day minus the promised day (0 the same day) and a promise still ahead is no wait; week lines may say "기한".
v7.1 (tidy.md v20): client, optional, only on a day whose week[] has the client's meeting: the draft of what to tell the client.
It goes to the wife without anyone reading it first, so it is checked harder ([check_client]); every reason starts with "client".
--ledger adds the ledger's names to the ones it must not carry; --drop-client takes that one key out and writes the file again.
v7.1.2 (tidy.md v21): late[].n, optional: how many calls and messages the line joins, a whole number from 1 on. --late-since <ms>
(with --state): the time the tidy counts late calls from; "lateDue: n" comes before the staleToday line, how many records of the
state are late by the tidy's rule ([late_due]).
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
TOP_OPTIONAL = ("late", "calls", "waiting", "week", "doneCheck", "changed", "client")
# v6.7 (tidy.md v18): doneCheck[] went; a report of the version before still passes, for this version only.
# r18 (tidy.md v9, user 11/13): today[].tag, one of five in this order (the KakaoTalk list's thumbnails). Optional, so a v8
# report (before the routine moves to v9 on the release day) still passes; the phone reads a missing tag as confirm or request.
TAGS = ("important", "confirm", "request", "regular", "optional")
MAX_IMPORTANT = 3
ITEM_OPTIONAL = {"today": {"tag": str}, "inProgress": {"status": str, "days": int, "unsure": bool},
                 "calls": {"company": str, "unsure": bool}, "waiting": {"company": str, "unsure": bool}, "late": {"n": int}}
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

# v7.1: client {"at","lines":[{"text","src"}]}, the draft for the client's meeting. The phone numbers the lines and puts them in
# texts of 200 characters (KakaoReport.LIMIT), two at most; what does not fit there fails here.
CLIENT_LINES, CLIENT_LINE_MAX, CLIENT_SRC_MAX, CLIENT_TEXTS, CLIENT_TEXT_MAX = 6, 70, 3, 2, 200
CLIENT_MEETING_RE = re.compile(r"발주처\s*(공정\s*)?회의|공정\s*회의")
CLIENT_AT_RE = re.compile(r"^([01]\d|2[0-3]):[0-5]\d$")
CLIENT_TIME_RE = re.compile(r"(오전|오후)?\s*(\d{1,2})(?::(\d{2})|\s*시(?:\s*(\d{1,2})\s*분|\s*(반))?)")
CLIENT_SRC_RE = re.compile(r"^(?:(today|yesterday|late|inProgress|calls|waiting|changed)\[(\d+)\]|week\[(\d+)\]\.items\[(\d+)\])$")
CLIENT_CANCELLED_RE = re.compile(r"취소|연기")
# Kept the same as ClientDraft.kt's MONEY and REASON.
CLIENT_MONEY_RE = re.compile(r"\d\s*(?:원|만|천|백|억|%|퍼센트|프로(?!젝|그))|[십백천만억]\s*원(?![가-힣]*형)|[십백천]\s*만(?![가-힣])|"
                             r"[일이삼사오육칠팔구십백천]\s*(?:억|퍼센트|프로(?!젝|그))|(?:비용|금액)[가-힣 ]*[일이삼사오육칠팔구십백천]{2}|"
                             r"(?:두|세|네|몇|\d)\s*배(?![가-힣]*[관선수전])|대금|기성|입금|선지급|단가")
CLIENT_REASON_RE = re.compile(r"때문|탓|실수(?!량|전)|달라(?![지진졌집질고는])|바람에|(?<!확)인해|관계로|사정")
# A date that is not settled. "쯤" and "정도" count only on the date itself ("9일쯤"), not on an hour or an amount ("5대 정도").
CLIENT_FUZZY_RE = re.compile(r"목표|예상|미정|불확실|확인 필요|재협의|이나 |(?:\d일|\d/\d{1,2}|[월화수목금토일]요일|주|초|순|말)\s*(?:쯤|정도|경)")
# A line with a date says how sure the date is.
CLIENT_GRADE_RE = re.compile(r"목표|예상|미정|예정|확정은 아닙니다")
CLIENT_WHEN_RE = re.compile(r"(?:이번|다음|다다음)\s?(?:주|달)|주말|연말|월말|글피|열흘|이틀|사흘|보름|오전|오후")
CLIENT_COUNT_RE = re.compile(r"(?<![가-힣])(?:한|두|세|네|다섯|여섯|일곱|여덟|아홉|열)\s?(?:대(?!상)|개|명|곳|장(?!소|비)|번|층|동|차례)")
CLIENT_PHRASES = ("정해지면 말씀드리겠습니다", "금액은 정리해 따로 말씀드리겠습니다", "확인 부탁드립니다")
CLIENT_PROMISE_RE = re.compile(r"겠습니다|드릴|드리|부탁")
CLIENT_DOING_RE = re.compile(r"[가-힣]+ 중(?! 하나| 한 | 어느)(?=입니다|이며|이고|이라|인|에|으로|[\s.,]|$)|[가-힣]{2,}중(?=입니다|이며|이고|이라|인\s|에|으로)")
CLIENT_GOING_RE = re.compile(r"([가-힣]+)하고 있")
CLIENT_PART_RE = re.compile(r"(\d{1,2})월\s*(초|중순|말|중)(?![가-힣]*일)")
# "1/27~29", "1월 27~29일", "1월 27일", "29일", "1/27": month (or none), day, last day of a range (or none).
CLIENT_DATE_RE = re.compile(r"(?<!\d)(\d{1,2})/(\d{1,2})\s*[~∼-]\s*(\d{1,2})(?![\d/])|(?:(\d{1,2})월\s*)?(\d{1,2})\s*(?:일)?\s*[~∼-]\s*(\d{1,2})\s*일|(?:(\d{1,2})월\s*)?(\d{1,2})\s*일|(?<!\d)(\d{1,2})/(\d{1,2})(?!\d)")
CLIENT_UNIT_RE = re.compile(r"(\d+(?:[.,]\d+)?)\s*(시|분|층|동|호|차|대|개|곳|명|주|번|회|장|단계|공구|구간|세대|월|mm|cm|m|톤)")
CLIENT_CLOCK_RE = re.compile(r"(?<!\d)\d{1,2}:\d{2}(?!\d)")
CLIENT_WEEKDAY_RE = re.compile(r"([월화수목금토일])요일")
CLIENT_NEAR = (("오늘", 0), ("내일", 1), ("모레", 2), ("어제", -1))
# Words in a `who` that name no one: titles, and what a side is called instead of its name.
CLIENT_TITLES = ("대표", "대표이사", "이사", "소장", "단장", "부장", "과장", "차장", "팀장", "실장", "반장", "사장", "전무", "상무", "주임", "대리", "기사", "사원", "직원", "담당자")
CLIENT_ROLES = ("발주처", "본사", "감리", "현장", "설계", "설비", "전기", "현장소장", "안전팀장", "감리단", "설계사", "시공사", "사무소", "사무실", "레미콘", "크레인", "지게차", "포크레인", "엘리베이터", "승강기", "협력사")


def squeeze(text):
    return re.sub(r"\s+", "", text)


def client_pack(lines):
    """The numbered lines as the phone puts them in texts (ClientDraft.pack): whole lines only."""
    out = []
    for i, line in enumerate(lines):
        s = f"{i + 1}. {line}"
        if out and len(out[-1]) + 1 + len(s) <= CLIENT_TEXT_MAX:
            out[-1] += "\n" + s
        else:
            out.append(s)
    return out


def client_names(report, ledger=None):
    """Company and person names the draft must not carry, without spaces: the report's own and the ledger's."""
    companies, people = set(), set()

    def person(v):
        # "바닥재 시공업체" describes a side; it is no name.
        if not isinstance(v, str) or v.strip().endswith(("업체", "담당")):
            return
        words = [w for w in re.split(r"[\s()/,]+", v) if w]
        for i, w in enumerate(words):
            title = max((t for t in CLIENT_TITLES if w.endswith(t)), key=len, default="")
            bare = w[:len(w) - len(title)]
            # Two-letter words of a `who` ("장비", "판넬") are words of the site, so a short name counts only with its title.
            if len(bare) >= 3:
                people.add(bare)
            elif bare and title:
                people.add(w)
            elif bare and i + 1 < len(words) and words[i + 1] in CLIENT_TITLES:
                people.add(w + words[i + 1])

    def company(v):
        if isinstance(v, str):
            companies.add(squeeze(re.sub(r"\((?:주|유)\)|㈜|주식회사|[()]", "", v)))
    for section in ("yesterday", "today", "check", "late", "calls", "waiting", "doneCheck"):
        for item in report.get(section) or [] if isinstance(report.get(section), list) else []:
            if isinstance(item, dict):
                person(item.get("who"))
                company(item.get("company"))
    if isinstance(ledger, dict):
        for c in ledger.get("companies") or []:
            if isinstance(c, dict):
                for v in [c.get("name")] + list(c.get("aliases") or []):
                    company(v)
        for p in ledger.get("people") or []:
            if isinstance(p, dict):
                company(p.get("company"))
                for v in [p.get("name")] + list(p.get("aliases") or []):
                    person(v)
    return {n for n in companies | people if len(n) >= 2 and n not in CLIENT_ROLES and n not in CLIENT_TITLES}


def client_dates(text):
    """The (month or None, day) pairs [text] names; the ends of a range each count."""
    out = []
    for m in CLIENT_DATE_RE.finditer(text):
        g = m.groups()
        if g[0]:
            out += [(int(g[0]), int(g[1])), (int(g[0]), int(g[2]))]
            continue
        g = g[3:]
        if g[1]:
            out += [(int(g[0]) if g[0] else None, int(g[1])), (int(g[0]) if g[0] else None, int(g[2]))]
        elif g[4]:
            out.append((int(g[3]) if g[3] else None, int(g[4])))
        else:
            out.append((int(g[5]), int(g[6])))
    return out


def client_source(report, src):
    """(text, date or None, usable) of a source place; None when there is no such line."""
    import datetime
    m = CLIENT_SRC_RE.match(src) if isinstance(src, str) else None
    if not m:
        return None
    try:
        if m.group(1):
            item = report[m.group(1)][int(m.group(2))]
            if isinstance(item, str):
                return item, None, True
            text = " ".join(item[k] for k in ("what", "status") if isinstance(item.get(k), str))
            return text, None, item.get("unsure") is not True and item.get("check") is not True
        group = report["week"][int(m.group(3))]
        text = group["items"][int(m.group(4))]
        return (text, datetime.date.fromisoformat(group["date"]), True) if isinstance(text, str) else None
    except (KeyError, IndexError, TypeError, ValueError, AttributeError):
        return None


def client_times(text):
    """The times in a schedule line as "HH:MM" ("10시", "오후 2시 반"; "2시" alone is the afternoon)."""
    out = set()
    for half, hour, minute, minute_word, thirty in CLIENT_TIME_RE.findall(text):
        h, mi = int(hour), int(minute or minute_word or (30 if thirty else 0))
        for v in ({h % 12 + 12} if half == "오후" else {h} if half or h > 6 else {h + 12}):
            out.add("%02d:%02d" % (v, mi))
    return out


def client_line_problems(p, text, sources, day, names):
    """Rule breaks of one line of the draft against its [sources] ([client_source])."""
    import datetime
    out = text_problems(p, text, banned=False)
    if len(text) > CLIENT_LINE_MAX:
        out.append(f"{p}: 한 줄 {len(text)}자 (최대 {CLIENT_LINE_MAX}자)")
    if "\n" in text:
        out.append(f"{p}: 줄바꿈")
    if not re.search(r"니다\.?$", text):
        out.append(f"{p}: '~니다'로 끝나지 않음")
    if CLIENT_MONEY_RE.search(text):
        out.append(f"{p}: 금액이나 대금 말")
    if CLIENT_REASON_RE.search(text):
        out.append(f"{p}: 이유를 대는 말")
    flat = squeeze(text)
    if any(n in flat for n in names):
        out.append(f"{p}: 업체나 사람 이름")
    rest = text
    for phrase in CLIENT_PHRASES:
        rest = rest.replace(phrase, "")
    if CLIENT_PROMISE_RE.search(rest):
        out.append(f"{p}: 정해진 세 말 밖의 약속이나 부탁")
    basis = " ".join(s[0] for s in sources)
    flat_basis = squeeze(basis)
    for m in CLIENT_GOING_RE.finditer(text):
        if m.group(1) not in flat_basis:
            out.append(f"{p}: 근거 줄에 없는 '~하고 있음'")
    for m in CLIENT_DOING_RE.finditer(text):
        if squeeze(m.group(0)) not in flat_basis:
            out.append(f"{p}: 근거 줄에 없는 '~중'")
    # Numbers: a date of the sources, or the number with its unit as a source has it; anything else is not known to be right.
    dates = {(d.month, d.day) for _, d, _ in sources if d}
    for m, d in client_dates(basis):
        dates.add((m, d))
        if m is None and day is not None:
            # "10일" of a source is the nearest such day, from a week back on.
            near = [x for x in (day + datetime.timedelta(days=n) for n in range(-7, 31)) if x.day == d]
            dates.update((x.month, x.day) for x in near[:1])
    days = {d for _, d in dates}
    if (client_dates(text) or CLIENT_WEEKDAY_RE.search(text)) and not CLIENT_GRADE_RE.search(text):
        out.append(f"{p}: 날짜가 있는데 예정, 목표, 예상, 미정이 없음")
    # "예정" for a date that its own part of a source calls a goal or a guess.
    parts = [(set(client_dates(x)) or ({(d.month, d.day)} if d else set()), x) for s, d, _ in sources for x in s.split(",")]
    for clause in re.split(r"[,.]", text):
        if "예정" in clause and any(d == d2 and (m is None or m2 is None or m == m2) and CLIENT_FUZZY_RE.search(x)
                                  for m, d in client_dates(clause) for have, x in parts for m2, d2 in have):
            out.append(f"{p}: 근거 줄은 목표나 예상인데 '예정'")
    for m in list(CLIENT_WHEN_RE.finditer(text)) + list(CLIENT_COUNT_RE.finditer(text)) + list(CLIENT_CLOCK_RE.finditer(text)):
        if squeeze(m.group(0)) not in flat_basis:
            out.append(f"{p}: 근거 줄에 없는 때나 수")
    left = text
    for m in CLIENT_PART_RE.finditer(text):
        if squeeze(m.group(0)) not in flat_basis:
            out.append(f"{p}: 근거 줄에 없는 날짜")
    left = CLIENT_PART_RE.sub(" ", left)
    for month, d in client_dates(left):
        if (month, d) not in dates and not (month is None and d in days):
            out.append(f"{p}: 근거 줄에 없는 날짜")
    left = CLIENT_CLOCK_RE.sub(" ", CLIENT_DATE_RE.sub(" ", left))
    units = {squeeze(m.group(0)) for m in CLIENT_UNIT_RE.finditer(basis)}
    for m in CLIENT_UNIT_RE.finditer(left):
        if squeeze(m.group(0)) not in units:
            out.append(f"{p}: 근거 줄에 없는 숫자")
    if re.search(r"\d", CLIENT_UNIT_RE.sub(" ", left)):
        out.append(f"{p}: 단위 없는 숫자")
    when = [d for _, d, _ in sources if d]
    for w in CLIENT_WEEKDAY_RE.findall(text):
        if w + "요일" not in basis and all("월화수목금토일"[d.weekday()] != w for d in when):
            out.append(f"{p}: 근거 줄에 없는 요일")
    for word, n in CLIENT_NEAR:
        if word in text and word not in basis and (day is None or day + datetime.timedelta(days=n) not in when):
            out.append(f"{p}: 근거 줄에 없는 '{word}'")
    return out


def check_client(report, ledger=None):
    """client (v7.1): the draft for the client's meeting. Every reason starts with "client", so the routine knows that the rest
    of the report is fine and drops only this key."""
    import datetime
    client = report["client"]
    if not isinstance(client, dict):
        return ["client: 객체가 아님"]
    out = [f"client.{k}: 모르는 키" for k in client if k not in ("at", "lines")]
    try:
        day = datetime.date.fromisoformat(report.get("day"))
    except (TypeError, ValueError):
        day = None
    week = report.get("week")
    meeting = [i for d in week if isinstance(d, dict) and d.get("date") == report.get("day") and isinstance(d.get("items"), list)
               for i in d["items"] if isinstance(i, str) and CLIENT_MEETING_RE.search(i) and not CLIENT_CANCELLED_RE.search(i)] if isinstance(week, list) else []
    if not meeting:
        out.append("client: 오늘 일정에 발주처 회의가 없음")
    at = client.get("at")
    if not isinstance(at, str) or (at and not CLIENT_AT_RE.match(at)):
        out.append("client.at: HH:MM도 빈 문자열도 아님")
    elif at and meeting and not any(at in client_times(i) for i in meeting):
        out.append("client.at: 그 일정 줄에 없는 시각")
    lines = client.get("lines")
    if not isinstance(lines, list):
        return out + ["client.lines: 배열이 아님"]
    if not 1 <= len(lines) <= CLIENT_LINES:
        out.append(f"client.lines: {len(lines)}줄 (1~{CLIENT_LINES}줄)")
    names = client_names(report, ledger)
    texts = []
    for i, line in enumerate(lines):
        p = f"client.lines[{i}]"
        if not isinstance(line, dict) or not isinstance(line.get("text"), str) or not line["text"].strip():
            out.append(f"{p}: text가 있는 객체가 아님")
            continue
        out += [f"{p}: 모르는 키" for k in line if k not in ("text", "src")]
        texts.append(line["text"])
        src = line.get("src")
        found = []
        if not isinstance(src, list) or not 1 <= len(src) <= CLIENT_SRC_MAX:
            out.append(f"{p}.src: 근거 줄이 1~{CLIENT_SRC_MAX}개가 아님")
        else:
            for j, x in enumerate(src):
                got = client_source(report, x)
                if got is None:
                    out.append(f"{p}.src[{j}]: 없는 자리")
                elif not got[2]:
                    out.append(f"{p}.src[{j}]: 확인 필요가 붙은 줄")
                else:
                    found.append(got)
        out += client_line_problems(p, line["text"], found, day, names)
    if len(client_pack(texts)) > CLIENT_TEXTS:
        out.append(f"client.lines: 카톡 글 {CLIENT_TEXTS}통에 들어가지 않음")
    return out


def check(report, file_day=None, ledger=None):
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
            if section == "late" and is_int(item.get("n")) and item["n"] < 1:
                out.append(f"{p}.n: 1 이상의 정수가 아님")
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
    if "client" in report:
        out += check_client(report, ledger)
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


def late_due(report, state, since):
    """v7.1.2 (tidy.md v21): how many of the state's records are late: from before yesterday 00:00 KST of the report's day, and
    summed up (doneMs, or atMs without one) after [since] (epoch ms). The state holds work records only."""
    import datetime
    records = state.get("records") if isinstance(state, dict) else None
    try:
        day = datetime.date.fromisoformat(report["day"])
    except (KeyError, TypeError, ValueError):
        return None
    if not is_int(since) or not isinstance(records, list):
        return None
    kst = datetime.timezone(datetime.timedelta(hours=9))
    end = int(datetime.datetime(day.year, day.month, day.day, tzinfo=kst).timestamp() * 1000) - 86_400_000

    def late(r):
        done = r["doneMs"] if is_int(r.get("doneMs")) else r["atMs"]
        return r["atMs"] < end and done > since
    return sum(1 for r in records if isinstance(r, dict) and is_int(r.get("atMs")) and late(r))


def read_state(path):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    except (OSError, ValueError):
        return None


def check_file(path, wrong=None, failed=None, quiet=None, ledger=None):
    name = os.path.basename(path)
    file_day = name[:-5] if name.endswith(".json") and DAY_RE.match(name[:-5]) else None
    try:
        with open(path, encoding="utf-8") as f:
            report = json.load(f)
    except OSError:
        return ["파일을 읽지 못함"]
    except ValueError:
        return ["JSON 형식이 깨짐"]
    return check(report, file_day, ledger) + check_wrong(report, wrong or set()) + check_quiet(report, quiet or set()) + check_failed(report, failed)


def drop_client(path):
    """Takes the client key out of the report at [path]; False when the file cannot be read or written."""
    report = read_state(path)
    if not isinstance(report, dict):
        return False
    report.pop("client", None)
    try:
        with open(path, "w", encoding="utf-8") as f:
            f.write(json.dumps(report, ensure_ascii=False, separators=(",", ":")) + "\n")
    except OSError:
        return False
    return True


def main(argv=None):
    args = list(sys.argv[1:] if argv is None else argv)
    if "--drop-client" in args:
        paths = [a for a in args if a != "--drop-client"]
        if len(paths) != 1 or not drop_client(paths[0]):
            print("report_check: client를 빼지 못함")
            return 2
        print(f"report_check: {os.path.basename(paths[0])} client를 뺌")
        return 0
    ledger = None
    if "--ledger" in args:
        k = args.index("--ledger")
        if k + 1 >= len(args):
            print("사용법: python3 tools/report_check.py report/YYYY-MM-DD.json [--ledger ledger/ledger.json]")
            return 2
        ledger = read_state(args[k + 1])
        del args[k:k + 2]
    late_since = None
    if "--late-since" in args:
        k = args.index("--late-since")
        # Not epoch milliseconds (13 digits), or no value (the end, another option or the report itself comes next): no lateDue
        # line. The count is for the self-report only: it never fails a report nor changes the exit code.
        value = args[k + 1] if k + 1 < len(args) and not args[k + 1].startswith("--") and not args[k + 1].endswith(".json") else None
        late_since = int(value) if value is not None and re.fullmatch(r"[1-9][0-9]{12}", value) else None
        del args[k:k + (1 if value is None else 2)]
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
        reasons = check_file(path, wrong, state_failed_n, quiet, ledger)
        name = os.path.basename(path)
        if reasons:
            failed = True
            print(f"report_check: {name} 실패 {len(reasons)}건")
            for r in reasons:
                print("- " + r)
            if all(r.startswith("client") for r in reasons):
                print("client만 실패")
        else:
            print(f"report_check: {name} 통과")
            due = late_due(read_state(path), state, late_since)
            if due is not None:
                print(f"lateDue: {due}")
            stale = stale_today(read_state(path), state)
            if stale is not None:
                print(f"staleToday: {stale}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
