# Desktop ↔ phone pairing, protocol v2

Status: **proposed** (2026-12-07). Replaces pairing v1 (`phone-pub.json` + 6-digit code).
Fixes work-plan items A1-1 (server MITM), A1-2 (silent deep link) and W0-1/W0-2 (viewer stuck).
Both sides must implement it: the Android app (this repo) and the viewer (`vipemee/hopmap-viewer`).

## 1. Why v1 is replaced

In v1 the viewer encrypted to the phone's public key fetched from `HopMap/pairing/phone-pub.json`.
That file is writable by anyone who can write the user's WebDAV (i.e. the server). A server that
swaps `phone-pub.json` for its own key receives a payload protected only by the 6-digit code,
which it can brute-force offline (10^6 tries). The fingerprint was shown **after** the trace had
been sealed, so checking it could not prevent the leak.

v2 moves the trust anchor to the **QR code**: it is shown on the user's screen and read by the
phone camera, so the server never sees it. Everything that goes through WebDAV is then
authenticated and encrypted with a key derived from a secret the server never had.

## 2. Roles and goal

- **Viewer** (desktop app): wants read access to the user's trace.
- **Phone** (HopMap app): owns the trace.
- **Server** (Murena/Nextcloud WebDAV): untrusted relay, it only stores files.

Goal: the phone gives the viewer a fresh random **viewer passphrase `P`**, then publishes the trace
sealed with `P` as `HopMap/solo/<deviceId>/keystore.sealed.viewer` (format unchanged, see
`SealedKey`). Only the viewer that displayed the QR can learn `P`.

## 3. Primitives

| Use | Primitive |
|---|---|
| Key agreement | X25519 (RFC 7748), raw 32-byte public keys |
| KDF | HKDF-SHA256 (RFC 5869) |
| AEAD | AES-256-GCM, 12-byte random nonce, 128-bit tag |
| Encoding | base64url without padding (`b64u`) in the QR; standard base64 in JSON |
| Random | CSPRNG only (`SecureRandom`, `crypto.getRandomValues`) |

No PBKDF2 in v2: the QR secret has 128 bits of entropy, so there is nothing to slow down.

## 4. Flow

```
Viewer                                   WebDAV (untrusted)                 Phone
------                                   ------------------                 -----
1. vk = X25519 keypair (ephemeral)
   s  = 16 random bytes
   id = 16 random bytes (hex)
   exp = now + TTL
   show QR  ───────────── camera (out of band) ─────────────────────────▶  2. scan (in-app scanner ONLY)
                                                                             confirm dialog
                                                                             check exp, v
                                                                          3. pk = X25519 keypair (ephemeral)
                                                                             P  = 32 random bytes
                                                                             derive K_enc, K_sas
                                                                             ct = AEAD(K_enc, P, aad)
                                         ◀── PUT pairing/<id>.resp.json ──   write response
4. poll pairing/<id>.resp.json ──GET──▶
   derive K_enc, K_sas, decrypt P
   show SAS                                                               5. show SAS, ask "Same code on
                                                                             your computer?"  [Matches]/[Doesn't]
                                                                          6. Matches: seal trace with P,
                                         ◀── PUT keystore.sealed.viewer ─    delete resp file
7. poll keystore.sealed.viewer, open it with P
   keep P locally (OS keychain)
```

If the user taps **Doesn't match**, the phone deletes the response file, publishes nothing, and
logs a `pairing_aborted` event. The viewer gives up when its TTL expires.

## 5. QR content

```
hopmap-pair:v2?id=<32 hex>&vk=<b64u 32 bytes>&s=<b64u 16 bytes>&exp=<unix seconds>
```

- The phone accepts this URI **only from its in-app scanner**. A `hopmap-pair:` deep link from
  another app opens the scanner (or an explanation) and never pairs by itself.
- `exp`: the phone refuses the QR when `now > exp` or `exp - now > pairing_max_ttl_sec`
  (user setting, default 600 s).
- The QR contains a secret: the viewer must never log it, never put it in a URL it fetches, and
  must clear it from memory when pairing ends.

## 6. Key derivation

```
shared   = X25519(own_priv, peer_pub)                 // 32 bytes
th       = SHA-256("HopMap-pair-v2" || id_bytes || vk || pk || be64(exp))   // transcript hash
okm      = HKDF-SHA256(ikm = shared, salt = s, info = "HopMap-pair-v2 keys" || th, L = 64)
K_enc    = okm[0..32)
K_sas    = okm[32..64)
```

`id_bytes` = the 16 raw bytes of the hex id. `be64` = 8-byte big-endian. Both sides MUST reject an
all-zero `shared` (low-order point).

## 7. Response file `HopMap/pairing/<id>.resp.json`

```json
{
  "v": 2,
  "pk": "<base64 32 bytes>",
  "nonce": "<base64 12 bytes>",
  "ct": "<base64 AES-256-GCM(K_enc, nonce, P, aad = th)>",
  "createdAt": 1796680000000
}
```

- `aad = th`: tampering with `pk`, `id`, `vk` or `exp` makes decryption fail.
- The phone writes it with `If-None-Match: *` (never overwrites an existing response).
- The viewer accepts only `v == 2`, decrypts, and on failure shows "Pairing failed, try again"
  (it never retries silently with another file).

## 8. Short authentication string (SAS)

```
sas_bytes = HMAC-SHA256(K_sas, "HopMap-pair-v2 sas")[0..4)
SAS       = (be32(sas_bytes) mod 1_000_000), shown as "123 456"
```

Both screens show it. The phone seals and publishes **only after** the user taps "Matches".
This catches a swapped QR (for example the phone scanned someone else's screen).

## 9. After pairing

- The viewer stores `P` in the OS keychain (Electron `safeStorage`) and opens
  `keystore.sealed.viewer` with it on every launch and refresh (fixes W0-3).
- The phone stores `P` in its Keystore-backed storage, and re-seals `keystore.sealed.viewer`
  every `viewer_reseal_interval_ms` (user setting) while paired, so the desktop stays current.
- **Unpair** (phone Settings): deletes `keystore.sealed.viewer`, forgets `P`. Pairing again
  creates a new `P`.
- Cleanup on both sides: delete `pairing/<id>.resp.json` after use. On upgrade the phone deletes
  the v1 leftovers `pairing/phone-pub.json` and `pairing/<id>.json` (A1-11).

## 10. What the server still sees

The pairing id, file sizes and timing, and that a pairing happened. Never `s`, `P`, `K_*` or
the trace content.

## 11. Compatibility and rollout

- The phone keeps reading v1 QR codes (`hopmap-pair://<id>`) for one release, shows a warning
  "Update your desktop app", then drops v1.
- The viewer switches to v2 only (no v1 fallback, since v1 is the vulnerable path).
- Test vectors (fixed keys, s, id, exp, P, nonce → th, K_enc, K_sas, ct, SAS) will be generated
  by the Android unit test `PairingV2Test` and copied into the viewer tests, so both sides prove
  byte-for-byte agreement.

## 12. Viewer checklist

- [ ] Generate `vk`, `s`, `id`, `exp`; render the QR from §5; never log it.
- [ ] Poll `pairing/<id>.resp.json` (tolerate 404/423/502) until `exp`.
- [ ] Derive keys (§6), check `aad`, decrypt `P`, show the SAS (§8) with the text
      "Check that your phone shows the same code".
- [ ] Poll `keystore.sealed.viewer`, open it with `P`, store `P` with `safeStorage`.
- [ ] Delete the response file. Remove all `phone-pub.json` and 6-digit-code code paths.
- [ ] Unit test with the shared test vectors.
