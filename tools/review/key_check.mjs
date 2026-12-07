// Node check of the page's key fingerprint (docs/review/crypto.js) against a public key given on argv. Prints JSON.
import { fingerprint, keyState } from "../../docs/review/crypto.js";
import { REGISTERED } from "../../docs/review/registered.js";
const print = await fingerprint(process.argv[2]);
process.stdout.write(JSON.stringify({ print, registered: REGISTERED.current, state: keyState(print, REGISTERED),
  none: keyState("", REGISTERED), other: keyState("00", REGISTERED), old: keyState("ab", { current: "cd", old: ["ab"] }) }));
