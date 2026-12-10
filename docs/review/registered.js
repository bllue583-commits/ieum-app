// The reviewer key the app is built with: SHA-256 (hex) of ops/review-key.pub's bytes (the public key, SPKI). Public data:
// a fingerprint, not a key. tools/review/test_review_key_print.py checks it against ops/review-key.pub, so a new key and
// this file change together. When the key is replaced, move the old fingerprint to `old` (the page then says "옛 키").
export const REGISTERED = {
  current: "5124efc8e245b36aa2e4a2ebada0404c32489f63ea3eb1bbe50c0ccdd169c035",
  // 3c60ce94: the 12/5 key made in a PC browser; replaced on 12/7 by the key made in the iPhone home-screen app.
  old: ["3c60ce949636980f05a8a18a990b387272fcac54fa35e1b06a23a763931c3ba8"],
};
