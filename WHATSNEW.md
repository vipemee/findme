# FindMe — What's new

Per-release novelties, by category. Newest first. (Markdown mirror of `WHATSNEW.html`)

## Unreleased (0.1.0-beta29-dev16)

### F4 (branch f11-f4): trace weight

- **"My trace" opens in seconds instead of minutes (F4-1).** Measured on the dev phone with 30 days of SYNTHETIC data (24,180 filtered points, in a separate benchmark store): reading the trace took 246 s (of which 237 s were decryption: every row used the Android Keystore, about 10 ms per row on this phone) plus 7.5 s of JSON parsing. Now: the rows are encrypted with a random data key that is kept wrapped by the same Keystore key (the confidentiality at rest is unchanged: the data key is only in memory while the app runs), the rows are read as text and only the position, accuracy and time are scanned (no full JSON parse), decrypted on several cores. Same 24,180 points: 1.06 s to read plus 0.70 s for the geometry on a cold start (0.78 + 0.36 s warm). The map drawing time is logged on each opening (`trace screen: ... map idle after N ms`). Existing rows are re-encrypted in the background, in small checked batches, the first time the new version runs (verified on the dev phone: 237 rows converted, same counts).
- **Also fixed on the way:** every recorded point did a full scan of the trace to remove a duplicate timestamp (the comparison hid the index); and the purge of the oldest day decrypted every row of that day at each append (about 9 s per point with the old encryption once the trace is 30 days long): it now runs at most every 6 hours per trace.
- **Simplified line when zoomed out (F4-2).** The trace screen draws a Douglas-Peucker line (tolerance 10 m, at most 4000 points; the tolerance grows to fit) and switches to the detail line (the newest 8000 points) from zoom 14; the heat segments are computed on the simplified points. 24,180 points give a line of 3280 points. Settings (Advanced): tolerance, point cap, detail zoom, detail cap.
- **Fewer points stored in a vehicle (F4-3).** In vehicle state a point is stored when the path turns by more than 20 degrees, after 25 m, or after 2 minutes; the newest point is held back until the next one decides (so the history, the stored trace and the upload queue only get final points, F9-5), and the current position is always the latest fix. Leaving the vehicle state releases the held-back point. The log counter line gets `vehicle_points_thinned`. The legacy unpaced upload path (setting off) still sends every point.
- **Raw trace kept 7 days, no coarse fixes (F4-4).** The raw trace is purged after 7 days (setting; 0 = like the trace retention) and measurements with an accuracy above 100 m (setting; 0 = store all) are counted (`raw_coarse_not_stored` in the hourly counters) instead of stored. On the owner export, 1008 of the 4764 raw rows (21 percent) were coarse.
- **Lighter diagnostic export (F4-5).** Filtered trace simplified by default (10 m; the points around a pause longer than 10 minutes, points with `gap_movement` and events are always kept), raw trace is a separate opt-in box, and both boxes show a size estimate. Coordinates are rounded to 6 decimals (0.1 m), accuracy to 0.1 m, no indentation inside the trace arrays (one compact feature per line). THE KEYS AND THE STRUCTURE ARE UNCHANGED (`traceFiltered` and `traceRaw` are arrays of GeoJSON features with the same properties), so the desktop viewer and the replay tests read the file as before; the new top-level block `traceFormat` says whether the filtered trace was simplified and whether raw is included. On the owner 3-day export (old file 3.83 MB): head with log 0.27 MB, plus simplified filtered trace (874 of 2708 points) 0.54 MB, plus raw 1.88 MB.
- **New Advanced settings (all with Reset):** vehicle trace thinning (distance, turn angle, shortest segment, longest hold), trace screen (tolerance, point cap, detail zoom, detail cap), raw retention days, raw accuracy limit, export tolerance and pause length.
- **Debug builds only:** a benchmark helper (`src/debug`, not in release builds) fills a separate synthetic store and can switch the trace screen to it.

