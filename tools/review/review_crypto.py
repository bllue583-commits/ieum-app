"""Reference for the 확인 요청 clip format (android .../review/ReviewCrypto.kt, docs/review/crypto.js).

  "IEUMR1" | u16 BE ephemeral SPKI length | ephemeral SPKI (DER) | 12-byte nonce | AES-256-GCM ciphertext+tag
  key = HKDF-SHA256(ECDH(eph, reviewer), salt=ephemeral SPKI, info="ieum-review-v1", 32), AAD = "IEUMR1"
  plaintext = u32 BE JSON length | UTF-8 JSON | WAV

Used only by tests and for making fixtures; nothing here runs on the phone or touches real data.
"""
import os
import struct

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

MAGIC = b"IEUMR1"
INFO = b"ieum-review-v1"


def spki(public_key):
    return public_key.public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)


def _key(shared, salt):
    return HKDF(algorithm=hashes.SHA256(), length=32, salt=salt, info=INFO).derive(shared)


def seal(reviewer_public, plain, eph_private=None, nonce=None):
    eph = eph_private or ec.generate_private_key(ec.SECP256R1())
    eph_spki = spki(eph.public_key())
    key = _key(eph.exchange(ec.ECDH(), reviewer_public), eph_spki)
    nonce = nonce or os.urandom(12)
    return MAGIC + struct.pack(">H", len(eph_spki)) + eph_spki + nonce + AESGCM(key).encrypt(nonce, plain, MAGIC)


def open_sealed(reviewer_private, blob):
    if blob[:6] != MAGIC:
        raise ValueError("REVIEW_MAGIC")
    (n,) = struct.unpack(">H", blob[6:8])
    eph_spki = blob[8:8 + n]
    nonce = blob[8 + n:20 + n]
    eph = serialization.load_der_public_key(eph_spki)
    key = _key(reviewer_private.exchange(ec.ECDH(), eph), eph_spki)
    return AESGCM(key).decrypt(nonce, blob[20 + n:], MAGIC)


def pack(json_text, wav):
    j = json_text.encode("utf-8")
    return struct.pack(">I", len(j)) + j + wav


def unpack(plain):
    (n,) = struct.unpack(">I", plain[:4])
    return plain[4:4 + n].decode("utf-8"), plain[4 + n:]
