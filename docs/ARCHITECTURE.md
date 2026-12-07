# HopMap Architecture — MVP (Murena Workspace backend)

Group location sharing, end-to-end encrypted, **without a dedicated server**: storage and relay go
through **Murena Workspace (Nextcloud)** via WebDAV + public links, as in the previous ShareMyLoc
project. No personal hosting is needed for the MVP.

- Principles: see [README.md](../README.md)
- Decisions taken (including ADR 14 = Murena backend for the MVP): [DECISIONS.md](DECISIONS.md)
- WebDAV storage and flows in detail: [BACKEND-WEBDAV.md](BACKEND-WEBDAV.md)
- Self-hosted dedicated server (Node/TS + PostgreSQL + WebSocket + ntfy): **future V2 option**,
  the bootstrap code is kept in `server/` and `docker/` (see §9).

## 1. Overview

```
┌────────────────┐   HTTPS (WebDAV + OCS)   ┌─────────────────────────────┐
│  App Android   │ ◄──────────────────────► │  Murena Workspace           │
│  (Kotlin,      │   MLS-encrypted blobs    │  (Nextcloud, murena.io      │
│   io.github.vipemee.hopmap│  + metadata only        │   or self-hosted instance)  │
└────────────────┘                          │  folder shared via public   │
                                            │  editable link (WebDAV)     │
                                            └─────────────────────────────┘
        ▲
        │ lien d'invitation hopmap://join#... (QR) — membres sans compte Murena
        │ (token du lien public en identifiant WebDAV, aucun compte requis)
```

**Golden rule: zero-knowledge.** Murena only stores and sees **MLS-encrypted blobs** and
metadata (random file names, sizes, dates, IPs). No plaintext location ever transits through or
is stored on the server.

## 2. End-to-end encryption: MLS (RFC 9420)

Each HopMap group = one **MLS group**, as decided (ADR 6).

- The group creator creates the MLS group locally (mls-kmp on Android, pure Kotlin — ADR 15).
- MLS messages (KeyPackage, Welcome, Commit, Proposal) are relayed **as encrypted/opaque files**
  in the shared WebDAV folder (see BACKEND-WEBDAV.md §3) — Murena cannot read them.
- A location = an MLS-encrypted message (current epoch) whose plaintext is **GeoJSON RFC 7946**
  (`Point [lon, lat, alt?]`, properties `timestamp` ISO-8601 UTC, `accuracy_m`, `altitude_m`,
  `speed_mps`, `bearing_deg`, `provider`), stored in `pos/<membre>.bin` (current location,
  overwritten) and `hist/YYYY-MM-DD/<membre>.bin` (day's history).
- Revocation: removal Commit MLS → new epoch → the excluded member can no longer decrypt anything.
  The admin additionally deletes the excluded member's files (WebDAV DELETE, the public link has
  permission 15).
- MLS authenticates each message: a member cannot forge another member's location.

## 3. Authentication and roles

Two profiles, no Murena account password ever entered in the app:

1. **Creator / admin**: Murena account, sign-in via **Login Flow v2** (isolated WebView, reused
   from ShareMyLoc) → **revocable app password**, used as Basic Auth on WebDAV to create the
   group folder and the **editable public share** via the OCS API (`shareType=3`,
   `permissions=15` = read+write+create+delete, optional link password).
2. **Members**: **no account required**. The invitation link `hopmap://join#...` (QR code) contains
   the server URL, the public link token and optionally the link password. On the public WebDAV
   endpoint (`/public.php/webdav/`), the **token acts as the identifier** in Basic Auth.

The app password is stored encrypted on the Android side (`EncryptedSharedPreferences` +
Android Keystore MasterKey, reused from ShareMyLoc). It can be revoked at any time in the Murena
account settings.

**Scope limitation (server-side):** a Nextcloud/Murena app password is *account-wide* — there is
no per-folder app password, so the grant technically covers the whole workspace. HopMap therefore
enforces the boundary **client-side**: `WebDavClient` refuses (SecurityException, before any
network call) any WebDAV/OCS path outside `/HopMap/` in the owner's tree, outside a mounted group
share (`…/files/<login>/<groupId>`, resolved from `/HopMap/<groupId>`), or outside the bare
endpoint roots used for connectivity probing. All HopMap data lives under `HopMap/` only.

> Local accounts (email + password): impossible without a dedicated server (ADR 8) → postponed to
> the "dedicated server" mode in V2. In the MVP, authentication goes exclusively through Murena
> (creator) or through the public link (members).

## 4. Android client (Kotlin, `io.github.vipemee.hopmap`)

- **Google-free location**: `LocationManager` (standard API), never `passive`, never the Play
  Services Fused Location. "Now" location: logic reused from ShareMyLoc (last location reused if
  < 2 min, otherwise `requestSingleUpdate` network + GPS, 15 s max).
- **Continuous sharing**: foreground service `foregroundServiceType="location"` + persistent
  notification (mandatory), permissions `ACCESS_FINE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`,
  `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`.