### F11 (branch f11-f4)

- **Motion detection uses the speed between successive good fixes (F11-1, F11-2).** The phone keeps a short persisted window (6 by default) of the last good GPS fixes (real GPS, accuracy below 30 m, accepted by the F2 rule: a rejected or network fix never enters, so the filter and the movement state cannot feed each other). The speed implied between them (median of consecutive pairs, and the speed over the whole window) is upgrade evidence when the GPS gives no fresh speed (a network fix, a tunnel) and a cross-check when it does: a displacement that stays inside the accuracy circles is jitter and counts as zero, so a still phone with the accelerometer twitching no longer drifts to "walking", and a walking-speed reading that the fixes do not confirm is ignored. The hysteresis (fast up, slow down) and the 15-minute vehicle hold are unchanged.
- **A gap is classified from its average speed (F11-3).** After more than 2 minutes without a good fix, the average speed between the last good fix before and the first good fix after the gap decides: at vehicle level the state becomes vehicle immediately (no extra confirmation: the ride is already sustained), and the point after the gap carries an optional property `gap_movement` (`vehicle` or `walking`) in the filtered and the raw trace. The average is never used to lower a state. Gaps longer than 3 hours are not classified.
- **Settings (Advanced, all with Reset):** good-fix accuracy (30 m), window size (6, 0 = off), gap threshold (120 s), longest classified gap (180 min), pairs needed (3).
- **Replay on the owner export of Dec 9 to 11 (counts only):** 3806 raw points with a position; the Dec 10 train gap (filtered points 773 to 776, raw index 1380 to 1390) is a 15-minute gap at 17.8 m/s average: the state goes walking to vehicle at the first good fix after it (raw index 1387, filtered 775). A second vehicle-level gap of 4 minutes is found (11.9 m/s) and the state was already vehicle. State changes over the 3 days: 32 without the evidence, 33 with it (the replay proxies the accelerometer with the state recorded at the time, so it cannot show the still-phone benefit; that case is covered by the synthetic tests).

### F9 + F3 (branch f9-f3)

- **Uploads are separate from recording and run on a schedule (F9-1).** The phone records as before but contacts Murena once per slot (default 5 minutes, setting 1 to 30), and only when something is new (queued filtered points, a newer position, a desktop-copy step due); an unchanged position is no longer re-uploaded. The slot also carries a no-op hook for the future watch-request check (F6). A group in vehicle state uses a shorter slot (default 60 s, setting). The retention purge runs every 6 hours instead of at every upload. Night mode (after 60 minutes still, slots of 15 minutes) exists as a setting, OFF by default, pending the owner decision. Turning the schedule off restores the old per-recording upload.
- **Only the filtered trace leaves the phone (F9-3).** The desktop-app copy (`keystore.sealed.viewer`) and the account backup no longer contain the raw trace; rejected, provisional and coarse points are also filtered out of every upload, with a unit test. NOTE for the desktop app: it must accept an envelope without `raw` (see docs/UPLOAD-LAYOUT.md section 1).
- **Small per-batch history files, behind a setting (F9-2).** Setting `hist_layout` (Advanced, default 1 = legacy one file per day). Layout 2 writes `hist/<day>/<HHMM>-<n>.bin`, one small create-only file per upload, never read back or rewritten. The phone reads both layouts and the retention purge handles both. Default stays 1 until the desktop app reads layout 2.
- **Desktop copy as a daily base plus small updates, behind a setting (F9-4).** Switch "Desktop app copy as one daily file plus small updates" (default OFF). When on: the whole copy is re-sealed once a day, and new points go out as small `viewer-delta/` files at most every 15 minutes. When off: the whole copy is re-sealed hourly as before (without raw).
- **History upload can no longer lose a day (A0-9, tested).** Only a real 404 means "no file yet"; any other read error or unreadable body aborts and keeps the points queued; writes are conditional (If-Match / If-None-Match). Covered by tests against an in-memory WebDAV.
- **Upload counters (F9-7).** The log gets a daily line (uploads and bytes by kind: position, history, viewer copy, other; slots that uploaded; checks) and the export a matching `uploadsToday` block.
- **Less GPS in a vehicle (F3-2).** The continuous GPS request in vehicle state is relaxed from 5 s to 10 s while speed (within 1.5 m/s) and heading (within 10 degrees) have been steady for 6 fixes, and is closed after 60 seconds without movement (it re-opens when a regular cycle sees movement). Every fix still passes the F2 acceptance rule. Settings in Advanced (on/off, steady interval, stop delay, speed and heading bands).
- **Fewer exact alarms (F3-3).** The exact alarm (`setAlarmClock`, alarm icon) is now armed only while walking or in a vehicle; when the phone is stopped only the inexact while-idle alarm is used. The old code skipped the while-idle alarm on phones without the exact-alarm permission by mistake (that alarm does not need it).
- **One probe fewer per upload (F3):** the check that the solo folder's `config.bin` still exists (a GET at every upload, map refresh and heartbeat) now runs at most every 6 hours per process (setting).
- **Spec for the new upload layout** in `docs/UPLOAD-LAYOUT.md` (small per-batch history files, base plus delta desktop copy, pos.bin rule), shared with the desktop viewer.

