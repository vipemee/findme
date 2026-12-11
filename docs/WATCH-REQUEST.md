# Watch request (shared contract, phone and viewer)

Status: SPEC v1, written by the phone agent (F6), 2026-12-11. Readers and writers: the phone app and
the desktop viewer (hopmap-viewer, task V-F7). Anything marked MUST is part of the contract. The
companion file `STATUS-REPORT.md` (F10) defines the answer the phone writes back.

## 0. What it is, and what it is not

A person who opens a phone's position (desktop viewer, or a group member on the map) can ask the phone
for fast, fresh updates for a short time. The phone checks for such a request during its normal 5 minute
wake-ups (one cheap conditional request), answers with a fresh accurate fix, then falls back to its
battery-saving schedule when the lease ends.

- Uses only the Murena Workspace storage (WebDAV). No new server, no Google service, no push.
- Nothing leaves the phone in clear. A request and an answer are encrypted; the server sees only file
  names, sizes and times.
- It is NOT instant. Latency of the FIRST answer = the time to the phone's next check: about 5 minutes
  (the slot, default 5 min, 15 min with night mode), up to about 9 minutes more in the worst case in
  Android sleep mode (see `docs/UPLOAD-LAYOUT.md` section 2 and the F5 notes in WHATSNEW). Say so in the
  viewer ("asked the phone, the first answer can take a few minutes").
- Optional and ignorable: a phone or a viewer that does not know this document works as before
  (section 8).

## 1. Who may request

| Mode | Requester | How it proves it may |
|---|---|---|
| Solo (Murena account) | the paired desktop viewer | it holds the viewer passphrase `P` from pairing v2 (`PAIRING-V2.md`); only the holder can build a valid file |
| Group | any current member of the group (phone or, if one day a viewer is a member, the viewer) | the file is an MLS application message of the group; the MLS sender must be the member the file is named after (same rule as `pos/`) |

A non-member (including the server) cannot write a valid request: it has neither `P` nor the group keys.
The server can DELETE or replay a file (section 5 handles replay; deletion only ends the watching early).

## 2. Solo mode: file and encryption

Path, in the device folder of the watched phone (the folder that holds `pos.bin` and
`keystore.sealed.viewer`):

```
HopMap/solo/<deviceId>/watch.req
```

One file per device folder, written with a plain `PUT` (overwrite) by the viewer, read by the phone.
`<deviceId>` is the folder name (32 hex characters).

### 2.1 Sealing (cheap, no PBKDF2)

`P` is already 256 bits of randomness, so no slow key derivation is needed (a request is renewed every
few minutes). Primitives: HKDF-SHA256, AES-256-GCM.

```
ikm   = the 43 ASCII characters of the viewer passphrase (base64url of P, no padding), as UTF-8 bytes
salt  = "HopMap-watch-v1" (UTF-8)
info  = "watch.req|" + <deviceId>            (for the answer file: "status.sealed|" + <deviceId>)
key   = HKDF-SHA256(ikm, salt, info, 32 bytes)
file  = "HMW1" (4 ASCII bytes) || kind (1 byte: 0x01 request, 0x02 status) || nonce (12 random bytes)
        || AES-256-GCM(key, nonce, plaintext, aad = "HMW1" || kind || <deviceId> as ASCII) (ciphertext || 16-byte tag)
```

- A fresh random nonce for every file written.
- `kind` and `deviceId` are bound by the key (info) and by the AAD: a request cannot be used as a status
  answer, nor copied into another phone's folder.
- Unknown magic or `kind`: ignore the file (no error shown).

### 2.2 Plaintext (UTF-8 JSON object)

```json
{
  "v": 1,
  "kind": "watch",
  "req": "<32 hex, random, new for every written file>",
  "issuedAt": 1797000000000,
  "expiresAt": 1797000600000,
  "from": "viewer",
  "_pad": "   "
}
```

| Field | Rule |
|---|---|
| `v` | integer, `1`. A phone MUST ignore a request with `v` greater than 1 (and any `kind` other than `watch`). Unknown extra fields MUST be ignored. |
| `req` | request id, random. Echoed in the answer (`STATUS-REPORT.md`, field `watch.req`). |
| `issuedAt` | epoch milliseconds when the viewer wrote it, by its clock. MUST be strictly greater than the `issuedAt` of every request the same viewer wrote before (use `max(now, previous + 1)`). |
| `expiresAt` | epoch milliseconds, the end of the lease asked for. The viewer SHOULD ask for 10 minutes: `expiresAt = issuedAt + 600000`. |
| `from` | `"viewer"` (solo) or `"member"` (group). Informational. |
| `_pad` | optional string of spaces: pad the JSON to a multiple of 256 bytes so the size does not leak anything (same trick as `Padding.padJson`). |

### 2.3 Viewer behaviour (MUST / SHOULD)

1. When the owner opens a phone's position: write `watch.req` (lease 10 minutes).
2. While the view stays open, RENEW: write a new file (new `req`, later `issuedAt`) when less than
   half of the lease remains (about every 5 minutes). Renewal is just a new request.
3. When the view closes: DELETE `watch.req` (best effort). The phone treats a missing file as the end of
   the lease at its next check; if the delete never happens, the lease simply expires.
4. Show the request state from the answer (`STATUS-REPORT.md`, section 4): "Request sent at 14:03; the phone
   checks at the latest every 5 min" then "Answered at 14:06" or "No answer after 10 min", followed by the
   reasons of F10.
5. Never log `P`, the file name with its content, or the plaintext.

## 3. Group mode: file and encryption

```
<group folder>/watch/<memberId>.bin
```

