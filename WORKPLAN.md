# FindMe — In-depth review & working plan (2026-12-07)

Scope: `findme-main` (Android app + docs + V2 server stub) and `findme-viewer-main` (Electron/web viewer).
Paths: Android = `android/app/src/main/kotlin/org/findme/app/…`, Viewer = `findme-viewer-main/…`.
Priorities: **P0** = broken / data loss / security hole — fix first. **P1** = important. **P2** = improvement.

How findings were verified:
- **Checked directly in the code during this review:**
  - receiver hold (A0-1), MLS state not persisted (A0-3), shared `member_id` key (A0-6)
  - sender identity dropped (A1-3), `PositionFilter` unused, ntfy image typo, missing `proguard-rules.pro`
  - viewer Close button bug (W0-1); the viewer crash, x25519 output and bundle freshness were checked by running them
- **Based on careful code reading but not re-run:** everything else.
- **Must be confirmed at runtime or in the mls-kmp library:** items marked *(verify)*.

---

# PRIORITY 0 — Field feedback from 3 days of beta use (2026-12-11)

**These items come BEFORE everything else in this file. Group management work is paused until they are done.**
Source: the owner used beta29 for 3 days (Dec 9 to 11, Fairphone 6) and exported `hopmap-backup-1797013716572.json` (3.8 MB). Analysis by the manager, 2026-12-11. Numbers below are from that file. Order of work: F1, F2, F3, F4, F5, F6 (decided by the owner: measure first, then data quality). F7 (sign-in window, added the same day) is small and independent: it can be done any time, ideally right after F2. F8 (no coarse position shown during a refresh, added 2026-12-11) goes right after F2 and shares its acceptance rule. F9 (recording separated from uploading, filtered trace only, added 2026-12-11) is the core of F3 and is done together with it, after F1. F10 (explain why a position is not updated: "probably here, still since 22:30", added 2026-12-11) comes after F9 and F6, because it uses the 5-minute scheduler and the watch request. F11 (motion detection refined with the speed between successive points, added 2026-12-11) comes after F2 and before the final F3/F9 battery numbers, because the movement state sets the sampling rate.

## F1. Make the diagnostic log and the export usable, and measure the battery (IN PROGRESS, agent f1-f7)
- **Goal:** the next export must let us prove where the battery goes and why the phone sleeps overnight. Today it cannot.
- **Evidence:** the exported `diagnosticLog` (last 200,000 characters of `hopmap.log`) is ONE base64-looking line of about 199 KB plus 5 normal lines: a log call with no length limit (probably an exception message that embeds a payload) filled it. `SettingsActivity.kt` exports `takeLast(200_000)` characters; `LogFile.log` has no per-line cap.
- **Tasks**
  - [x] F1-1. Cap every log line (for example 400 characters, with "…[+N chars]") in `LogFile.log`. Find which call wrote the 199 KB line (search for exception messages / response bodies being logged) and stop logging payloads.
  - [x] F1-2. Export the last N lines (for example 3,000) instead of the last N characters.
  - [x] F1-3. Add hourly counters written to the log and to the export: location cycles, GNSS-on minutes, uploads (HTTP requests by kind), alarm wake-ups, time per movement state. Goal: after one normal day we can say "X% of the energy went to GNSS, Y to uploads".
  - F1 done in 0.1.0-beta29-dev8 (branch f1-f7). F1-1: `LogFile.capLine` (setting `log_line_max_chars`, default 400) caps every line; the 199 KB line most probably came from `JSONObject(String(dav.get(...)))` in `SoloSync` (history read): a `JSONException` message embeds the whole text it failed to parse ("Value AAAA... of type java.lang.String cannot be converted to JSONObject"). All `LogFile.log(... ${e.message})` calls in sync/, GroupRepository and Pairing now use `LogFile.brief(e)` (class + 120 characters). F1-2: export = last 3000 lines (setting `export_log_lines`), across `hopmap.log.old` + `hopmap.log`, each line capped again. F1-3: `util/UsageStats.kt`, one log line per hour ("hourly counters over N min: location_cycles=... gnss_on_min=... alarm_wakes=... http=N out=..B in=..B [PUT:pos:3 ...] state_min=walking:10.0,..."), flushed by the first event after the hour (no timer, no wake-up), plus `usageCountersCurrentHour` in the export. Sources: `LocationProvider.getFreshLocation` (cycles: continuous/borrowed/fresh, GNSS window time), `ContinuousGnss` (on/off minutes), `SyncReceiver` (alarm wake-ups), `SecureStore.saveMovementClass` (minutes per state), an OkHttp interceptor on the Murena and WebDAV clients (requests by method + category pos/hist/mls/viewer/ocs/login/dav, request body bytes, response Content-Length bytes; chunked responses count 0 in). Limit: a partial hour is lost if the process is killed.
  - [ ] F1-4. Day-long measurement (owner or manager), commands below. Short sample run on the dev phone: see WHATSNEW / agent report.
  - **Battery measurement commands (F1-4).** Phone connected over USB debugging, then UNPLUG the cable (or use `adb tcpip`/wireless debugging) because charging resets the statistics. Package `io.github.vipemee.hopmap`, `adb` = `C:\sdk_android\platform-tools-latest-windows\platform-tools\adb`.
    1. Start: `adb shell dumpsys batterystats --reset` (clears since-last-charge statistics), `adb shell dumpsys batterystats --enable full-wake-history`, optionally `adb shell dumpsys netstats --reset` is NOT needed (use the UID counters below).
    2. Live normal day (commute, nothing else changed), screen use as usual. Note the start time.
    3. End of day, plug in the cable again, then:
       - `adb shell dumpsys batterystats --charged io.github.vipemee.hopmap > hopmap-batterystats.txt` (per-package section: "Estimated power use (mAh)", CPU time, wakelocks, "Foreground services", "Location" and network totals for the UID)
       - `adb shell dumpsys batterystats --charged --checkin > hopmap-checkin.txt` (machine readable; the `pwi` lines give power per UID, the `wl`/`awl`/`jb` lines wake locks and jobs)
       - `adb shell dumpsys batterystats --charged > hopmap-batterystats-full.txt` (device summary: total mAh used, screen-on time, per-UID ranking, so the HopMap share = its mAh / total mAh)
       - `adb shell dumpsys alarm > hopmap-alarm.txt` then search the file for `io.github.vipemee.hopmap` (alarm count, wakeups, "Top Alarms")
       - `adb shell dumpsys location > hopmap-location.txt` (search for the package: location request history, interval and duration)
       - `adb shell "dumpsys netstats detail" > hopmap-net.txt` and `adb shell pm list packages -U io.github.vipemee.hopmap` (gives the UID to find in the netstats file: bytes sent/received per UID)
       - In the app: Settings > Export > log, then read the hourly `UsageStats` lines and `usageCountersCurrentHour`: GNSS minutes, HTTP requests and bytes, wake-ups, minutes per movement state, to compare with the batterystats numbers.
    4. Compare: HopMap mAh / total mAh (target in F3: under 5%), GNSS minutes against "Location" time, wake-ups against `dumpsys alarm`, bytes against netstats.
- **Done when:** an export contains a readable log with the counters, and we know the main consumer.

## F2. False positions, duplicates and wrong movement state (DONE on branch f2-f8, 0.1.0-beta29-dev9; owner device test pending, see checklist.md)
- **Goal:** the displayed trace never shows a position you did not visit; when the phone has no good fix, the trace shows a gap, not an invented point.
- **Evidence (filtered trace, 1-based numbers as in the viewer)**
  - Points 371 to 377 and 773 to 775 are `network` or `fused` fixes with accuracy exactly 50.0 m, never `gps`. In total 12 filtered points have accuracy exactly 50.0 m, all from network/fused.
  - They are stale cached locations: 371 to 377 repeat the same spot for 25 minutes (11:32 to 11:56) while the user moved, then a 1,058 m jump to the next GPS fix. Points 773, 774, 775 are the SAME fix saved three times in the same second (06:54:53), 3,036 m after point 772 (68 km/h) and 13,447 m before point 776.
  - The phone said "walking" while on a train at about 64 km/h, so it never entered vehicle mode; GPS had no fix in the train.
  - `maxAccuracyM` is 100 m: a 50 m fix passes. Nothing checks speed jumps or duplicate timestamps.
  - 53 filtered points are out of time order (6 to 223 s older than the previous one, 51 of them GPS in vehicle state): the display zigzags and numbering shifts.
- **Design (F2 + F8 share ONE rule):** `location/PositionAcceptance.kt` (pure, unit-tested) decides for every fix whether it may become a displayed / filtered-trace / uploaded point; `location/PositionGate.kt` wraps it with the persisted state (last accepted point, last GPS time, first-seen non-GPS fix) and is called by the foreground service, the daemon (`SyncScheduler`) and the map refresh. Every threshold is a setting (AGENTS.md). The raw trace keeps every fix (a `rejected` property gives the reason); rejected fixes are not added to the filtered trace, not published to history, not queued for upload.
  - Known limit of F2-4: without a log of the 2026-12-10 06:54 ride we cannot say why the state stayed "walking"; the fix targets the visible mechanism (candidate "vehicle" reset by every cycle without GPS speed, so the 60 s upgrade confirmation never completed) by holding the vehicle evidence for a while after the last vehicle-speed fix.
- **Tasks**
  - [x] F2-1. Never accept a `network` or `fused` (non-GPS) fix as a displayed point while the movement state is walking or vehicle, or when the previous accepted point was a GPS fix less than 10 minutes ago. Keep them in the raw trace only. Allowed when stopped and indoors (no GPS) with a fresh, non-repeated fix.
  - [x] F2-2. Reject a fix identical (same coordinates) to a previous non-GPS fix after more than 2 minutes ("stale cache"), and reject duplicates with the same timestamp (replace, never append).
  - [x] F2-3. Plausibility check against the last accepted point: implied speed above `maxSpeedMps` (now 40 m/s) is rejected; a non-GPS fix implying more than about 10 m/s while the state is not vehicle is rejected.
  - [x] F2-4. Fix the state machine so a train is recognised: when GPS speed is available use it; when GPS is lost right after a vehicle-speed fix, stay in vehicle for a short period instead of dropping to walking. Check why the state was "walking" at 06:54 on Dec 10 (log needed, see F1).
  - [x] F2-5. Insert points in time order (sort by timestamp on insert, or drop a fix older than the last accepted one by more than a few seconds).
  - [x] F2-6. Unit tests built from the exact cases above (use the point sequences 371 to 378 and 772 to 776 with coordinates replaced by synthetic ones).
- **Done (agent f2-f8):** replay of the owner's export (local only, counts): filtered points 371-377 and 773-775 all rejected; of 2,708 filtered points 105 rejected (96 non-GPS while walking/vehicle, 7 non-GPS shortly after a GPS fix, 2 stale repeats), 0 GPS points rejected, 6 non-GPS kept (stopped). Raw replay: 1,008 coarse, 1 duplicate GPS rejected. Optional local test `ReplayExportTest` (env `HOPMAP_REPLAY_FILE`, skipped otherwise, prints counts/indexes only). Remaining limit: a ride with no GPS speed at all still cannot be recognised as vehicle (no log of 2026-12-10 06:54).
- **Done when:** replaying the owner's raw trace through the new filter removes points 371 to 377 and 773 to 775 and leaves the GPS points untouched.

## F3. Battery: HopMap is 20 to 60% of the phone's daily consumption
- **Goal:** bring HopMap under about 5% on a normal day, without losing the trace quality.
- **Evidence and hypotheses (to confirm with F1)**
  - Vehicle state lasted 216 minutes on Dec 11 with continuous GNSS, one point every 5 s (median), 2,336 vehicle steps in 3 days.
  - 225 "recording gap" events in 24 h: planned cycles of 19 to 27 s actually took 49 to 131 s.
  - Probable cause: every cycle also uploads (several HTTP requests to Murena: config, position, history, PROPFIND). Not confirmed.
  - Nights are NOT the problem: only 3 measurements in 7 hours overnight.
- **Tasks** (details depend on the F1 measurement)
  - [x] F3-1. (Widened and replaced by F9: do it there.) Decouple recording from uploading in solo mode: record every 5 s if useful, upload at most every 3 to 5 minutes in batches (the existing fixed-schedule logic is the starting point, make it the default in solo mode). For a group that watches live, keep a shorter interval only while someone is watching or in vehicle state.
  - [x] F3-2. Review GNSS usage in vehicle state: duty-cycle or raise the interval (5 s to 10 s) when speed is steady; stop when stationary for a minute.
  - [x] F3-3. Check wake-ups: `setAlarmClock` every 90 to 180 s keeps the device awake and shows an alarm icon; replace it with an inexact or while-idle alarm where possible.
  - [ ] F3-4. Re-measure with F1 counters and `dumpsys batterystats`; target recorded in WHATSNEW.md.
- **Done when:** a day with the same commute shows HopMap well below the owner's current 20 to 60%.

## F4. Trace weight: storage, display, export
- **Goal:** the "My trace" screen opens quickly and the export is small, even after 30 days.
- **Evidence:** 2,708 filtered + 4,764 raw rows in 3 days (about 316 bytes per point); projected for the 30-day retention: about 27,000 filtered and 48,000 raw points; export 3.8 MB for 3 days. A line simplification with 10 m tolerance keeps only 29% of the points (787 of 2,708), with 25 m only 16%. The raw trace also stores 854 coarse fixes of 1 km or worse.
- **Tasks**
  - [x] (f11-f4, dev16; measured 246 s before, 1.8 s cold after, see WHATSNEW) F4-1. Measure the load time of the "My trace" screen with 30 days of data (generate synthetic data) and find the bottleneck (loading, parsing, drawing).
  - [x] (dev16) F4-2. Simplify before display: draw a simplified line (about 10 m tolerance) and show details only when zoomed in; a point count limit per screen.
  - [x] (dev16; paced uploads and the local trace; the unpaced legacy path still uploads every point) F4-3. Thin the stored filtered trace in vehicle state (store a point when it changes direction by more than X degrees or moved more than about 25 m, not every 5 s).
  - [x] (dev16) F4-4. Keep the raw trace for a few days only (default 3 to 7 days, setting) and do not store coarse fixes (accuracy above 100 m) in it, or only count them.
  - [x] (dev16; keys unchanged, see WHATSNEW) F4-5. Make the export lighter: filtered trace simplified by default, raw trace opt-in with a size estimate, compact encoding (shorter keys, rounded coordinates).
- **Done when:** with 30 days of synthetic data the trace screen opens in a time the owner finds fine (target: under 2 seconds) and the default export is under 1 MB for 3 days.

