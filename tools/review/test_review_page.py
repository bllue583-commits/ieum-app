"""확인 페이지 (12/7): the iPhone home-screen app. The manifest makes a standalone app (its own storage, outside Safari's
7-day rule), the page links it, and the CSP widens only for the manifest and the page's own icons."""
import json
import os
import re
import unittest

DOCS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "docs", "review")


class ReviewPageTest(unittest.TestCase):
    def test_manifest_is_a_standalone_app_of_this_folder(self):
        m = json.load(open(os.path.join(DOCS, "manifest.webmanifest"), encoding="utf-8"))
        self.assertEqual((m["start_url"], m["scope"], m["display"]), ("./", "./", "standalone"))
        self.assertTrue(m["name"] and m["short_name"])
        sizes = {i["sizes"] for i in m["icons"]}
        self.assertEqual(sizes, {"180x180", "512x512"})
        for i in m["icons"]:
            self.assertTrue(os.path.isfile(os.path.join(DOCS, i["src"])), i["src"])

    def test_page_links_the_app_and_keeps_the_csp_narrow(self):
        page = open(os.path.join(DOCS, "index.html"), encoding="utf-8").read()
        self.assertIn('<link rel="manifest" href="manifest.webmanifest">', page)
        self.assertIn('<link rel="apple-touch-icon" href="icon-180.png">', page)
        self.assertIn('name="apple-mobile-web-app-title"', page)
        csp = re.search(r'Content-Security-Policy" content="([^"]+)"', page).group(1)
        self.assertEqual(sorted(x.strip() for x in csp.split(";")), sorted([
            "default-src 'none'", "script-src 'self'", "style-src 'unsafe-inline'", "connect-src https://api.github.com",
            "media-src blob:", "img-src 'self' data:", "manifest-src 'self'", "form-action 'none'", "base-uri 'none'"]))

    def test_keys_are_added_never_overwritten(self):
        app = open(os.path.join(DOCS, "app.js"), encoding="utf-8").read()
        self.assertRegex(app, r'const saveKeys = pair => idb\("readwrite", s => s\.add\(pair, "pair"\)\)')

    def test_unregistered_key_waits_without_opening_clips(self):
        app = open(os.path.join(DOCS, "app.js"), encoding="utf-8").read()
        body = app[app.index("async function start()"):]
        gate = body.index("if (keyNow !== KEY_REGISTERED)")
        self.assertLess(gate, body.index("listClips") if "listClips" in body else len(body))
        self.assertIn("등록을 기다리는 중이에요. 정상이에요.", body[gate:gate + 400])
        self.assertIn("await checkToken(); return;", body[gate:gate + 400])

    def test_iphone_steps_cover_in_app_browsers_and_old_icons(self):
        page = open(os.path.join(DOCS, "index.html"), encoding="utf-8").read()
        box = page[page.index('<div id="iosTabBox"'):]
        box = box[:box.index("</div>")]
        for words in ("Safari로 열기", "홈 화면에 추가", "웹 앱으로 열기", "주소창 오른쪽의 <b>⋯</b> → <b>공유</b>", "옛 iOS", "Safari가 아니에요"):
            self.assertIn(words, box)


if __name__ == "__main__":
    unittest.main()