- **Battery (ADR 10)**: **automatic adaptive interval** (stationary 5–15 min, walking 1–2 min,
  vehicle 15–30 s), distance filter, geofencing for zone alerts, motion detection via
  accelerometer, batched uploads via AlarmManager alarm, only the last location of each window is
  written. No wakelock.
- **Reception without push (adapted ADR 11)**: no FCM, no ntfy without a dedicated server →
  **WebDAV polling** (PROPFIND Depth:1 + GET of new files via ETags) every 30–60 s in the
  foreground, and in the background via AlarmManager alarm setAndAllowWhileIdle (frequency limited
  by Doze, ~15 min minimum) + local geofencing. Live "find my phone" therefore depends on another
  member having the app open, or on V2.
- **Map**: MapLibre Native + `assets/osm-style.json` (OSM mirrors, configurable URL, local cache),
  markers + accuracy circle (≤ 1 km), age of locations displayed, stale locations greyed out.
- **Network security**: `usesCleartextTraffic="false"` + `network_security_config` (system CAs
  only) — reused from ShareMyLoc.

## 5. History and retention (adapted ADR 9)

No server-side purge possible (no server) → **cooperative retention on the clients**:

- History is stored in per-day files `hist/YYYY-MM-DD/<membre>.bin` (MLS-encrypted).
- The group retention (default 30 days, choices 7/30/90/365/unlimited) is stored encrypted in
  `config.bin` at group creation.
- At each sync, each client deletes (WebDAV DELETE, permission 15) the `hist/` files older than
  the retention. GPX export on the client at any time.

## 6. "Find my phone" web app (V2)

Nextcloud does not send CORS headers on its WebDAV/OCS endpoints: a browser therefore cannot call
the public link directly. The V2 web app therefore requires the **dedicated server mode** (§9,
which adds CORS and real push), or a CORS proxy configured by the user themselves (at their own
risk: the proxy sees the metadata). In the MVP without a dedicated server, the fallback for
finding a phone is another group member's Android app.

## 7. Threats and privacy

- **Metadata visible to Murena**: existence of the folder, number of files, sizes, dates, client
  IPs. Contents encrypted. Random file names (nothing leaks through the name).
- **Abuse**: any link holder can write/delete files → MLS encryption protects reading and
  authenticity; optional link password recommended; MLS revocation + admin DELETE in case of a
  problem.
- **Excluded member (revocation limits)**: MLS removal + OCS share revocation stop all FUTURE
  access (new epoch, server refuses requests), but positions already downloaded by the excluded
  member remain readable by them — inherent to end-to-end encryption. Group management is
  single-admin (ADR 13/19), so concurrent `config.bin` rewrites are not a concern.
- **GDPR**: explicit consent when creating/joining a group, "pause" button, leaving the group =
  deletion of one's own files + departure Commit MLS. EU hosting (murena.io).
- **Transport**: HTTPS mandatory (WebView and OkHttp: system authorities only, cleartext blocked
  on the Android side).
- **Known limits of the Murena backend**: instance throughput/quotas (Murena free tier), possible
  disabling of editable public links by the instance admin, no push.
- **Sealed blob risk (ADR 16)**: `HopMap/solo/keystore.sealed` (trace encrypted with a key derived
  from the Murena password) is hosted on the Murena server. An attacker compromising this server
  can attempt an **offline brute-force of the Murena password** against this blob — the same risk
  accepted by Nextcloud's E2E encryption, which relies on the same principle. Countermeasure: a
  strong Murena password. The WebDAV app password CANNOT be used as a sealing secret (it transits
  to the server in a Basic header). On the phone, the "remember" option stores the password
  encrypted at rest (EncryptedSharedPreferences / Keystore): local risk only. Apart from that,
  HopMap does not weaken account protection: separate, revocable WebDAV app password, MLS keys in
  the Keystore (non-exportable).

## 8. Roadmap

- **MVP**: Murena auth (Login Flow v2) for the creator, public link for members, MLS groups
  (link/QR invitation), live Android sharing (adaptive foreground service), encrypted 30-day
  history with cooperative purge, MapLibre map, exclusion = MLS Commit + DELETE.
- **V2**: "find my phone" web app (requires the dedicated server), self-hosted dedicated server
  (Node/TS + PostgreSQL + WebSocket + ntfy push — bootstrap code in `server/`, `docker/`),
  selective visibility, GPX export, passkeys, local accounts.
- **V3**: advanced multi-device, wearables, offline, integrations.

## 9. "Dedicated server" mode (future, bootstrap code kept)

`server/` (Node.js + TypeScript + Fastify + Prisma, zero-knowledge relay) and `docker/`
(Docker Compose: PostgreSQL + ntfy + server) remain in the repository for V2: they bring
real-time (WebSocket), push (UnifiedPush/ntfy), server-side retention purge, local accounts and
CORS for the web app. The Android client will have to support both backends (Murena WebDAV /
HopMap API) behind an abstract storage interface.