## F5. Long gaps while stopped (point 752 came 440 minutes after point 751)
- **Goal:** the owner can tell "phone sleeping because you were still" from "app stopped working".
- **Evidence:** between 22:30 (Dec 9) and 05:49 (Dec 10) the raw trace has only 3 measurements (and 2 overnight on Dec 10 to 11), although the stopped setting is 15 to 30 minutes. Cause unknown: either the app deliberately sleeps when still (waiting for significant motion), or the OS delayed or dropped the alarms. The log needed to tell is lost (F1).
- **Tasks**
  - [x] F5-1. (dev17) Found from the raw trace of the owner export: cycles ran at 22:30, 03:03, 05:49 (273 and 166 min apart), no deliberate sleep in the code; the service wait runs on the uptime clock and the alarm ignored an overdue service. See the agent plan below and WHATSNEW.
  - [x] (dev17: not deliberate, but the marker is done: "stayed here" from replaced_timestamp, gap_reason, quiet_declared, cycle_skipped) F5-2. If deliberate: record a lightweight "still here" marker (no GPS, no new point) in the trace so the display shows "stayed at this place from 22:30 to 05:49" instead of a hole; show it in the trace screen.
  - [x] (dev17: the sync alarm runs the cycle when the service is overdue; Advanced switch "Wake exactly while stopped") F5-3. If the OS is the cause: add a watchdog and tell the owner the battery-optimisation settings to change.
  - [x] (dev17: Doze worst case documented in WHATSNEW; setting text still reads 15 to 30 min as a target) F5-4. Reconcile the setting text "15 to 30 min when stopped" with what really happens.
