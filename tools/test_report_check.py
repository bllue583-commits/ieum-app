import contextlib, datetime, io, json, os, sys, tempfile, unittest
sys.path.insert(0, os.path.dirname(__file__))
import report_check as rc


def good():
    """DESIGN_V5 1절's example report (ids filled in)."""
    return {"day": "2026-11-07", "generatedMs": 1793996000000, "tidyRev": 12,
            "head": {"calls": 7, "newChecks": 3, "todayChecks": 2, "issues": 2},
            "yesterday": [{"who": "△△철강 김민수 대표", "what": "철근 단가 재협의, 견적서 금요일까지 보내기로"},
                          {"who": "○○전기", "what": "배선 자재 내일 입고, 검수 입회 요청"}],
            "today": [{"id": "t_a1b2c3d4", "what": "견적서 보내기", "who": "△△철강", "since": "어제 요청", "status": "", "check": False},
                      {"id": "t_e5f6a7b8", "what": "안전 점검 서류", "who": "본사 박과장", "since": "3일 전 요청",
                       "status": "메일 발송 확인 완료", "check": False}],
            "inProgress": [{"what": "철근 단가 재견적: 업체 회신 대기, 금요일 계약 예정"}],
            "check": [{"what": "13층/30층 중 어느 쪽인지", "who": "△△철강"}]}


def board():
    """good() with the v12 sections (tidy.md 9-1, r25-1); every name and number made up."""
    r = good()
    r["inProgress"] = [{"what": "철근 단가 재견적", "status": "업체 회신 대기, 금요일 계약 예정", "days": 12},
                       {"what": "3층 슬래브 타설", "days": 3, "unsure": True}, {"what": "옛 형식 한 줄"}]
    r["calls"] = [{"who": "박하늘 과장", "company": "가나건설", "what": "거푸집 반입 시간 다시 묻기", "since": "11/5"},
                  {"who": "이도윤", "what": "견적 회신 독촉", "since": "어제", "unsure": True}]
    r["waiting"] = [{"who": "박하늘 과장", "company": "가나건설", "what": "수정 도면", "since": "10/20", "days": 18},
                    {"who": "최서준 대리", "company": "다라전기", "what": "배선 자재 견적서", "since": "11/4", "days": 3}]
    r["week"] = [{"date": "2026-11-07", "items": ["3층 슬래브 타설", "철근 반입 오전"]}, {"date": "2026-11-10", "items": ["소방 검사"]}]
    r["changed"] = ["철근 반입 11/9로 바뀜", "새 일 2건"]
    return r


def meeting():
    """board() on a day with the client's meeting, with the draft for it (tidy.md v20); every name and number made up."""
    r = board()
    r["inProgress"].append({"what": "승강기 설치와 검사", "status": "치수 확인 중, 11월 27~29일 검사 목표", "days": 9})
    r["week"] = [{"date": "2026-11-07", "items": ["10시 발주처 회의", "철근 반입 오전"]},
                 {"date": "2026-11-10", "items": ["소방 검사", "자재 차 하루 5대 정도"]}, {"date": "2026-11-11", "items": ["지붕 마무리 목표"]}]
    r["changed"] = ["전면 색판을 다시 붙이기로 함", "색판 나오는 날짜 없음", "창짝 11/12 반입 예상"]
    r["client"] = {"at": "10:00", "lines": [
        {"text": "전면 색판은 다시 시공합니다. 반입 날짜는 미정입니다.", "src": ["changed[0]", "changed[1]"]},
        {"text": "승강기 검사는 11월 27~29일이 목표입니다.", "src": ["inProgress[3]"]},
        {"text": "소방 검사는 10일 예정입니다.", "src": ["week[1].items[0]"]},
        {"text": "변경 금액은 정리해 따로 말씀드리겠습니다.", "src": ["changed[0]"]}]}
    return r


def kst(day, hour, minute=0):
    """Epoch ms of a time in November 2026, Korean time."""
    tz = datetime.timezone(datetime.timedelta(hours=9))
    return int(datetime.datetime(2026, 11, day, hour, minute, tzinfo=tz).timestamp() * 1000)


LEDGER = {"companies": [{"name": "정다운"}], "people": [{"name": "한가람 부장", "company": "라마 설비", "aliases": ["한 부장"]}, {"name": "장비 기사"}]}


