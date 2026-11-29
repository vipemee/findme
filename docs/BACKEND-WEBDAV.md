# WebDAV backend — Murena Workspace (Nextcloud)

Storage and flow details for the MVP (ADR 14). Everything goes over HTTPS; contents are
MLS-encrypted on the client (zero-knowledge). Non-Murena account holders join via a public link:
no account required.

## 1. Endpoints

| Role | Endpoint | Auth |
|---|---|---|
| Creator/admin (Murena account) | `{server}/remote.php/dav/files/{login}/` (or `/remote.php/webdav/`) | Basic Auth `login` + **app password** (Login Flow v2) |
| Members (public link) | `{server}/public.php/webdav/` (variant: `/public.php/dav/files/{token}/` — to be verified on the instance) | Basic Auth: **link token** as username, link password if set |
| Creating the public share | `POST {server}/ocs/v2.php/apps/files_sharing/api/v1/shares` (header `OCS-APIRequest: true`) | Basic Auth Murena account |

- Creating the public link: `shareType=3`, `permissions=15` (read 1 + update 2 + create 4
  + delete 8), `path=/FindMe/<groupId>`, `password` optional but recommended.
- WebDAV: `PROPFIND` (Depth:0/1), `MKCOL`, `PUT`, `GET`, `DELETE`. OkHttp on the Android side
  (HttpURLConnection refuses arbitrary methods). TLS = system authorities, no custom CA.

## 2. Group folder layout

Created by the admin at the root of the Murena account: `FindMe/<groupId>/`, shared publicly.

```
FindMe/<groupId>/
├── config.bin                    encrypted config (MLS app-message): group name, retentionDays, members
├── keypackages/<memberId>.bin    member's MLS KeyPackage (public by design), for invitations
├── mls/<timestamp>-<rand>.bin    relayed opaque MLS messages: Welcome / Commit / Proposal (encrypted)
├── pos/<memberId>.bin            member's current position (encrypted MLS message, rewritten on each publish)
└── hist/YYYY-MM-DD/<memberId>.bin  day history (array of encrypted MLS positions, rewritten)
```

- `<groupId>` and `<memberId>`: random identifiers (128 bits, hex) — file names reveal nothing.

## 2bis. Private solo folder and sealed trace (ADR 16)

```
FindMe/solo/
├── config.bin          encrypted config (single-member MLS group)
├── pos.bin             current position (MLS-encrypted, rewritten on each publish)
├── keystore.sealed     plaintext trace (GeoJSON) sealed with AES-256-GCM, key derived from the
│                       Murena password (PBKDF2-HMAC-SHA256, 600,000 iterations) — for the local webapp
└── hist/YYYY-MM-DD.bin daily history (JSON container of base64 MLS blobs)
```

`keystore.sealed`: `"FNDMKEY1" || salt(16) || iv(12) || AES-256-GCM(JSON {v,kind:"findme-trace",exportedAt,features})`.
Re-sealed at each location update if local remember-me is enabled. **Risk**: offline brute-force
of the Murena password against this blob if the server is compromised (see ARCHITECTURE.md §7).
- One file per member, overwritten at each upload: no write conflicts, no unbounded growth
  for the current location.

## 3. Flows

### Create a group (admin, Murena account)

1. Login Flow v2 → app password (stored encrypted, Keystore).
2. `MKCOL FindMe/<groupId>/` (+ subfolders).
3. Creates the MLS group locally, writes `config.bin` (encrypted).
4. OCS `POST .../shares`: editable public share of the folder, optional password.
5. Generates the invitation link/QR: `findme://join#server=...&token=...&group=...(&pw=...)`.
   **The group key NEVER goes through the server**: MLS joining happens via KeyPackage/Welcome
   relayed in the folder (encrypted), not via a key in the URL.

### Join (member, no account)

1. Scan the QR / open the link `findme://join#...`.
2. Public WebDAV connection (token as Basic Auth).
3. Generates its MLS key pair, publishes `keypackages/<memberId>.bin`.
4. The admin (or a member) reads the KeyPackage, emits an MLS Welcome → `mls/...bin`; the member
   reads it and joins the group (current epoch).

### Send a location

1. `LocationManager` (no Play Services) → GeoJSON RFC 7946.
2. MLS encryption (current epoch) → blob.
3. `PUT pos/<memberId>.bin` + update of `hist/<date>/<memberId>.bin`.

### Receive (polling, no push in the MVP)

1. `PROPFIND Depth:1` on the folder (and subfolders) → list + ETags + dates.
2. `GET` only new/modified files.
3. MLS decryption on the client, map display (MapLibre).
4. Frequency: 30–60 s in the foreground; AlarmManager alarm setAndAllowWhileIdle in the background
   (~15 min minimum under Doze); local geofencing for zone alerts without polling.

### Exclude a member (admin)

1. Removal Commit MLS (new epoch: the excluded member can no longer decrypt).
2. `DELETE` of the member's files (`pos/`, `hist/`, `keypackages/`).
3. Revoke the public link if compromised (OCS) + recreate the share.

### Retention (cooperative, no server)

At each sync, each client `DELETE`s the `hist/YYYY-MM-DD/` folders older than `retentionDays`
(read from `config.bin`). GPX export on the client.

## 4. Points of attention (reused from ShareMyLoc)

- Editable public links are sometimes disabled by instance admins; verify on murena.io.
- Instance quotas/throughput (Murena free tier): monitor the folder size.
- A link holder can write/delete: encryption protects reading; link password recommended;
  revocation via MLS epoch + admin DELETE.
- CORS: Nextcloud does not allow cross-origin WebDAV calls from a browser → the V2 "find my
  phone" web app requires the dedicated server mode (or a user-configured CORS proxy).
- Always HTTPS: `normalizeServerUrl` enforces https, cleartext blocked on the Android side.
