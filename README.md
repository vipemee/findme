# FindMe

Group location sharing, **end-to-end encrypted**, open source (AGPLv3), **with no Google services**.

FindMe lets a group of people (family, friends, team) share their location live and view a **travel
history**, with end-to-end encryption: the server can never read the locations ("zero-knowledge"
architecture). A **web app** (V2) will make it possible to find a lost phone from any browser.

## Principles

- **Privacy**: end-to-end encryption (MLS, RFC 9420); the server only stores and relays encrypted
  blobs. No data is sold, no trackers, no analytics SDK.
- **No Google**: no Google Play Services, no FCM (push via UnifiedPush/ntfy), no Google Maps
  (MapLibre + OpenStreetMap tiles), location via the standard Android API.
- **Transparency**: 100% open source code (AGPLv3), self-hostable server, open formats
  (GeoJSON RFC 7946, GPX export).
- **Sovereignty**: login possible with a **Murena account** (Login Flow v2, no password entered in
  the app), or with a local account on any self-hosted instance.

> FindMe is an independent project, not affiliated with Murena. "Murena" is used only to designate
> the optional identity provider.

## Project status

- **MVP (in progress)**: Android app, **Murena Workspace backend** (no server to host, ADR 14) —
  creator signed in with a Murena account (Login Flow v2), members invited by link/QR **without an
  account**, MLS-encrypted groups, live location sharing, 30-day history by default, MapLibre/OSM map.
- **V2**: dedicated self-hosted server (bootstrap code in `server/` + `docker/`) bringing real-time
  WebSocket, UnifiedPush/ntfy push, server-side purge, local accounts, CORS — and therefore the
  **"find my phone" web app**, selective visibility, GPX export, passkeys.
- **V3**: advanced multi-device, watches/wearables, offline mode, integrations.

## Architecture

Monorepo:

```
FindMe/
├── android/   Native Kotlin Android client (org.findme.app) — core of the MVP
├── docs/      Architecture, Murena WebDAV backend, decisions (ADR)
├── server/    Dedicated Node+TS+PostgreSQL server (zero-knowledge relay) — V2 option
├── web/       TypeScript web app "find my phone" — V2 (requires the dedicated server, CORS)
└── docker/    Dedicated server deployment (Docker Compose: PostgreSQL + ntfy + server) — V2
```

The local **viewer** (webapp on 127.0.0.1 + Electron desktop app with release builds) lives in the
separate repository [`vipemee/findme-viewer`](https://github.com/vipemee/findme-viewer).

**MVP: no server to host.** Storage/relay is handled by Murena Workspace (Nextcloud)
via WebDAV and editable public links; all content is end-to-end encrypted (MLS), Murena only
sees encrypted blobs. See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and
[docs/BACKEND-WEBDAV.md](docs/BACKEND-WEBDAV.md), and [docs/DECISIONS.md](docs/DECISIONS.md) for the
decisions made (ADR 14: Murena backend for the MVP).

## 📦 Beta version (Android) — installable now via Obtainium

A **beta version** of the Android app is available for direct download. It is published as a
**pre-release** on the
[Releases](https://github.com/vipemee/findme/releases) page of this repository (e.g. `v0.1.0-beta1`).

⚠️ This is a **beta**: preferably install it on a test device, and wait for the stable version
before any critical use.

### Step-by-step installation (recommended method: Obtainium)

**Obtainium** is a small open source application that watches for new releases published here and
offers them to you with one tap.

1. **Install Obtainium** on the Android phone:
   - either from **F-Droid** (search for "Obtainium"), F-Droid being a catalog of open source
     applications (itself to be installed from [f-droid.org](https://f-droid.org));
   - or by downloading the Obtainium APK from the
     [github.com/ImranR98/Obtainium/releases](https://github.com/ImranR98/Obtainium/releases)
     page (take the latest `.apk` file), then opening it from the phone's file manager.
2. **Allow installation**: Android asks for the "Install unknown apps" permission for the
   application used (F-Droid, the browser, or the file manager). Open **Settings → Apps → Special
   app access → Install unknown apps**, then allow the relevant source.
3. **Open Obtainium** → tap **"Add app"** (the `+` button) → choose the **"GitHub"** source →
   enter **`vipemee/findme`** → confirm.
4. Obtainium automatically detects the project's releases → select the most recent
   **pre-release** (e.g. `v0.1.0-beta1`) that contains a `findme-...apk` file → tap **Install**.
5. Once installation is complete, open **FindMe** from the app launcher.
6. **Updates**: Obtainium regularly checks for new pre-releases; a notification appears when a
   new beta is available → **Update**.

### Alternative without Obtainium (manual download)

1. On the phone, open in the browser:
   [github.com/vipemee/findme/releases](https://github.com/vipemee/findme/releases)
2. Expand the desired pre-release (e.g. `v0.1.0-beta1`) and tap the
   **`findme-0.1.0-beta1.apk`** file to download it.
3. Open the downloaded file (notification or file manager) → allow installation from the browser
   if asked → **Install**.
4. For a later beta: download the new APK again and install it over the existing one (the
   signature being identical, the update is kept; otherwise Android will refuse and you will have
   to uninstall the old version first).

> The beta release process (build, tag, pre-release, APK) is documented in
> [docs/RELEASE-BETA.md](docs/RELEASE-BETA.md).

## Usage (MVP)

1. The group creator signs in with their **Murena account** in the Android app (Login Flow v2:
   no password entered in the app) and creates the group → the app creates the WebDAV folder and
   the editable public share.
2. Members receive an **invitation link/QR** (`findme://join#...`) and join **without an account**.
3. Everyone shares their location continuously (MLS-encrypted); 30-day history by default;
   MapLibre/OSM map.

## Development

- Android (MVP): open `android/` in Android Studio (minSdk 24, targetSdk 34).
- Dedicated server (V2): `cd server && npm install && npx prisma migrate dev && npm run dev`;
  deployment: `cd docker && cp .env.example .env && docker compose up -d --build` (behind a TLS
  reverse proxy in production — FindMe requires HTTPS).
- Web (V2): `cd web && npm install && npm run dev`
- Viewer (local webapp / Electron desktop app): separate repo [`vipemee/findme-viewer`](https://github.com/vipemee/findme-viewer) — `npm start` (web), `npm run electron` (desktop), `npm run dist` (release builds).

## License

[AGPLv3](LICENSE) — server, web app and Android client. See also
[CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md).