### Fixes

- **Murena sign-in page fits the window width.** The Murena login page is laid out about 6 percent wider than the window, so two texts were cut at the right edge; the sign-in window now forces the page boxes to fit and wraps long button text.
- **No more false positions in the trace (F2).** One acceptance rule now decides what is displayed, stored in the trace and uploaded: network/fused fixes are refused while walking or in a vehicle and for 10 minutes after a GPS fix; a network fix repeating the same place for more than 2 minutes is dropped as a stale cache; duplicates (same place within 2 s) are dropped; impossible jumps (over 40 m/s, or over 10 m/s for a non-GPS fix) are dropped. Refused fixes stay in the raw trace only, with a `rejected` reason. All thresholds are in the Advanced settings.
- **Trace points are shown in time order (F2-5)**, even when GPS fixes were saved late.
- **A train no longer drops to "walking" when GPS is lost (F2-4):** the vehicle state is kept for 15 minutes (setting) after the last vehicle-speed fix.
- **No coarse position during a refresh (F8).** The map keeps the last definitive position, shows "Refreshing..." in the title bar and moves once, to the accepted fix. Coarse circles and the system's raw last-known fix are never drawn; if no acceptable fix arrives a message gives the last known time. Coarse or rejected fixes are never uploaded.
- **The diagnostic log can no longer be flooded by one huge line (F1-1).** Every log line is capped (400 characters by default, then "[+N chars]"); exception messages that embed a whole payload (a JSON parse error on a downloaded file wrote a 199 KB line) are shortened to the exception class and 120 characters.
- **The log export holds the last 3000 lines (F1-2)** across the rotated and the current log, instead of the last 200,000 characters.- **"Unpair" confirmation now mentions Murena Versions too**, not only the Trash, and says how to remove both.
- **Murena sign-in window (F7).** The header can no longer be drawn over the Murena page: the layout is now an XML layout that respects the status bar, navigation bar, camera cutout and keyboard; long texts wrap instead of being cut. The "Open in browser" button is removed (the external browser breaks the sign-in with "state token does not match"). "Cancel" is at the top left, and Back does the same. The "Page from: <host>" line stays.
- **"Unpair" confirmation now mentions Murena Versions too**, not only the Trash, and says how to remove both.

### Improvements

- **Hourly usage counters (F1-3)** in the diagnostic log and in the export: location cycles (continuous / borrowed / fresh), GNSS-on minutes, alarm wake-ups, HTTP requests by kind with bytes, minutes per movement state. In memory, written once an hour by the first event after the hour: no timer, no extra wake-up. Used to measure where the battery goes (commands in WORKPLAN.md, F1-4).- **Release workflow prints the APK signing certificate fingerprint** (apksigner), so the signing key can be checked in the Actions log.
- **Release workflow prints the APK signing certificate fingerprint** (apksigner), so the signing key can be checked in the Actions log.