- **Agent plan (branch f5-f6-f10, started 2026-12-11), commit group 1:**
  - F5-1 finding (from the owner's export, LOCAL ONLY, counts and times): the raw trace has real GPS cycles at 22:30:03, 03:03:52 and 05:49:53 (UTC, Dec 9 to 10), i.e. 273 and 166 minutes apart while the stopped setting was 15 to 30 minutes. The filtered trace has no point for 03:03 because that fix was a "replaced" fix (same place, so the stored point only got `replaced_timestamp`); that is why the filtered trace shows 440 minutes (22:30 to 05:49) while the phone really ran a cycle in the middle. The event log of that night is lost (the exported events start on Dec 10 17:45 and the log was one 199 KB line, F1). The code shows NO deliberate long sleep: the loop only ever waits `interval` (15 to 30 min) or less. What it does wait on is a coroutine timeout (`withTimeoutOrNull`) that runs on the uptime clock, which stops while the CPU is in deep sleep, and the sync alarm deliberately did nothing while the foreground service was running ("cycle left to it"). Result: Doze stretches the service's 15 to 30 minute wait to hours, and the alarm that should have forced the cycle was ignored. Process death cannot be excluded for part of the night, but is not needed to explain the numbers. Honest limit: no log of the night, so this is the mechanism the code allows and the numbers fit, not a proof.
  - F5-3 (done in code): the alarm now runs the cycle itself when the service is overdue by more than a grace (setting `service_overdue_grace_ms`, default 120 s); the service loop waits in slices against the stored `next_fix_due_ts` (so a cycle run by the alarm is not repeated).
  - F5-2 (declared quiet period and a visible reason): events `quiet_declared` ("stopped, check every a-b min, upload slot N min") when the phone enters stopped, `cycle_skipped` with a reason code when a cycle cannot run (no permission, location off, no fix, recording disabled), a `gap_reason` property on the first point after a gap (codes in WHATSNEW) and the same code in the `recording_gap` event; the trace screen shows "stayed here from T1 to T2" using the existing `replaced_timestamp`.
  - F5-4: setting text and docs say what really happens (inexact while-idle alarm in Doze: at least about 9 minutes between wake-ups, so "15 to 30 min" is a target, not a guarantee; worst case documented in WHATSNEW).

## F6. Brainstorm to settle (no code before the owner decides)
- How Google Maps location sharing and Find My Device work, and what HopMap can copy without Google: sleep fully when still and wake on the significant-motion sensor (already used); reuse fixes other apps requested (partly done); record often but upload rarely; optional wake-up on demand through UnifiedPush (for example ntfy) when a group member opens the map; skip the crowd-sourced Bluetooth finding network.
- Decision needed from the owner after F3: which of these to add, if any.

### F6 design decision (owner, 2026-12-11): "watch request" on Murena only, no extra server, no Google
- **Goal:** high-frequency updates for a group member only while someone is watching, with no battery cost otherwise, using nothing but the Murena Workspace storage (WebDAV, Nextcloud 33).
- **Why not a real push:** a push needs a server that can wake a sleeping phone. Google has one (FCM), we have none. Murena Workspace gives files only; Nextcloud's own push (`notify_push`) is probably not installed on murena.io (an unauthenticated probe: `/push/*` answers 404 like any missing page; not proof). The owner's OVH free hosting (100M, PHP only, scripts cut off after 120 to 165 s, no SSH on the free offer) cannot run ntfy, which is a standalone server program. microG's push path needs a proprietary library: excluded.
- **Design**
  1. A member who opens the map (phone or desktop viewer) writes a tiny encrypted "watch request" file in the shared folder, valid for about 10 minutes (a lease with an expiry time inside the encrypted content).
  2. The watched phone looks for the request during its normal wake-ups with a conditional request (ETag / If-None-Match: a few hundred bytes, no body when nothing changed).
  3. On an active request the phone switches to "watched" mode: a position about every 15 to 30 s until the lease expires or is renewed, then returns to the battery-saving schedule.
  4. Latency of the FIRST answer = time to the phone's next check: about 1 to 2 min while moving, about 5 to 15 min while still (the dial between battery and speed), immediate if the app is already open. Nothing in this design can make the first answer instant.
- **Tasks**
  - [x] (docs/WATCH-REQUEST.md; viewer V-F7 to implement from it) F6-1. Specify the request file (name, location in the group/solo folder layout, encryption with the existing keys, lease and expiry, who may write it, protection against replay and against a non-member writing a request) in the shared contract; mirror in the viewer workplan (V-F7).
  - [x] (dev18, WatchChecker; counted as checks and as watch/status requests in the usage counters) F6-2. Phone: conditional check of the request file inside the existing wake-ups (no new alarm). Count the cost in the F1 counters (requests per hour, bytes).
  - [x] (dev18; banner on the map screen is in the F10 commit) F6-3. Phone: "watched" mode with its own interval and a hard time limit; show it to the owner ("Someone is watching: updating every 20 s until 14:35") and add a switch to refuse watch requests.
  - [x] (dev18, WatchRequestTest 16 tests; battery counters in watched mode are NOT measured on a device) F6-4. Tests: expired lease, replayed old request, request from a non-member, no request (no extra traffic), lease renewal, battery counters in watched and unwatched mode.
  - [x] (dev18: the check rides on the 5 minute slot, 15 min with night mode; owner confirmation still wanted, see decisions) F6-5. Only after F1 and F3 give battery numbers: decide the check interval while stopped (5 to 15 min) with the owner.
- **Agent plan F6 (branch f5-f6-f10, commit group 2):** contract FIRST in `docs/WATCH-REQUEST.md` (done, with F5): solo file `HopMap/solo/<deviceId>/watch.req` sealed with HKDF-SHA256 + AES-256-GCM from the viewer passphrase `P` (no PBKDF2: a renewal every few minutes), group file `<group>/watch/<memberId>.bin` as an MLS message; lease with expiry, strictly increasing `issuedAt` against replay, clock-skew bound, rate limit (hour budget), switch to refuse. Phone: `WatchCheck` hook gets a real implementation (conditional GET, counted as checks), `WatchMode` (lease state, 20 s fixes, exact alarm while watched), answer through `status.sealed` (solo) or the position payload (group). Tests with the in-memory WebDAV (`WatchRequestTest`): expired, replayed, non-member / wrong key, no request (one conditional request, no body), renewal, rate limit, refused. Device test: simulate the request with a crafted file; what needs a second account or the desktop app is listed in the agent report. F6-6 (ntfy) stays out.
  - [ ] F6-6. Optional, LATER, only if an instant first answer is wanted: UnifiedPush with ntfy as distributor (the app talks to a distributor app on the phone, ntfy is the default one and is on F-Droid). The ntfy server needs a small virtual server or the public ntfy.sh (a third party would see which topic is pinged and when, not the content). Before any work: verify the licences of the UnifiedPush connector library and ntfy, and check whether /e/OS ships a distributor. Not planned now.

## F7. Murena sign-in window: layout and buttons (owner feedback, 2026-12-11) (IN PROGRESS after F1, agent f1-f7)
- **Goal:** the sign-in window looks clean and finished: nothing cut off, nothing covering the Murena page, and every button does something useful.
- **What the owner sees (Fairphone 6, Android 16)**
  - Part of the text is cut.
  - The top section (the HopMap header with the "Page from: <host>" line and the buttons) is drawn over the Murena logo of the web page.
  - The "open in a browser" and "cancel" buttons: the owner is not sure they are useful, because "open in a browser" fails anyway when tried.
- **Where:** `auth/LoginFlowActivity.kt`. The whole screen is built in code (about lines 95 to 210: a root layout with padding, a cancel button, continue and "external browser" buttons, the "Page from" label from `login_page_host`, and a `WebView`). There is no XML layout and no handling of system bars. On Android 15 and newer the app is drawn edge to edge, so the header and the page can slide under the status bar or over each other. This is the likely cause, to be confirmed on the device.
- **Tasks**
  - [ ] F7-1. Reproduce on the dev phone with screenshots (`adb shell screencap`), at normal and large font sizes, portrait and landscape. Note exactly which texts are cut and where the header overlaps the page.
  - [x] F7-2. Fix the layout: handle the system-bar insets (padding for the status and navigation bars), keep the header above the `WebView` (not over it), and let long texts wrap or scroll instead of being cut. Prefer an XML layout or a clearly structured one over code-built views.
  - [x] F7-3. Investigate why "open in a browser" fails (see the intent at `Intent.ACTION_VIEW` with `loginUrl`: no browser installed, the flow needs the in-app session, or the login poll breaks when the browser is used). Then decide: fix it, or remove the button. The owner's rule: no dead buttons.
  - [x] F7-4. Review the "cancel" button: keep it only if it clearly stops the flow and returns to the Account screen (it must not leave a half-finished sign-in). Give it a clear label and place it where the owner expects it (top corner or back arrow).
  - [x] F7-5. Check that the "Page from: <host>" line (privacy feature: shows which host is displayed) stays visible and readable after the redesign.
  - [ ] F7-6. Re-run checklist item s1 (sign-out then sign-in) after the change; add screenshots to the agent's report.
  - F7 agent notes (0.1.0-beta29-dev9, branch f1-f7). NOT VERIFIED ON A DEVICE: the dev phone was not connected (adb devices empty) during the work, so F7-1 (screenshots) and F7-6 (sign-in re-run) are still open and the layout fix is built and unit-compiled only. F7-2: new es/layout/activity_login_flow.xml (header row with Cancel and a wrapping title, optional continue button, host line, WebView with weight 1, wrapping status line); ViewCompat.setOnApplyWindowInsetsListener pads the root with the system bars, display cutout and keyboard, so nothing is drawn under the status bar or over the page. F7-3: the Open in browser button is REMOVED: its own click handler told the user to come back to the WebView because the external browser causes state token does not match (see the class comment), and it let the sign-in page leave the host allow-list; no dead buttons. F7-4: Cancel is at the top left (and Back does the same), stops the poll and returns with RESULT_CANCELED; credentials are stored only after the server confirms, so nothing is left half done. F7-5: Page from: <host> is kept, under the header, wrapping, updated on every page start. Texts moved to strings.xml.
- **Done when:** the owner signs in on the Fairphone with nothing cut and nothing overlapping, and every button on the screen works.

## F8. Coarse locations must not be displayed during a refresh (owner feedback, 2026-12-11) (DONE on branch f2-f8, 0.1.0-beta29-dev9; owner device test pending, see checklist.md)
- **Goal:** only the definitive position is shown. While a refresh is in progress and the first fixes are coarse (a very large accuracy circle), the map keeps the older position and replaces it only when a refined fix arrives.
- **What the owner sees:** during a refresh the point jumps to a coarse position with a huge accuracy circle, then jumps again when the good fix arrives.
- **Where:** `ui/MapActivity.kt` around lines 880 to 915 draws each provisional (not yet qualified) fix "like a normal point" with a larger circle, and each new provisional fix replaces the previous one. Qualification is in `location/LocationProvider.kt` (`isQualified`, `keepBest`, `goodAccuracyM` = 20 m, `locationMaxWaitMs` = 5 s). The display rule for the stored/shared position is in `location/PositionPolicy.kt`.
- **Tasks**
  - [x] F8-1. Do not draw provisional fixes at all: during a refresh keep showing the last definitive position (with a small "refreshing…" indication, not a moving point). Replace it only when a qualified fix arrives, or when the wait ends and the best fix is still acceptable under a clear rule.
  - [x] F8-2. Define "coarse": for example accuracy above `goodAccuracyM` (20 m) is provisional; accuracy above about 100 m is never shown, even as a last resort. If the wait ends with no acceptable fix, keep the old position and say so ("no precise position yet, last known: 14:32").
  - [x] F8-3. Check that provisional or coarse fixes are never published to the group or to the solo backup (`pos.bin`): only definitive positions are uploaded. Fix if they are.
  - [ ] F8-4. The same rule in the desktop viewer (see V-F3): never draw a coarse circle as the current position when a more recent but worse fix exists.
  - [x] F8-5. Test with a replayed sequence: coarse fix (8,000 m), coarse fix (500 m), good fix (6 m). Expected display: old position, old position, new position (never the first two).
- **Done (agent f2-f8):** F8-4 (desktop viewer) is for the hopmap-viewer agent, not done here. F8-3 verified: only the final fix was ever uploaded (never provisional ones), and now only accepted fixes reach history, pos.bin, group pos and the offline queue. The map no longer draws the system last-known fix either (it could be coarse): it shows the stored definitive position. "Refreshing..." appears as the title-bar subtitle; when no acceptable fix arrives a toast says "No precise position yet, last known: <time>".
- **Relation to F2:** F2 removes false positions from the stored trace; F8 removes them from what is shown live. Both rely on the same acceptance rule, so do F8 right after F2 and share the code.
- **Done when:** during a refresh on the owner's phone the point never jumps to a coarse position; it only moves once, to the refined one.

## F9. Separate recording from uploading; upload only the clean (filtered) trace (owner, 2026-12-11)
- **Goal:** recording frequency and the update of the Murena account are two independent things. Recording follows movement (as today). The upload to Murena happens on a fixed, rare schedule (default every 5 minutes, so a watch request, see F6, is seen within 5 minutes). Only the cleaned filtered trace leaves the phone; the raw trace stays on the phone for logs and debugging.
- **Owner's reasoning:** 288 uploads a day is acceptable for battery and data if each upload is small, and less shared data is better for privacy.
- **Manager's assessment (to verify by the agent):** the principle is right, with four conditions found in the code and the owner's data.
  1. **The history upload must become incremental first.** `solo/…/hist/YYYY-MM-DD.bin` is one file per day, "rewritten" at each update (comment in `sync/SoloSync.kt` line 32; existing item A0-9: GET plus PUT of the WHOLE day file each time, and a transient GET error can overwrite the day). A position padded to 1,024 bytes is about 1.4 KB once encoded, so a day of about 900 points is more than 1 MB; 288 whole-file rewrites would move hundreds of MB a day. The fix is a new small file per batch (for example `hist/<day>/<HHMM>.bin`), never a rewrite.
  2. **The viewer copy uploads the RAW trace too.** `SoloSync.publishSealedTraceAs` (called by `Pairing.resealViewerIfDue`, default once an hour while a desktop app is paired, `viewerResealIntervalMs` = 3,600,000) seals and uploads one file with BOTH `filtered` and `raw` for the whole 30-day retention. For the owner's 3 days that is about 3.8 MB each hour; for 30 days it would grow to tens of MB an hour. This contradicts "raw stays local" and is a likely big consumer of data and battery whenever a desktop app is paired.
  3. **The 5-minute promise depends on Android's sleep mode (Doze).** While the phone is still, screen off and unplugged, Android defers network and most alarms. The owner's data shows only 3 measurements in 7 hours overnight (see F5). So "at most 5 minutes" is a target when moving or awake; at night it may be longer unless the app uses a privileged alarm (which keeps the device awake and shows an alarm icon: today's `setAlarmClock`, expensive) or the user exempts HopMap from battery optimisation. Measure before promising (F1, F5), and consider a longer night interval (for example 15 minutes after the phone has been still for an hour, configurable).
  4. **"Always every 5 minutes" should not mean "always uploading".** Split it into a cheap CHECK every 5 minutes (a conditional request for the watch request, a few hundred bytes) and an UPLOAD only when there is something new (a new definitive position or points since the last upload). HopMap already skips an unchanged position ("pos.bin not re-published: point not newer than the last published one"); keep that.
- **Tasks**
  - [x] F9-1. Scheduler: one upload scheduler independent of the recording cycles. Default interval 5 minutes (setting 1 to 30 minutes). Reuse and generalise the existing "Upload on a fixed schedule" logic (`UploadPacer`), make it the default in solo mode, and remove the per-cycle upload. Per interval: cheap watch check always; upload only if something new.
  - [x] (phone side, behind setting hist_layout, default 1) F9-2. Incremental history: replace the rewritten day file by small per-batch files (migration: keep reading old day files; viewer and group readers must read both: mirror in the viewer workplan, V-F8). Fix A0-9 at the same time (only a real 404 means "empty", use `If-Match`).
  - [x] F9-3. Upload the filtered trace only. Remove `raw` from every file that leaves the phone (`publishSealedTraceAs`, the account backup `keystore.sealed`, group history). The raw trace stays in the local database and in the opt-in diagnostic export. Add a test that no uploaded envelope contains a `raw` key or non-GPS coarse fixes.
  - [x] (phone side, behind setting viewer_delta_enabled, default OFF) F9-4. Viewer copy: stop re-uploading the whole 30-day trace every hour. Options to evaluate: upload only the new filtered points since the last re-seal as small delta files, or re-seal at most daily, with the filtered trace simplified (see F4). Agree the new file layout with the viewer (V-F8).
  - [x] (f11-f4: the held-back tail now exists with F4-3, paced path) F9-5. Thinned tail rule (with F4-3): the current position file (`pos.bin`) always carries the latest definitive position; the history only receives points that are final (not a pending point that thinning may still drop).
  - [x] (setting, default OFF, PENDING owner decision q1) F9-6. Night mode: after about an hour without movement, lengthen the check interval (default 15 minutes, setting); document honestly in the UI what delay to expect. Decide with the owner after the F1 and F5 measurements.
  - [x] F9-7. Counters (F1): bytes uploaded per day, requests per upload, uploads per day, by kind (position, history, viewer copy, check). Target to confirm with the owner: well under 5 MB a day of upload traffic for a normal day.
- **Agent plan (branch f9-f3, started 2026-12-11), one commit per group, in this order:**
  1. SPEC `docs/UPLOAD-LAYOUT.md` (layout 2 `hist/<day>/<HHMM>-<n>.bin`, create-only, base+delta viewer copy, pos.bin rule, reader merge). Viewer work is listed in its section 7 (the manager mirrors it in the viewer WORKPLAN, V-F8).
  2. F9-1 scheduler (UploadPacer generalised, default ON, 5 min, check hook for F6/F10, upload only if new; group: own shorter live interval, never per cycle).
  3. F9-3 no raw in any uploaded envelope (+ test). FINDING (read-only check of the viewer): `src/decrypt.js traceSets()` requires BOTH `filtered` and `raw` arrays, otherwise throws "Unknown sealed content (no trace)": the viewer does NOT tolerate a missing `raw`. One-line viewer fix needed before the owner installs this phone build.
  4. F9-2/F9-4 phone side behind settings `hist_layout` (default 1) and `viewer_delta_enabled` (default OFF); A0-9 fixed in the layout-1 path and tested.
  5. F9-5 (pos.bin rule in force; held-back tail only when F4-3 thinning exists), F9-6 night mode (default OFF, PENDING owner decision q1), F9-7 counters.
  6. F3-2 GNSS duty-cycle in vehicle state, F3-3 wake-up review, F3-4 short on-device measurement.
- **Agent notes (f9-f3, 0.1.0-beta29-dev12):**
  - Done and unit-tested (JVM): scheduler rules (`UploadSchedule`, 10 tests), no-raw envelopes (`UploadEnvelope`, 5), layout 2 and A0-9 against an in-memory WebDAV (`HistLayoutTest`, 9; note: layout-1 code already had A0-9 handling, now proven by tests, plus a 409 handling), viewer copy plan (4), daily counters (2), GNSS duty cycle (9), alarm policy (3).
  - F9-1 caveat: the setting `fixed_upload_enabled` now defaults to ON, but an install that stored an explicit OFF earlier (the dev phone did) keeps OFF and still uploads per recording cycle: switch it on in Settings. The legacy per-cycle path is kept as that opt-out, not removed.
  - Group mode: the slot rewrites the group position at each slot (as the old fixed schedule did) so "last seen" stays fresh; the shorter slot (default 60 s) applies only in vehicle state. A still phone in solo mode uploads nothing when nothing is new; F10 will announce the status.
  - F9-5: thinning (F4-3) does not exist yet, so no point is held back; the rule is documented in docs/UPLOAD-LAYOUT.md section 4.
  - Viewer: does NOT tolerate a missing `raw` (see item 3 above). It does not read `hist/` at all today.
  - F3-4 short sample on the dev phone (screen off, phone still on a desk, state stopped, 11 minutes each, app dev9 then dev12): upload requests 4 and 4 (one recording cycle each: GET hist day file, PUT hist, PUT pos, PROPFIND hist), because the dev phone had the schedule switch stored OFF, so the new upload path was NOT exercised on the device (the phone locked itself, no way to flip the switch without unlocking). Alarm wake-ups in the process: 5 (dev9) and 6 (dev12), no real difference at rest. What the device DID confirm: the log shows `sync alarm scheduled (... setAndAllowWhileIdle)` only, without `setAlarmClock`, in stopped state. The F3-2 vehicle GPS and F9 slot behaviour are verified only in unit tests; the day-long measurement stays with the owner (d3).
- **Relation to other items:** replaces and widens F3-1. Needed by F6 (the watch check rides on the 5-minute scheduler) and F4-5. Do F1 first, then F9 together with F3.
- **Done when:** on a normal day the phone does at most 288 small uploads (and fewer when nothing changed), no uploaded file contains raw measurements, no file is rewritten whole, and the F1 counters show the data and battery numbers.

## F10. Explain why a position is not updated: "probably here, it is still" (owner, 2026-12-11)
- **Goal:** when someone asks for another user's position and it has not been updated, the answer says why in plain words, and above all "this person is most probably here, because the phone has been still since 22:30" instead of a bare old time.
- **What is knowable (design principle):** only the phone knows why it is quiet, and it can say so only while it can still talk to Murena. So the phone must TELL its status in advance and at the last moment; the viewer must then interpret silence against what the phone announced. Silence alone can never separate "offline", "powered off" and "app killed": say so honestly.
- **Status the phone publishes, inside the already encrypted position payload (Murena never sees it):**
  - movement state (still, walking, vehicle) and since when it has been still;
  - time of the last real fix (exists: `last_fix_ts`) and the quality of that fix;
  - **declared quiet period:** "next news within at most N minutes" (for example 5 while moving or watched, 30 or more while still at night). Silence longer than declared is then an anomaly, not normal sleep;
  - whether location is on and permitted, and a reason code if recording is paused (user switch, permission revoked, location off);
  - battery level and charging (optional, per-group switch, default off for privacy; useful as "last known battery 3%");
  - current mode (normal, watched, night) and app version.
- **Last-gasp and recovery events** (sent when possible): battery low (for example 5%), shutdown, location turned off or permission revoked, app restarted. After a loss of network the phone reports on reconnect "offline from 14:02 to 14:20".
- **What the person asking sees (viewer and phone map)**
  - Still and as announced: "Probably here: still since 22:30. Checked 05:12, next news expected by 05:42."
  - Moving and fresh: "Moving, updated 20 s ago."
  - Overdue (silence longer than declared): "No news since 14:02 (expected every 5 min). Last known: moving at 40 km/h, battery 41%: may be in a tunnel or without network. Do not assume this is the current position." If the last state was "still", the same line says "last known still at this place".
  - Location off or paused (reported by the phone): "Location is switched off on this phone since 09:10."
  - After a watch request (F6): "Request sent at 14:03; the phone checks at the latest every 5 min", then "Answered at 14:06" or "No answer after 10 min", followed by the reasons above.
- **Tasks**
  - [x] (docs/STATUS-REPORT.md; viewer V-F9 to implement from it) F10-1. Specify the status fields and the declared-quiet-period rule in the shared contract (JSON inside the existing encrypted payload, optional fields so old phones and old viewers still work); mirror in the viewer workplan (V-F9).
  - [x] (dev19: StatusPublisher, status.sealed for the paired viewer, hopmap_status in the group position; written only when changed, promise run out, or a watch answer) F10-2. Phone: fill the status from the movement state machine, the location settings and permission, and the battery; publish it with the 5-minute scheduler (F9) and on every state change. A still phone sends one small update that says "still, next news within 30 min" and then stays quiet.
  - [x] (dev19: low battery and OKAY verified on the dev phone with the real system broadcasts via dumpsys battery; shutdown not tested; no_network recovery unit-tested logic only) F10-3. Phone: last-gasp and recovery events (battery low, shutdown broadcast, location off, permission revoked, reconnect after offline period). Test each on the dev phone with the real broadcasts and settings.
  - [x] (phone side, dev19: sentence line on the map screen; viewer V-F9 not done here; wording is a PROPOSAL, q3 pending) F10-4. Phone map and viewer: the sentences above, computed from the status and the age of the last news, with a visible difference between "as announced", "overdue" and "reported problem". Wording reviewed with the owner; never claim more certainty than the data gives.
  - [x] (dev19: one phone-wide switch for the battery, default off, not per group; privacy section 9 of STATUS-REPORT.md) F10-5. Group privacy switch for the status details (battery and mode) and a note in the privacy documentation: what each member can learn about the others.
  - [x] (dev19, StatusReportTest 11 tests) F10-6. Tests with synthetic histories: still overnight (quiet as declared), tunnel (overdue while moving), location switched off (reported), battery death (last gasp then silence), old phone without status (falls back to today's "last seen").
- **Agent plan F10 (branch f5-f6-f10, commit group 3):** contract in `docs/STATUS-REPORT.md` (done, with F5): status object (declared quiet period `declaredMs` and `nextNewsBy`, reason codes `still`, `night_quiet`, `location_off`, `no_network`, `battery_saver`, `permission_missing`, `recording_disabled`, `last_gasp`, watch answer), sealed like the other data, i18n sentence keys (English, wording = PROPOSAL, owner decision q3 pending). Phone: `StatusReport` (pure: build, JSON, sentence), `StatusPublisher` (writes only when the status changed or the promise runs out; rides with slot uploads and the watch answer), last-gasp receivers (battery low, shutdown) and reconnect recovery, in-app sentence on the map screen, switch for the battery detail (default off). Tests with synthetic histories: still overnight, tunnel, location off, battery death, old phone without status.
- **Relation to other items:** F5 (long gaps while still) is the same story seen from the owner's own trace: the "still here" marker there and the status here share one model. F6 supplies the request, F9 the scheduler. Depends on F1 (the declared interval must match what Android really allows at night).
- **Done when:** for each case in the list, the owner (as the asker) sees the matching sentence, and an overnight still phone is shown as "probably here, still since …" and not as a stale position.

## F11. Refine motion detection with the speed between successive points (owner idea, 2026-12-11)
- **Question asked by the owner:** is the association "point to motion" already refined with the velocity between a succession of points? Would it help, and is it cheap for the battery?
- **Answer from the code (manager, 2026-12-11): not yet.**
  - `location/MovementStateMachine.kt` classifies stopped / walking / vehicle from three things only: the phone's own GPS speed reading (`loc.speed`, valid for a limited age), the hardware step counter and the accelerometer flag. Without a fresh GPS speed (network fix, no GPS) it falls back to steps and accelerometer, which says "walking" in a train.
  - The speed implied by the distance and time between two points IS computed, but only in `location/PositionAcceptance.kt` (F2) to reject impossible jumps. It never reaches the movement state.
- **Why it would help**
  - **Trains, tunnels, GPS loss:** when GPS comes back after a gap, the distance between the last accepted fix and the new one divided by the time (for example 13 km in 13 min = 17 m/s) is strong evidence of a vehicle, even though no GPS speed was ever available during the gap. Today the state stays "walking" through the whole ride (seen on Dec 10).
  - **GPS speed noise:** a median over the last few fixes is more robust than one speed reading; a displacement smaller than the accuracy circle is jitter and not movement, so a still phone indoors stops looking like "walking".
  - **Better label for the gap:** the viewer could draw the gap as "vehicle, about 60 km/h average" instead of an unexplained hole (feeds V-F1 and F10).
  - **Battery:** fewer wrong "walking" or "vehicle" states mean fewer needless fast recording cycles.
- **Cost:** negligible. It is arithmetic (a distance and a division) on the last 2 to 5 fixes that are already in memory or in the persisted state. No new sensor, no new wake-up, no extra GPS time. The only cost is a few persisted numbers.
- **Cautions the agent must handle**
  - Speed over a long gap is an AVERAGE, not an instant speed: use it as upgrade evidence only (stopped or walking to vehicle) and to label the gap, with a limit on the time span, and never to downgrade.
  - Use only good GPS fixes for it (accuracy below about 30 m), never rejected or non-GPS fixes; otherwise the F2 filter and the state machine feed each other (circular).
  - Keep the asymmetric hysteresis (fast up, slow down) and the F2-4 vehicle hold.
  - Every threshold is an Advanced setting (AGENTS.md rule), default values confirmed with the owner's data.
- **Tasks**
  - [x] (f11-f4 branch, dev13) F11-1. Keep a short window of the last good GPS fixes (position, time, accuracy) in the persisted movement state; compute the implied speed between consecutive good fixes and a median over the window.
  - [x] (dev13) F11-2. Feed it into `MovementStateMachine.evaluate` as extra evidence: used when no fresh GPS speed exists, and as a cross-check when it exists (ignore displacement inside the accuracy circle).
  - [x] (dev13; optional property `gap_movement` = vehicle or walking on the point after the gap, filtered and raw; viewer mirror V-F10 still to do in the viewer repo) F11-3. After a gap (more than about 2 minutes), classify the gap from the implied average speed and store the class on the point after the gap (for example `gap_movement=vehicle`) in the filtered trace and the raw trace; mirror the optional field in the viewer workplan (V-F10: label the gap).
  - [x] (dev13; ImpliedSpeedTest, 13 tests; local replay done: the Dec 10 train gap is classified vehicle at its first good fix) F11-4. Unit tests with synthetic sequences: train with a GPS gap (13 km in 13 min), a walk (1.4 m/s), a still phone with 8 m jitter and 15 m accuracy, a traffic jam (slow then fast), a bike. Replay the owner's Dec 10 train case locally (counts only, no coordinates in the repo).
  - [ ] (replay counts done and in WHATSNEW; device cost measured over a few hours, see the agent report) F11-5. Measure on the dev phone that the cycle cost does not change (F1 counters), and record the state-change counts before and after on a replayed trace.
- **Relation to other items:** extends F2-4 (train recognised); improves F5 and F10 (explaining gaps); do it after F2 and before F9/F3 numbers are final, because the movement state sets the sampling rate.
- **Done when:** the replayed train ride with GPS loss is classified as vehicle from the first good fix after the gap, a still indoor phone is not "walking", and the F1 counters show no extra cost.

---

# PRIORITY 1 - Days, activities, parking, return route, statistics (agreed with the owner 2026-12-12)

Rule for every item below: SIMPLE AND CLEAR UX. One level of information per screen, the next level only on tap; at most about 4 things visible at once; no new icon on the map except one "Car" button; no information shown without being asked for when it is not useful; plain words. Everything is computed on the phone from the filtered trace; nothing new leaves the phone except what the owner decides in D0.

Owner decisions (2026-12-12): 1A three screens (Map, Days, Stats; detail on tap). 2A automatic guess of the activity plus one-tap correction. 3 revised 2026-12-12: the return route is an own ARROW SCREEN (works for everyone), plus GPX share and an optional hand-off to another navigation app (the owner uses Organic Maps, which only displays tracks; Google Maps cannot follow a track). 4 changed 2026-12-12: NO long-term data. Day summaries and statistics are kept only for the recording period (the trace retention setting, 30 days by default) and deleted with the trace they come from; speeds shown as percentiles, never the single maximum. 5A phone first, the viewer shows the same data. Suggested order: D0, D1, D2, D3, then D4 and D5, then D6 and D7, last D8.

Facts the plan relies on (checked in the code 2026-12-12): states are only stopped / walking / vehicle (MovementStateMachine); the hardware step counter is already read at each cycle (stepsDelta) but no daily total is stored; the filtered trace holds timestamp, accuracy, provider, movement, speed, gap_movement; the detailed trace is kept about 30 days (F4), statistics therefore cover the recording period only (owner decision 2026-12-12: nothing is kept longer than the trace itself); F5 gives a reason for every gap; F11 gives the implied speed between good fixes.

## D0. Contract and data model (first, shared with the viewer)
- [ ] D0-1. Write docs/DAYS.md: the day summary (date in local time with the timezone offset, stays, trips, totals, steps), the trip record (start, end, mode_guess, mode_user, distance, moving duration, speed p5/p50/p95, mean moving speed, gap flag), the stay record (start, end, place index, no street address), the parking record, the statistics rules, and the upload file (sealed like the other data, for example days/<yyyy-mm>.sealed, one small file per month, updated at most once per upload slot when a day changed). Say what an old viewer or phone ignores.
- [ ] D0-2. Privacy rules in the doc: the daily summaries hold NO coordinates (durations, distances, speeds, steps, mode only) and live exactly as long as the trace they come from (the recording period setting, 30 days by default); coordinates stay in the detailed trace and in the parking record; stays are identified by a local place index, never an address. The owner decides in q7 whether summaries go to the viewer copy.
- [ ] D0-3. Mirror the viewer work in hopmap-viewer/WORKPLAN.md (V-D1..V-D6, see that file).

## D1. Days model on the phone (segmentation)
- [ ] D1-1. Split the filtered trace of a day into STAYS (still period: reuse the still-period rule, F5/F10 still-since) and TRIPS (movement between stays); a gap with a gap_reason is kept inside the trip as a flagged gap, never silently merged; days are local calendar days (a stay or trip crossing midnight is cut at midnight in the display and kept whole in the summary).
- [ ] D1-2. A new table for day summaries (encrypted like the trace, with the F4 data key), rebuilt for the last 2 days when the Days screen opens or after a day change, and finalised once per day; never rebuilt from thinned data in a way that changes totals of past days; RETENTION = the recording period: a summary is deleted by the same purge that deletes the trace of that day (so changing the retention setting changes both; nothing outlives the trace); about 1 KB per day. Unit tests with synthetic days (home, commute by vehicle, walk, overnight gap, midnight crossing, a day with only two points).
- [ ] D1-3. No separate setting for summaries (they follow the recording period); "Delete all my trace" also deletes them and the parking record, with the wording updated in the confirmation dialogs (s4 wording).

## D2. Steps per day
- [ ] D2-1. Store a daily step total from the hardware counter deltas; handle the counter resetting at reboot (never negative, never doubled); steps counted only while the app is allowed to read the counter; show nothing (not zero) when the counter is unavailable.
- [ ] D2-2. Unit tests for reboot, missing sensor and midnight.

## D3. Days screen (UX first, then code)
- [ ] D3-1. Short UX spec in this file or docs/DAYS.md with a sketch of the three screens before coding, validated with the owner (wording, order, what is shown at each level).
- [ ] D3-2. Days screen: one card per day that has data (days without data are not listed), newest first, one line each ("12.3 km - 2 h 10 in transit - 8,412 steps"); tap = the day timeline: rows for stays and trips ("Home 22:10-07:40", "Trip, vehicle, 25 min, 18 km", "Walk, 12 min"), flagged gaps in a muted row with the reason (F5); tap a row = that part on the map; tap a trip = actions "Export GPX", "Change activity". Day to day navigation by swipe or previous/next.
- [ ] D3-3. Map screen unchanged except the single "Car" button (D5).
- [ ] D3-4. Accessibility and size: large touch targets, readable on the Fairphone, works with the system font size, no new permission.

## D4. GPX export
- [ ] D4-1. Export a trip, a stay-to-stay range, or a whole day as GPX 1.1 through the system share sheet (no network): one track per trip (or per activity), one segment per continuous part, a flagged gap starts a new segment; time and elevation only if present; name = activity and date; filtered trace only (the raw trace is never exported to GPX); coordinates rounded like the diagnostic export.
- [ ] D4-2. Tests: valid XML, segment splitting at gaps, time order, round trip through a GPX reader in a unit test.

## D5. Where is my car
- [ ] D5-1. When a vehicle trip ends and walking starts, store a parking record (time, position, accuracy, good fix only; F2 acceptance rule; walking must follow within a few minutes, otherwise it was a stop in traffic, not a parking). Keep only the latest one (setting: how many, default 1); it is deleted by "Delete all my trace".
- [ ] D5-2. Map: one "Car" button; tap = centres on the parking position, shows "Parked at 08:42 - 350 m from you" and a button to open it in a navigation app (geo: link, same mechanism as D8). No notification, no extra GPS time. Allow marking the parking by hand (long press) for cases the detection misses.
- [ ] D5-3. Tests with synthetic trips: parking after a drive, traffic stop (no parking), drive followed by a train gap, two parkings in a row.

## D6. Activity guess and correction
- [ ] D6-1. Guess per trip from speed percentiles, step rate and the movement states: walk, run, bike, vehicle; thresholds are Advanced settings with Reset; steps help: no steps at bike speed means bike or vehicle; run = high step rate at moderate speed. The guess is a label with a confidence; never claim more than known ("vehicle" stays one class by default).
- [ ] D6-2. Correction: tap a trip, choose from a short list (walk, run, bike, car, train, bus, tram, other vehicle); stored as mode_user and used by every statistic and export; applying "always for this kind of trip" is out of scope for now; the original guess is kept.
- [ ] D6-3. Tests: synthetic walk 1.4 m/s, jog, bike 5 m/s without steps, car with traffic jam, a train with a GPS gap (F11 gap_movement), a slow bike versus a fast walk.
- [ ] D6-4. Replay on the owner's export LOCALLY (counts only, no coordinates in the repo): how many trips, how many guessed as which mode; measure how often the guess would need a correction.

## D7. Statistics screen
- [ ] D7-1. Stats screen: period selector (week, month, whole recording period) and a small list per activity: time spent, distance, number of trips, mean speed while moving, typical speed (median) and fast speed (95th percentile, setting); plus a line for steps (daily mean and best day). Detail (the per-trip distribution) one tap deeper. Never display the single maximum speed; the slow figure is the 5th percentile of the moving speed, not zero.
- [ ] D7-2. All numbers come from the day summaries (D1) a day summary is kept as long as the trace (the recording period), so statistics cover that period only and the screen says so ("last 30 days"); a day summary stores per mode: seconds, metres, and the speed histogram (for example 1 km/h bins) so percentiles can be merged over many days exactly enough.
- [ ] D7-3. Honest limits shown in the UI: "activity guessed" count, days with gaps; a day with a long gap shows its totals as "at least".
- [ ] D7-4. Tests with synthetic months (percentile merge from histograms against the exact percentile of the raw points, tolerance written in the test).

## D8. Petit Poucet: come back on my steps (revised 2026-12-12)
Why revised: a geo: link carries ONE destination point and a navigation app then computes its own route; Google Maps cannot follow a GPX track at all (a directions link takes a destination plus about 9 waypoints and routes over roads between them); Organic Maps only displays a GPX line; only some apps (OsmAnd "follow track") follow a track as it is. So no common app can be relied on, and the main method is our own arrow screen.
- [ ] D8-1. ARROW SCREEN (main method, works offline, no other app, no Google service): from a chosen trip, a day range, or "since the car" (parking record), reverse the stored trace and guide the user back along it: a big arrow pointing to the next point of the reversed line (compass bearing from the position and heading), distance to that point, distance left in total, "you are N m away from the path" when off track, the path drawn on a plain map layer below; the next point advances when the user is within a radius (setting, default about 15 m, never smaller than the current accuracy); keeps the screen on only while this screen is open; asks for nothing beyond the location permission the app already has; uses the existing fix pipeline (F2 rule, no extra tracking beyond a short fast-fix lease while the screen is open, ended when the screen closes); announces arrival.
- [ ] D8-2. Simplify the reversed line lightly (tolerance setting, default about 5 m) and keep the full shape; never reduce it to a few waypoints for the arrow screen or the GPX.
- [ ] D8-3. GPX share of the reversed full line (system share sheet / open-with), for apps that follow a track (OsmAnd "follow track"); no promise that every app can follow it.
- [ ] D8-4. "Open in another navigation app" (any app, including Google Maps, chosen by the user in the Android chooser): a standard geo: link to the start point, or a directions link with at most about 9 evenly spaced waypoints for apps that accept it; the UI says plainly "this app will compute its own route over roads and may not follow your steps"; this is a user-triggered hand-off of coordinates to another app (the owner's own choice; mention it in the privacy notes); never done automatically; no Google library or API in HopMap.
- [ ] D8-5. Tests: reversal order, the next-point advance rule with accuracy, off-path distance, bearing maths (synthetic), simplification keeps shape, geo: URI and waypoint cap, GPX validity; on the dev phone: walk simulation with mock locations if available, otherwise unit tests plus a manual walk test in the owner's checklist; the screen layout checked with a UI dump on the dev phone.
- [ ] D8-6. UX: the arrow screen is reached from a trip row ("Go back this way") and from the Car button ("Walk back to the car" later, the car is a destination, not a trace); one big arrow and two numbers, nothing else.
## Open decisions for the owner (checklist section 0)
- q7. Do the daily summaries (statistics only, no coordinates; recording period only) also go to the desktop viewer copy so the viewer shows the same Days and Stats screens? Proposed: yes, in a small sealed file per month (D0-1), off until the viewer reads it.
- q8. (closed 2026-12-12) Nothing is kept beyond the recording period: summaries follow the trace retention setting.
- q9. (answered 2026-12-12) The owner uses Organic Maps (display only) and wants other users free to use their own app, Google Maps included: arrow screen as the main method.

---

# PART A — FindMe Android app

## A0. P0 fixes — stability ("App not responding"), data loss

### A0-1. Main ANR cause: the sync alarm receiver holds its broadcast for minutes
- **Code:** `sync/SyncScheduler.kt:43-113` (SyncReceiver).
- **What happens:**
  - `goAsync()` is called first, and `finish()` is only called after a full daemon cycle. That cycle includes accelerometer and step sampling (2 s + 2 s), a location fix (up to 15 s), several WebDAV calls (20 s OkHttp timeouts, no overall limit) and MLS work.
  - Then **l.77-107** deliberately waits `AdaptiveInterval.next()` for significant motion: **5–15 min when stopped**.
  - Android's broadcast limit is about 60 s (10 s in the foreground), so this ends in an ANR. The process is killed, which also kills the location service; that explains the `recording_gap` events.
- **Made worse by:**
  - the alarm being re-armed on every service cycle (`LocationForegroundService.kt:146, 288`);
  - the stopped heartbeat every 1–2 min;
  - `setAlarmClock` (l.419), which breaks Doze and shows an alarm icon.
- **Fix:**
  1. Remove the significant-motion wait from the receiver. Arm a wake-up `TYPE_SIGNIFICANT_MOTION` trigger from the service instead.
  2. Put the receiver's work inside `withTimeout(25 s)` and always call `finish()` after it. Better: hand the work to a short-lived FGS or JobScheduler/WorkManager.
  3. When `LocationForegroundService` is running, the receiver returns immediately and the service stops arming alarms.
  4. Replace `setAlarmClock` with `setAndAllowWhileIdle` or an inexact window.

### A0-2. Whole traces stored in EncryptedSharedPreferences
- **Code:** `auth/SecureStore.kt:337-383` (`appendTracePoint`), plus `logEvent` (l.466) and the outbox.
- **What happens:**
  - Every fix decrypts, parses, deduplicates and re-encrypts the **whole** 30-day trace JSON, then rewrites the whole prefs file. This happens up to 3–4 times per point (service l.163/229, `GroupSync.kt:83`, `SoloSync.kt:152`).
  - `apply()` writes are flushed **on the main thread** in `QueuedWork.waitToFinish()` (activity stop, service start), which causes ANRs.
  - The same file also holds the app password, the MLS states and the pairing key, so first access (`prefs()` l.95-112, under a lock) is slow on cold starts.
- **Fix:**
  - Move the trace, event log and outbox to **Room/SQLite** (SQLCipher, or per-row AES-GCM with a Keystore key) as **append-only** storage.
  - Write each point once per cycle.
  - Keep encrypted prefs only for small secrets. Migrate away from the deprecated `security-crypto` (Tink + Keystore, or DataStore + Tink).

### A0-3. MLS state is not saved after epoch changes (group breakage)
- **Code:** `saveMlsState` is called only on create/join: `HomeActivity.kt:276, 367, 469` and `SyncScheduler.kt:163`. It is never called after:
  - `processRelayedMessage` (`GroupSync.kt:209-219`)
  - add-member commits (`GroupAdminActivity.kt:272`)
  - `removeMember` (l.319)
  - `encryptApplicationMessage`
- **Effect:**
  - After any restart (frequent, because of A0-1) the engine is back at an old epoch.
  - The relayed commit is skipped forever, because its ETag is already cached. Members get stuck and can't decrypt.
  - Admin add/remove commits are lost.
  - *(verify with mls-kmp)* Sender-ratchet generations may be reused, which would mean AES-GCM key/nonce reuse.
- **Fix:**
  - Persist `exportState()` atomically right after **every** state-changing call, under the engine lock.
  - Mark an ETag as processed only after the state is saved.
  - Rewrite `MlsKmpEngineTest.kt:84-110`, which currently enshrines the limitation, into a persistence test.

### A0-4. Solo MLS group may be recreated after a restart *(verify at runtime)*
- **Code:** `SoloSync.prepare` (`SoloSync.kt:99-130`).
- **What happens:**
  - If `config.bin` can't be decrypted, the code treats the solo group as non-existent and calls `createGroup`, overwriting config.bin.
  - The code itself says its own blobs become unreadable after a state restore, so this probably happens after every restart. Earlier history becomes undecryptable.
- **Related race:** both `FindMeApp.kt:120-129` and `prepare` (l.83-96) can assign `MlsEngines.soloEngine`.
- **Fix:**
  - Distinguish "missing" (404) from "undecryptable".
  - Never overwrite when the file is merely undecryptable.
  - Use a single engine initialisation (`Mutex`/`lazy`).

### A0-5. Only one MLS engine and one state, but the UI allows several groups
- **Code:** `MlsEngine.kt:62`, `SecureStore.kt:49`, `HomeActivity.kt:103-150, 353-367`.
- **Effect:** creating, joining or switching groups overwrites the previous group's state, so earlier groups become cryptographically dead.
- **Fix:** keep an engine and a persisted state **per groupId**. Until then, hide multi-group in the UI.

### A0-6. Leaving a group regenerates the device memberId
- **Code:** `clearGroupSession` removes `KEY_MEMBER_ID` (`SecureStore.kt:1060`). That key is shared with `getOrCreateMemberId` (l.266-270).
- **Effect:** the solo folder `FindMe/solo/<memberId>` changes and the old history is orphaned.
- **Fix:** use a separate key for the stable device id, plus a migration.

### A0-7. Other main-thread work (ANR when the UI is in use)
- **`MapActivity.kt`:**
  - l.605-629: the 45 s trace poll decrypts and parses the trace on `Dispatchers.Main`.
  - l.886-892 `showTrace`, l.738-742.
  - l.941-1041 `drawHeatmap`: **one Polyline annotation per segment**.
  - l.646 `logEvent` on main.
  - **Fix:** load and parse on IO, build the geometry off the main thread, render with a single `GeoJsonSource` + `LineLayer` (data-driven colour). Cache settings in memory.
- **`SettingsActivity.kt:289-291`:** the diagnostic export (2 MB log + traces, `toString(2)`) runs on the UI thread. Move it to IO and show a progress indicator.
- **SecureStore reads in `onCreate`/`onResume`:** `HomeActivity` (≈20 call sites), `SettingsActivity` l.494-553 (≈25 loads, plus a save on every keystroke), `AccountActivity`, `GroupAdminActivity`. Load them through a ViewModel on IO.
- **`FindMeApp.kt`:**
  - l.94: `System.loadLibrary("maplibre")` (13 MB) runs on every process start, including alarm wakes. Load it lazily in MapActivity.
  - l.66-83: the "watchdog" runs on the main looper, so it captures its own stack. Replace it with `ApplicationExitInfo.getTraceInputStream()` (API 30+) to collect real ANR traces at the next start.

### A0-8. Foreground service robustness
- **Code:** `LocationForegroundService.kt:77-111`.
- **Problems:**
  - `onCreate` builds `MovementDetector`, which reads SecureStore on main, **before** `startForeground`.
  - Exceptions from `startForeground` are rethrown, which crashes the app (Android 12+ `ForegroundServiceStartNotAllowedException`, Android 14 `SecurityException`).
  - l.117-123: if the MLS engine isn't ready yet (cold sticky restart), the service **stops permanently** (B1).
- **Fix:**
  - Call `ServiceCompat.startForeground(…, FOREGROUND_SERVICE_TYPE_LOCATION)` first thing.
  - Catch the exception and `stopSelf`.
  - Await engine init instead of exiting.
  - Consider `START_NOT_STICKY`.

### A0-9. History upload: quadratic traffic and data loss
- **Code:** `PublishSerializer.appendHistPoint` (`PublishSerializer.kt:208-234`).
- **What happens:**
  - Each point does a GET plus PUT of the **whole day's file**.
  - Any GET error is treated as 404, so a transient error **overwrites the day file with a single point**.
  - `SoloSync.backupLocalTrace` repeats this per point on the first login.
- **Fix:**
  - Only a real 404 means "empty".
  - Use `If-Match` ETags.
  - Store one file per hour or per batch (also reduces the metadata leak, see A1).

### A0-10. Other bugs
- `WebDavClient` builds **a new OkHttpClient per instance** (`WebDavClient.kt:49, 64-71`): no connection reuse, a TLS handshake every time. Use one shared client.
- Unsynchronised read-modify-write in `appendTracePoint`, `enqueuePendingPosition`, `logEvent` and `addGroupSession`, called from 3–4 threads, so points and events are lost. This disappears with Room (A0-2) or a single writer.
- `MapActivity`:
  - `mapView.onDestroy()` is never called (native leak on every rotation).
  - The MapView is created in `doOnPreDraw`, so its `onStart`/`onResume` are missed.
- In the service, `speedAgeMs` is always about 0 (l.183 then l.191), so old speeds count as fresh.
- After an error, the service calls `getFreshLocation` a second time (l.275): another 15 s.
- `SettingsActivity.confirmDeleteTrace` uses an unscoped `CoroutineScope` (l.421).
- Logout (`AccountActivity.kt:93-98`):
  - no confirmation;
  - doesn't stop the service or alarms or reset the engines;
  - doesn't revoke the app password (`DELETE /ocs/v2.php/core/apppassword`);
  - wipes the local trace, which ADR 17 calls the primary store.
- Pairing (the Android side of the viewer bug, see W0-2):
  - The deep-link path never calls `Pairing.publishIdentityPub` (`SettingsActivity.kt:208, 250-256`), so the viewer waits forever. Fix: publish at the start of `completePairing` (`Pairing.kt:195`).
  - The 20 s wait (`Pairing.kt:219`) is too short; use 60 s.
  - Auto-detect counts `phone-pub.json` as a pending request (`Pairing.kt:208`), so the "no file id" path always fails.
  - The TTL check accepts a `createdAt` in the future.

## A1. P0/P1 — E2E encryption & security

| # | Problem | Fix |
|---|---|---|
| A1-1 | **Desktop pairing can be intercepted by the server (MITM)**: the phone key is fetched from server-writable `phone-pub.json`; a substituted key plus a 6-digit code can be brute-forced offline. The fingerprint is shown *after* the trace has been sealed. | Redesign: the QR carries the viewer's ephemeral X25519 key plus a 128-bit secret; the phone encrypts back to it, which removes `phone-pub.json`. Bind the metadata as GCM AAD. Confirm fingerprints *before* sealing. |
| A1-2 | **A `findme-pair://` deep link silently completes pairing** (exported SettingsActivity). | Accept the code only from the in-app scanner, and always show a confirmation. |
| A1-3 | **Positions are not bound to the MLS sender**: `decryptApplicationMessage` returns `.content` only (`MlsKmpEngine.kt:112`). Every member can write `pos/<other>.bin`, so a member can forge or hide another member's position. | Return the sender leaf. Require sender == file memberId == entry in the committed member map. |
| A1-4 | **Join verification by `sha256(login)` can be defeated**: any member can write `keypackages/<hash>.bin` (shared folder, perms 15). | Check the file owner (`oc:owner-id` via PROPFIND) == expected uid. Put the uid in the MLS credential. |
| A1-5 | **The joiner accepts any Welcome in `mls/`** (`GroupRepository.kt:253-266, 316-321`), so it can be pulled into an attacker's group. | Check `groupId == invite.groupId` before accepting. |
| A1-6 | **Fuzzy account resolution** (`resolveAccountUid` l.151-158, `contains` / first suggestion): "bob" can resolve to "bobby". | Require an exact uid or e-mail match, and confirm the resolved display name. |
| A1-7 | **Invite link shows no inviter, no group and no server**. After Accept, the position is published automatically. | Show `uidOwner` and the group name. Require an explicit per-group "share my position". |
| A1-8 | **No safety numbers**; `MlsGroupPolicy.Permissive`. | Per-member safety number and QR verification, a warning when a key changes, the MLS epoch authenticator for group-wide comparison, strict policy *(verify what Permissive relaxes)*. |
| A1-9 | **`guardPath` uses `contains("/FindMe")`**, so `/FindMeX/` and `/FindMe/../Documents` pass (the ADR 18 claim is overstated). | `URI.normalize()` plus an exact segment prefix. Never trust PROPFIND hrefs without checking them. |
| A1-10 | **Personal data in `findme.log`**, which is copied to public Download/ on crash: logins, shared uids, WebDAV URLs, Login Flow token URLs, QR contents (`SettingsActivity.kt:189`). | Redact or hash. Never log QR contents or tokens. Keep the log in private storage; export only on request. |
| A1-11 | **Legacy `keystore.sealed`** (sealed with the Murena password, i.e. offline brute force of the account/SSO password) may still be on servers. Docs and the `account_benefits` string still promise it. `keystore.sealed.viewer`, `pairing/*`, `config.bin` and old `solo/<id>` folders are not deleted by "Delete all my trace". | Delete them on upgrade and on "delete all". Add "Unpair". Warn that Nextcloud **versions and trash** keep ciphertexts (or purge them via the trashbin DAV). |
| A1-12 | **Metadata leaks**: the same memberId in every group and in solo; write cadence reveals the motion state; the size of the daily file reveals the fix count; KeyPackage names use an unsalted `sha256(login)`. | Per-group pseudonymous ids, padding to fixed buckets, fixed-cadence batched uploads, salted hashes. |
| A1-13 | **The LoginFlow WebView allows any HTTPS host and has no URL bar.** | Allow-list the server and SSO hosts, and show the host. |
| A1-14 | **`docker-compose.yml:25` uses image `docker.io/binwieder/ntfy:latest`**. The official image is `binwiederhier/ntfy`, so this is a typo or typosquat risk, and it is unpinned. | Fix the name and pin a digest. |

### Signal-inspired roadmap (P2)
- **Safety numbers and QR verification** per member, with a "key changed" warning (A1-8).
- **Disappearing positions:**
  - Retention is enforced by everyone.
  - A **time-boxed share** (15 min / 1 h / 8 h / until I stop), as in WhatsApp.
- **Reduced precision per group:** rounded coordinates or a geohash.
- **Forward secrecy and post-compromise security:**
  - A periodic self-update commit (daily or every N messages).
  - Delete old epoch secrets; keep `decryptFormerEpoch` only within a bounded window.
- **Padding and fixed cadence:** Signal pads messages, and sealed sender has no WebDAV equivalent, so minimise what file names, sizes and timing reveal (A1-12).
- **Linked devices** as separate MLS leaves, added through a QR with an ephemeral key, as Signal does with Linked Devices. Never copy keys.
- **Post-quantum:**
  - mls-kmp supports only ciphersuite 0x0001 (X25519/AES128/Ed25519).
  - Track `draft-ietf-mls-pq-ciphersuites` (ML-KEM-768 + X25519 hybrid).
  - Design ciphersuite agility now: location *history* is exposed to harvest-now-decrypt-later.
- **At-rest security:** Keystore-wrapped database, `dataExtractionRules` (API 31+), optional app lock.
- **Publish a threat model** that says what Murena sees (account, IP, timing, sizes), and seek an external crypto review.

## A2. P1 — Location accuracy, latency and battery

How it works today:
- One `getFreshLocation` per cycle: fused (GMS or microG) HIGH_ACCURACY 5 s, or raw `requestSingleUpdate` GPS+NETWORK, with a 15 s timeout.
- A fix "qualifies" only if it has **speed AND bearing** and accuracy < 20 m.
- **The passive provider is never used.**
- States: STOPPED / WALKING (≥ 0.5 m/s) / VEHICLE (≥ 3 m/s). Upgrades need 60 s, downgrades need 300 s.

Problems and fixes:
1. **Requiring a bearing to qualify:** a stationary phone never qualifies, so the GPS stays on for 5–15 s every cycle. Drop the bearing requirement, and require speed only when moving.
2. **Trip start detected late:**
   - From STOPPED, confirming a move needs a second evaluation 5–15 min later.
   - Fix: when the candidate state is higher than the current one, schedule the next cycle at the candidate's interval (about 30 s).
3. **The GPS is switched on and off for up to 15 s per cycle.** Without assisted GPS (common on degoogled phones), the time to first fix is longer than that.
   - In VEHICLE mode, keep **one continuous request** (about 5–10 s interval, 20–50 m minimum distance) with `setMaxUpdateDelayMillis` batching, and upload once per batch.
4. **Use `PASSIVE_PROVIDER` (free: reuses Google Maps / OsmAnd / Strava fixes):**
   - Register it permanently with a `PendingIntent`.
   - If a passive fix of 30 m or better arrived within the current interval, **skip your own active fix**.
   - This answers your question: **yes**, the app can reuse GNSS fixes produced for other apps. On /e/OS, microG's network fixes also come through the platform NETWORK provider.
5. **Remove `play-services-location`.** It is proprietary, blocks F-Droid and contradicts "no Google". Use instead:
   - `LocationManagerCompat`
   - `LocationManager.FUSED_PROVIDER` when present (AOSP, API 31+)
   - otherwise GPS + NETWORK. On /e/OS, NETWORK = microG + BeaconDB.

   microG's fused client has known bugs with stale fixes (GmsCore #3035, #2949), and CoMaps disables it by default. If you keep it, put it in a separate flavour and cross-check its fixes against GPS. Reference design: the Traccar Client SDK, released July 2026 (FLP if present, LocationManager otherwise, a `preferPlatformProviders` flag). `requestSingleUpdate` is deprecated, so use `getCurrentLocation`.
6. **Battery:**
   - The stopped heartbeat every 1–2 min (a Doze-breaking alarm plus 3–5 HTTPS calls on new TLS connections) is probably **the largest drain**. Default it to 15 min or more, cache `findAccountBase` and `SoloSync`, and share one OkHttpClient.
   - The accelerometer runs continuously on the main looper in the service. Replace it with the wake-up significant-motion trigger plus batched sampling only when needed.
   - The map re-downloads every member file every 45 s. Use ETags / `If-None-Match`.
   - Coroutine `delay` stalls in deep sleep (no wakelock), so cycles overlap with alarms. Use a single scheduler.
   - The heartbeat re-stamps old coordinates with "now" (`Heartbeat.kt:17-27`). Send `last_fix_ts` separately so a phone without a fix doesn't look fresh.
7. **Smoothing:** a constant-velocity Kalman filter (accuracy as measurement noise) plus speed and impossible-jump rejection. Merge it with `PositionPolicy`, and remove the unused `PositionFilter.kt`.
8. **Not recommended:** `GnssMeasurementRequest.setFullTracking` (dual-frequency L5). It disables GNSS duty cycling for the whole device and costs much more power. Use `GnssStatus` for diagnostics only.

How others do it:
- **Life360:** geofence and Wi-Fi/cell when stationary; GPS only after motion is detected.
- **OwnTracks:** Quiet/Significant/Move modes plus passive.
- **e-mission/OpenPATH:** an exit geofence duty-cycles tracking; explicit high-frequency duty cycling *increased* drain.
- **Garmin UltraTrac:** sparse GNSS plus dead reckoning.
- **GPSLogger:** a "passive" mode that borrows fixes from other apps.

## A3. P1 — Motion type detection (walk, run, bike, vehicle…), no Google

Constraints:
- AOSP has **no public activity-recognition API**.
- **microG does not implement Activity Recognition** (GmsCore #2539 is open).
- So the app has to do it itself. Today running and cycling are classified as **VEHICLE** (threshold 3 m/s).

Proposed hierarchical design, cheapest signal first:
1. **STILL:**
   - No GNSS.
   - A wake-up `TYPE_SIGNIFICANT_MOTION` trigger (or `TYPE_MOTION_DETECT`/`TYPE_STATIONARY_DETECT` if present).
   - A passive listener.
   - A slow heartbeat.
   - Optional: `addProximityAlert` around the last position, with hysteresis.
2. **On wake:**
   - Read the `TYPE_STEP_DETECTOR` cadence, plus 10–20 s of accelerometer at 25–50 Hz **batched in the sensor hub** (`maxReportLatencyUs` ≈ 10 s).
   - Steps at 1.4–2.2 Hz means **walk**; above 2.5 Hz with high impact means **run**.
   - High vibration with no steps means a bike or vehicle candidate.
3. **Confirm with speed** (network fix, then GNSS):
   - under 7 km/h: walk
   - 10–30 km/h with no steps and a pedalling periodicity: **bike / e-scooter**
   - over 30 km/h: **vehicle**
   - over 250 km/h, or altitude/pressure profile: plane
4. **Optional on-device ML** (LiteRT/TFLite, runs offline, FOSS-friendly):
   - A model trained on the **SHL dataset** (still/walk/run/bike/car/bus/train/subway, about 86–95% F1 on 60 s windows).
   - Ready-made models: `PhilippMatthes/tmd` (check the licence).
   - Run it only in the ambiguous moving state.
   - Barometer: detects tunnels and subway.
5. **Hysteresis:** N agreeing windows before switching state. Map each state to a location strategy:
   - still: passive only
   - walk: 2–5 min balanced
   - run/bike: 30–60 s GNSS
   - vehicle: continuous GNSS with batching
6. Add `ACTIVITY_RECOGNITION` permission handling (needed for the step sensors on API 29+). Add per-mode markers on the map and per-mode segment colours in the trace.

## A4. P1 — UX

1. **Members can't be identified on the map** (an emoji plus a time). Show a name, colour or initials, and a member list.
2. **Excluding a member is effectively impossible:** it needs the full 32-hex id typed by hand, the member list is never updated after approvals, and there is no confirmation. Build the list from `engine.memberIds()` plus the uid map, with an "Exclude" button per row and a confirmation.
3. **The join flow is long, and the admin isn't notified of pending requests.**
   - Auto-approve requests that match a declared member.
   - Show a "join pending" status card.
   - Restore "copy invite link". `no_mail_app` points to an action that no longer exists.
   - Consistent wording: login vs e-mail.
4. **First launch stacks 4 dialogs** (onboarding, permission, welcome, tour). Sequence them, with a prominent disclosure **before** asking for background location.
5. **OnboardingChecker:** one row per missing item, each with its own action and live status. "Don't show again" must not hide critical problems.
6. **Recording and sharing are coupled in one FAB.** Separate "record my trace" from "share with <group>", and show a "sharing with X" banner.
7. **Map:**
   - "Live" hides the other members.
   - Auto-follow resets the zoom to 15.
   - Grey out stale positions by age.
   - De-emphasise multi-km accuracy circles.
   - The trace panel's hard-coded colours break dark mode.
8. **Accessibility:** 22 dp status icons (use 48 dp), Toasts (use Snackbar/inline), list rows without a role or ripple.
9. **i18n:** about 51 hard-coded strings and only English. Add `values-fr`, and show friendly error messages instead of raw `e.message`.
10. **Settings:**
    - 20 raw engineering fields, saved on every keystroke (typing "15" saves "1"). Move them to an "Advanced" screen with validation, sliders and "reset".
    - Retention never reaches `config.bin` or the other members.
11. **Misleading copy:** the tour points to wrong button positions, `account_benefits` describes a removed feature, `delete_all_trace_confirm` overpromises.
12. **Empty states:** replace the "No positions yet" Toast on every refresh with an overlay. Pending-join errors are silently swallowed.

## A5. P2 — Dead / legacy code, build hygiene

- **Remove the legacy public-link design** (ADR 19 replaced it): `DavMode.PUBLIC_LINK`, `GroupSession.publicToken/publicPassword`, `DavCredentials.PublicLink`, the PUBLIC_LINK branch in `GroupSync.forSession`, the `InviteLink` token/pw parameters, and the public.php branch of `guardPath`.
- **Functions with no call sites:**
  - `WebDavClient.createPublicShare`, `publicBase`, `listOutgoingShares` / `OutgoingShare`
  - `MlsEngine.exportKeyPackage`
  - `SoloSync.publishSealedTrace`
  - `Pairing.listPendingPairingIds` (or use it to fix the auto-detect bug)
  - `SecureStore.loadPairingIdentityPub`, `removeExpectedMemberEmail`
  - `GroupRepository.countPendingKeyPackages` (wrong file names)
- **Unused classes:** `location/PositionFilter.kt`; the unused HandlerThread in `SignificantMotionWatcher` (l.47).
- **Unused values:**
  - `CreatedGroup.keyPackage`: a KeyPackage is generated for nothing.
  - `Invite.server` is parsed but ignored, so cross-server invites fail silently.
  - `OnboardingChecker.KEY_DISMISSED`.
- **Wrong KeyPackage names:** `leaveGroup` and `removeMember` delete `keypackages/<memberId>.bin`, but the files are named by emailHash.
- **Unused imports** in MapActivity, SettingsActivity, Pairing and MlsKmpEngine.
- **Unused resources:**
  - Drawables: `ic_check`, `ic_paste`, `ic_refresh`, `status_dot_ko`.
  - 17 strings: clipboard and copy-invite leftovers, among others.
- **Stale or misplaced KDoc:** GroupRepository l.355-361, SettingsActivity l.35-44 and 573, MapActivity l.274 and 502-505, HomeActivity l.319-322. Also French comments (build files, PositionFilter, SoloSync, LoginFlowActivity, MurenaClient, server/docker).
- **The `MlsEngine` interface has a single implementation**, and callers downcast it. Keep it only if it gains the per-group and sender-identity API (A0-5, A1-3).
- **`server/` + `docker/`** are a stub (`/api/health` only, `TODO(MVP)`). Move them to a `v2` branch, or at least fix the ntfy image.
- **Build:**
  - **targetSdk 34 → 35/36** (Play requirement).
  - compileSdk 37 with AGP 8.5 needs a suppression flag: upgrade AGP.
  - Kotlin 1.9.24 plus `-Xskip-metadata-version-check` to consume mls-kmp built with Kotlin 2.4 is fragile: upgrade to Kotlin 2.x.
  - **`proguard-rules.pro` is missing**, while minify is on, so there are no keep rules for mls-kmp, zxing or org.json (risk of release-only crashes).
  - **The release is signed with the debug keystore** (`build.gradle.kts:24-36`, CI `DEBUG_KEYSTORE_B64`). Use a dedicated key, and fail the build if it is missing.
  - versionCode 25 ≠ versionName beta26.
  - Build a GMS-free `fdroid` flavour.
- **TODOs:** only 3, all for UnifiedPush/V2 (`build.gradle.kts:98`, `AndroidManifest.xml:115`, `server/src/index.ts:41`). There is no FIXME, HACK or XXX.
- **Tests:**
  - Add: GroupRepository join/approve/remove, GroupSync, `InviteLink.parse`, `guardPath`, pairing auto-detect, multi-group, MLS persistence.
  - `SealedKeyTest` covers a path the app no longer uses.
- **Docs:**
  - ARCHITECTURE, BACKEND-WEBDAV and the README still describe public links and a group `hist/`.
  - DECISIONS has two ADR "15"s and ADR 16 is not marked superseded.
  - There is no ADR for pairing.

---

# PART B — FindMe Viewer (Electron webapp)

## W0. P0 fixes

### W0-1. Why the button is unavailable at the end of pairing (confirmed)
- **Code:**
  - `src/main.js:1726-1730`: `setModalBusy(true)` disables **every** `.modal-actions` button except Cancel, **including `pairModalClose`**.
  - It is called in `renderCheckStep()` (l.1733), i.e. when you click "Connect" in step 1.
  - **`setModalBusy(false)` is never called anywhere.**
  - At the end, `renderDoneStep` and `renderFailedStep` (l.1785-1813) hide Cancel and un-hide Close (`hidden = false`) but leave it `disabled`.
- **Result:** the only button is greyed out, there is no Esc or overlay click, and the full-screen overlay (`style.css:178`) blocks the app until a reload.
- **Why it seems intermittent:** when the viewer was already connected (auto-reconnect), step 1 is skipped and Close works.
- **Fix:**
  ```js
  // after the connection check succeeds (renderQrStep / startPairSession):
  setModalBusy(false);
  // defensively in renderDoneStep(), renderFailedStep() and openPairModal():
  $('pairModalClose').disabled = false;
  $('pairModalCancel').disabled = false;
  ```
  Also remove the duplicated lines 1794-1795, and add an Esc key and overlay-click handler.

### W0-2. Other ways pairing never finishes (spinner forever)
1. **QR scanned with the system camera:** the phone's deep-link path never publishes `phone-pub.json` (Android A0-10), so the viewer stays in `wait-key` forever with no timeout (`main.js:1830-1839`).
2. **Race:** viewer polling (3 s) plus PBKDF2 600k plus a PUT must fit inside the phone's 20 s window.
3. **Several phones on one account:**
   - The viewer watches the *first* `keystore.sealed.viewer`/`pos.bin` it finds (`main.js:1846-1856`), possibly another device's folder.
   - `phone-pub.json` is one file per account.
   - Stale-file cleanup deletes only the first match.
4. **A custom `davRoot` breaks pairing**, because the phone hardcodes `FindMe/pairing`. Remove the option.
5. **Structural fix:** the A1-1 redesign (viewer key in the QR, phone encrypts back to it, phone writes its folder path into the reply). This removes 1–3 and the MITM.

### W0-3. After pairing, nothing works on relaunch or refresh
- **`boot()` (l.1940-1950):**
  - It calls `unlock(saved)` **before** `doDavConnect`, so it always fails with "not found".
  - `unlock()` (l.777-783) looks for `keystore.sealed`, while the pairing passphrase only opens `keystore.sealed.viewer`.
  - So you effectively have to re-pair on every launch.
- **`refreshScan()` (l.62) and `showStore()` (l.179):** they use the wrong file and the wrong key, so every 30 s the status shows "Unlock failed: Wrong passphrase". `sealedMtime` is never set after pairing.
- **The `.viewer` copy is written only once by the phone** (`Pairing.kt:250`), so it is a dated snapshot.
- **Fix:**
  - Use `keystore.sealed.viewer` everywhere, and connect before unlocking.
  - On the phone, keep the viewer passphrase (Keystore-encrypted) and re-seal `.viewer` on each publish. Otherwise, clearly label the trace as a "snapshot of <date>".

### W0-4. Security (P0)
- **The server can be crashed by any web page (confirmed):** `server.js:261` `decodeURIComponent` throws on `GET /%E0%A4%A`. Wrap it in try/catch and return 400.
- **The local API has no access control:**
  - DNS rebinding and CSRF (`POST /api/webdav/login` with a text/plain body) let a remote site read or write WebDAV through the proxy, or switch the session to an attacker server.
  - **Fix:** a random token at startup, passed to the page and required in a header. Check `Host` == `127.0.0.1:<port>` and check `Origin`.
- **Electron navigation:**
  - There is no `will-navigate` guard and no `setWindowOpenHandler`.
  - Clicking the OSM attribution link loads openstreetmap.org **with the preload**, so the remote page gets `electronSecret` and `electronWebdav` (passphrase and app password) and `readImport`.
  - **Fix:** `will-navigate` → `preventDefault`, open external links with `shell.openExternal`, and check `senderFrame.url` in every `ipcMain.handle`.
- **`findme-import-read` (main.cjs:397-402) reads any path:** any XSS becomes arbitrary local file read (`~/.ssh/id_rsa`). Restrict it to files picked through `dialog.showOpenDialog` in the main process.
- **XSS:**
  - Leaflet `bindTooltip`/`bindPopup` render HTML. `fmtTs` returns the raw timestamp string when the date is invalid, so an imported backup containing `<img onerror>` runs script.
  - `escHtml` doesn't escape quotes but is used in attributes.
  - `renderPhaseTimeline` (l.1189) outputs `ph.cat` unescaped.
  - **Fix:** escape everything; make `escHtml` handle non-strings and escape `"` and `'`.
- **No CSP:** add `default-src 'self'; img-src 'self' data: https://tile.openstreetmap.org; style-src 'self' 'unsafe-inline'; connect-src 'self'`.
- **Secrets:**
  - The WebDAV app password is stored at connect time, in **plaintext `sessionStorage`** in browser mode.
  - Cancel, Disconnect and "Forget saved account" don't clear it.
- **Pairing code** uses `Math.random()` (l.1742). Use `crypto.getRandomValues`.
- **`x25519.js`** doesn't reject an all-zero shared secret (confirmed). Add the check.

## W1. P1 — Bugs and robustness
- `refreshScan` (l.52-53) doesn't check `r.ok`. A 502 then makes `renderTree(undefined)` throw, so the UI shows "Connection failed" although the login worked, plus an unhandled rejection every 30 s.
- `pollPairing` race: cancelling during an in-flight request means `pairing` is null and a TypeError is thrown twice.
- `server.js:224-238`:
  - the PUT handler has no try/catch (unhandled rejection);
  - no body size limit;
  - a logout during the await gives a TypeError.
- `davJoin` (l.91-97) doesn't encode segments: `#`, `?` and spaces break, and `%2e%2e` gets past the `..` check. Apply `encodeURIComponent` per segment.
- **Performance:**
  - `davScan` (l.136-144) downloads every `hist/*.bin` (up to 5 MB) every 30 s just to count points. They are MLS-encrypted, so the parse always fails. Remove this.
  - PROPFINDs run one after another; parallelise them.
- PBKDF2 600k freezes the UI for about 1 s. Run it in a Web Worker.
- `toPtsLocal` throws if `timestamp` is a number.
- **Dependencies:**
  - **Electron 33 is end-of-life** (Chromium CVEs). Upgrade to a supported major; Chromium 133+ has native X25519 in WebCrypto, so `x25519.js` can be dropped.
  - Bump esbuild (0.17 has an advisory) and electron-builder.

## W2. P2 — Dead code & repo hygiene
- **`src/main.js`:**
  - `fetchJsonFile` (l.167) and `lastRawFeatures` (l.702) are unused.
  - `passphrase`/`unlockBtn`/`secretHint`/`unlockStatus` refer to elements that no longer exist in the HTML (l.778-806, 1552, 1558, 1976).
  - The `silent` parameter of `cancelPairing` is ignored.
  - The `#phonePubInput` manual key-paste field (l.1761) is confusing and lets users paste an attacker's key: remove it.
  - The header comments (l.1-4) are stale.
- **`src/decrypt.js`:** the `traceFeatures` export is unused; some messages are in French.
- **`server.js`:** the comment at l.42 is misplaced.
- **`electron/main.cjs`:** the comment at l.9 (`FINDME_DATA_DIR`) is stale.
- **`package.json`:**
  - The `leaflet` npm dependency is unused (Leaflet is vendored).
  - `build.files` includes `src/`, which is not needed at runtime.
  - `npm test` needs a running server.
- **`public/bundle.js` is committed build output** (currently in sync). Either git-ignore it and build in CI, or add a CI check that it matches the source.
- **README is stale:**
  - It describes the old local mirror `C:\share-murena\FindMe` and `FINDME_DATA_DIR`, and the removed passphrase/Unlock UI.
  - It says "import plaintext .geojson", but the UI only accepts backup JSON.
  - `test/scan.test.js` doesn't exist.
  - It says OSM tiles are the "only external requests", which is false.
- **CSS:** `style.css:202` `.modal-card p:has(button)` right-aligns the "use the 6-digit code" button, which overrides its intended centring.

## W3. P1/P2 — UX
- **Pairing modal:**
  - Esc and overlay click to close; step numbers.
  - Keep the e-mail when the connect step fails (l.1721).
  - Show progress in step 2.
  - Center the QR.
  - A timeout with help text in `wait-key` ("open FindMe → Settings → Pair, signed in to Murena").
- **Fingerprint:** show it on both sides with a "Matches / Doesn't match" choice **before** the passphrase is sent.
- **After pairing:**
  - Show "snapshot dated <exportedAt> / last updated".
  - Auto-select the paired device's folder.
  - Make relaunch work (W0-3).
- **Errors:** clear messages for 502 and expired credentials, with retry. Use one status area instead of `davStatus` serving two places.
- **Accessibility:**
  - `aria-label` on emoji-only buttons (🎯 ☰ ◀ ▶).
  - The modal needs `role="dialog"`, `aria-modal`, a focus trap and focus restore.
  - `aria-live` on the pairing body.
  - A visible hint for ← → navigation.
  - Low contrast of disabled `#3a4356`.
- **Map:**
  - Tile and decryption loading indicator.
  - Date-range and fit-to-trace controls for the timeline.
  - Per-mode segment colours, once A3 exists.

---

# PART C — Name: keep "FindMe" or rename?

**Recommendation: rename now, while the app is still in beta (v0.1.x, not yet on F-Droid).** The cost of renaming only grows afterwards.

Why:
- **"FindMe – Location Share" on Google Play** (`com.location.track.find.gps`, 1M+ installs) does exactly the same thing, plus another "FINDME" child-tracker app and many GitHub "findme" repos.
- **Very close to Apple's registered "FIND MY" trademarks** (USPTO 6897811, 6903635…) and to Google's former "Find My Device".
- **FMD "Find My Device"** (`de.nulide.findmydevice`) is on F-Droid and targets the **same no-Google audience**. Users will confuse the two.
- **The package `org.findme.app` uses a domain you don't own** (findme.org), and F-Droid prefers ownership of the reverse-DNS domain. Even if you keep the name, change the applicationId to something like `io.github.vipemee.<name>`.
- ADR 1 ("name not reserved for open source") is true legally for the code, but not for app-store listing, search discoverability or trademark objections.

Candidates (a quick web search found no location-app hits; **check EUIPO/INPI/USPTO, F-Droid, Play and GitHub before choosing**):
- **Waypact**
- **Hushtrail**
- **Waymesh**
- **Clavis** (or **Clavis Map**, from the Latin for "key", fits E2E)
- **Ostra**
- Ideas not yet checked: Tandmark, Kinward, Seelpath, Nidmap

Names already taken in this space (avoid): Kinfold, Covey, Cairn, Konvoi, Sigilo, VeilMap, SealPoint, Nearkin, TraceLock, Hearthmap, Lodestar.

When renaming, change together: applicationId, the deep-link schemes (`findme://`, `findme-pair://`), the WebDAV root `FindMe/` (with a migration), the repos, the viewer `appId`, and the docs. Do it in **one** release, ideally together with the A0 storage migration.

---

# Suggested sequencing

| Sprint | Android | Viewer |
|---|---|---|
| 1 (stability) | A0-1 receiver, A0-8 FGS, A0-7 main thread, shared OkHttp, heartbeat ≥ 15 min | W0-1 Close button, W0-4 server crash plus Electron navigation/IPC/CSP/XSS |
| 2 (data integrity) | A0-3 MLS persistence, A0-4 solo recreate, A0-6 memberId, A0-9 hist upload, A0-2 Room migration | W0-3 relaunch/refresh, W1 robustness |
| 3 (crypto) | A1-1/A1-2 pairing redesign, A1-3 sender binding, A1-4/5/6/7 join hardening, A1-9 guardPath, A1-10 logs | Pairing redesign (viewer side), fingerprint gate, drop phone-pub/manual paste |
| 4 (location) | A2 passive provider, drop GMS / fdroid flavour, continuous GNSS in vehicle, candidate-based scheduling | — |
| 5 (motion + UX) | A3 motion detection, A4 UX, A0-5 multi-group | W3 UX, Electron upgrade |
| 6 (release hygiene + rename) | A5 cleanup, targetSdk, signing, proguard, Kotlin 2, docs; **rename** | W2 cleanup, README, CI build |

---

# Status and residual actions — Android (2026-12-08, after beta26-dev29)

Detailed per-item notes (version, what was done) are in the shared TODO, section `# App`. Everything up to `b1bc877` is committed locally, **not pushed** (pushed with the beta27 release). The user's device test list is in `TEST-CHECKLIST.html` (git-ignored, repo root).

## Done
- **Sprints 1–4:** A0-1, A0-3, A0-4, A0-6, A0-8; A1-1 (phone side), A1-2 to A1-13; A2-1 to A2-5; fixed upload schedule (A1-12, optional).
- **Sprint 5 so far:** A0-5 (one MLS engine and state per group), A4-2 (member list with exclude + confirmation), A4-11 (tour, account text), A4-12 (empty states, friendly errors).

## 0. Gate before more group work — user device tests
Many group changes have never run with a real group: per-group MLS state (A0-5), verify members / safety numbers, per-group member ids and salted hashes (A1-12), the strict admin-only MLS policy, the map ETag cache, the named member list, background join. **Read the user's results in `TEST-CHECKLIST.html` (and the logs they send) first, and fix what failed before continuing.**

## 1. Rename (user's decision, see the checklist's answer)
- If the user renamed the GitHub repos (`findme` → `hopmap`, `findme-viewer` → `hopmap-viewer`) and the folders: check `git remote -v` in both, update paths in `AGENTS.md`, docs and `.claude/skills`, rebuild, and check Claude's memory folder was carried over.
- Still open, user side: trademark / domain check for "HopMap", optional frog icon.

## 2. Sprint 5 — remaining
| Item | What is left |
|---|---|
| A4-1 | Identify members on the map: name / colour / initials, member list, tap to focus (also TODO: per-user icons, per-group colours). |
| A4-3 | Join flow: auto-approve declared members, pending card, copy invite link. |
| A4-4 / A4-5 | First launch: one sequence of dialogs, prominent disclosure before background location; OnboardingChecker per-item rows. |
| A4-6 | Separate "record my trace" from "share with &lt;group&gt;". |
| A4-7 | Map: live mode keeps members, follow keeps zoom, stale greying, accuracy circles, dark mode. |
| A4-8 | Accessibility: 48 dp targets, Snackbar instead of Toasts, roles / content descriptions. |
| A4-9 | i18n: externalise the remaining hard-coded strings (HomeActivity, GroupAdminActivity…), `values-fr`, use `FriendlyError` everywhere `"Error: ${e.message}"` is shown. |
| A4-10 | Remainder: retention change propagated to `config.bin` and the members; maybe sliders. |
| A3 | Motion type detection (walk / run / bike / vehicle) without Google; per-mode markers and colours; needs real-world tests. |
| Admin UX | Pick a group first, then show its admin actions (TODO item). |

## 3. Partial items carried over
- **A0-2:** small secrets still in security-crypto prefs; move them off (trace / events / outbox already in SQLite).
- **A0-7:** remaining main-thread work.
- **A0-9:** history upload follow-ups (see TODO notes).
- **A2-6:** single scheduler; batched accelerometer.
- **A2-7:** Kalman smoothing merged into PositionPolicy, remove PositionFilter — do it with the user watching the results.
- **A1-1:** pairing — viewer side belongs to the viewer agent.
- **Viewer:** display `last_fix_ts` ("position measured") — viewer agent.

## 4. Sprint 6 — release hygiene
- A5 cleanup: legacy public-link code, dead functions / classes / resources, wrong KeyPackage names, French comments.
- A5 build: targetSdk 35/36, AGP + Kotlin 2.x, `proguard-rules.pro`, versionCode alignment.
- A5 tests (GroupRepository, GroupSync, InviteLink, guardPath, pairing, MLS persistence) and docs (ADRs, architecture, "server-free on Murena Workspace" explanation).

## 5. Release beta27 (on the user's "go")
Bump to `0.1.0-beta27`, update `WHATSNEW.html` (dev14 → dev29+ novelties by category), push branch + tag, check the CI signing (`release keystore restored`, cert fingerprint `0dfc3f4c…`), install on the dev phone, upgrade-over-beta26 test.

## 6. Design review: bring the "Pond" look and the multi-phone display to the whole app (2026-12-08)

**Reference:** `HOPMAP-ICON-CONCEPT.html` (the concept) and what the viewer already built from it (`hopmap-viewer`: tokens in `public/style.css`, `DEVICE_STYLES` / `frogShapes` / `addHopTrace` in `src/main.js`, "Phones" list with an eye per phone). Reviewed from screenshots of beta29 on the dev phone (map, group, settings) and the layouts.

### What the app looks like today
- **No design system.** `colors.xml` has 3 colours; the theme is the stock `Theme.Material3.DayNight`, so everything is default purple (switches, buttons, links) and a black action bar. The launcher background is blue (`#2962FF`): the app does not look like the viewer, and the frog identity exists only in the viewer.
- **Map:**
  - Other members are default **red pins** with a time in the title: no identity, no colour, no legend (A4-1).
  - A pill of 3 round icons at the top has no label and an unclear meaning.
  - 3 floating buttons in 3 different colours (white, blue, slate) with no grouping.
  - No list of members, and no way to hide or focus one.
  - Plain straight lines for traces, while the concept has dashed hop arcs and lily pads.
- **Group screen:**
  - The title "Group" appears twice (toolbar and heading).
  - The role is shown as a raw enum, `(MEMBER)`, with a text triangle as an expander.
  - "Create group" and "Leave group" have the same filled style, so a destructive action looks like the main one.
  - Hints are cut off in the field ("…invite (c").
- **Settings:** a long list of dropdowns where basic and "reference values (advanced)" are mixed, with long privacy paragraphs in body text (A4-10).
- **Strengths to keep:** Material 3 base, dark mode already works, the privacy wording is clear, and every screen has the same toolbar.

### Target: one design language, shared with the viewer
1. **D0 - Tokens.**
   - Write one tokens file (frog green `#2e8b57`, button fill `#247a4c`, lily pad `#5fae7a`, water blue `#2b6a96`, surfaces and ink as in `style.css`), used by both repos so they cannot drift (a `DESIGN-TOKENS.md` in `hopmap/docs`, the viewer links to it).
   - On Android: `colors.xml` + `values-night`, a `Theme.HopMap` on top of Material 3 (primary, containers, surface, 10 dp shapes), themed top bar and status bar.
   - Adaptive icon from the viewer's `icon.svg`, replacing the blue background.
2. **D1 - Animals instead of pins.**
   - Port `frogShapes` (frog, toad, tadpole, tree frog) to Android bitmaps registered as MapLibre images, one per style.
   - The silhouette differs as well as the colour, so it works for colour-blind users and small markers.
   - Add the initials or first name under the marker.
3. **D2 - Several phones of the same user, as in the viewer.**
   - Every device gets its **own animal and colour**, also two phones of one account. Remove the "one dot per account" merge from beta29 for the user's own devices; for other users keep one dot per account, unless they also choose to show their devices separately.
   - A **"Phones and people" panel** (bottom sheet): first "Me" (this phone) and my other phones, then the other members. One row each: animal, name, "seen 2 min ago", an **eye** to show or hide it, a tap to focus it on the map. "Fit" covers every visible one.
   - The animal is assigned once per member id and **stored** (the viewer lists "persist the choice" as open): `SecureStore` map memberId to style, first free style first. Needs more than 4 styles for a group: define 8 (4 animals x 2 colour sets) and decide the rule when it overflows.
4. **D3 - Traces:** dashed hop arcs with fading lily pads (one GeoJSON layer, arcs computed off the main thread, as in the viewer), the animal on the latest point, and the hop animation on the timeline.
5. **D4 - Map chrome:** one themed top bar; one group of 3 buttons with labels or tooltips (locate, trace, share) in the Pond colours; a calm status pill; an empty-state card with a call to action ("Create or join a group"), as in the viewer.
6. **D5 - Group and admin screens:**
   - Cards per group, with a role chip (Admin / Member) in place of the raw text.
   - Destructive actions (leave, delete, exclude) in an outlined danger style.
   - In the admin page, the status chips of members that beta28 added (joined, waiting, share failed) in the Pond palette.
   - Create-group fields with visible hints.
7. **D6 - Settings:** Basic screen plus an "Advanced" screen (links A4-10), grouped cards, short help text with a "Learn more" link, using the same tokens.
8. **D7 - Dark mode:** a dark pond theme (the viewer lists a dark map style as open too) and a night map style.
9. **D8 - Accessibility and language:** 48 dp targets, contrast checks of the tokens (the viewer already checked the button fill: 5.3:1), content descriptions on the animals, French (A4-8, A4-9).

### Status (2026-12-09, 0.1.0-beta29-dev3)
- **Done and checked on the dev phone:** D0 theme and tokens (light and dark, icon), D1 animal markers, D2 per-phone animal and colour with persisted style, "Phones and people" panel (focus, show/hide, persisted), danger style for "Leave group".
- **Built, not yet seen on screen:** D3 dashed hop arcs in trace mode (dev4); the phone is stationary so the trace has no hops to show.
- **Remaining:** D3 lily pads and hop animation, D4 map button colours and empty-state card, rest of D5 (cards, role chips), D6 settings split, D7 night map style, D8 French.

### Order and rules
- Do **D0, D1, D2 first** (identity and the multi-phone panel; this is where users feel the difference and it closes A4-1), then D3-D5, then D6-D8.
- Do this **before** section 7, because the "refresh now" and "live view" actions land in the new map chrome and the Phones panel.
- Nothing hard-coded for behaviour: palette sizes and animal styles are design data, but all intervals stay settings.
- Check each step on the dev phone, with two phones on one account and one group with another account, in light and dark.
- Open decisions for the user: the number of styles per group; whether a user's several phones merge for other users (default merged); whether to ship the animals as vector drawables or generated bitmaps (default: generated, one source of truth with the viewer).

## 7. Speed up the display of other members (found in the beta29 two-phone test)

**Symptom:** the test worked, but another member (or the second device) appears on the map only after a couple of minutes.

**Where the time goes today** (the delays add up):
1. The background position cycle runs about every 60-100 s while walking (longer when stopped).
2. The map re-reads `pos/` only every `loadMapPollMs` (45 s by default).
3. After an approval, the admin's position is republished only at its next cycle, and the new member's first position only at theirs.
4. The new member completes the join only at the next check of the waiting screen (the map poll interval), and the admin has to open the app and tap "Process join requests" (see A4-3).

**Fixes** (every interval below must be a user-editable setting, never a constant):
1. **Publish immediately on events:** the admin republishes its position right after approving a member (new epoch), and a new member publishes its first position right after the join completes.
2. **Refresh when the map opens or resumes:** one immediate `syncPositions(all = true)` instead of waiting for the next poll, plus a visible "refresh now" action.
3. **Live view:** while the map is on screen, shorten the position cycle and the poll to a "live interval" setting (a few seconds). Back to the normal intervals when the screen is closed, to save battery.
4. **Cheap polling:** poll with a PROPFIND on `pos/` only (ETag compare) and download only the files that changed, so a short interval costs little traffic.
5. **Faster join:** a shorter check interval on the join-waiting screen (own setting), and for the admin auto-approve declared members from the background cycle (A4-3) so nobody has to tap "Process join requests".
6. **Optional:** a notification to the admin when a join request is pending (no Google push available; use the cycle).

**Acceptance:** measure the delay from "position published on phone A" to "dot moved on phone B", with the screen on and with the screen off, and record both in the test checklist. The target values are settings with sensible defaults, not hard-coded.

**Done (dev5):** fix 2 in part: the map poll now syncs as soon as the map opens (it used to wait one interval) and redraws the markers after every poll (it used to fetch and discard the result). Not measured yet; fixes 1, 3-6 remain.

**Done (dev6):** fix 1 (position republished right after a join completes in the foreground or background, and after the admin approves members) and fix 3 in part (map poll default 45 s to 20 s, still the user setting "map poll"). Not measured; needs the two-phone test. Remaining: 4, 5, 6 and a separate live interval for the position cycle.

**Already done (beta29):** decrypted positions are cached (an MLS message key can be used only once), the publish guard is per group and per epoch, and a second device of the same account is shown as its own dot.


## Imported from the personal TODO file (2026-12-09)

Source: `FindMe TODO.md` (imported items were removed from it; backup in `C:\data\vincent\github\FindMe-TODO.backup-2026-12-09.md`). Items marked `[~]` carry their progress notes; some overlap items of the sections above (same A*/W* ids): merge when working on them.

- [ ] motion/phase validation method — APP side: same computation in MovementStateMachine (or a validator pass) over the same stamped fields (movement, speed_mps, steps, accuracy_m, sampling_interval_ms) and the same settings thresholds, so the phone can re-stamp or flag points/phases itself
- [ ] Motion type should be refined afterwards using a few points to confirm or not the individual points
- [ ] add device model in murena backup so that if a user has many device, he can see its device name in desktop webapp
- [ ] in live mode, move bearing arrow live
- [ ] send logs to the developer on github
- [ ] make github participation easy
- [ ] detect parking
- [ ] split the trace into transport / rest / sport sequences
- [ ] view the trace day by day
- [ ] choose the heatmap: frequency, speeds, freshness
- [ ] per-user max sharing duration and recording-off periods
- [ ] route to a pinned map point via the default navigation app (handle if not being installed)
- [ ] "find me" mode: pick a meeting point + people, zoom to fit all positions, refresh every seconds for 15 min (with extend prompt)
- [ ] GPX export
- [ ] reconcile encryption and sharing: group-specific encryption key?
- [~] A0-7 main-thread work (beta26-dev4: trace poll/refresh/trace button load+parse on IO, heatmap geometry on Default and rendered as ONE GeoJsonSource + LineLayer; manual_refresh logEvent on IO; diagnostic export built/written on IO; maplibre preload only for UI process starts; watchdog now samples the main stack from a background thread (watchdog_block_ms) + ApplicationExitInfo ANR traces logged at next start. REMAINING: SecureStore reads in HomeActivity/SettingsActivity/AccountActivity/GroupAdminActivity onCreate → ViewModel on IO)
- [~] A2-6 battery (beta26-dev4: stopped heartbeat default preset 15–30 min, findAccountBase cached, shared HTTP client. beta26-dev23: heartbeat now sends last_fix_ts (time of the last real measurement) beside the refreshed replaced_timestamp; the phone map shows "position measured <time>" in the marker details. VIEWER: should show last_fix_ts too)
- [~] A0-9 hist upload (beta26-dev6: only a real 404 = empty (typed NotFoundException), If-Match / If-None-Match:* conditional PUT with 412 retry; backupLocalTrace batched to one append per day using each point's own day. REMAINING: per-hour/batch files — needs a hist format change coordinated with the viewer agent)
- [~] A0-2 trace/events/outbox to Room (append-only, encrypted); secrets only in encrypted prefs (beta26-dev12: store/TraceStore.kt = framework SQLite, no new dependency, each row AES-256-GCM with a non-exportable Keystore key, dedup via Keystore HMAC of the timestamp, retention by UTC day; transactions fix the lost-update race; outbox dequeues by row id; one write per point (publish paths no longer re-write); one-time migration verified on the dev phone (5 filtered, 18 raw, 7 events moved, legacy keys removed). REMAINING: move small secrets off deprecated security-crypto)
- [~] A1-1 pairing redesign — with viewer agent (beta26-dev11: PHONE SIDE DONE — Pairing.kt v2: scan → confirm → code check → seal; v1 removed; periodic re-seal of keystore.sealed.viewer (setting viewer_reseal_interval_ms, 1 h); 8 tests incl. RFC 7748 + RFC 5869 vectors; shared test vectors in PAIRING-V2.md §13. Viewer side pending. Earlier, 2026-12-07: protocol spec written, docs/PAIRING-V2.md — QR carries viewer X25519 key + 128-bit secret + exp, phone answers pairing/<id>.resp.json with the viewer passphrase AEAD-encrypted (HKDF, transcript as AAD), 6-digit SAS compared on both screens BEFORE the phone seals. User approved. REMAINING: phone implementation + test vectors (PairingV2Test), viewer implementation by the viewer agent)
- [ ] Signal-style roadmap: time-boxed share, reduced precision per group, periodic self-update commits, linked devices, PQ agility, dataExtractionRules, threat model doc
- [~] A2-6 battery: accelerometer off main looper / batched, ETag on map polling, single scheduler (accelerometer: already on the service's sensor HandlerThread, not the main looper. beta26-dev24: map polling serves unchanged member files (same ETag) from an in-memory cache instead of re-downloading and decrypting them; not checked on device (no group on the dev phone). REMAINING: single scheduler (service coroutine delay vs alarm), batched accelerometer sampling)
- [ ] A2-7 Kalman smoothing merged into PositionPolicy, remove PositionFilter
- [ ] A3 motion type detection (walk/run/bike/vehicle) without Google, ACTIVITY_RECOGNITION permission, per-mode markers/colours
- [ ] A4-1 identify members on map (name/colour/initials, member list)
- [ ] A4-3 join flow: auto-approve declared members, pending card, copy invite link
- [ ] A4-4 first launch: sequence dialogs, prominent disclosure before background location
- [ ] A4-5 OnboardingChecker per-item rows
- [ ] A4-6 separate "record my trace" from "share with <group>"
- [ ] A4-7 map: live keeps members, follow keeps zoom, stale greying, accuracy circles, dark mode
- [ ] A4-8 accessibility (48 dp, Snackbar, roles)
- [ ] A4-9 i18n: externalise strings, values-fr, friendly errors
- [~] A4-10 Settings: Advanced screen with validation, save on commit; retention to config.bin (beta26-dev26: engineering values in a collapsed "Show advanced settings" block with "Reset advanced settings" (confirmation); a value is saved when committed — focus leaves the field, "Done", or the screen is left — never per keystroke; non-positive / non-numeric input refused with an inline error; clean number display; checked on device ("15" saved as 15). User-facing switches (fixed upload schedule, vehicle GPS) stay visible. REMAINING: sliders; retention change propagated to config.bin and the members)
- [ ] A5 remove legacy public-link code, dead functions/classes/resources, wrong KeyPackage names, French comments
- [ ] A5 build: targetSdk 35/36, AGP + Kotlin 2.x, proguard-rules.pro, versionCode alignment
- [~] A5 dedicated release key (2026-12-07: build.gradle.kts reads FINDME_RELEASE_STORE_FILE / _STORE_PASSWORD / _KEY_ALIAS / _KEY_PASSWORD from ~/.gradle/gradle.properties or env; CI restores FINDME_RELEASE_KEYSTORE_B64 + the 3 password/alias secrets. REMAINING: user creates the key and sets the secrets)
- [ ] A5 tests (GroupRepository, GroupSync, InviteLink, guardPath, pairing, MLS persistence) and docs (ADRs, architecture, pairing ADR)
- [~] Part C rename to HopMap (name picked 2026-12-07, frog mascot hopping between points) (beta26-dev10: Android done — applicationId/namespace/package io.github.vipemee.hopmap, class HopMapApp, WebDAV folder HopMap/, schemes hopmap:// and hopmap-pair, prefs/log/channel/actions/fileprovider, strings, docs, CI release key vars HOPMAP_RELEASE_*, skill hopmap-principles. NEW app side by side with the old one (new id): no server/data migration possible, old data is encrypted with keys inside the old app. docs/RENAME-HANDOFF.md lists what the viewer must change. REMAINING: rename GitHub repos (vipemee/findme -> hopmap, findme-viewer -> hopmap-viewer) + local sibling folder; trademark/domain/F-Droid check; frog launcher icon + in-app arc/frog marker; server/ and docker/ stubs not renamed; WHATSNEW rename note; user uninstalls the old org.findme.app after exporting a backup)
- [ ] make different icons for different users (propose different icons but by defaut use different ones for the different users of a group) [viewer 2026-12-08: DONE for the phones of one account (frog/toad/tadpole/tree frog, each with its own colour); group members still need the app's group data]
- [ ] see list of people in group and click on one or click on the map
- [ ] make different colors for different groups
- [ ] most of the group administration actions are linked to a group, so, as an admin, i should first pick a group name, and then see actions to do in this group (add,exclude users, delete group). The "join a group" section in the groups panel, which is only information should be removed.
- [ ] in documentation add explanation on the fact that the app is server free and rely on murena workspace, explain why this choice and what it means for group participation. [viewer README 2026-12-08: server-free explained + docs/THREAT-MODEL.md; group participation part still open]

## Checklist pass (2026-12-09, beta29-dev7)
- [x] s4 mismatch: the unpair confirmation mentioned only Trash, the checklist expects Trash AND Versions -> wording fixed (strings.xml `unpair_confirm_msg`).
- [x] r1 mismatch: the release workflow never printed the APK certificate fingerprint (only "release keystore restored"), so the checklist's `0dfc3f4c` could not be read from the log -> new step "Print APK signing certificate fingerprint" (apksigner verify --print-certs) in release.yml (effective from the next release run).
- [ ] r3 viewer-side: show `last_fix_ts` ("position measured") in the desktop app. VIEWER agent; contract: position property `last_fix_ts` (ISO-8601 UTC string of the last real fix, same format as `replaced_timestamp`, see PositionPolicy.PROP_LAST_FIX_TS; the viewer also tolerates epoch ms. Viewer done on branch feat/last-fix-ts). To mirror in the hopmap-viewer WORKPLAN.
