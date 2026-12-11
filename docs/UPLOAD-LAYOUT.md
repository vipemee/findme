# Upload layout and upload schedule (shared contract, phone and viewer)

Status: SPEC v1, written by the phone agent (F9), 2026-12-11. Readers: the phone app and the
desktop viewer (hopmap-viewer). Anything marked MUST is part of the contract. Nothing here
changes how data is encrypted (MLS blobs in `hist/`, `pos.bin`; passphrase seal for the viewer
copy, see `PAIRING-V2.md`).

All paths are relative to the device folder `HopMap/solo/<memberId>/` on the Murena WebDAV
account (one folder per phone, so two phones never write the same file).

## 1. What leaves the phone (F9-3, in force from the first release containing it)

1. Only the FILTERED trace leaves the phone: points that passed the acceptance rule
   (`PositionAcceptance`, F2). Rejected, coarse (accuracy above the limit), provisional and
   non-GPS-while-moving fixes never leave the phone.
2. No uploaded file contains a `raw` key. The v2 sealed envelope becomes
   `{ "v": 2, "kind": "hopmap-trace", "exportedAt": "<ISO>", "filtered": [ ...GeoJSON... ] }`.
   Viewer MUST accept an envelope without `raw` (treat as `raw = []`). Today
   `src/decrypt.js` `traceSets()` throws "Unknown sealed content (no trace)" when `raw` is
   missing: this must be fixed in the viewer BEFORE the owner installs a phone build with F9-3.
   The viewer's "raw" view then shows "raw measurements stay on the phone" instead of data.
3. The raw trace stays in the phone database and in the opt-in diagnostic export only.

## 2. Upload schedule (F9-1)

- One upload scheduler on the phone, independent of the recording cycles. Slots are aligned on
  wall-clock multiples of the interval (default 5 minutes, setting 1 to 30 minutes).
- Each slot: (a) a cheap conditional CHECK (hook for the watch request, F6; today a no-op,
  no request); (b) an UPLOAD only if something is new: queued filtered points, or a position
  newer than the last published one, or a viewer-copy step due. Otherwise no request at all.
- Night mode (F9-6, setting, default OFF until the owner decides): after 60 minutes without
  movement the slot length becomes 15 minutes.
- Consequence for readers: the age of `pos.bin` can be up to one slot (plus Android Doze delay)
  even when the phone is alive and still. Absence of a new file does NOT mean the phone is
  dead (see F10 for the status the phone will announce).

## 3. History layout 2: small per-batch files (F9-2)

Today (layout 1): `hist/YYYY-MM-DD.bin`, one JSON file per UTC day, `{"v":1,"points":[<base64
MLS blob>, ...]}`, rewritten whole at each update (GET, add, PUT). Cost grows with the day
(over 1 MB for 900 points) and a GET error used to overwrite the day (A0-9).

Layout 2:

```
hist/<YYYY-MM-DD>/<HHMM>-<n>.bin
```

- `<YYYY-MM-DD>` is the UTC day of the UPLOAD time (not of the points: a batch may carry points
  of the previous day after an offline period; readers MUST use the point timestamps, never
  the path, to date points).
- `<HHMM>` is the UTC hour and minute of the upload, `<n>` a decimal counter starting at 0,
  per minute. Example: `hist/2026-12-11/0735-0.bin`.
- Content: exactly the layout 1 JSON, `{"v":1,"points":[<base64 MLS blob>, ...]}`, so one
  parser serves both. A batch holds the points queued since the previous successful upload
  (typically 0 to 100 points, a few KB to 140 KB; capped by the setting `fixed_upload_batch_max`).
- Atomic create: `PUT` with `If-None-Match: *`. On 412 (name taken: second device clock skew,
  retry after a crash) increment `<n>` and retry. A file is NEVER read back, modified or
  overwritten: no GET-modify-PUT, no `If-Match` loop. The day folder is created with MKCOL
  (405 = exists is fine); a PUT answering 409 means the folder is missing: MKCOL, retry once.
- A batch is removed from the phone queue only after a 2xx answer. If the answer is lost after
  the server stored the file, the next slot uploads the same points again under a new name;
  readers MUST therefore deduplicate by point timestamp (they already do: the trace is keyed
  by `properties.timestamp`).
- Retention (cooperative purge, as today): a day folder older than the retention setting is
  deleted with one `DELETE` on the folder; legacy day files are deleted individually.
- No compaction in v1 (it would rewrite). At most about 288 files per day, 8,640 per 30 days;
  listing is one PROPFIND depth 1 on `hist/` plus one per day folder that is needed.

### Reading (both layouts, MUST)

1. `PROPFIND hist/` depth 1. Entries are either legacy files `YYYY-MM-DD.bin` or day folders
   `YYYY-MM-DD/`. Ignore any other name.
2. Skip days older than the wanted window (by the day in the name). For each wanted day read
   the legacy file (if present) AND every `*.bin` in the day folder (PROPFIND depth 1).
