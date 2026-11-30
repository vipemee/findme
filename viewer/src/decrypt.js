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
  let plain;
  try {
    plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv }, key, ciphertext);
  } catch (e) {
    // AES-GCM tag mismatch = wrong passphrase (or the blob was sealed with an
    // older Murena password — reset the remembered passphrase in the app Settings).
    throw new Error('Wrong passphrase. If you recently changed your Murena password, the sealed trace may still use the old one — reset it in the FindMe app (Settings → Reset webapp passphrase) and it will be re-sealed at the next position.');
  }
  const text = new TextDecoder().decode(plain);
  try {
    return JSON.parse(text);
  } catch (e) {
    // Decryption OK (correct passphrase) but binary content: old export (raw MLS state)
    // produced by an earlier version of the app, before the JSON envelope.
    throw new Error('Non-JSON content — old format (raw MLS state). Re-export the sealed key from the up-to-date Android app (Settings).');
  }
}

/** Extracts the GeoJSON features from the decrypted envelope (v1: single trace). */
export function traceFeatures(envelope) {
  if (!envelope || envelope.kind !== 'findme-trace') {
    throw new Error('Enveloppe inconnue (kind=' + (envelope && envelope.kind) + ')');
  }
  if (Array.isArray(envelope.filtered) && Array.isArray(envelope.raw)) {
    return envelope.filtered; // v2: caller should use traceSets() to get both
  }
  if (!Array.isArray(envelope.features)) {
    throw new Error('Enveloppe inconnue (pas de features)');
  }
  return envelope.features;
}

/**
 * Returns BOTH histories from the decrypted envelope:
 *  - filtered: the displayed trace (PositionPolicy applied on the app side)
 *  - raw: every measured point, unfiltered (investigation)
 * v1 envelopes (single "features") are returned as both filtered and raw.
 */
export function traceSets(envelope) {
  if (!envelope || envelope.kind !== 'findme-trace') {
    throw new Error('Enveloppe inconnue (kind=' + (envelope && envelope.kind) + ')');
  }
  if (Array.isArray(envelope.filtered) && Array.isArray(envelope.raw)) {
    return { filtered: envelope.filtered, raw: envelope.raw };
  }
  if (Array.isArray(envelope.features)) {
    return { filtered: envelope.features, raw: envelope.features };
  }
  throw new Error('Enveloppe inconnue (pas de features)');
}
