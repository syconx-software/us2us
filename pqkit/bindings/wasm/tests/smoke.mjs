// Node calls pqkit's WebAssembly module through the generated bindings (scripts/build.sh test-wasm): a round trip,
// the errors JavaScript sees, and the values us2us Drive sealed (tests/vectors/drive-interop.txt).
//
// Usage: node smoke.mjs <wasm-bindgen --target nodejs output directory> <drive-interop.txt>

import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import path from 'node:path';

const [dir, vectorsFile] = process.argv.slice(2);
if (!dir || !vectorsFile) {
  console.error('usage: node smoke.mjs <wasm-bindgen nodejs output directory> <drive-interop.txt>');
  process.exit(2);
}
const pq = createRequire(import.meta.url)(path.resolve(dir, 'pqkit_wasm.js'));

let failures = 0;
let checks = 0;

function check(condition, what) {
  checks += 1;
  if (!condition) {
    failures += 1;
    console.log(`FAIL: ${what}`);
  }
}

function expectError(name, what, body) {
  try {
    body();
    check(false, `${what}: no error, expected ${name}`);
  } catch (error) {
    check(error instanceof Error && error.message === name, `${what}: ${error?.message}, expected ${name}`);
  }
}

const bytes = (text) => new TextEncoder().encode(text);
const equal = (a, b) => a.length === b.length && a.every((value, i) => value === b[i]);
const unhex = (text) => Uint8Array.from(text.match(/../g) ?? [], (pair) => parseInt(pair, 16));

const info = bytes('pqkit/test/v1');
const aad = bytes('header');

// Round trip.
const seed = pq.generateSeed();
check(seed instanceof Uint8Array && seed.length === 32, 'seed is 32 bytes');
check(!equal(seed, pq.generateSeed()), 'fresh seeds differ');
const publicKey = pq.publicKeyFromSeed(seed);
check(publicKey.length === 1216, 'public key is 1216 bytes');
check(equal(publicKey, pq.publicKeyFromSeed(seed)), 'the seed determines the key');
pq.validatePublicKey(publicKey);
const sealed = pq.seal(publicKey, info, aad, bytes('hello from node'));
const { enc, ciphertext } = sealed;
check(enc.length === 1120, 'enc is 1120 bytes');
check(ciphertext.length === 15 + 16, 'ciphertext is plaintext + 16');
check(new TextDecoder().decode(pq.open(seed, enc, info, aad, ciphertext)) === 'hello from node', 'round trip');
sealed.free();

const empty = pq.seal(publicKey, info, new Uint8Array(), new Uint8Array());
check(pq.open(seed, empty.enc, info, new Uint8Array(), empty.ciphertext).length === 0, 'empty plaintext and aad');

const big = new Uint8Array(1 << 20).map((_, i) => i % 251);
const bigSealed = pq.seal(publicKey, info, aad, big);
check(equal(pq.open(seed, bigSealed.enc, info, aad, bigSealed.ciphertext), big), '1 MiB round trip');

// Errors.
const otherSeed = pq.generateSeed();
const flip = (array, at) => {
  const copy = Uint8Array.from(array);
  copy[at] ^= 1;
  return copy;
};
expectError('Decrypt', 'wrong key', () => pq.open(otherSeed, enc, info, aad, ciphertext));
expectError('Decrypt', 'changed enc', () => pq.open(seed, flip(enc, 7), info, aad, ciphertext));
expectError('Decrypt', 'changed ciphertext', () => pq.open(seed, enc, info, aad, flip(ciphertext, 0)));
expectError('Decrypt', 'changed aad', () => pq.open(seed, enc, info, bytes('headex'), ciphertext));
expectError('Decrypt', 'changed info', () => pq.open(seed, enc, bytes('pqkit/test/v2'), aad, ciphertext));
expectError('InvalidSeed', 'short seed', () => pq.publicKeyFromSeed(new Uint8Array(31)));
expectError('InvalidSeed', 'short seed to open', () => pq.open(new Uint8Array(31), enc, info, aad, ciphertext));
expectError('InvalidPublicKey', 'short public key', () => pq.validatePublicKey(publicKey.subarray(1)));
expectError('InvalidPublicKey', 'bad encoding', () => pq.seal(new Uint8Array(1216).fill(0xff), info, aad, bytes('x')));
expectError('InvalidInfo', 'empty info', () => pq.seal(publicKey, new Uint8Array(), aad, bytes('x')));
expectError('InvalidLength', 'short enc', () => pq.open(seed, enc.subarray(1), info, aad, ciphertext));
expectError('InvalidLength', 'short ciphertext', () => pq.open(seed, enc, info, aad, new Uint8Array(15)));

// us2us Drive's values open here too.
const vectors = readFileSync(vectorsFile, 'utf8')
  .split('\n\n')
  .map((block) => Object.fromEntries(block.split('\n')
    .filter((line) => line && !line.startsWith('#'))
    .map((line) => {
      const at = line.indexOf(':');
      return [line.slice(0, at), line.slice(at + 1).trim()];
    })))
  .filter((v) => v.name);
check(vectors.length === 5, 'five Drive vectors');
for (const v of vectors) {
  const [vSeed, vInfo, vAad, vEnc, vCt] = [v.seed, v.info, v.aad, v.enc, v.ciphertext].map(unhex);
  check(equal(pq.open(vSeed, vEnc, vInfo, vAad, vCt), unhex(v.plaintext)), `Drive vector ${v.name}`);
  expectError('Decrypt', `Drive vector ${v.name} changed`, () => pq.open(vSeed, vEnc, vInfo, vAad, flip(vCt, 0)));
}

if (failures > 0) {
  console.log(`${failures} of ${checks} checks failed`);
  process.exit(1);
}
console.log(`wasm smoke test: all ${checks} checks passed`);
