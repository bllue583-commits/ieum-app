"""r18 (user 11/13): the morning report's web view, docs/report/index.html.

The phone puts the masked report in the URL fragment (#d=): zlib deflate, then base64url without padding
(KakaoReport.packWeb; its own round trip is in KakaoReportTest). Here: the page's decoder (the DECODE block, run in node
when node 18 or later is there) gives back the same JSON from a fragment made the phone's way, the page draws old and new
reports (its script in node over a small stand-in for the document), and it calls nothing outside itself (no address at all, a
policy that allows only the font and logo files beside the page, noindex, no-referrer).
"""
import base64, json, os, re, shutil, subprocess, tempfile, unittest, zlib

PAGE = os.path.join(os.path.dirname(__file__), "..", "docs", "report", "index.html")


def page():
    with open(PAGE, encoding="utf-8") as f:
        return f.read()


def pack(obj):
    """What the phone does: compact JSON, zlib at level 9, base64url without '='."""
    raw = json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return base64.urlsafe_b64encode(zlib.compress(raw, 9)).decode("ascii").rstrip("=")


SAMPLE = {"v": 1, "day": "2026-11-13", "label": "11/13(금)", "phone": False,
          "head": {"calls": 7, "newChecks": 3, "todayChecks": 2, "issues": 1, "pendingCalls": 0},
          "today": [{"what": "견적서 보내기", "who": "△△철강", "since": "어제 요청", "status": "", "tag": "important"},
                    {"what": "안전 점검 서류", "who": "본사", "since": "3일 전 요청", "status": "메일 발송 확인 완료", "tag": "request"}],
          "inProgress": [{"what": "철근 단가 재견적: 업체 회신 대기"}], "check": [{"what": "13층/30층 중 어느 쪽인지", "who": "△△철강"}],
          "yesterday": [{"who": "○○전기", "what": "배선 자재 내일 입고"}], "late": [], "cut": True}


