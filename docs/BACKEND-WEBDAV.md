# WebDAV backend — Murena Workspace (Nextcloud)

Storage and flow details for the MVP (ADR 14). Everything goes over HTTPS; contents are
MLS-encrypted on the client (zero-knowledge). Group folders are shared only to the declared
members' Murena accounts (OCS user share, shareType=0) — joining requires a Murena account,
and the server binds each writer to that account.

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
└── (no hist/ in the shared folder — ADR 15 revised: only the latest position is shared;
     each member's full trace is in their private FindMe/solo/)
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
2. `MKCOL FindMe/<groupId>/` (+ subfolders). **No public link is created**: the folder stays
   private to the admin until members are added.
3. Creates the MLS group locally, writes `config.bin` (encrypted).
4. Generates the invitation link `findme://join#group=<groupId> (short form; server omitted = the member's own Murena server)` — it carries **no
   credential** (the group key never goes through the server or the link: MLS joining happens
   via KeyPackage/Welcome relayed encrypted in the folder).

### Add a member (admin, by e-mail)

1. The admin enters the member's Murena e-mail (stored locally only as a sha256 hash).
2. OCS `POST .../shares` with `shareType=0`, `shareWith=<Murena login>`, `permissions=15`: a **user
   share** of `FindMe/<groupId>/` to that account. From then on the SERVER restricts the
   folder to that account — this is what binds a joiner to the declared e-mail.
3. The app opens the mail composer pre-filled with the `findme://join#...` link (a
   server-generated link would be an https:// web link and would not open the app, so the
   invitation e-mail is sent from the admin's own mail account on the device).

### Join (member, Murena account required)

1. The member opens the `findme://join#group=<groupId> (short form; server omitted = the member's own Murena server)` link from the invitation e-mail
   on their phone: the app shows an accept/decline dialog — nothing is sent before Accept.
2. On Accept, the app lists the shares received by the member's own account
   (OCS `GET .../shares?shared_with_me=true`), locates the mounted group folder, and connects
   with the member's OWN app-password — the server guarantees the writer is the owner of the
   shared-to account.
3. Publishes its MLS KeyPackage as `keypackages/<sha256(member email)>.bin`; the hash lets the
   admin verify the joiner against the declared e-mail (unmatched KeyPackages are never
   approved).
4. The admin's app ("Process join requests") emits an MLS Welcome → `mls/...bin`; the member
   reads it and joins the group (current epoch). Until then the request stays pending and is
   retried automatically on each background sync.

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
3. Revoke the member's OCS **user share** (`DELETE .../shares/<id>`) so the server refuses any
   further WebDAV access from that account — folder access and decryption are both revoked.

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
