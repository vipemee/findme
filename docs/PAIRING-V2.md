# Desktop ↔ phone pairing, protocol v2

Status: **implemented on the phone** (HopMap 0.1.0-beta26-dev11, `pairing/Pairing.kt`, tests in
`PairingTest`); **implemented in the viewer** (hopmap-viewer 47aa047, `src/pairing.mjs`). Replaces pairing v1 (`phone-pub.json` + 6-digit code).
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

`P` is 32 random bytes. The `SealedKey` passphrase is the **base64url encoding of `P` without
padding** (43 ASCII characters), used exactly like a typed passphrase.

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
- Cleanup on both sides: delete `pairing/<id>.resp.json` after use. There are no v1 leftovers to
  clean: HopMap is a new app writing to a new `HopMap/` folder; the old `FindMe/pairing/` files
  belong to the old app (A1-11).
- "Delete all my trace" and sign-out also delete `keystore.sealed.viewer` (sign-out unpairs first,
  while the credentials still work).

## 10. What the server still sees

The pairing id, file sizes and timing, and that a pairing happened. Never `s`, `P`, `K_*` or
the trace content.

## 11. Compatibility and rollout

- No v1 at all on the phone: the rename to HopMap already forces a viewer update (new folder), so
  keeping the vulnerable path for one release bought nothing. A v1 QR (`hopmap-pair://<id>`) is
  refused with "This desktop app uses an old pairing method: update it".
- The viewer switches to v2 only (no v1 fallback, since v1 is the vulnerable path).
- A `hopmap-pair:` link opened from another app or a web page never pairs: the phone explains
  that pairing goes through its own scanner and offers to open it.

## 12. Viewer checklist

- [x] Generate `vk`, `s`, `id`, `exp`; render the QR from §5; never log it.
- [x] Poll `pairing/<id>.resp.json` (tolerate 404/423/502) until `exp`.
- [x] Derive keys (§6), check `aad`, decrypt `P`, show the SAS (§8) with the text
      "Check that your phone shows the same code".
- [x] Poll `keystore.sealed.viewer`, open it with `P`, store `P` with `safeStorage`.
- [x] Delete the response file. Remove all `phone-pub.json` and 6-digit-code code paths.
- [x] Unit test with the shared test vectors (§13). (viewer 47aa047: `test/pairing-v2.test.mjs`, all values match; plus `test/e2e-pairing.cjs`)

## 13. Test vectors

Generated and checked by `PairingTest` ("test vectors are stable"). The primitives are also
checked against RFC 7748 §6.1 (X25519) and RFC 5869 test case 1 (HKDF). All values hex unless noted.

Inputs:

```
viewer_priv = a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf
phone_priv  = c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf
id          = 00112233445566778899aabbccddeeff
s           = 101112131415161718191a1b1c1d1e1f
exp         = 1800000000            (decimal, seconds)
P           = e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff
nonce       = 202122232425262728292a2b
createdAt   = 1799999990000         (decimal, ms; not part of any hash)
```

QR: `hopmap-pair:v2?id=00112233445566778899aabbccddeeff&vk=YFpyXSpK3-6xop4X7dYhwbdZPujNvESsbEq24vgF0jw&s=EBESExQVFhcYGRobHB0eHw&exp=1800000000`

Outputs:

```
vk         = 605a725d2a4adfeeb1a29e17edd621c1b7593ee8cdbc44ac6c4ab6e2f805d23c
pk         = dc2cca31e8e43bbd91dff7e475cca3347eb478107d5bd765aba4ae4a30c35d44
shared     = 3b87c5035cce13678dd93d2dbc3a3d42039ebec86444a1ff82cd61b84c6fe968
th         = 87503fb55fafeb13964c61bf978ab63c6297d8c48685c44f46c71c93f8238735
K_enc      = c39c2b5b20a42b1e35f29b8daf2f4182752f3927d3dc24fd5e491e19fc5b13f8
K_sas      = 787320e51a424768cc586c209570e86ee0fc959ce9d4248db17a97d3a8df00d5
ct         = b3a8f526b7c95db99d731a02a6975270f47cfda961c7d5ac9b0109c6a88476c36d081cce6fabe1d0d7bdf3e196f5d51c
             (32-byte ciphertext || 16-byte GCM tag, as WebCrypto returns it)
SAS        = 300 277
passphrase = 4OHi4-Tl5ufo6err7O3u7_Dx8vP09fb3-Pn6-_z9_v8   (base64url of P, no padding)
```