class ReportPageTest(unittest.TestCase):
    def test_nothing_leaves_the_page(self):
        text = page()
        self.assertIn('<meta name="robots" content="noindex', text)
        self.assertIn('<meta name="referrer" content="no-referrer">', text)
        self.assertIn("default-src 'none'", text)
        self.assertIn("connect-src 'none'", text)
        self.assertNotRegex(text, r"<script[^>]+src=", "no outside script")
        self.assertNotRegex(text, r"<link[^>]+href=", "no outside style or font")
        self.assertNotRegex(text, r"https?://", "no address at all")
        self.assertNotIn("innerHTML", text, "the report's words are set as text only")
        self.assertNotIn("…", text)
        self.assertIn("prefers-color-scheme: dark", text)
        self.assertIn("width=device-width", text)
        self.assertIn("더 많은 내용은 앱에서 볼 수 있어요", text)
        # v7.0: the kinds of a to-do have no colour of their own any more (white on orange was 2.8:1); 중요 is the soft blue one.
        self.assertNotIn("--t-", text)
        # v4.4 r25-2: "waiting" is a block of the board now (r.waiting), never a tag.
        for gone in ("urgent", "waiting"):
            self.assertNotIn(f'{gone}:"', text)
        self.assertNotIn("urgent", text)

    def test_only_the_files_beside_the_page_are_asked_for(self):
        # v7.0: the fonts and the logo lie beside the page, whole, so what is asked for never depends on the report's words
        # (the split "dynamic subset" of the font would show which letters it has).
        text = page()
        self.assertIn("img-src 'self'; font-src 'self'; connect-src 'none'", text)
        self.assertNotIn("unicode-range", text)
        files = re.findall(r"src:url\(([^)]+)\)", text) + re.findall(r'(?:src|srcset)="([^"]+\.webp)"', text)
        self.assertEqual(["Pretendard-Bold.subset.woff2", "Pretendard-Regular.subset.woff2", "Pretendard-SemiBold.subset.woff2",
                          "logo-dark.webp", "logo-light.webp"], sorted(files))
        for f in files:
            self.assertLess(1000, os.path.getsize(os.path.join(os.path.dirname(PAGE), f)))

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_old_and_new_reports_are_drawn(self):
        # The page changes for every phone at once, so it must still draw the reports of app versions before the board.
        script = re.search(r"<script>(.*?)</script>", page(), re.S).group(1)
        dom = """
        function E(t){this.t=t;this.c=[];this.style={};this.className="";this.a={}}
        E.prototype={appendChild(x){this.c.push(x);return x},setAttribute(k,v){this.a[k]=v},addEventListener(){},
          set textContent(v){this.c=v===""?[]:[{x:String(v)}]},get textContent(){return this.c.map(n=>"x" in n?n.x:n.textContent).join("|")},
          querySelector(s){for(const n of this.c){if(n.t===s||("."+n.className)===s)return n;const f=n.querySelector&&n.querySelector(s);if(f)return f}return null}};
        const root=new E("main"),msg=new E("p");
        globalThis.document={createElement:t=>new E(t),createTextNode:v=>({x:v}),getElementById:i=>i==="page"?root:msg,querySelector:()=>null};
        globalThis.location={hash:""};globalThis.window=globalThis;
        """
        def draw(report):
            with tempfile.TemporaryDirectory() as tmp:
                f = os.path.join(tmp, "draw.js")
                with open(f, "w", encoding="utf-8") as h:
                    h.write(dom + script + "\nshow(" + json.dumps(report) + ");"
                            "const lift=root.querySelector('.lift');process.stdout.write(JSON.stringify([root.textContent,lift?lift.c.length:0]));")
                out = subprocess.run(["node", f], capture_output=True, text=True, timeout=30)
            self.assertEqual(0, out.returncode, out.stderr)
            return json.loads(out.stdout)
        words, rows = draw(SAMPLE)
        self.assertEqual(2, rows)
        self.assertTrue(words.startswith("11/13(금)|아침 보고|"), words)
        for w in ("견적서 보내기|어제 요청, △△철강|중요", "3일 전 요청, 본사|메일 발송 확인 완료|요청", "철근 단가 재견적: 업체 회신 대기",
                  "더 많은 내용은 앱에서 볼 수 있어요|11/13(금) 아침 보고 기준"):
            self.assertIn(w, words)
        self.assertNotIn("Open-Meteo", words)
        words, _ = draw(dict(SAMPLE, waiting=[{"who": "최서준 대리", "company": "다라전기", "what": "배선 견적서", "since": "11/3", "days": 10, "unsure": True}],
                             week=[{"date": "2026-11-13", "label": "11/13(금)", "near": "오늘", "items": ["3층 타설"], "x": [61, 70, 12, -1, 6, 3, 12, -2], "k": [1]}]))
        self.assertIn("다라전기 최서준 대리|확인 필요|, 배선 견적서, 11/3 약속|10|일째", words)
        self.assertIn("오늘|11/13(금)|비 70%  -1°/6°|3층 타설|일평균 3℃", words)
        self.assertTrue(words.endswith("날씨 Open-Meteo, 인천 기준|한중 콘크리트 기준: 일평균 4℃ 이하 또는 타설 후 24시간 최저 0℃ 이하"), words)
        words, rows = draw({"v": 1, "day": "2026-10-30", "head": {}})
        self.assertEqual(0, rows)
        self.assertIn("새로 챙길 일 없음", words)

    def test_pack_is_base64url_without_padding(self):
        d = pack(SAMPLE)
        self.assertRegex(d, r"^[A-Za-z0-9_-]+$")
        pad = "=" * (-len(d) % 4)
        self.assertEqual(SAMPLE, json.loads(zlib.decompress(base64.urlsafe_b64decode(d + pad)).decode("utf-8")))

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_the_page_decodes_the_phone_fragment(self):
        block = re.search(r"/\* DECODE:BEGIN.*?\*/(.*?)/\* DECODE:END \*/", page(), re.S).group(1)
        version = subprocess.run(["node", "-e", "process.stdout.write(String(typeof DecompressionStream))"],
                                 capture_output=True, text=True, timeout=30).stdout
        if version != "function":
            self.skipTest("node has no DecompressionStream")
        with tempfile.TemporaryDirectory() as tmp:
            script = os.path.join(tmp, "decode.js")
            with open(script, "w", encoding="utf-8") as f:
                f.write(block + "\ndecodeReport(process.argv[2]).then(r=>process.stdout.write(JSON.stringify(r)),"
                        "e=>{console.error(String(e));process.exit(1)});\n")
            out = subprocess.run(["node", script, pack(SAMPLE)], capture_output=True, text=True, timeout=30)
        self.assertEqual(0, out.returncode, out.stderr)
        self.assertEqual(SAMPLE, json.loads(out.stdout))

    def test_failed_calls_line_only_when_there_are_some(self):
        # v4.0 r21 review L9: head.failedCalls (the phone's webData) shows one line, only when it is above 0.
        # v6.6: the calls without a text and those without an analysis are told apart; not known which: the words true of both.
        self.assertIn('var untold=h.pendingCalls||0,texting=Math.min(h.untranscribedCalls||0,untold);', page())
        self.assertIn('if(texting>0)p.appendChild(el("p","note","어제 통화 "+texting+"건은 아직 글자로 바꾸는 중이에요"));', page())
        self.assertIn('if(untold>texting)p.appendChild(el("p","note","어제 통화 "+(untold-texting)+"건은 아직 정리하지 못했어요"));', page())
        self.assertIn('if(h.failedCalls>0)p.appendChild(el("p","note","어제 글자로 못 바꾼 통화가 "+h.failedCalls+"건 있어요"));', page())

    def test_board_blocks_in_order(self):
        # v4.4 r25-2: 오늘 챙길 일, then the board (전화할 곳, 답을 기다리는 중, 이번 주 일정), 진행 중, 확인 필요,
        # 어제 정리, 뒤늦게 정리된 통화, 어제와 달라진 것; with none of the new blocks the page is as it was.
        text = page()
        order = ['"오늘 챙길 일"', '"전화할 곳"', '"답을 기다리는 중"', 'weekBlock(r.week', '"진행 중"', '"확인 필요"',
                 '"어제 정리"', '"뒤늦게 정리된 통화"', '"어제와 달라진 것"']
        at = [text.index(o, text.index("var blocks=[")) for o in order]
        self.assertEqual(sorted(at), at)
        self.assertIn('if(!days.length)return null;', text)
        self.assertIn('warn&&days>7', text)

    def test_long_blocks_fold_without_script(self):
        # r25 review: five rows a block (the to-dos all, the week three days), the rest in details/summary (no script, the CSP
        # stays); the day the report stands for at the foot (v7.0).
        text = page()
        self.assertIn("var SHOW=5;", text)
        self.assertIn('el("details","more")', text)
        self.assertIn('el("summary",null,n+label+" 더 보기")', text)
        self.assertIn('days.slice(0,3)', text)
        self.assertIn('"새로 챙길 일 없음",true)', text)
        self.assertIn('" 아침 보고 기준"', text)
        self.assertIn("details.more summary::-webkit-details-marker{display:none}", text)
        self.assertIn("default-src 'none'", text)

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_the_page_decodes_a_board(self):
        board = dict(SAMPLE, calls=[{"who": "박하늘 과장", "company": "가나건설", "what": "거푸집 반입 시간", "since": "11/12"}],
                     waiting=[{"who": "최서준 대리", "company": "다라전기", "what": "배선 견적서", "since": "11/3", "days": 10, "unsure": True}],
                     week=[{"date": "2026-11-13", "label": "11/13(금)", "near": "오늘", "items": ["3층 슬래브 타설"]}],
                     changed=["철근 반입 11/16으로 바뀜"])
        block = re.search(r"/\* DECODE:BEGIN.*?\*/(.*?)/\* DECODE:END \*/", page(), re.S).group(1)
        if subprocess.run(["node", "-e", "process.stdout.write(String(typeof DecompressionStream))"],
                          capture_output=True, text=True, timeout=30).stdout != "function":
            self.skipTest("node has no DecompressionStream")
        with tempfile.TemporaryDirectory() as tmp:
            script = os.path.join(tmp, "decode.js")
            with open(script, "w", encoding="utf-8") as f:
                f.write(block + "\ndecodeReport(process.argv[2]).then(r=>process.stdout.write(JSON.stringify(r)));\n")
            out = subprocess.run(["node", script, pack(board)], capture_output=True, text=True, timeout=30)
        self.assertEqual(board, json.loads(out.stdout))


    def test_weather_rides_with_the_week_and_is_optional(self):
        # v4.5 r26-2: a day's forecast as numbers (x) and caution kinds (k), the site's name (wl); an old fragment has none
        # and the page draws the week as before. The source line only when a day showed weather.
        text = page()
        self.assertIn('weekBlock(r.week||[],r.wl,foot)', text)
        self.assertIn('var wx=wxHead(d.x);if(wx)', text)
        self.assertIn('if(shown)foot.push("날씨 Open-Meteo, "+(site||"인천")+" 기준");', text)
        self.assertIn('(Array.isArray(d.k)?d.k:[]).slice(0,2)', text)
        # r26-3: the criterion's words once under the source (v7.0: both at the foot of the page), only with a cold line.
        self.assertIn('if(cold)foot.push(COLD_RULE);', text)
        self.assertNotRegex(text, r"[\U0001F300-\U0001FAFF\u2600-\u27BF]", "no emoji")

    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_the_page_writes_the_phones_words(self):
        # The same sentences as Weather.kt (R26WeatherTest pins those): the head, the 30% line, snow, whole degrees, the
        # cold line with KCS 14 20 40's words, rain at 60 and gusts.
        block = re.search(r"/\* WX:BEGIN.*?\*/(.*?)/\* WX:END \*/", page(), re.S).group(1)
        cases = [
            ("wxHead([3,29,0,2.2,9.4,5,6,null])", "흐림  2°/9°"),
            ("wxHead([61,70,12,-1,6,3,12,-2])", "비 70%  -1°/6°"),
            ("wxHead([73,70,1,-3,1,-1,4,null])", "눈 70%  -3°/1°"),
            ("wxHead([0,0,0,-0.4,0.5,0,1,null])", "맑음  0°/1°"),
            ("wxHead([95,10,0,null,null,0,1,null])", "뇌우"),
            ("String(wxHead(null))", "null"),
            ("wxCaution(1,[61,70,12,-1,6,2.5,12,-2])", "일평균 2.5℃, 다음 날 최저 -2℃ 예상 (한중 콘크리트 기준 해당)"),
            ("wxCaution(1,[3,10,0,1,9,4.4,6,-0.5])", "다음 날 최저 -0.5℃ 예상 (한중 콘크리트 기준 해당)"),
            ("wxCaution(1,[3,10,0,1,9,3.1,6,2])", "일평균 3.1℃ 예상 (한중 콘크리트 기준 해당)"),
            ("COLD_RULE", "한중 콘크리트 기준: 일평균 4℃ 이하 또는 타설 후 24시간 최저 0℃ 이하"),
            ("wxCaution(2,[61,60,12,-1,6,3,12,-2])", "비 올 확률 60%, 예상 강수 12mm"),
            ("wxCaution(2,[71,80,3.5,-1,6,3,12,null])", "눈 올 확률 80%, 예상 강수 3.5mm"),
            ("wxCaution(3,[3,10,0,1,9,4,10,null])", "순간풍속 10m/s 예상"),
            ("String(wxCaution(9,[3,10,0,1,9,4,10,null]))", "null"),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            script = os.path.join(tmp, "wx.js")
            with open(script, "w", encoding="utf-8") as f:
                f.write(block + "\nprocess.stdout.write(JSON.stringify([" + ",".join(c for c, _ in cases) + "]));\n")
            out = subprocess.run(["node", script], capture_output=True, text=True, timeout=30)
        self.assertEqual(0, out.returncode, out.stderr)
        self.assertEqual([e for _, e in cases], json.loads(out.stdout))


if __name__ == "__main__":
    unittest.main()
