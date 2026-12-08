# FindMe → HopMap: what the viewer must change

The Android app was renamed on 2026-12-07 (beta26-dev10). It is a NEW app (new application id), installed
next to the old one; it does not read the old app's data and there is no server-side migration
(old data is encrypted with keys that only live inside the old app).

| Item | Before | After |
|---|---|---|
| App id / package | `org.findme.app` | `io.github.vipemee.hopmap` |
| Display name / folder on WebDAV | `FindMe/` (`FindMe/solo/<deviceId>/`, `FindMe/pairing/`, `FindMe/<groupId>/`) | `HopMap/` (same layout under it) |
| Invite link scheme | `findme://join#…` | `hopmap://join#…` |
| Pairing QR scheme | `findme-pair://<id>` (v1) | `hopmap-pair:v2?…` (see `PAIRING-V2.md`; v1 is dropped) |
| Sealed trace envelope `kind` | `findme-trace` | `hopmap-trace` (keep accepting the old value when opening an old file) |
| HKDF / hash labels in pairing v2 | `FindMe-pair-v2…` | `HopMap-pair-v2…` (exact strings in `PAIRING-V2.md`) |
| Log file / exports | `findme.log`, `findme-backup-*.json` | `hopmap.log`, `hopmap-backup-*.json` |
| Repos | `vipemee/findme`, `vipemee/findme-viewer` | `vipemee/hopmap`, `vipemee/hopmap-viewer` (GitHub redirects the old URLs) |

Viewer checklist:
- [x] Read/write under `HopMap/` instead of `FindMe/` (solo folder discovery, pairing folder, group folders).
- [x] Accept `kind: "hopmap-trace"` (and still `findme-trace` for files written by the old app).
- [x] Implement pairing v2 (`PAIRING-V2.md`) with the `HopMap-pair-v2` labels; remove `phone-pub.json` and the 6-digit code.
- [x] Rename the Electron `appId`, window title, README and release assets. (viewer 47aa047; the GitHub repo rename to `vipemee/hopmap-viewer` is still to do by the user)
- [ ] Re-pair after the phone switches to the new app: the old `keystore.sealed.viewer` was sealed by the old app. (user action, after installing the new viewer build)
