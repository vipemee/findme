---
name: hopmap-principles
description: HopMap product constraints checklist (E2E, privacy, transparency, no Google services, F-Droid, /e/OS, solo local/Murena + group modes). Use before designing a feature, adding a dependency, touching location/crypto/sync/logging code, or reviewing a change in the HopMap Android app.
---

# HopMap principles

HopMap is an open-source Android app for **end-to-end encrypted location sharing** (MLS groups) that also works in **solo mode**, either purely **local** or bound to a **Murena** (Nextcloud/WebDAV) account. The server is untrusted: it only ever stores ciphertext.

Reference backlog: `FINDME_WORKPLAN.md` (repo root). Project conventions: `AGENTS.md`.

## Checklist for every change

### No Google, runs everywhere
- No GMS, Firebase, Play Services, ML Kit, Play Integrity, FCM, Google Maps SDK. Target: any Android phone **and /e/OS / de-googled phones**.
- Location: AOSP `LocationManager` (GPS / network / passive / fused provider only if present via `LocationManager`). Motion: raw sensors (accelerometer, step counter, significant motion), not Activity Recognition.
- Known debt: `play-services-location` in `android/app/build.gradle.kts` — to be removed (work plan A2 / Sprint 4). Don't add new GMS usage; prefer code paths that work without it.
- Push/wake-ups: alarms, foreground service, WorkManager/JobScheduler, or self-hostable UnifiedPush/ntfy — never FCM.

### F-Droid compliant
- Every dependency must be FOSS with a compatible license and buildable from source; no binary blobs, no proprietary SDKs, no trackers/analytics/crash reporters.
- No non-free network services required. Any network service must be user-chosen (Murena/Nextcloud, self-hosted).
- Anything that would be an F-Droid anti-feature (NonFreeNet, Tracking, NonFreeDep…) must be avoided or explicitly flagged to the user.
- Keep the build reproducible (pinned versions, no dynamic `+` versions, no download-at-build-time of opaque artifacts).

### Confidentiality
- Location data leaves the device **only E2E encrypted**. Solo-local mode must work fully offline.
- Minimise metadata the server can see (file names, sizes, timing, member ids) — see work plan A1-12.
- Never log personal data: logins, uids, tokens, URLs with secrets, QR contents, coordinates. Logs stay in private storage; export only on explicit user action.
- Secrets in Keystore-backed storage; no plaintext location at rest outside app-private encrypted storage.
- Least permissions; explain each permission in-app; data deletion must really delete (incl. server-side leftovers).

### Transparency
- Open source, honest docs: never claim a security property the code doesn't provide (update docs/ADRs when behaviour changes).
- User sees and controls what is shared, with whom, and for how long.
- Security-relevant UX (fingerprints, safety numbers, key changes) is shown, not hidden.

### Project rules (from AGENTS.md)
- Reference values (thresholds, timeouts, intervals, caps) are user-editable settings, never hardcoded constants.
- English for UI strings, comments, docs. Bump `-devN` on each code change, build, install on the dev phone.