## 0.1.0-beta26 (vs 0.1.0-beta25)

### Fixes

- **"App not responding" (ANR) largely eliminated.** All EncryptedSharedPreferences/Keystore access moved off the main thread and the prefs instance is now cached (one Keystore access per process); the map style loads on a background thread; the 13 MB MapLibre native library is preloaded on a background thread and map creation deferred until after the first frame; the APK is arm64-only (58 MB → 16 MB) so cold starts are fast (+440 ms measured).
- **Pairing fixed end-to-end.** QR-only pairing (`findme-pair://<id>?code=…`), scanner pinned to portrait, pairing file polled for up to 20 s, X25519 keys in raw wire format, PBKDF2 over raw bytes matching the viewer's WebCrypto.

### Improvements

- **Release pipeline builds release APKs.** Tag-triggered GitHub pre-releases now ship the minified arm64-only release APK (signed with the pinned debug key via `DEBUG_KEYSTORE_B64`), signature-compatible with local installs.

## 0.1.0-beta25 (vs 0.1.0-beta24)

### Fixes

- **Remaining main-thread disk reads on app open removed.** The MapLibre style (`osm-style.json`) was read from the APK on the main thread inside `getMapAsync` (StrictMode `ZipFile` DiskReadViolations, ANR contribution) — it is now loaded on a background thread.

## 0.1.0-beta24 (vs 0.1.0-beta23)

### Improvements

- **"Enable the PC webapp?" dialog removed.** The one-time prompt asking for the Murena password on sign-in/app open (and all the logic behind it: remembered-passphrase auto re-seal, sealed-key storage) is gone — desktop access now goes through the pairing flow only (`keystore.sealed.viewer`).

## 0.1.0-beta23 (vs 0.1.0-beta22)

### Fixes

- **Remaining ANRs ("App not responding") — root cause removed.** `SecureStore.prefs()` rebuilt the Android Keystore master key and the `EncryptedSharedPreferences` object on *every* call (Keystore disk I/O each time — visible as StrictMode violations even after beta20). The prefs instance is now created once and cached, so only the very first access (warmed on a background thread at startup) pays the Keystore cost.

## 0.1.0-beta22 (vs 0.1.0-beta21)

### Fixes

- **Crash on Android 16 when granting location permission — fixed.** The sync fallback alarm (`setAndAllowWhileIdle`, an *exact* alarm) threw `SecurityException: needs SCHEDULE_EXACT_ALARM/USE_EXACT_ALARM`; called unguarded from the foreground-service loop, it killed the app. The fallback is now skipped unless `canScheduleExactAlarms()` is true, and `SyncScheduler.enqueue` can no longer throw to its callers.
- **Crash-log export now includes the crash itself.** The log queue is flushed before `findme-crash-*.log` is copied to `Download/`, so the `Crash:` stack trace line is no longer lost to the async writer race.

## 0.1.0-beta21 (vs 0.1.0-beta20)

### New features

- **Crash log auto-export.** On any uncaught crash, `findme.log` is now also copied to the public `Download/` folder as `findme-crash-<timestamp>.log` (MediaStore), so the log can be recovered over MTP **without developer mode or adb**.

## 0.1.0-beta20 (vs 0.1.0-beta19)

### Fixes

- **"App not responding" (ANR) when granting the location permission — root cause removed.** The diagnostic log showed bursts of main-thread Android Keystore disk I/O (EncryptedSharedPreferences via `SecureStore`) at startup and in the permission callback. All `SecureStore` access in the map screen and app entry point now runs on background threads (MLS engine restore, sharing flag, event log, sync alarm, status-icon account/session reads); the in-memory sharing flag replaces the on-main disk read in `toggleSharing()`.

