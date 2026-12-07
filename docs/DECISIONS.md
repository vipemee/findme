# Architecture decisions (ADR)

Log of the decisions taken for HopMap, in order. Each entry: decision, date, and why.

| # | Date | Decision | Why |
|---|------|----------|----------|
| 1 | 2026-02 | **Name "HopMap" kept** despite existing apps (Find My/Find Hub, FMD on F-Droid, a self-hosted "HopMap" project) | Self-explanatory name; for open source software the name is not reserved. Differentiation through open code + E2E + history. Android package: `io.github.vipemee.hopmap`. |
| 2 | 2026-02 | **AGPLv3 license everywhere** (server, web, client) | Closes the "modified SaaS" loophole; consistent with the Nextcloud / Murena Workspace spirit. |
| 3 | 2026-02 | **Stack: Node.js/TypeScript + PostgreSQL + WebSocket/SSE** server-side; web app in TypeScript; client **native Kotlin** | MLS-TS crypto shareable with the web; large contributor pool; native Kotlin is better for battery than a cross-platform framework. |
| 4 | 2026-02 | **MVP = Android only** (account/group, live sharing, history); **"find my phone" web app in V2** | Ship the core product quickly; the web app is V2. |
| 5 | 2026-02 | **Hosting: independent GitHub** (dedicated org) + official self-hosted instance in Docker | Independence, visibility; documented self-hosting remains the heart of the project. |
| 6 | 2026-02 | **Full MLS (RFC 9420) from the MVP**, zero-knowledge server (simple relay of encrypted messages) | IETF standard; forward secrecy, post-compromise recovery, revocation by epoch (better than "new key + new folder"). Implementations: MLS-TS (TS) and OpenMLS (Kotlin via UniFFI), interoperable because MLS is standardized. |
| 7 | 2026-02 | **User account via Murena (Login Flow v2)** | No password entered in the app (isolated WebView), revocable app password — proven asset from ShareMyLoc. |
| 8 | 2026-02 | **Murena OAuth + optional per-instance local accounts** | Self-hosted instances can work without depending on Murena (email + Argon2id). |
| 9 | 2026-02 | **Per-group retention, default 30 days** (choices: 7d/30d/90d/1y/unlimited), configurable ceiling per instance, automatic server-side purge, GPX export | Balance between history usefulness and data minimization (GDPR). |
| 10 | 2026-02 | **Battery: automatic adaptive interval** (stationary 5–15 min, walking 1–2 min, vehicle 15–30 s), distance filter, geofencing, foreground service, motion detection via accelerometer, batched uploads (AlarmManager alarm) | No user setting, frugal by default; better than Life360 on consumption. |
| 11 | 2026-02 | **Push: UnifiedPush (self-hosted ntfy)** + WebSocket as foreground fallback | No FCM; the push payload only contains "sync", never a location. |
| 12 | 2026-02 | **Maps: public OSM tiles (mirrors) + local cache + configurable tile URL**; personal tile server in V2 | No Google Maps; MapLibre (FOSS); sovereignty possible via config. |
| 13 | 2026-02 | **Simple group governance**: admin = creator, all members see each other, exclusion = automatic MLS rekey; selective visibility in V2 | Simple for the MVP; MLS makes revocation clean and immediate. |

## Post-brainstorm updates

