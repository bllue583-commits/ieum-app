"""v5.5 K1: checks app/version.signed.json before it goes up (release-apk's publish job), the way the phone does
(UpdateSig.open): the payload is exactly version.json's bytes, the key label is the public key's, the signature holds.

  python3 tools/release/check_envelope.py version.signed.json version.json PUBLIC_KEY_B64

PUBLIC_KEY_B64 is base64 SPKI (ops/update-key.pub). Exit 0 and one line when good; exit 1 and the reason otherwise.

  python3 tools/release/check_envelope.py --shape version.json CODE

The sign jobs' gate before signing: version.json is this run's (versionCode CODE, apk releases/assets/<n>, a 64-hex sha256,
size > 0), so a build step that went wrong cannot get anything else signed.
"""
import base64, hashlib, json, re, sys


def shape_problem(version_bytes, code):
    """None when version.json has this run's shape, else a short reason."""
    try:
        v = json.loads(version_bytes)
    except Exception:
        return "not JSON"
    if not isinstance(v, dict):
        return "not an object"
    if v.get("versionCode") != code:
        return "versionCode is not %d" % code
    if not re.fullmatch(r"releases/assets/\d+", str(v.get("apk", ""))):
        return "apk is not releases/assets/<n>"
    if not re.fullmatch(r"[0-9a-f]{64}", str(v.get("sha256", ""))):
        return "sha256 is not 64 hex"
    if not isinstance(v.get("size"), int) or v["size"] <= 0:
        return "size is not a positive whole number"
    return None


def problem(envelope_bytes, version_bytes, public_b64):
    """None when the envelope is good, else a short reason."""
    from cryptography.exceptions import InvalidSignature
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    try:
        env = json.loads(envelope_bytes)
        payload, sig = base64.b64decode(env["payload"], validate=True), base64.b64decode(env["sig"], validate=True)
    except Exception:
        return "envelope is not {payload, sig, key}"
    if payload != version_bytes:
        return "payload is not version.json"
    try:
        spki = base64.b64decode(public_b64.strip(), validate=True)
        key = serialization.load_der_public_key(spki)
        assert isinstance(key, ec.EllipticCurvePublicKey) and key.curve.name == "secp256r1"
    except Exception:
        return "public key is not a P-256 SPKI"
    if env.get("key") != hashlib.sha256(spki).hexdigest()[:8]:
        return "envelope names another key"
    try:
        key.verify(sig, payload, ec.ECDSA(hashes.SHA256()))
    except InvalidSignature:
        return "signature does not hold"
    return None


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--shape":
        why = shape_problem(open(sys.argv[2], "rb").read(), int(sys.argv[3]))
        if why:
            sys.exit("version.json not signed: " + why)
        print("version.json has this run's shape")
        sys.exit(0)
    if len(sys.argv) != 4:
        sys.exit("usage: check_envelope.py version.signed.json version.json PUBLIC_KEY_B64")
    why = problem(open(sys.argv[1], "rb").read(), open(sys.argv[2], "rb").read(), sys.argv[3])
    if why:
        sys.exit("envelope check failed: " + why)
    print("envelope good: payload is version.json, signed by key", json.load(open(sys.argv[1]))["key"])
