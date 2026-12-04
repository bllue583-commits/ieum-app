"""확인 요청 page: docs/review/score.js (what an answer measures; only random whole calls reach status/gold-*.json).
Runs tools/review/score_check.mjs under Node. Made-up lines only."""
import os
import shutil
import subprocess
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


class ReviewScoreTest(unittest.TestCase):
    @unittest.skipIf(shutil.which("node") is None, "node not installed")
    def test_score_rules(self):
        out = subprocess.run(["node", os.path.join(HERE, "score_check.mjs")], capture_output=True, text=True, timeout=60)
        self.assertEqual(out.returncode, 0, out.stderr)
        self.assertEqual(out.stdout.strip(), "ok")

    def test_page_reaches_github_api_only(self):
        page = open(os.path.join(HERE, "..", "..", "docs", "review", "index.html"), encoding="utf-8").read()
        self.assertIn("connect-src https://api.github.com;", page)
        self.assertIn("script-src 'self';", page)
        app = open(os.path.join(HERE, "..", "..", "docs", "review", "app.js"), encoding="utf-8").read()
        self.assertNotIn("extractable: true", app)
        self.assertNotIn("exportKey(\"pkcs8\"", app)


if __name__ == "__main__":
    unittest.main()
