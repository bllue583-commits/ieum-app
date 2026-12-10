"""v5.5 K1: tools/derive_signing_key.py's manifest modes and tools/release/check_envelope.py (the phone's UpdateSig rules)."""
import base64, json, os, subprocess, sys, tempfile, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
DERIVE = os.path.join(ROOT, "tools", "derive_signing_key.py")
sys.path.insert(0, HERE)

try:
    import cryptography  # noqa: F401
    HAVE = True
except ImportError:
    HAVE = False


def run(seed, *args):
    env = dict(os.environ, TEST_MANIFEST_SEED=seed)
    return subprocess.run([sys.executable, DERIVE, "--seed-env", "TEST_MANIFEST_SEED", "--tag", "ieum-manifest-v1", *args],
                          env=env, capture_output=True, text=True)


@unittest.skipUnless(HAVE, "needs cryptography")
class ManifestSignTest(unittest.TestCase):
    SEED = "test-only-seed-not-a-secret-0123456789"

    def setUp(self):
        import check_envelope
        self.check = check_envelope.problem
        self.dir = tempfile.mkdtemp()
        self.version = os.path.join(self.dir, "version.json")
        with open(self.version, "w") as f:
            f.write(json.dumps({"versionCode": 1200, "versionName": "v5.6", "apk": "releases/assets/1", "sha256": "ab" * 32,
                                "size": 3, "notes": "새 버전이에요"}, ensure_ascii=False))
        self.pub = run(self.SEED, "--public").stdout.strip()

    def sign(self, seed=None):
        out = os.path.join(self.dir, "env.json")
        r = run(seed or self.SEED, "--sign", self.version, out)
        self.assertEqual(0, r.returncode, r.stderr)
        return open(out, "rb").read()

    def test_the_public_key_is_fixed_by_the_seed(self):
        self.assertEqual(self.pub, run(self.SEED, "--public").stdout.strip())
        self.assertNotEqual(self.pub, run(self.SEED + "x", "--public").stdout.strip())
        self.assertNotIn(self.SEED, run(self.SEED, "--public").stdout + run(self.SEED, "--public").stderr)

    def test_a_good_envelope_passes(self):
        self.assertIsNone(self.check(self.sign(), open(self.version, "rb").read(), self.pub))

    def test_the_payload_is_the_exact_bytes(self):
        env = json.loads(self.sign())
        self.assertEqual(open(self.version, "rb").read(), base64.b64decode(env["payload"]))

    def test_bad_envelopes_fail(self):
        good, v = self.sign(), open(self.version, "rb").read()
        self.assertEqual("payload is not version.json", self.check(good, v + b" ", self.pub))
        other = run(self.SEED + "-other", "--public").stdout.strip()
        self.assertEqual("envelope names another key", self.check(good, v, other))
        e = json.loads(good)
        e["sig"] = base64.b64encode(b"\x30\x06\x02\x01\x01\x02\x01\x01").decode()
        self.assertEqual("signature does not hold", self.check(json.dumps(e).encode(), v, self.pub))
        self.assertEqual("envelope is not {payload, sig, key}", self.check(b"nope", v, self.pub))
        # Signed with another seed but labelled with ours.
        e = json.loads(self.sign(self.SEED + "-other"))
        e["key"] = json.loads(good)["key"]
        self.assertEqual("signature does not hold", self.check(json.dumps(e).encode(), v, self.pub))

    def test_a_short_or_missing_seed_is_refused(self):
        self.assertNotEqual(0, run("short", "--public").returncode)
        self.assertNotEqual(0, run("", "--public").returncode)
        self.assertNotEqual(0, subprocess.run([sys.executable, DERIVE, "--seed-env", "TEST_MANIFEST_SEED", "--tag", "other-tag", "--public"],
                                              env=dict(os.environ, TEST_MANIFEST_SEED=self.SEED), capture_output=True).returncode)

    def test_not_a_version_json_is_not_signed(self):
        with open(self.version, "w") as f:
            f.write("not json")
        self.assertNotEqual(0, run(self.SEED, "--sign", self.version, os.path.join(self.dir, "x.json")).returncode)


class ShapeTest(unittest.TestCase):
    def test_only_this_runs_version_json(self):
        import check_envelope
        good = {"versionCode": 1200, "apk": "releases/assets/77", "sha256": "ab" * 32, "size": 3}
        self.assertIsNone(check_envelope.shape_problem(json.dumps(good).encode(), 1200))
        self.assertEqual("versionCode is not 1201", check_envelope.shape_problem(json.dumps(good).encode(), 1201))
        for k, v in (("apk", "https://evil/x.apk"), ("sha256", "AB" * 32), ("size", 0), ("size", "3")):
            self.assertIsNotNone(check_envelope.shape_problem(json.dumps(dict(good, **{k: v})).encode(), 1200), k)
        self.assertEqual("not JSON", check_envelope.shape_problem(b"x", 1200))


if __name__ == "__main__":
    unittest.main()
