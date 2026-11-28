/**
 * Test du format de la clé scellée (keystore.sealed) : round-trip seal/unseal
 * avec WebCrypto, identique à la logique de src/decrypt.js côté navigateur.
 * Le côté "seal" simule ce que fera l'app Android.
 *
 *   node test/seal-format.test.js
 */
'use strict';
const { webcrypto } = require('crypto');
const assert = require('assert');

const MAGIC = 'FNDMKEY1';
const ITERATIONS = 600000;

async function seal(stateBytes, passphrase) {
  const subtle = webcrypto.subtle;
  const enc = new TextEncoder();
  const salt = webcrypto.getRandomValues(new Uint8Array(16));
  const iv = webcrypto.getRandomValues(new Uint8Array(12));
  const km = await subtle.importKey('raw', enc.encode(passphrase), 'PBKDF2', false, ['deriveKey']);
  const key = await subtle.deriveKey(
    { name: 'PBKDF2', salt, iterations: ITERATIONS, hash: 'SHA-256' },
    km, { name: 'AES-GCM', length: 256 }, false, ['encrypt']);
  const ct = new Uint8Array(await subtle.encrypt({ name: 'AES-GCM', iv }, key, stateBytes));
  const out = new Uint8Array(8 + 16 + 12 + ct.length);
  out.set(enc.encode(MAGIC), 0); out.set(salt, 8); out.set(iv, 24); out.set(ct, 36);
  return out;
}

async function unseal(sealed, passphrase) {
  const subtle = webcrypto.subtle;
  const enc = new TextEncoder();
  assert.strictEqual(new TextDecoder().decode(sealed.slice(0, 8)), MAGIC, 'magic');
  const km = await subtle.importKey('raw', enc.encode(passphrase), 'PBKDF2', false, ['deriveKey']);
  const key = await subtle.deriveKey(
    { name: 'PBKDF2', salt: sealed.slice(8, 24), iterations: ITERATIONS, hash: 'SHA-256' },
    km, { name: 'AES-GCM', length: 256 }, false, ['decrypt']);
  return new Uint8Array(await subtle.decrypt({ name: 'AES-GCM', iv: sealed.slice(24, 36) }, key, sealed.slice(36)));
}

(async () => {
  const state = new TextEncoder().encode('ETAT-MLS-FICTIF');
  const sealed = await seal(state, 'ma-phrase-secrete');
  const plain = await unseal(sealed, 'ma-phrase-secrete');
  assert.deepStrictEqual([...plain], [...state]);
  console.log('round-trip seal/unseal: OK');

  await assert.rejects(() => unseal(sealed, 'mauvais-mot-de-passe'));
  console.log('mauvais mot de passe rejeté: OK');

  // unsealKeystore du bundle navigateur partage les mêmes constantes
  const src = require('fs').readFileSync(__dirname + '/../src/decrypt.js', 'utf8');
  assert.ok(src.includes("const MAGIC = 'FNDMKEY1'"), 'magic alignée');
  assert.ok(src.includes('const PBKDF2_ITERATIONS = 600000'), 'itérations alignées');
  console.log('constantes alignées avec src/decrypt.js: OK');
})().catch((e) => { console.error('ÉCHEC:', e.message); process.exit(1); });
