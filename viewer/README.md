# FindMe Viewer

**Local and open source** viewer for the FindMe trace and current location,
from the local mirror of the Murena Workspace folder (`C:\share-murena\FindMe`).

- Server: pure Node.js, no dependencies, listens on `127.0.0.1` only.
- Map: [Leaflet](https://leafletjs.com) + [OpenStreetMap](https://www.openstreetmap.org) tiles (the only external requests).
- Decryption: 100% in the browser (WebCrypto: PBKDF2 + AES-256-GCM) — no data ever leaves the machine.
- License: AGPL-3.0-only.

## Run

```bash
cd viewer
npm install        # dependencies: leaflet, ts-mls (+ noble/hpke)
npm run build      # browser bundle (public/bundle.js)
npm start          # http://127.0.0.1:8787
```

Options: `FINDME_DATA_DIR=/path/to/FindMe FINDME_PORT=8080 npm start`
(default `C:\share-murena\FindMe`, port `8787`).

## Usage

1. Open http://127.0.0.1:8787 — the folder tree appears (`solo/` folders and groups, number of points per `hist/` file).
2. Click a folder (`solo` or a group id) to display it on the map.
3. Enter the **passphrase** chosen in the Android app, then "Unlock":
   `keystore.sealed` is decrypted in the browser → the trace (polyline) and the
   current location (marker + accuracy circle) are displayed.
   (`pos/` and `hist/` remain MLS-encrypted server-side — the webapp reads the sealed trace.)
4. Keyless alternative: import a plaintext `.geojson` file via the left panel.

## Sealed key format (`keystore.sealed`)

Produced by the Android app (Settings → "Export sealed key"): the **plaintext trace**
(GeoJSON envelope) encrypted with the user's passphrase — **never** the WebDAV password,
which transits through the server:

```
"FNDMKEY1" (8 bytes) || salt (16) || iv (12) || ciphertext AES-256-GCM
key = PBKDF2-HMAC-SHA256(phrase, salt, 600,000 iterations, 32 bytes)
plain = JSON { v: 1, kind: "findme-trace", exportedAt: "…", features: [Feature, …] }
```

See `test/seal-format.test.js` (verified round-trip) and `src/decrypt.js`.

**Risk (ADR 16, see `docs/ARCHITECTURE.md` §7)**: the sealed blob being hosted on the Murena
server, an attacker compromising that server can attempt an offline brute-force of the Murena
password against this file — the same risk as Nextcloud E2E encryption. Use a strong password.

## Tests

```bash
node test/scan.test.js        # scan of the data folder
node test/seal-format.test.js # sealed key format
node test/http.test.js        # HTTP API (with npm start running)
```

## Known limitations

- Without `keystore.sealed`, only folder metadata is visible (the `pos/`/`hist/` blobs remain
  MLS-encrypted, undecryptable without the phone's keys).
- The sealed trace is a **dated export**: run "Export sealed key" again in the app
  to publish more recent locations.