3. Decrypt every blob, drop undecryptable ones, key the result by `properties.timestamp`
   (a point present twice keeps one copy). Sort by timestamp. A day can exist in both layouts
   (a phone switched layout in the middle of the day): the union is the answer.
4. A read error on a file is an error, not an empty file: never conclude "no data" from
   anything but a real 404 / empty listing (A0-9).

### Writer rules for layout 1 (the phone's old path, A0-9 fixed)

Only a real 404 on the GET means "no file yet" (then `If-None-Match: *`). Any other GET error
or an unparsable body aborts the append and keeps the points queued; the write is
`If-Match: <etag read>`; on 412 re-read and retry up to `hist_append_max_attempts`; never
overwrite a day file after a GET error.

### Rollout

The phone setting `hist_layout` (1 or 2) defaults to 1 until the viewer reads layout 2. Phones
write ONE layout at a time; readers always handle both.
Note: today the viewer does not download `hist/` at all (it reads `keystore.sealed.viewer` and
`pos.bin`); layout 2 matters to the phone's own readers (restore, second phone) and to a
future viewer. The viewer MUST NOT assume the file names beyond "ends with .bin".

## 4. Current position: `pos.bin` (F9-5)

- Always the latest DEFINITIVE position: the displayed current position that passed the
  acceptance rule. Never a provisional, coarse or rejected fix, never a point that thinning
  (F4-3) may still drop.
- Written with a plain `PUT` (one writer per device folder), only when its timestamp is newer
  than the last published one (no rewrite of an unchanged position).
- It carries no history. The history receives a point only when the point is FINAL; today no
  thinning exists, so every accepted point is final; since F4-3 (vehicle state only), the newest accepted
  point is held back from the stored trace and from the upload queue until the next one decides whether it
  stays (a corner, 25 m travelled, or 2 minutes elapsed); leaving the vehicle state releases it. The
  current position (`pos.bin`) is never held back. The legacy unpaced upload path (setting off) still
  publishes every accepted point immediately.

## 5. Viewer copy: base plus deltas (F9-4)

Today `keystore.sealed.viewer` (sealed envelope of the whole 30-day trace) is re-uploaded
whole every hour (about 3.8 MB for 3 days, with raw). New design, no raw, no hourly full
re-seal:

- BASE: `keystore.sealed.viewer`, same name and seal (passphrase from pairing), envelope
  `{ "v": 2, "kind": "hopmap-trace", "exportedAt": "<ISO>", "baseId": "<exportedAt as epoch ms>", "filtered": [...] }`.
  Re-sealed at most once per day (setting `viewer_base_interval_ms`, default 24 h) and at
  pairing. The `baseId` field is new and optional (viewers that do not know deltas ignore it
  and show the base: stale by up to one day).
- DELTA: `viewer-delta/<baseId>-<seq 6 digits>.sealed` (folder created with MKCOL), one per
  upload slot that has new filtered points (at most one per `viewer_delta_min_interval_ms`,
  default 15 minutes, because each file costs one 600,000-iteration key derivation), created with `If-None-Match: *`, never
  rewritten. Sealed with the same passphrase. Envelope
  `{ "v": 3, "kind": "hopmap-trace-delta", "baseId": "<id>", "seq": n, "exportedAt": "<ISO>", "filtered": [new points since the previous delta] }`.
  `seq` starts at 0 for each base. Size: only the new points (a few KB).
- When a new base is written, the phone deletes the deltas of older bases afterwards
  (best effort). The viewer ignores any delta whose `baseId` differs from the base it read.
- Viewer algorithm (MUST when `viewer-delta/` exists): read the base; list `viewer-delta/`;
  for the files named with the base's `baseId`, download only the ones not yet cached (names
  are unique and immutable, so a name is a cache key), decrypt, merge `filtered` by
  `properties.timestamp`. `seq` gaps are tolerated (a delta that failed is retried by the
  phone under the next number, with the same points).
- Phone setting `viewer_delta_enabled`, default OFF until the viewer supports it. While OFF:
  the whole base is re-sealed at the old interval (`viewer_reseal_interval_ms`, 1 h), without
  raw, and no delta is written.
- `unpair` and "delete all my trace" delete the base, the `viewer-delta/` folder and `hist/`.

## 6. Counters (F9-7, phone only)

The phone's hourly usage line gains uploads per day and bytes by kind: position (`pos.bin`),
history (`hist/`), viewer copy (base and deltas), check (conditional request). No viewer
action needed.

## 7. What the viewer agent must do (summary)

1. Accept a sealed envelope without `raw` (REQUIRED, blocking: see section 1).
2. Optional now, needed before the phone default changes: read base plus deltas (section 5).
3. Optional: read `hist/` in both layouts (section 3) if it ever downloads history.
4. Do not infer "phone dead" from an old `pos.bin`: the phone uploads at most every slot
   (default 5 minutes, 15 minutes at night) and not at all while nothing is new.
