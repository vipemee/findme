/**
 * Decryption in the browser (no data ever leaves the page).
 *
 * keystore.sealed = "FNDMKEY1" || salt(16) || iv(12) || AES-256-GCM(enveloppe JSON)
 *   key = PBKDF2-HMAC-SHA256(passphrase, salt, 600,000 iterations, 32 bytes) — WebCrypto.
 * The decrypted envelope is the plaintext trace exported by the Android app:
 *   { v: 1, kind: "findme-trace", exportedAt: "…", features: [GeoJSON Feature, …] }
 * (Nextcloud E2E model: the Murena server only stores encrypted data).
 */

const MAGIC = 'FNDMKEY1';
const PBKDF2_ITERATIONS = 600000;

function toU8(x) {
  return x instanceof Uint8Array ? x : new Uint8Array(x);
}

/** Decrypts keystore.sealed with the passphrase → parsed JSON envelope. */
export async function unsealKeystore(sealedBytes, passphrase) {
  const buf = toU8(sealedBytes);
  const magic = new TextDecoder().decode(buf.slice(0, 8));
  if (magic !== MAGIC) throw new Error('Unknown sealed key format (magic)');
  const salt = buf.slice(8, 24);
  const iv = buf.slice(24, 36);
  const ciphertext = buf.slice(36);

  const keyMaterial = await crypto.subtle.importKey(
    'raw', new TextEncoder().encode(passphrase), 'PBKDF2', false, ['deriveKey']);
  const key = await crypto.subtle.deriveKey(
    { name: 'PBKDF2', salt, iterations: PBKDF2_ITERATIONS, hash: 'SHA-256' },
    keyMaterial,
    { name: 'AES-GCM', length: 256 },
    false,
    ['decrypt']);
  const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, ciphertext);
  const text = new TextDecoder().decode(plain);
  try {
    return JSON.parse(text);
  } catch (e) {
    // Decryption OK (correct passphrase) but binary content: old export (raw MLS state)
    // produced by an earlier version of the app, before the JSON envelope.
    throw new Error('Non-JSON content — old format (raw MLS state). Re-export the sealed key from the up-to-date Android app (Settings).');
  }
}

/** Extracts the GeoJSON features from the decrypted envelope. */
export function traceFeatures(envelope) {
  if (!envelope || envelope.kind !== 'findme-trace' || !Array.isArray(envelope.features)) {
    throw new Error('Enveloppe inconnue (kind=' + (envelope && envelope.kind) + ')');
  }
  return envelope.features;
}
