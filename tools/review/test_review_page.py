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


if __name__ == "__main__":
    unittest.main()
