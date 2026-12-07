"""확인 페이지 키 지문: docs/review/registered.js is the fingerprint of the key the app is built with (ops/review-key.pub),
and the page computes the same fingerprint (SHA-256 of the SPKI bytes). A new key must change both files together."""
import base64
import hashlib
import json
import os
import re
import shutil
import subprocess
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.join(HERE, "..", "..")


def pub():
    return open(os.path.join(ROOT, "ops", "review-key.pub"), encoding="utf-8").read().strip()


class ReviewKeyPrintTest(unittest.TestCase):
    def test_registered_file_matches_the_built_key(self):
        js = open(os.path.join(ROOT, "docs", "review", "registered.js"), encoding="utf-8").read()
        m = re.search(r'current:\s*"([0-9a-f]{64})"', js)
        self.assertIsNotNone(m, "registered.js must hold current: \"<sha256 hex>\"")
        self.assertEqual(m.group(1), hashlib.sha256(base64.b64decode(pub())).hexdigest())
        self.assertNotIn(m.group(1), re.search(r"old:\s*\[([^\]]*)\]", js).group(1))

    @unittest.skipIf(shutil.which("node") is None and not os.environ.get("CI"), "node not installed")
    def test_page_fingerprint_is_the_same(self):
        out = subprocess.run(["node", os.path.join(HERE, "key_check.mjs"), pub()], capture_output=True, text=True, timeout=60)
        self.assertEqual(out.returncode, 0, out.stderr)
        got = json.loads(out.stdout)
        self.assertEqual(got["print"], hashlib.sha256(base64.b64decode(pub())).hexdigest())
        self.assertEqual((got["state"], got["none"], got["other"], got["old"]), (1, 0, 2, 3))

    def test_the_page_never_exports_the_private_key(self):
        for f in ("app.js", "crypto.js"):
            src = open(os.path.join(ROOT, "docs", "review", f), encoding="utf-8").read()
            self.assertNotIn("extractable: true", src, f)
            self.assertNotIn('"pkcs8"', src, f)
            self.assertNotIn('"jwk"', src, f)
        crypto = open(os.path.join(ROOT, "docs", "review", "crypto.js"), encoding="utf-8").read()
        self.assertIn('{ name: "ECDH", namedCurve: "P-256" }, false, ["deriveBits"]', crypto)


if __name__ == "__main__":
    unittest.main()
