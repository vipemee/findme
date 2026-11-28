/**
 * Déchiffrement côté navigateur (aucune donnée ne quitte la page).
 *
 * keystore.sealed = "FNDMKEY1" || salt(16) || iv(12) || AES-256-GCM(enveloppe JSON)
 *   clé = PBKDF2-HMAC-SHA256(phrase, salt, 600 000 itérations, 32 octets) — WebCrypto.
 * L'enveloppe déchiffrée est la trace en clair exportée par l'app Android :
 *   { v: 1, kind: "findme-trace", exportedAt: "…", features: [GeoJSON Feature, …] }
 * (modèle Nextcloud E2E : le serveur Murena ne stocke que du chiffré).
 */

const MAGIC = 'FNDMKEY1';
const PBKDF2_ITERATIONS = 600000;

function toU8(x) {
  return x instanceof Uint8Array ? x : new Uint8Array(x);
}

/** Déchiffre keystore.sealed avec la phrase de passe → enveloppe JSON parsée. */
export async function unsealKeystore(sealedBytes, passphrase) {
  const buf = toU8(sealedBytes);
  const magic = new TextDecoder().decode(buf.slice(0, 8));
  if (magic !== MAGIC) throw new Error('Format de clé scellée inconnu (magic)');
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
    // Décryption OK (bonne phrase) mais contenu binaire : ancien export (état MLS brut)
    // produit par une version antérieure de l'app, avant l'enveloppe JSON.
    throw new Error('Contenu non JSON — ancien format (état MLS brut). Réexportez la clé scellée depuis la version à jour de l\'app Android (Paramètres).');
  }
}

/** Extrait les features GeoJSON de l'enveloppe déchiffrée. */
export function traceFeatures(envelope) {
  if (!envelope || envelope.kind !== 'findme-trace' || !Array.isArray(envelope.features)) {
    throw new Error('Enveloppe inconnue (kind=' + (envelope && envelope.kind) + ')');
  }
  return envelope.features;
}
