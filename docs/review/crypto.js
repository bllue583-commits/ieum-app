// 확인 요청 clip format — see android/app/src/main/java/kr/callbrief/pipeline/review/ReviewCrypto.kt.
// Works in the browser and in Node 18+ (globalThis.crypto.subtle). No data in this file.
const MAGIC = new TextEncoder().encode("IEUMR1");
const INFO = new TextEncoder().encode("ieum-review-v1");
const subtle = globalThis.crypto.subtle;

export async function newKeyPair() {
  // The private key never leaves the browser (not extractable); only the public key is shown.
  return subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, false, ["deriveBits"]);
}

export async function publicKeyB64(publicKey) {
  const spki = new Uint8Array(await subtle.exportKey("spki", publicKey));
  let s = ""; for (const b of spki) s += String.fromCharCode(b);
  return btoa(s);
}

/** SHA-256 (hex) of a public key given as base64 SPKI: the fingerprint the page compares with the app's ([REGISTERED]). */
export async function fingerprint(spkiB64) {
  const bytes = Uint8Array.from(atob(spkiB64), c => c.charCodeAt(0));
  return [...new Uint8Array(await subtle.digest("SHA-256", bytes))].map(b => b.toString(16).padStart(2, "0")).join("");
}

/** Where a fingerprint stands against the app's registered key: 1 registered, 2 not registered yet (a new build is
 * needed), 3 an old key the app no longer uses. 0 is kept for "no key in this browser". */
export const KEY_NONE = 0, KEY_REGISTERED = 1, KEY_UNREGISTERED = 2, KEY_OLD = 3;
export function keyState(print, registered) {
  if (!print) return KEY_NONE;
  if (print === registered.current) return KEY_REGISTERED;
  if ((registered.old || []).includes(print)) return KEY_OLD;
  return KEY_UNREGISTERED;
}

export async function openSealed(privateKey, buffer) {
  const blob = new Uint8Array(buffer);
  for (let i = 0; i < 6; i++) if (blob[i] !== MAGIC[i]) throw new Error("REVIEW_MAGIC");
  const n = (blob[6] << 8) | blob[7];
  const ephSpki = blob.slice(8, 8 + n);
  const nonce = blob.slice(8 + n, 20 + n);
  const ct = blob.slice(20 + n);
  const eph = await subtle.importKey("spki", ephSpki, { name: "ECDH", namedCurve: "P-256" }, false, []);
  const shared = await subtle.deriveBits({ name: "ECDH", public: eph }, privateKey, 256);
  const ikm = await subtle.importKey("raw", shared, "HKDF", false, ["deriveKey"]);
  const key = await subtle.deriveKey({ name: "HKDF", hash: "SHA-256", salt: ephSpki, info: INFO }, ikm,
    { name: "AES-GCM", length: 256 }, false, ["decrypt"]);
  return new Uint8Array(await subtle.decrypt({ name: "AES-GCM", iv: nonce, additionalData: MAGIC, tagLength: 128 }, key, ct));
}

export function unpack(plain) {
  const n = new DataView(plain.buffer, plain.byteOffset, 4).getUint32(0, false);
  const meta = JSON.parse(new TextDecoder().decode(plain.slice(4, 4 + n)));
  return { meta, wav: plain.slice(4 + n) };
}
