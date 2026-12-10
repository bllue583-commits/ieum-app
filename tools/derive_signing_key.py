"""Derive the app's stable signing key from a CI secret, so every build installs as an update.

No key is stored anywhere: the same secret always yields the same EC P-256 key and the same
self-signed certificate (RFC 6979 deterministic signature, fixed dates/serial). Usage:
  IEUM_SIGNING_SEED=<secret> python3 tools/derive_signing_key.py out.p12
If IEUM_SIGNING_SEED is empty the mailbox token IEUM_INBOX_TOKEN is used as the seed (how every build until now was signed),
so copying the current token into the IEUM_SIGNING_SEED secret keeps the same certificate and lets the token change later.
The keystore password is fixed ("ieum-signing"); secrecy comes from the seed. The seed is never printed.
Key rotation (tools/rotate_signing_key.sh): `--seed-env IEUM_SIGNING_SEED_V2` reads only that variable, with no fallback,
so a missing new seed can never silently produce the old key again.
v5.5 K1: `--seed-env IEUM_MANIFEST_SEED --tag ieum-manifest-v1 --public | --sign version.json out.json` makes the key that
signs app/version.json (only in release-apk's `sign` job and the update-key workflow, environment release-sign) and prints
its public key or writes the envelope app/version.signed.json. The APK key paths above are unchanged.
"""
import base64, datetime, hashlib, hmac, json, os, sys
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.serialization import pkcs12
from cryptography.x509.oid import NameOID

args = sys.argv[1:]
MANIFEST_TAGS = {"ieum-manifest-v1"}


def manifest_key(source, tag):
    """v5.5 K1: the key that signs app/version.json. Its own seed (no fallback, 32 characters or more) and its own tag, so it
    is never the APK signing key, whatever the seed."""
    if tag not in MANIFEST_TAGS:
        sys.exit("unknown tag " + tag)
    seed = os.environ.get(source, "").strip().encode()
    if len(seed) < 32:
        sys.exit(source + " missing or shorter than 32 characters")
    n = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
    k = int.from_bytes(hmac.new(seed, tag.encode(), hashlib.sha256).digest(), "big") % (n - 1) + 1
    return ec.derive_private_key(k, ec.SECP256R1())


def spki(public):
    return public.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def fingerprint(public):
    return hashlib.sha256(spki(public)).hexdigest()[:8]


def envelope(key, payload):
    """{"payload", "sig", "key"} for the payload bytes (version.json as uploaded); checked once with the public key."""
    sig = key.sign(payload, ec.ECDSA(hashes.SHA256()))
    key.public_key().verify(sig, payload, ec.ECDSA(hashes.SHA256()))
    return {"payload": base64.b64encode(payload).decode(), "sig": base64.b64encode(sig).decode(), "key": fingerprint(key.public_key())}


# derive_signing_key.py --seed-env NAME --tag ieum-manifest-v1 --public         prints the public key (base64 SPKI) only
# derive_signing_key.py --seed-env NAME --tag ieum-manifest-v1 --sign IN OUT    writes the envelope of IN's bytes to OUT
if len(args) >= 5 and args[0] == "--seed-env" and args[2] == "--tag":
    source, tag, mode = args[1], args[3], args[4]
    key = manifest_key(source, tag)
    if mode == "--public" and len(args) == 5:
        print(base64.b64encode(spki(key.public_key())).decode())
    elif mode == "--sign" and len(args) == 7:
        payload = open(args[5], "rb").read()
        json.loads(payload)  # a version.json, not anything else
        with open(args[6], "w") as f:
            json.dump(envelope(key, payload), f)
        print("signed", args[5], "with key", fingerprint(key.public_key()))
    else:
        sys.exit("usage: derive_signing_key.py --seed-env NAME --tag TAG (--public | --sign IN OUT)")
    sys.exit(0)
if len(args) == 3 and args[0] == "--seed-env":
    source, out = args[1], args[2]
    seed = os.environ.get(source, "").strip().encode()
    if len(seed) < 20:
        sys.exit(source + " missing or shorter than 20 characters")
elif len(args) == 1:
    out = args[0]
    source = "IEUM_SIGNING_SEED"
    seed = os.environ.get(source, "").strip().encode()
    if not seed:
        source = "IEUM_INBOX_TOKEN"
        seed = os.environ.get(source, "").strip().encode()
    if len(seed) < 20:
        sys.exit("IEUM_SIGNING_SEED missing (and IEUM_INBOX_TOKEN is not usable as the fallback)")
else:
    sys.exit("usage: derive_signing_key.py [--seed-env NAME] out.p12")
print("signing seed taken from", source)  # the name only, never the value
order = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
scalar = int.from_bytes(hmac.new(seed, b"ieum-app-signing-v1", hashlib.sha256).digest(), "big") % (order - 1) + 1
key = ec.derive_private_key(scalar, ec.SECP256R1())
name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "ieum"), x509.NameAttribute(NameOID.ORGANIZATION_NAME, "ieum")])
cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(0x1E0F).not_valid_before(datetime.datetime(2026, 1, 1, tzinfo=datetime.timezone.utc))
        .not_valid_after(datetime.datetime(2056, 1, 1, tzinfo=datetime.timezone.utc))
        .sign(key, hashes.SHA256(), ecdsa_deterministic=True))
data = pkcs12.serialize_key_and_certificates(b"ieum", key, cert, None,
                                             serialization.BestAvailableEncryption(b"ieum-signing"))
open(out, "wb").write(data)
print("signing certificate sha256:", cert.fingerprint(hashes.SHA256()).hex())