class ReportCheckTest(unittest.TestCase):
    def assertBreaks(self, report, *fragments):
        got = rc.check(report)
        self.assertTrue(got, "expected a failure")
        for f in fragments:
            self.assertTrue(any(f in r for r in got), (f, got))

    def test_design_example_passes(self):
        self.assertEqual([], rc.check(good()))

    def test_empty_yesterday_passes(self):
        r = good()
        r["yesterday"] = []
        r["head"]["calls"] = 0
        self.assertEqual([], rc.check(r))
        r.update(today=[], inProgress=[], check=[])
        r["head"]["todayChecks"] = 0
        self.assertEqual([], rc.check(r))

    def test_too_many_lines(self):
        r = good()
        r["yesterday"] = [{"who": f"업체{i}", "what": "자재 입고"} for i in range(9)]
        self.assertBreaks(r, "yesterday: 9줄 (최대 8줄)")
        r = good()
        r["inProgress"] = [{"what": "공정 진행"}] * 21
        self.assertBreaks(r, "inProgress: 21줄 (최대 20줄)")

    def test_v12_board_passes_and_v11_still_passes(self):
        self.assertEqual([], rc.check(board()))
        self.assertEqual([], rc.check(good()), "every v12 key is optional")
        r = board()
        r.update(calls=[], waiting=[], week=[], changed=[])
        self.assertEqual([], rc.check(r))

    def test_v17_done_check_still_passes_for_one_version(self):
        r = board()
        r["doneCheck"] = [{"what": "안전 교육 일지 제출", "who": "본사"}]
        self.assertEqual([], rc.check(r))

    def test_stale_today_counts_lines_due_over_eight_days_ago(self):
        r = {"day": "2026-11-07", "today": [{"id": i} for i in ("a", "b", "c", "d", "e")]}
        state = {"tasks": [{"id": "a", "due": "2026-10-29"}, {"id": "b", "due": "2026-10-30"}, {"id": "c", "due": ""},
                           {"id": "d", "due": "다음 주"}, {"id": "z", "due": "2026-01-01"}]}
        self.assertEqual(1, rc.stale_today(r, state), "nine days ago counts, eight does not")
        self.assertIsNone(rc.stale_today(r, None))
        with tempfile.TemporaryDirectory() as d:
            report, st = os.path.join(d, "2026-11-07.json"), os.path.join(d, "state.json")
            with open(report, "w", encoding="utf-8") as f:
                json.dump(good(), f)
            with open(st, "w", encoding="utf-8") as f:
                json.dump({"tasks": [{"id": good()["today"][0]["id"], "due": "2026-10-01"}]}, f)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, rc.main([report, "--state", st]))
            self.assertEqual("staleToday: 1", out.getvalue().strip().splitlines()[-1])

    def test_v12_limits(self):
        r = board()
        r["calls"] = [{"who": "박하늘", "what": "전화", "since": "어제"}] * 11
        self.assertBreaks(r, "calls: 11줄 (최대 10줄)")
        r = board()
        r["waiting"] = [{"who": "박하늘", "what": "도면", "since": "어제", "days": 1}] * 21
        self.assertBreaks(r, "waiting: 21줄 (최대 20줄)")
        r = board()
        r["changed"] = ["바뀐 것"] * 7
        self.assertBreaks(r, "changed: 7줄 (최대 6줄)")
        r = board()
        r["week"][0]["items"] = ["일정"] * 7
        self.assertBreaks(r, "week[0].items: 7줄 (최대 6줄)")
        r = board()
        r["week"] = [{"date": f"2026-11-{d:02d}", "items": ["일정"]} for d in range(7, 15)]
        self.assertBreaks(r, "week: 8일 (최대 7일)", "week[7].date: 보고 날짜부터 7일 안이 아님")

    def test_v12_shapes(self):
        r = board()
        r["waiting"][0]["days"] = "18일째"
        self.assertBreaks(r, "waiting[0].days: 정수가 아님")
        r = board()
        del r["waiting"][1]["days"]
        self.assertBreaks(r, "waiting[1].days: 빠짐")
        r = board()
        r["inProgress"][0]["days"] = True
        self.assertBreaks(r, "inProgress[0].days: 정수가 아님")
        r = board()
        r["inProgress"][0]["days"] = -1
        self.assertBreaks(r, "inProgress[0].days: 0 이상의 정수가 아님")
        r = board()
        r["calls"][0]["unsure"] = "yes"
        self.assertBreaks(r, "calls[0].unsure: 참/거짓이 아님")
        r = board()
        r["calls"][0]["since"] = "지난주"
        self.assertBreaks(r, "calls[0].since: 날짜 표현이 아님")
        r = board()
        r["calls"][0]["phone"] = "x"
        self.assertBreaks(r, "calls[0].phone: 모르는 키")
        r = board()
        r["week"] = {"2026-11-07": ["타설"]}
        self.assertBreaks(r, "week: 배열이 아님")
        r = board()
        r["week"][0]["date"] = "11/7"
        self.assertBreaks(r, "week[0].date: YYYY-MM-DD 형식이 아님")
        r = board()
        r["week"][1]["date"] = "2026-11-07"
        self.assertBreaks(r, "week[1].date: 날짜순이 아님")
        r = board()
        r["week"][1]["items"] = []
        self.assertBreaks(r, "week[1].items: 비어 있음")
        r = board()
        r["week"][0]["date"] = "2026-11-06"
        self.assertBreaks(r, "week[0].date: 보고 날짜부터 7일 안이 아님")
        r = board()
        r["changed"] = [{"what": "바뀜"}]
        self.assertBreaks(r, "changed[0]: 문자열이 아님")

    def test_review_since_days_and_week_words(self):
        # r25 review: an unknown date stays as "" (the line is not dropped), the days follow the dates, a promise ahead is no wait.
        r = board()
        r["calls"][0]["since"] = ""
        r["waiting"][1]["since"] = ""
        self.assertEqual([], rc.check(r))
        r = board()
        r["waiting"][1]["days"] = 4
        self.assertBreaks(r, "waiting[1].days: 보고 날짜에서 약속한 날짜를 뺀 날 수(3)와 다름")
        r = board()
        r["waiting"][1].update(since="11/9", days=0)
        self.assertBreaks(r, "waiting[1].since: 약속한 날이 아직 오지 않음")
        r = board()
        r["waiting"][1].update(since="오늘", days=0)
        self.assertEqual([], rc.check(r))
        r = board()
        r["waiting"] = [{"who": "박하늘", "what": "견적", "since": "12/20", "days": 322}]
        self.assertEqual([], rc.check(r), "a later month/day far ahead is last year's")
        r = board()
        r["week"][0]["items"][0] = "구조 검토서 제출 기한"
        self.assertEqual([], rc.check(r))
        r["changed"][0] = "제출 기한 바뀜"
        self.assertBreaks(r, "changed[0]: 금지어 '기한'")

    def test_v12_waiting_oldest_first(self):
        r = board()
        r["waiting"].reverse()
        self.assertBreaks(r, "waiting: 오래된 것부터가 아님")

    def test_v12_doubt_is_a_flag_not_a_tail(self):
        for section, key in (("calls", "what"), ("waiting", "what"), ("inProgress", "status")):
            r = board()
            r[section][0][key] = "철근 13톤 (숫자 확인 필요)"
            self.assertBreaks(r, f"{section}[0].{key}: 확인 필요 꼬리 대신 unsure:true")
        r = board()
        r["calls"][0]["what"] = "견적 금액 (확인 필요)"
        self.assertBreaks(r, "calls[0].what: 확인 필요 꼬리")

    def test_v12_text_rules_and_lines(self):
        r = board()
        r["changed"][0] = "도면 회신 010-1234-5678"
        self.assertBreaks(r, "changed[0]: 전화번호로 보이는 숫자")
        r = board()
        r["week"][0]["items"][0] = "타설 · 반입"
        self.assertBreaks(r, "week[0].items[0]: 가운데 점이나 말줄임표")
        r = board()
        r["waiting"][0]["what"] = "도면 보내 준대요"
        self.assertBreaks(r, "waiting[0].what: 해요체")
        r = board()
        r["calls"][0]["what"] = "가" * (60 - len("가나건설 박하늘 과장: ") - len(" (11/5)") + 1)
        self.assertBreaks(r, "calls[0]: 한 줄 61자")
        r["calls"][0]["what"] = r["calls"][0]["what"][1:]
        self.assertEqual([], rc.check(r))
        r = board()
        r["inProgress"][0]["status"] = "가" * 60
        self.assertBreaks(r, "inProgress[0]: 한 줄")
        r = board()
        r["changed"][0] = "가" * 61
        self.assertBreaks(r, "changed[0]: 한 줄 61자")
        # Names are not held to the report style ("김하늘 대리님이요" is not a sentence ending).
        r = board()
        r["calls"][0]["company"] = "가나건설이에요"
        self.assertEqual([], rc.check(r))

    def test_line_over_sixty(self):
        r = good()
        r["yesterday"][0]["what"] = "가" * 60
        self.assertBreaks(r, "yesterday[0]: 한 줄")
        # The today line counts who, since and status with the title.
        r = good()
        r["today"][1]["status"] = "메일 발송 확인 완료, 첨부 서류 두 건 회신 받음, 원본 우편 발송 예정"
        self.assertBreaks(r, "today[1]: 한 줄")
        r = good()
        r["yesterday"][0]["what"] = "가" * (60 - len("△△철강 김민수 대표: "))
        self.assertEqual([], rc.check(r))

    def test_phone_numbers(self):
        for number in ("010-1234-5678", "01012345678", "010 1234 5678", "02-123-4567", "031)123-4567", "+82 10-1234-5678",
                       "070-1234-5678", "1588-1234"):
            r = good()
            r["yesterday"][1]["what"] = f"배선 자재 입고, {number}로 연락 요청"
            self.assertBreaks(r, "yesterday[1].what: 전화번호")
            r = good()
            r["check"][0]["who"] = f"김 소장 {number}"
            self.assertBreaks(r, "check[0].who: 전화번호")
        # Amounts, quantities, dates and floors are no phone numbers.
        r = good()
        r["yesterday"][1]["what"] = "철근 120톤 1,250만원, 11/12 반입, 2026-11-20 타설, 13층"
        self.assertEqual([], rc.check(r))

    def test_wider_separators_and_mail_addresses(self):
        """r15-4 (L10): three separator signs between the parts, and mail addresses."""
        for number in ("010 - 1234 - 5678", "(031) 123-4567", "02 .123. 4567"):
            r = good()
            r["yesterday"][1]["what"] = f"배선 자재 입고, {number}로 연락 요청"
            self.assertBreaks(r, "yesterday[1].what: 전화번호")
        for mail in ("kim.ms@steel.co.kr", "a_b+1@x-y.com"):
            r = good()
            r["today"][0]["what"] = f"견적서 {mail}로 보내기"
            self.assertBreaks(r, "today[0].what: 메일 주소")
            self.assertFalse(any(mail in x for x in rc.check(r)))
        r = good()
        r["yesterday"][1]["what"] = "철근 120톤 1,250만원, 11/12 반입, 2026-11-20 타설, 13층 @현장"
        self.assertEqual([], rc.check(r))

    def test_reasons_never_carry_the_text(self):
        r = good()
        r["yesterday"][1]["what"] = "010-1234-5678로 연락 요청"
        self.assertFalse(any("1234" in x for x in rc.check(r)))

    def test_english_status_value(self):
        for word in ("FAILED", "needs_confirmation", "done", "PENDING"):
            r = good()
            r["today"][0]["status"] = f"{word}"
            self.assertBreaks(r, "today[0].status: 영어 상태값")
        # An English company name is no status value.
        r = good()
        r["yesterday"][1]["who"] = "Ready Mix 레미콘"
        self.assertEqual([], rc.check(r))

    def test_banned_words_and_signs(self):
        cases = [("what", "견적서 보내기, 기한 오늘", "금지어 '기한'"), ("status", "회신 기한 지남", "금지어 '지남'"),
                 ("status", "3일 지났어요", "금지어 '지났'"), ("what", "서류 정리 · 제출", "가운데 점"),
                 ("what", "서류 정리…", "가운데 점이나 말줄임표"), ("status", "금요일까지", "'까지'로 끝나는"),
                 ("status", "메일 보냈어요", "해요체")]
        for key, value, reason in cases:
            r = good()
            r["today"][0][key] = value
            self.assertBreaks(r, f"today[0].{key}: {reason}")

    def test_format_and_fields(self):
        r = good()
        del r["head"]
        self.assertBreaks(r, "head: 빠짐")
        r = good()
        r["day"] = "2026-11-7"
        self.assertBreaks(r, "day: YYYY-MM-DD")
        r = good()
        r["today"][0]["check"] = "false"
        self.assertBreaks(r, "today[0].check: 참/거짓")
        r = good()
        r["today"][0]["since"] = "11월 4일"
        self.assertBreaks(r, "today[0].since: 요청 날짜 표현")
        r = good()
        r["head"]["todayChecks"] = 5
        self.assertBreaks(r, "head.todayChecks: today 줄 수와 다름")
        r = good()
        r["yesterday"][0]["extra"] = "x"
        self.assertBreaks(r, "yesterday[0].extra: 모르는 키")
        r = good()
        r["generatedMs"] = True
        self.assertBreaks(r, "generatedMs")
        self.assertEqual(["맨 위가 JSON 객체가 아님"], rc.check([]))

    def test_file_and_exit_code(self):
        with tempfile.TemporaryDirectory() as d:
            ok = os.path.join(d, "2026-11-07.json")
            with open(ok, "w", encoding="utf-8") as f:
                json.dump(good(), f, ensure_ascii=False)
            self.assertEqual(0, rc.main([ok]))
            other_day = os.path.join(d, "2026-11-08.json")
            with open(other_day, "w", encoding="utf-8") as f:
                json.dump(good(), f, ensure_ascii=False)
            self.assertEqual(["day: 파일 이름의 날짜와 다름"], rc.check_file(other_day))
            self.assertEqual(1, rc.main([other_day]))
            broken = os.path.join(d, "2026-11-09.json")
            with open(broken, "w", encoding="utf-8") as f:
                f.write("{")
            self.assertEqual(["JSON 형식이 깨짐"], rc.check_file(broken))
            self.assertEqual(1, rc.main([ok, broken]))
            self.assertEqual(2, rc.main([]))

    def test_v8_pending_and_late(self):
        """tidy.md v8 (DESIGN_V7 3.2 M3, M4): head.pendingCalls and late[] pass, are optional and are checked like the rest."""
        r = good()
        r["head"]["pendingCalls"] = 9
        r["late"] = [{"who": "○○전기 이과장", "what": "분전반 교체 일정 확정, 다음 주 화요일 시공"}]
        self.assertEqual([], rc.check(r))
        r["late"] = []
        self.assertEqual([], rc.check(r))
        self.assertEqual([], rc.check(good()), "a v7 report without them still passes")
        bad = good()
        bad["head"]["pendingCalls"] = -1
        self.assertBreaks(bad, "head.pendingCalls: 0 이상의 정수가 아님")
        bad["head"]["pendingCalls"] = "9"
        self.assertBreaks(bad, "head.pendingCalls: 0 이상의 정수가 아님")
        r["late"] = [{"who": f"업체{i}", "what": "도면 회신"} for i in range(6)]
        self.assertBreaks(r, "late: 6줄 (최대 5줄)")
        r["late"] = [{"who": "○○전기", "what": "회신 받아요"}]
        self.assertBreaks(r, "late[0].what: 해요체")
        r["late"] = [{"who": "○○전기", "what": "가" * 60}]
        self.assertBreaks(r, "late[0]: 한 줄")
        r["late"] = [{"who": "○○전기", "what": "010-1234-5678로 회신"}]
        self.assertBreaks(r, "late[0].what: 전화번호")
        r["late"] = [{"who": "", "what": "회신"}]
        self.assertBreaks(r, "late[0].who: 비어 있음")
        r["late"] = [{"who": "○○전기", "what": "회신", "atMs": 1}]
        self.assertBreaks(r, "late[0].atMs: 모르는 키")

    def test_v21_late_count(self):
        """tidy.md v21 (v7.1.2): late[].n, how many calls and messages a line joins; optional, a whole number from 1 on."""
        r = good()
        r["late"] = [{"who": "가나건설", "what": "철근 반입 날짜 정함", "n": 12}, {"who": "다라전기", "what": "도면 회신", "n": 1},
                     {"who": "박하늘 과장", "what": "검수 일정 물음"}]
        self.assertEqual([], rc.check(r))
        for bad in (True, "2", 2.0, None):
            r["late"][0]["n"] = bad
            self.assertBreaks(r, "late[0].n: 정수가 아님")
        for bad in (0, -1):
            r["late"][0]["n"] = bad
            self.assertBreaks(r, "late[0].n: 1 이상의 정수가 아님")
        # The way out of tidy.md 9-1: without n, then without the lines.
        del r["late"][0]["n"]
        self.assertEqual([], rc.check(r))
        r["yesterday"][0]["n"] = 1
        self.assertBreaks(r, "yesterday[0].n: 모르는 키")

    def lines(self, report, state, *args):
        """The checker's printed lines for [report] with [state] (made-up data)."""
        with tempfile.TemporaryDirectory() as d:
            path, st = os.path.join(d, report["day"] + ".json"), os.path.join(d, "state.json")
            for p, o in ((path, report), (st, state)):
                with open(p, "w", encoding="utf-8") as f:
                    json.dump(o, f, ensure_ascii=False)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, rc.main([path, "--state", st, *args]))
            return out.getvalue().strip().splitlines()

    def test_v21_one_day_the_analysis_stopped(self):
        """The analysis stopped on 11/5 and came back on the 6th: the 7th tells the calls of the 5th, which no report had."""
        state = {"tasks": [], "generatedMs": kst(7, 4, 58), "records":
                 [{"key": f"a{i}", "atMs": kst(5, 9 + i), "doneMs": kst(6, 11)} for i in range(8)]  # late
                 + [{"key": "b", "atMs": kst(4, 15), "doneMs": kst(4, 16)}]  # told on the 5th
                 + [{"key": "c", "atMs": kst(6, 10), "doneMs": kst(6, 11)}]}  # yesterday's own
        r = good()
        r["late"] = [{"who": "가나건설", "what": "철근 반입 날짜 정함", "n": 5}, {"who": "다라전기", "what": "도면 회신", "n": 3}]
        # The tidy of the 6th read a state of 04:58 and wrote its report at 05:20: the earlier of 04:58 and 04:50.
        since = min(kst(6, 4, 58), kst(6, 5, 20) - 30 * 60_000)
        got = self.lines(r, state, "--late-since", str(since))
        self.assertEqual(["lateDue: 8", "staleToday: 0"], got[-2:], "staleToday stays the last line")
        self.assertEqual("staleToday: 0", self.lines(r, state)[-1])
        self.assertFalse(any("lateDue" in x for x in self.lines(r, state)))
        self.assertFalse(any("lateDue" in x for x in self.lines(r, state, "--late-since", "없음")), "not a number fails nothing")

    def test_v21_a_wrong_or_missing_late_since(self):
        """It only leaves the lateDue line out: the exit code is the report's own, good or bad."""
        state = {"tasks": [], "records": [{"key": "a", "atMs": kst(4, 9), "doneMs": kst(6, 9)}]}
        bad = good()
        bad["today"][0]["tag"] = "urgent"
        ms = str(kst(5, 5))
        with tempfile.TemporaryDirectory() as d:
            st = os.path.join(d, "state.json")
            with open(st, "w", encoding="utf-8") as f:
                json.dump(state, f)
            for name, r, code in (("good", good(), 0), ("bad", bad, 1)):
                os.makedirs(os.path.join(d, name))
                p = os.path.join(d, name, "2026-11-07.json")
                with open(p, "w", encoding="utf-8") as f:
                    json.dump(r, f, ensure_ascii=False)
                def run(*args):
                    out = io.StringIO()
                    with contextlib.redirect_stdout(out):
                        got = rc.main(list(args))
                    return got, "lateDue" in out.getvalue()
                self.assertEqual((code, code == 0), run(p, "--state", st, "--late-since", ms), name)
                for v in ("0", ms[:10], ms + "0", "-" + ms, "", "없음"):
                    self.assertEqual((code, False), run(p, "--state", st, "--late-since", v), f"{name} {v!r}")
                for args in ((p, "--state", st, "--late-since"), (p, "--late-since", "--state", st), ("--state", st, "--late-since", p)):
                    self.assertEqual((code, False), run(*args), f"{name}: no value")

    def test_v21_four_days_without_a_tidy(self):
        """The calls were analysed each day, only the tidy did not run from the 3rd to the 6th: its last report is the 2nd's."""
        state = {"tasks": [], "generatedMs": kst(7, 4, 58), "records":
                 [{"key": f"d{d}{i}", "atMs": kst(d, 10 + i), "doneMs": kst(d, 11 + i)} for d in range(1, 7) for i in range(5)]}
        r = good()
        r["late"] = [{"who": f"업체{i}", "what": "자재 입고 일정 정함", "n": 4} for i in range(5)]
        got = self.lines(r, state, "--late-since", str(kst(2, 4, 50)))
        self.assertEqual("lateDue: 20", got[-2], "the 2nd to the 5th; the 1st was told, the 6th is yesterday")
        # 24 hours back, as before v21, found none of the first three days.
        self.assertEqual("lateDue: 0", self.lines(r, state, "--late-since", str(kst(6, 5, 5)))[-2])

    def test_v21_late_due_edges(self):
        r = {"day": "2026-11-07"}
        def due(*records):
            return rc.late_due(r, {"records": list(records)}, kst(5, 5))
        self.assertEqual(1, due({"atMs": kst(6, 0) - 1, "doneMs": kst(6, 8)}, {"atMs": kst(6, 0), "doneMs": kst(6, 8)}), "yesterday 00:00 in Korea")
        self.assertEqual(1, due({"atMs": kst(4, 9), "doneMs": kst(5, 5)}, {"atMs": kst(4, 9), "doneMs": kst(5, 5) + 1}), "after, not at")
        self.assertEqual(1, due({"atMs": kst(5, 9), "doneMs": None}, {"atMs": kst(4, 9)}, {"doneMs": kst(6, 1)}, "x"), "without doneMs the call's own time")
        self.assertIsNone(rc.late_due(r, None, 1))
        self.assertIsNone(rc.late_due(r, {"records": []}, None))
        self.assertIsNone(rc.late_due({"day": "?"}, {"records": []}, 1))

    def test_v9_tags_and_ten_lines(self):
        """tidy.md v9 (r18): today[].tag is one of five, in their order, and today has 10 lines at most; a v8 report still passes."""
        r = good()
        r["today"][0]["tag"] = "important"
        r["today"][1]["tag"] = "request"
        self.assertEqual([], rc.check(r))
        self.assertEqual([], rc.check(good()), "a v8 report without tags still passes")
        r["today"] = [{"id": f"t_{i}", "what": "서류 보내기", "who": "△△철강", "since": "어제 요청", "status": "", "check": False,
                       "tag": "request"} for i in range(10)]
        r["head"]["todayChecks"] = 10
        self.assertEqual([], rc.check(r))
        r["today"].append(dict(r["today"][0], id="t_x"))
        r["head"]["todayChecks"] = 11
        self.assertBreaks(r, "today: 11줄 (최대 10줄)")
        bad = good()
        bad["today"][0]["tag"] = "urgent"
        self.assertBreaks(bad, "today[0].tag: 분류 부호가 아님")
        bad["today"][0]["tag"] = "waiting"
        self.assertBreaks(bad, "today[0].tag: 분류 부호가 아님")
        bad["today"][0]["tag"] = 1
        self.assertBreaks(bad, "today[0].tag: 분류 부호가 아님")
        order = good()
        order["today"][0]["tag"] = "optional"
        order["today"][1]["tag"] = "important"
        self.assertBreaks(order, "today: tag 순서가 아님")
        self.assertEqual(("important", "confirm", "request", "regular", "optional"), rc.TAGS)
        # 11/13: important is three lines at most (the first v9 report tagged 8 of 10).
        many = good()
        many["today"] = [{"id": f"t_{i}", "what": "서류 보내기", "who": "△△철강", "since": "어제 요청", "status": "", "check": False,
                          "tag": "important" if i < 4 else "request"} for i in range(6)]
        many["head"]["todayChecks"] = 6
        self.assertBreaks(many, "today: important가 3줄을 넘음")
        many["today"][3]["tag"] = "request"
        self.assertEqual([], rc.check(many))
        got = rc.check(bad)
        self.assertFalse(any("서류" in g or "견적" in g for g in got), "reasons only")


    def test_v14_state_quiet_items_stay_out_of_today(self):
        self.assertEqual({"a"}, rc.quiet_ids({"quiet": [{"id": "a", "title": "x"}, "b", 3]}))
        for none in ({}, {"quiet": None}, None, {"quiet": "a"}):
            self.assertEqual(set(), rc.quiet_ids(none))
        report = {"today": [{"id": "a"}, {"id": "b"}, {"id": 3}, "x"]}
        self.assertEqual(["today[0].id: 조용해진 일(state quiet)"], rc.check_quiet(report, {"a"}))
        self.assertEqual([], rc.check_quiet(report, set()))

    def test_v10_state_wrong_items_stay_out_of_today(self):
        """tidy.md v10 (v3.9 r20): with --state, a today line that is an item marked [틀렸어요] fails; no state file is no failure."""
        with tempfile.TemporaryDirectory() as d:
            report = os.path.join(d, "2026-11-07.json")
            with open(report, "w", encoding="utf-8") as f:
                json.dump(good(), f, ensure_ascii=False)
            state = os.path.join(d, "state.json")
            with open(state, "w", encoding="utf-8") as f:
                json.dump({"wrong": [{"id": "t_e5f6a7b8", "title": "안전 점검 서류", "company": None, "createdMs": 1, "wrongMs": 2}]}, f, ensure_ascii=False)
            reasons = rc.check_file(report, rc.wrong_ids(rc.read_state(state)))
            self.assertEqual(["today[1].id: 틀린 일로 뺀 일(state wrong)"], reasons)
            self.assertEqual(1, rc.main([report, "--state", state]))
            self.assertEqual(0, rc.main([report, "--state", os.path.join(d, "none.json")]))
            self.assertEqual(0, rc.main([report]))
            self.assertEqual(2, rc.main([report, "--state"]))
        self.assertEqual({"a", "b"}, rc.wrong_ids({"wrong": [{"id": "a"}, "b", 3]}))
        self.assertEqual(set(), rc.wrong_ids({"wrong": None}))
    def test_v11_failed_calls(self):
        """tidy.md v11 (v4.0 r21-1): head.failedCalls is optional, a non-negative integer, and with --state the state's
        pending.yesterdayFailed (0 when the state has none)."""
        r = good()
        r["head"]["failedCalls"] = 2
        self.assertEqual([], rc.check(r))
        r["head"]["failedCalls"] = -1
        self.assertBreaks(r, "head.failedCalls")
        r["head"]["failedCalls"] = "2"
        self.assertBreaks(r, "head.failedCalls")
        with tempfile.TemporaryDirectory() as d:
            report = os.path.join(d, "2026-11-07.json")
            r["head"]["failedCalls"] = 2
            with open(report, "w", encoding="utf-8") as f:
                json.dump(r, f, ensure_ascii=False)
            state = os.path.join(d, "state.json")
            with open(state, "w", encoding="utf-8") as f:
                json.dump({"pending": {"yesterdayCalls": 1, "yesterdayMin": 3, "yesterdayFailed": 2}}, f)
            self.assertEqual(0, rc.main([report, "--state", state]))
            with open(state, "w", encoding="utf-8") as f:
                json.dump({"pending": {"yesterdayCalls": 1, "yesterdayMin": 3}}, f)
            self.assertEqual(["head.failedCalls: state의 pending.yesterdayFailed와 다름"],
                             rc.check_file(report, set(), rc.state_failed(rc.read_state(state))))
            self.assertEqual(1, rc.main([report, "--state", state]))
            self.assertEqual(0, rc.main([report]), "without a state only the format is checked")
            del r["head"]["failedCalls"]
            with open(report, "w", encoding="utf-8") as f:
                json.dump(r, f, ensure_ascii=False)
            self.assertEqual(0, rc.main([report, "--state", state]), "a v10 report without the key passes")
        self.assertIsNone(rc.state_failed(None))
        self.assertEqual(0, rc.state_failed({"pending": None}))

    def client_line(self, text, *src):
        r = meeting()
        r["client"]["lines"] = [{"text": text, "src": list(src or ("changed[0]",))}]
        return rc.check(r, ledger=LEDGER)

    def test_v20_client_draft_passes_and_a_report_without_it_too(self):
        self.assertEqual([], rc.check(meeting(), "2026-11-07", LEDGER))
        r = meeting()
        del r["client"]
        self.assertEqual([], rc.check(r))
        r = meeting()
        r["client"]["at"] = ""
        self.assertEqual([], rc.check(r))

    def test_v20_client_shape(self):
        r = meeting()
        r["week"][0]["items"][0] = "10시 업체 회의"
        self.assertBreaks(r, "client: 오늘 일정에 발주처 회의가 없음")
        r = meeting()
        r["client"]["at"] = "11:00"
        self.assertBreaks(r, "client.at: 그 일정 줄에 없는 시각")
        r["client"]["at"] = "10시"
        self.assertBreaks(r, "client.at: HH:MM")
        for bad in ([], [{"text": "다시 시공합니다.", "src": ["changed[0]"]}] * 7, "글"):
            r = meeting()
            r["client"]["lines"] = bad
            self.assertBreaks(r, "client.lines")
        long = "전면 " + "색판 " * 22 + "시공합니다."
        self.assertTrue(rc.check({**meeting(), "client": {"at": "", "lines": [{"text": long, "src": ["changed[0]"]}]}}))
        five = "가" * 65 + "합니다."  # 69 letters: five of them take three texts
        r = meeting()
        r["client"]["lines"] = [{"text": five, "src": ["changed[0]"]}] * 5
        self.assertEqual(["client.lines: 카톡 글 2통에 들어가지 않음"], rc.check(r))
        r["client"]["lines"] = [{"text": five, "src": ["changed[0]"]}] * 4
        self.assertEqual([], rc.check(r))
        r = meeting()
        r["client"]["more"] = 1
        self.assertBreaks(r, "client.more: 모르는 키")
        self.assertTrue(self.client_line("다시 시공"))

    def test_v20_client_times(self):
        for line, want in (("오후 2시 발주처 회의", {"14:00"}), ("발주처 회의 10:30", {"10:30"}), ("2시 반 공정회의", {"14:30"}),
                           ("오전 9시 30분 회의", {"09:30"}), ("오후 12시 회의", {"12:00"})):
            self.assertEqual(want, rc.client_times(line), line)

    def test_v20_client_words_that_must_not_go_out(self):
        for text in ("추가 비용은 1,450만 원입니다.", "추가 비용은 300~400만 원 예상입니다.", "비용이 10% 늘어납니다.", "천만 원이 더 듭니다.",
                     "이번 달 기성을 정리했습니다.", "업체 대금을 확인했습니다."):
            self.assertTrue(any("금액" in x for x in self.client_line(text)), text)
        for text in ("실이 달라 다시 시공합니다.", "자재 때문에 늦어집니다.", "업체 사정으로 늦어집니다."):
            self.assertTrue(any("이유" in x for x in self.client_line(text)), text)
        self.assertEqual([], self.client_line("색이 달라집니다."))
        for text in ("가나건설이 다시 시공합니다.", "박하늘 과장이 시공합니다.", "정다운이 시공합니다.", "라마설비가 시공합니다.", "한가람 부장이 봅니다."):
            self.assertTrue(any("이름" in x for x in self.client_line(text)), text)
        self.assertEqual([], self.client_line("발주처 확인 뒤 장비로 시공합니다."), "a side's role and a word of the site are no names")
        for text in ("받는 대로 알려 드리겠습니다.", "빨리 답을 부탁드립니다.", "내용을 정리하겠습니다."):
            self.assertTrue(any("약속" in x for x in self.client_line(text)), text)
        self.assertEqual([], self.client_line("정해지면 말씀드리겠습니다."))

    def test_v20_client_numbers_and_state_come_from_the_source_line(self):
        for text in ("두께는 1450입니다.", "두께 225로 시공합니다."):
            self.assertTrue(any("단위 없는" in x for x in self.client_line(text)), text)
        self.assertEqual([], self.client_line("자재 차가 하루 5대 정도 들어옵니다.", "week[1].items[1]"))
        self.assertTrue(any("없는 숫자" in x for x in self.client_line("자재 차가 6대 들어옵니다.", "week[1].items[1]")))
        self.assertTrue(any("없는 날짜" in x for x in self.client_line("12일 검사가 있습니다.", "week[1].items[0]")))
        self.assertTrue(any("없는 날짜" in x for x in self.client_line("12월 10일 검사가 있습니다.", "week[1].items[0]")))
        self.assertTrue(any("없는 날짜" in x for x in self.client_line("검사는 12월 초입니다.", "week[1].items[0]")))
        self.assertEqual([], self.client_line("창짝은 11월 12일 반입 예상이며 확정은 아닙니다.", "changed[2]"))
        self.assertTrue(any("'예정'" in x for x in self.client_line("창짝은 12일 반입 예정입니다.", "changed[2]")))
        for text in ("반입을 앞당기는 중입니다.", "날짜를 확인 중입니다.", "날짜를 협의중입니다."):
            self.assertTrue(any("~중" in x for x in self.client_line(text)), text)
        self.assertEqual([], self.client_line("승강기 치수는 확인 중입니다.", "inProgress[3]"))
        self.assertTrue(any("요일" in x for x in self.client_line("소방 검사는 금요일입니다.", "week[1].items[0]")))
        self.assertEqual([], self.client_line("소방 검사는 화요일 예정입니다.", "week[1].items[0]"))
        self.assertTrue(any("내일" in x for x in self.client_line("소방 검사는 내일입니다.", "week[1].items[0]")))

    def client_from(self, text, *lines, date=None):
        """One line of the draft from made-up source lines (of changed[], or of the schedule of [date])."""
        r = meeting()
        if date:
            r["week"][1] = {"date": date, "items": list(lines)}
            src = [f"week[1].items[{i}]" for i in range(len(lines))]
        else:
            r["changed"] = list(lines)
            src = [f"changed[{i}]" for i in range(len(lines))]
        r["client"]["lines"] = [{"text": text, "src": src}]
        return rc.check(r, ledger=LEDGER)

    def test_v20_client_review_what_must_not_pass(self):
        for text, *lines in (
                ("반입은 3월 10일 예정입니다.", "10일 반입"), ("반입은 다음 주입니다.", "자재 반입"), ("반입은 월말입니다.", "자재 반입"),
                ("검사는 10일 오전 2시 예정입니다.", "10일 오후 2시 검사"),
                ("반입은 12일 예정이며 이어서 시공합니다.", "반입 12일 목표"), ("반입은 12일 예정으로 준비했습니다.", "반입 12일 목표"),
                ("12일에 반입합니다.", "반입 12일 목표"), ("12일에 반입합니다.", "반입 12일"), ("자재는 12일 입고 예정입니다.", "자재 12일이나 13일 입고"),
                ("추가 비용은 삼천만 정도입니다.", "추가 비용"), ("추가 비용은 천오백 정도입니다.", "추가 비용"), ("비용이 이십 퍼센트 늘어납니다.", "추가 비용"),
                ("비용이 오 프로 늘어납니다.", "추가 비용"), ("비용이 두 배로 늘어납니다.", "추가 비용"), ("반입은 다섯 대입니다.", "반입 3대"),
                ("날짜를 협의하고 있습니다.", "날짜 없음"), ("날짜를 확인중에 있습니다.", "날짜 없음"), ("날짜는 협의 중으로 정해지면 말씀드리겠습니다.", "날짜 없음")):
            self.assertTrue(self.client_from(text, *lines), text)

    def test_v20_client_review_what_must_pass(self):
        for text, *lines in (
                ("색상을 확인해 주시면 시공합니다.", "색상 확인 뒤 시공"), ("색을 바꿔 달라고 하신 곳은 다시 시공합니다.", "색을 바꿔 달라고 함"),
                ("화장실수전을 시공합니다.", "화장실 수전 시공"), ("두 가지 중 하나를 정해 주시면 시공합니다.", "두 가지 중 하나로"),
                ("검사는 12일 예정입니다. 반입 날짜는 미정입니다.", "검사 12일", "반입 날짜 미정"), ("창짝은 12일 반입 예정입니다.", "창짝 11/12 반입 예정, 색은 미정"),
                ("자재는 12일 반입 예정입니다.", "12일 반입, 하루 5대 정도"), ("반입은 11월 12일 예정입니다.", "12일 반입"),
                ("검사는 1월 27~29일 예정입니다.", "검사 1/27~29"), ("2단계 공사를 시작합니다.", "2단계 공사 시작"), ("검사는 14:00입니다.", "14:00 검사"),
                ("두 배관을 다시 시공합니다.", "배관 재시공"), ("현장 확인 뒤 다시 시공합니다.", "현장 확인 뒤 재시공")):
            self.assertEqual([], self.client_from(text, *lines), text)
        self.assertEqual([], self.client_from("전면은 10일 통제 예정입니다.", "차 하루 5대 정도, 전면 통제", date="2026-11-10"))
        self.assertTrue(self.client_from("마무리는 10일 예정입니다.", "마무리 목표", date="2026-11-10"))

    def test_v20_client_names_in_the_ledger(self):
        ledger = {"companies": [{"name": "(주)사아토건", "aliases": ["마바전기", None]}, {"name": ["x"]}],
                  "people": [{"name": "윤도현부장"}, {"name": "오 부장"}, {"name": "허준 과장"}, {"name": "이상무"}, {"name": "장비"}]}
        r = meeting()
        r["calls"][0]["company"] = "본사"
        r["waiting"][0]["who"] = "바닥재 담당"
        names = rc.client_names(r, ledger)
        for n in ("사아토건", "마바전기", "윤도현", "오부장", "허준과장", "이상무", "이도윤"):
            self.assertIn(n, names)
        for n in ("본사", "바닥재", "장비", "부장"):
            self.assertNotIn(n, names)

    def test_v20_client_meeting_called_off(self):
        r = meeting()
        r["week"][0]["items"][0] = "10시 발주처 회의 취소"
        self.assertBreaks(r, "client: 오늘 일정에 발주처 회의가 없음")

    def test_v20_client_sources(self):
        for src, why in (("changed[9]", "없는 자리"), ("check[0]", "없는 자리"), ("week[1]", "없는 자리"), (3, "없는 자리"), ("inProgress[1]", "확인 필요")):
            self.assertTrue(any(why in x for x in self.client_line("다시 시공합니다.", src)), src)
        r = meeting()
        r["client"]["lines"][0]["src"] = []
        self.assertBreaks(r, "client.lines[0].src")

    def test_v20_reasons_carry_no_words_and_the_key_can_be_dropped(self):
        r = meeting()
        r["client"]["lines"][0]["text"] = "가나건설이 1,450만 원에 시공합니다."
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "2026-11-07.json")

            def run(*args):
                out = io.StringIO()
                with contextlib.redirect_stdout(out):
                    code = rc.main([path, *args])
                return code, out.getvalue()

            def write(o):
                with open(path, "w", encoding="utf-8") as f:
                    json.dump(o, f, ensure_ascii=False)
            write(r)
            code, out = run()
            self.assertEqual(1, code)
            self.assertIn("client만 실패", out)
            self.assertNotIn("가나", out)
            self.assertNotIn("450", out)
            write({**r, "tidyRev": -1})
            self.assertNotIn("client만 실패", run()[1])
            write(r)
            self.assertEqual(0, run("--drop-client")[0])
            self.assertEqual(0, run()[0])
            del r["client"]
            with open(path, encoding="utf-8") as f:
                self.assertEqual(r, json.load(f))
            ledger = os.path.join(d, "ledger.json")
            with open(ledger, "w", encoding="utf-8") as f:
                json.dump(LEDGER, f, ensure_ascii=False)
            r = meeting()
            r["client"]["lines"][0]["text"] = "정다운이 시공합니다."
            write(r)
            self.assertEqual(0, run()[0], "not in the report, so only the ledger knows it")
            self.assertEqual(1, run("--ledger", ledger)[0])


if __name__ == "__main__":
    unittest.main()
