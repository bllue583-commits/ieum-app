"""The clip format is the same in Python (reference), the review page (WebCrypto, run here in Node) and the phone (Kotlin,
ReviewCryptoTest opens FIXTURE below). Fixed, made-up keys only."""
import base64
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import review_crypto as rc  # noqa: E402
from cryptography.hazmat.primitives import serialization  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
# A throwaway test key (never used for anything real).
TEST_PRIVATE = ec.derive_private_key(0x1E0F_2026_1204, ec.SECP256R1())
EPH_PRIVATE = ec.derive_private_key(0x5EED_0001, ec.SECP256R1())
NONCE = bytes(range(12))
# Kotlin's ReviewCryptoTest holds the same private scalar and this exact sealed blob.
FIXTURE_JSON = '{"schema":"ieum.review.v1","id":"c_test0001","line":{"text":"철근 D13 2톤 월요일 반입"}}'
FIXTURE_WAV = b"RIFF\x00\x00\x00\x00WAVEtest"


def fixture():
    return rc.seal(TEST_PRIVATE.public_key(), rc.pack(FIXTURE_JSON, FIXTURE_WAV), EPH_PRIVATE, NONCE)


class ReviewCryptoTest(unittest.TestCase):
    def test_round_trip(self):
        priv = ec.generate_private_key(ec.SECP256R1())
        blob = rc.seal(priv.public_key(), rc.pack('{"a":1}', b"wav"))
        self.assertEqual(rc.unpack(rc.open_sealed(priv, blob)), ('{"a":1}', b"wav"))

    def test_tamper_fails(self):
        blob = bytearray(fixture())
        blob[-1] ^= 1
        with self.assertRaises(Exception):
            rc.open_sealed(TEST_PRIVATE, bytes(blob))

    def test_wrong_key_fails(self):
        with self.assertRaises(Exception):
            rc.open_sealed(ec.generate_private_key(ec.SECP256R1()), fixture())

    def test_fixture_is_stable(self):
        # Deterministic given the fixed ephemeral key and nonce (the Kotlin test pins its base64).
        self.assertEqual(fixture(), fixture())
        self.assertEqual(rc.unpack(rc.open_sealed(TEST_PRIVATE, fixture())), (FIXTURE_JSON, FIXTURE_WAV))

    @unittest.skipIf(shutil.which("node") is None, "node not installed")
    def test_review_page_opens_it(self):
        pkcs8 = TEST_PRIVATE.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
        script = """
import { openSealed, unpack } from %s;
const [pk, blob] = process.argv.slice(-2).map(s => Uint8Array.from(Buffer.from(s, 'base64')));
const key = await crypto.subtle.importKey('pkcs8', pk, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
const { meta, wav } = unpack(await openSealed(key, blob));
console.log(JSON.stringify({ meta, wav: Buffer.from(wav).toString('base64') }));
""" % json.dumps("file://" + os.path.join(ROOT, "docs", "review", "crypto.js"))
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "open.mjs")
            with open(path, "w") as f:
                f.write(script)
            out = subprocess.run(["node", path, base64.b64encode(pkcs8).decode(), base64.b64encode(fixture()).decode()],
                                 capture_output=True, text=True, check=True).stdout
        got = json.loads(out)
        self.assertEqual(got["meta"], json.loads(FIXTURE_JSON))
        self.assertEqual(base64.b64decode(got["wav"]), FIXTURE_WAV)


if __name__ == "__main__":
    if sys.argv[1:] == ["--print-fixture"]:
        print(base64.b64encode(fixture()).decode())
        print(base64.b64encode(TEST_PRIVATE.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8,
                                                         serialization.NoEncryption())).decode())
    else:
        unittest.main()