- `<group folder>` is the group root the phone already uses (it contains `pos/` and `mls/`);
  `watch/` is created by the first requester with MKCOL (405 = exists is fine).
- `<memberId>` is the requester's member id (the same name as in `pos/<memberId>.bin`).
- Content: ONE MLS application message (`encryptApplicationMessage`) of the group, whose plaintext is the
  same JSON as section 2.2 with `"from": "member"`. Plain `PUT` (one writer per file).
- A reader decrypts with `decryptWithSender` and MUST refuse the request unless `senderId` equals the
  `<memberId>` of the file name (anyone in the group can write any file; only the MLS sender proves who
  wrote it). The requester cannot decrypt its own file and does not need to.
- An MLS message can be decrypted once per reader: a reader MUST remember the ETag of a file it handled
  and not download it again until the ETag changes.
- Every other member's phone that reads the request is "watched" for the lease. A member who does not want
  that turns the phone's switch "Accept watch requests" off (section 6).

## 4. How the phone checks (cost and latency)

- Solo: ONE conditional GET of `watch.req` per upload slot: `If-None-Match: "<etag of the last version
  handled>"`. Answers: 304 (nothing changed, no body), 404 (no request), 200 (a new or changed file). The
  cost with nothing to do is a few hundred bytes per slot, counted in the phone's counters as `checks`.
  A server that ignores `If-None-Match` and answers 200 is handled: the phone compares the ETag itself.
- Group: one PROPFIND depth 1 of `watch/` per slot (404 = no requests), then a GET only for a file whose ETag
  is new.
- While a lease is active the phone checks every 60 seconds (setting `watch_check_ms`) so a renewal or a
  deletion is seen quickly, and takes a fresh fix every 20 seconds (setting `watch_fix_interval_ms`).

## 5. Rules the phone applies (all settings, defaults in brackets)

The phone ignores the request (and says why in its status answer) unless ALL of these hold:

1. It decrypts (solo: the key above; group: MLS), `v` is 1 and `kind` is `watch`.
2. `watch_enabled` is on (default on). Off: answer `watch.state = "refused"`.
3. Not expired: `now <= expiresAt`.
4. Not from the future: `issuedAt <= now + watch_clock_skew_ms` (5 min). This bounds a wrong clock.
5. Not a replay: `issuedAt` is strictly greater than the `issuedAt` of the last request accepted from the
   same requester (solo: one requester; group: per member id). An old request replayed by the server is
   therefore ignored, and a still-valid replay cannot extend a lease.
6. Rate limit: the time granted in the last hour stays within `watch_budget_per_hour_ms` (30 min); the lease
   granted for one request ends at `min(expiresAt, now + watch_lease_max_ms)` (`watch_lease_max_ms` = 10 min).
   Over budget: answer `watch.state = "rate_limited"`.

The phone remembers only: the last accepted `issuedAt` per requester, the ETag handled, the lease end and
the hour budget. A lease is never longer than `watch_lease_max_ms` after the phone saw the request.

## 6. What the phone does while watched

- Fresh accurate fix every `watch_fix_interval_ms` (20 s) until the lease ends (the normal acceptance rules
  F2 and F8 still apply: no coarse fix is ever published), the exact alarm is used (alarm icon) because
  the interval is short, and every fix is answered at once (section 7).
- Hard stop at the lease end; the phone returns to its normal schedule (movement state and slots).
- The owner sees it: the map screen shows "Someone is watching: updating every 20 s until 14:35"; the
  setting "Accept watch requests" refuses them.
- Counters (hourly usage line): requests, bytes and fixes of the watched mode are counted apart.

## 7. The answer

Solo: the phone writes `HopMap/solo/<deviceId>/status.sealed` (sealed with `kind` 0x02, section 2.1) with the
fresh fix inside and the fields of `STATUS-REPORT.md` (`watch.req`, `watch.state`, `fix`). Group: the
phone writes `pos/<memberId>.bin` at every fix as usual, with the optional status property
(`STATUS-REPORT.md` section 6).

## 8. Versioning, what an old phone or viewer ignores

- `v` is the version of the plaintext. v1 here. A reader ignores a file with a higher `v`, and ignores
  fields it does not know. A writer never changes the meaning of an existing field in v1.
- An old phone never reads `watch.req` / `watch/`: the request is ignored, the viewer simply sees no answer
  ("No answer after 10 min": phones with this version are needed). An old viewer never writes it.
- Nothing in this document changes `keystore.sealed.viewer`, `pos.bin`, `hist/` or `viewer-delta/`
  (`UPLOAD-LAYOUT.md`).
- Cleanup: "unpair", "delete all my trace" and sign-out delete `watch.req` and `status.sealed`; group
  `watch/<memberId>.bin` is deleted by its writer, or by the group purge.

## 9. Test vector

Unit tests with an in-memory WebDAV live in `WatchRequestTest` (phone). The viewer SHOULD add the same
checks: seal then open round trip; a file sealed for another `deviceId` fails; tampering with one byte
fails; `issuedAt` not increasing is ignored; an expired request is ignored.

## 10. What the viewer agent must do (summary)

1. Solo: write `watch.req` (section 2) when a phone's position is opened, renew every 5 minutes, delete on
   close. Use HKDF-SHA256 + AES-256-GCM from the passphrase `P` already stored for pairing.
2. Read `status.sealed` (`STATUS-REPORT.md`) with a conditional GET (`If-None-Match`) about every 30 seconds
   while a request is open, otherwise about every minute: show the request state and the F10 sentences.
3. Do not assume the first answer is quick, and do not conclude "phone dead" from silence.