## 0.1.0-beta19 (vs 0.1.0-beta18)

### Fixes

- **Crash diagnostics when granting the location permission.** A global uncaught-exception handler now writes the full stack trace of any crash (any thread) to `findme.log` before the process dies, and every step of the location-permission callback (grant, background-location request, sharing flag, foreground service start, sync alarm) is logged and individually guarded — a failing step can no longer kill the app silently. Send `findme.log` if a crash still occurs.

## 0.1.0-beta18 (vs 0.1.0-beta17)

### Improvements

- **Automated release pipeline.** Pushing a `v*` tag now triggers a GitHub Actions workflow that builds the APK and creates a pre-release named after the tag, with `WHATSNEW.md` as the description and the APK attached.
- **`WHATSNEW.md`** added (markdown mirror of WHATSNEW.html) so release descriptions render on GitHub.

## 0.1.0-beta17 (vs 0.1.0-beta16)

### Fixes

- **ANR / lag root cause removed.** StrictMode logging (debug builds) showed ~10 main-thread disk violations on *every* alarm cycle: the alarm and boot receivers did EncryptedSharedPreferences I/O (alarm rescheduling, event logging) directly on the UI thread. Receivers now go async first and do all disk work on a background thread; the StrictMode log now also records stack traces.
- **69-minute recording gap fixed.** A `setAlarmClock` alarm was scheduled but never delivered during deep sleep on /e/OS. A `setAndAllowWhileIdle` fallback alarm is now set alongside (separate PendingIntent), and duplicate deliveries are deduped — no more silent hours.

## 0.1.0-beta16 (vs 0.1.0-beta15)

### Improvements

- **Step counting feeds movement detection (free).** The hardware step counter (non-wakeup, counted in the sensor hub) is read at each existing cycle — zero extra battery. The per-cycle step delta is stored on every trace point (`steps`) and, when no fresh GPS speed exists (indoors, coarse fixes), steps > 0 is walking evidence (and 0 steps in a car corroborates "not walking").
- **Heading arrow under the pin.** When a fix carries a bearing, a small arrow is drawn under the pin pointing in the direction of movement.

### New features

- **Desktop↔phone pairing (app side).** Settings → "Pair a desktop app…" with the 6-digit code shown by the PC viewer: the phone fetches the pairing file from its Murena WebDAV folder, derives the shared key (X25519 + PBKDF2 with the code), decrypts a fresh passphrase and publishes the trace re-sealed for the viewer (`keystore.sealed.viewer`) — the phone's original sealed trace and passphrase never leave the phone. The phone's identity fingerprint is shown to compare with the viewer (safety number). Pairing files are one-time, expiring (TTL) and deleted after use; the code is never sent in clear or logged.

## 0.1.0-beta15 (vs 0.1.0-beta14)

### Fixes

- **Recording gaps after an ANR no longer happen.** The next wake-up alarm is now rescheduled *before* any disk/Keystore work in the alarm and boot receivers, so a process killed by "FindMe ne répond pas" still leaves the next alarm scheduled instead of going silent for 20–30 min until the app is reopened.
- **"Stopped" is now detected when the phone is still but held.** A fresh GPS speed below the walking threshold is authoritative (candidate STOPPED) even if the accelerometer reports micro-vibrations; the accelerometer is only used when no fresh speed exists. Previously a still phone with speed=0 could stay classified "walking" for 20+ min because hand micro-motions kept the accelerometer flag on.
- **Diagnostic log no longer erases its own evidence.** findme.log now rotates to findme.log.old at the size cap (a setting, default 2 MB) instead of being deleted — the log now keeps the history around an ANR instead of only the last few minutes.

### Improvements