| # | Date | Decision | Why |
|---|------|----------|----------|
| 14 | 2026-02 | **MVP backend = Murena Workspace (Nextcloud)**: storage/relay via WebDAV + editable public links (OCS `shareType=3`, `permissions=15`). **No dedicated server for the MVP** (€0 hosting). The Node/TS server (`server/`, `docker/`) is kept as a **V2 option** (real-time WebSocket, ntfy push, server-side purge, local accounts, CORS for the web app). | The cheapest shared OVH hosting (PHP 8.5 + MySQL, no Node, no persistent process/WebSocket/ports) does not fit the Node stack; an OVH VPS would cost ~€5/month. Murena Workspace is already available, French/GDPR-compliant, and MLS encryption makes the content unreadable server-side. |
| 15 | 2026-11 | **Private trace folder + shared folder reduced to the last location (revised after real-world testing)**: every Murena account holder has ONE private folder `HopMap/solo/` (pos.bin + hist/YYYY-MM-DD.bin, encrypted by a single-member MLS group, state persisted separately via `MlsEngines.soloEngine`) containing ALL of their locations, in solo mode as in group mode. The group's shared folder now receives ONLY the last location (`pos/<memberId>.bin`) — no more history in the public link. The trace ("My trace") is read only from the private folder + a **systematic local cache** (encrypted, purged according to retention): fast display, resilient to network outages (offline queue) and reboots (our own MLS blobs become unreadable again after state restoration). The app first opens on the map; Murena account creation goes through the isolated WebView (`/signup/` then Login Flow v2). | Real-world test (1 h in a car): history in the shared folder leaked to non-account holders and complicated the trace; a single private folder makes solo and group identical for viewing ONE'S OWN trace, and the local cache speeds up display and covers network failures. Zero-knowledge preserved (single-member MLS group, no plaintext data server-side). |
| 17 | 2026-11 | **Local-first storage, Murena as backup copy**: the app works fully without a Murena account — every position is always written to the encrypted local cache (PRIMARY store, never cleared); the trace view reads it without any account. Murena Workspace (when an account exists) is only a **backup copy**: on account creation, the existing local trace is copied to `HopMap/solo/` (`SoloSync.backupLocalTrace`, local cache kept). When a group is active, the latest position is pushed to the shared folder FIRST at every cycle (i.e. at the user-defined frequency) for near-real-time group display; the private folder is updated right after. | Local mode removes the account requirement for personal tracking; Murena stays a pure backup (copy, not move); ordering group-first keeps sharing near real-time without the solo re-seal delaying it. Local cache dedupes by timestamp. |
| 15 | 2026-02 | **Android MLS engine = mls-kmp** (`com.vitorpamplona.mls:mls`, pure Kotlin/KMP) rather than OpenMLS via UniFFI | OpenMLS is not distributed as a consumable Kotlin artifact (no published Maven coordinates) and no Rust/NDK toolchain is available to compile its UniFFI bindings. mls-kmp is a 100% Kotlin RFC 9420 implementation (stdlib + crypto-kmp), tested in interop with OpenMLS and ts-mls via the RFC 9420 test vectors — interop with the V2 web app (MLS-TS) is therefore guaranteed by the standard, not by the library. ADR 6 remains valid (full MLS from the MVP). |
| 16 | 2026-11 | **Sealed trace for the local webapp (`HopMap/solo/keystore.sealed`)**: the app publishes a copy of the plaintext trace (GeoJSON) encrypted with AES-256-GCM, key = PBKDF2-HMAC-SHA256(**Murena password**, salt, 600 000 iterations) — Nextcloud E2E model. The local webapp (separate repo [`vipemee/hopmap-viewer`](https://github.com/vipemee/hopmap-viewer), 127.0.0.1 only) unseals it in the browser with the same password. Automatically re-sealed at each location if "remember on this device" is checked (password stored encrypted at rest, Keystore), and offered **only once at login** (LoginFlowActivity / HomeActivity) so there is nothing to do manually. **Documented risk**: since the sealed blob is on the Murena server, an attacker who compromises that server can attempt an offline brute-force of the Murena password against this blob (same risk accepted by Nextcloud E2E) → strong password required. The WebDAV app password is not suitable (sent to the server in Basic auth). | Allows viewing one's trace on a PC as on the phone with only Murena authentication, without a dedicated server or manual key export. See the `hopmap-viewer` repo README (format) and ARCHITECTURE.md §7 (threats). |
| 18 | 2026-11 | **App-password scope: client-side confinement to `HopMap/`**. A Murena/Nextcloud app password is account-wide (no per-folder app password exists — server-side limitation), so HopMap enforces the boundary itself: `WebDavClient.guardPath` throws a `SecurityException` before any network call for any WebDAV/OCS path outside `/HopMap/` in the owner's tree, outside a mounted group share (`…/files/<login>/<groupId>`, resolved only from a server-verified `/HopMap/<groupId>` share), or outside the bare endpoint roots used for connectivity probing. All HopMap data lives under `HopMap/` only. | The user legitimately worries that "grant access to the Murena workspace" sounds like full account access. The grant is technically account-wide (Nextcloud limitation), but HopMap provably cannot read/write anything outside its own folder — defense in depth against bugs and misuse of the stored credential. Documented in ARCHITECTURE.md §3. |
| 19 | 2026-11 | **Group join = user share + e-mail correlation, no public link**: the admin adds a member by Murena login/e-mail → the entered text is resolved to an account uid via the server autocomplete (`/ocs/v2.php/core/autocomplete/get`), the group folder is shared to that account (OCS `shareType=0`, permissions 15) and only `sha256(uid)` is stored locally. The invitation link `hopmap://join#group=<groupId>` carries no credential; opening it shows an accept/decline dialog; on accept the member joins with their OWN app password on the mounted share and publishes `keypackages/<sha256(login)>.bin`. The admin approves only hashes matching a declared member; exclusion revokes the OCS share + MLS removal. Invitation e-mail is sent from the admin's device mail composer (pre-filled, HTML+text) because a server-generated link would be an https web link that cannot open the app. | Binds the joiner to a real Murena account server-side (the public link let anyone with the token forge a hash); joining requires an account, which members need anyway for folder access. See BACKEND-WEBDAV.md §3. |

**Consequences of ADR 14 on the previous ADRs (MVP):**

- ADR 3 (Node/TS server stack): becomes the **V2** target; the MVP has no server.

- ADR 5 (GitHub + official self-hosted instance): unchanged for the code; the "official instance" does not exist in the MVP (everyone uses their Murena account or a personal Nextcloud instance).

- ADR 8 (local accounts): **impossible without a server** → postponed to V2. MVP: creator = Murena account (Login Flow v2). Members also need a Murena account now (ADR 19: user share + e-mail-correlated join, no public link).

- ADR 9 (retention): no server-side purge → **cooperative purge on the clients** (WebDAV DELETE of the `hist/` that are too old), retention still per group, default 30 days.

- ADR 11 (UnifiedPush/ntfy push): **no push in the MVP** → WebDAV polling every 30–60 s in the foreground, AlarmManager alarm ~15 min in the background (setAndAllowWhileIdle), local geofencing. Push in V2 with the dedicated server.

- "Find my phone" web app (ADR 4, V2): Nextcloud sends no CORS on WebDAV → the V2 web app requires the dedicated server (CORS) or a personal proxy; MVP fallback = another member's Android app.

## Reused from ShareMyLoc (previous project, abandoned)

- Murena **Login Flow v2** in an isolated WebView (fresh cookie jar, HTTPS-only navigation,
  cookies cleared on exit) → app password → exchanged for a HopMap JWT.
- **Encrypted storage** of secrets: `EncryptedSharedPreferences` + `MasterKey` AES-256-GCM
  (Android Keystore).
- **Map**: MapLibre Native + `osm-style.json` (OSM mirrors `tile.openstreetmap.de`,
  `tileserver.memomaps.de`), markers + accuracy circle (48-sided polygon, shown if ≤ 1 km).
- **Google-free location**: standard `LocationManager`, never the `passive` provider, reuse of
  the last location if < 2 min, otherwise `requestSingleUpdate` network + GPS (15 s max).
- **network_security_config**: cleartext forbidden, only approved system CAs.
- Location exchange format: **GeoJSON RFC 7946** (Point `[lon, lat, alt?]`, properties
  `timestamp` ISO-8601 UTC, `accuracy_m`, `altitude_m`, `speed_mps`, `bearing_deg`, `provider`).

## Changes compared to ShareMyLoc

- WebDAV/Nextcloud (public OCS link) → **REST API + WebSocket of our own server** (the
  "Murena backend" mode remains documented as an option).
- Symmetric AES-256-GCM group key → **MLS** (message authentication + revocation by epoch).
- Java → **native Kotlin**.
- Manual sending → **foreground service + adaptive continuous sending**.
- No history → **server-side encrypted history**, per-group retention, automatic purge.