- **ANR culprit logging (debug builds).** StrictMode detectAll with violations written to findme.log/logcat, so a recurring "not responding" dialog leaves its cause in the diagnostic log.
- **Significant-motion storm debounced.** The one-shot motion sensor can fire dozens of times per minute; motion-triggered cycles are now debounced (min delay between cycles, a setting, default 60 s) instead of each triggering a full GPS + network publish.
- **Recording-gap events.** When a cycle finds the last point older than 2× the expected interval, a `recording_gap` event is logged with the gap length — visible in backups even after log rotation.
- **Kept (reused) points show the latest motion type**, not the stale one from when the point was first recorded.
- **Quieter recording notification** — silent, non-ongoing, minimal priority: it appears when recording is (re)activated and can be dismissed.
- **No more "fixing…" label** — a provisional (coarse) fix is displayed like a normal point (icon + datetime + accuracy) with a larger circle while it refines.

## 0.1.0-beta14 (vs 0.1.0-beta13)

### Fixes

- **No more "FindMe ne répond pas" (ANR) dialog.** The UI thread could be blocked for seconds: location callbacks now run on a dedicated background thread instead of the main looper, the last-known-position lookup no longer blocks the UI thread, and diagnostic log file writes are now asynchronous.

### Improvements

- **Reliable position publishing.** Concurrent publishers (app open + background daemon + manual refresh) are now serialized, the shared position is never overwritten by an older point (timestamp guard), and history appends retry on write conflicts instead of silently losing a point.
- **Stopping sharing now removes your dot.** When you stop sharing, your position file is deleted from the group folder instead of lingering with an aging timestamp.
- **"Last seen" age on the map.** Each position marker now shows how long ago it was published (e.g. "5 min ago"), so a stale point (offline, no GPS) is distinguishable from a live one.
- **One dot per person.** If you use several phones with the same account, the group map now shows a single dot (the most recent one) instead of one per device.

### New features

- **Motion type on tap.** Tapping a position (live or trace) now shows a motion icon (🚗 vehicle / 🚶 walking / 🧍 stopped) next to the datetime and accuracy.
- **Stopped-motion heartbeat (new setting).** When stopped, the shared position's datetime can be refreshed much more often than a GPS fix (separate preset in Settings) — the group sees a fresh "last seen" without the battery cost of a GPS read. No new trace point is recorded.
- **Guided tour.** A 5-step in-app tour (shown once, also under Help) explains how to sign in, create/join a group, invite members and read the map.

## 0.1.0-beta13 (vs 0.1.0-beta12)

### Fixes

- **Recording now follows your movement.** The app previously did not wake up and apply the per-condition time settings when you started moving, so too few points were taken in a car and while walking. Movement is now classified (stopped / walking / vehicle) from GPS speed + accelerometer by a shared state machine with asymmetric hysteresis: switching to a faster mode is quick (a traffic jam does not downgrade a car), switching to a slower mode requires a sustained slowdown.
- **Instant wake-up on movement start.** A hardware significant-motion trigger now wakes the recording immediately when you start moving (app open or closed), instead of waiting for the full current interval. The daemon's motion sampling was also fixed (it silently failed from a thread without a looper).
- **Trace view refreshes by itself.** In trace mode, new points now appear in the heatmap and timeline on the regular poll without having to switch to live mode and back — the trace redraw no longer depends on the network sync succeeding.

### Improvements

- **Events in the history.** Wake-ups (alarm / significant motion), manual refreshes and movement-state changes are now recorded as events in the raw trace and in the diagnostic event log included in backups.
- **Richer JSON export.** Every exported point now carries the sampling interval that produced it (`sampling_interval_ms`), and coarse provisional fixes are flagged (`provisional: true`), so refined vs. coarse points can be told apart.
- **New settings** (Settings → Location & map): GPS speed max age, movement upgrade confirm time, movement downgrade delay.

### New features

- **Movement state machine** (stopped / walking / vehicle) driving the adaptive sampling interval, shared between the foreground service and the background daemon, with persisted state and per-state interval presets as before.
- **Significant-motion early wake** (`TYPE_SIGNIFICANT_MOTION`, one-shot hardware trigger, re-armed automatically) in both the app and the background daemon.
