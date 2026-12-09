# HopMap — checklist (owner tasks)

Tests and actions that need the owner. Converted from `TEST-CHECKLIST.html` on 2026-12-09 (ticks saved in the browser were not carried over: re-tick what you already did). Build under test: `0.1.0-beta26-dev29` or later, on two phones with two different Murena accounts. After a failed test: export the diagnostic log (Settings) and send it with the test id.

## 1. Group with two phones most important

- [ ] **g1** Create a group on phone A and invite phone B by Murena login — *How:* Group icon (top right) › Create a group › type B's login. — *Expect:* One e-mail per invitee opens, with a personal link. No error.
- [ ] **g2** Open the invitation on phone B — *Expect:* The dialog shows who invites you, the group name and the server. Accepting sends a join request ("Waiting for admin approval").
- [ ] **g3** Approve on phone A — *How:* Group admin screen › scan join requests. — *Expect:* B is approved. On B, the join completes (app open, or later in the background — see 1.10).
- [ ] **g4** "Share my position with this group?" on phone B — *Expect:* B is asked after joining. Answering "Not now" keeps B's position private; the switch under the group in the list turns it on later.
- [ ] **g5** Both phones see each other on the map — *How:* Start recording on both (round button, bottom right). Wait one cycle. — *Expect:* Each map shows the other member. No `position REFUSED` in the logs (that would mean the sender check rejects a genuine position).
- [ ] **g6** Verify members (safety numbers) — *How:* Group list › "Verify members…" on both phones. — *Expect:* Both show the SAME group check code and the SAME number for each member. Tap "They match": members get a ✓. No red "key changed" warning.
- [ ] **g7** Member list with names (admin) — *How:* Phone A › group admin screen. — *Expect:* "You (creator)" and B's login, each on its own row; B's row has an "Exclude" button.
- [ ] **g8** Member marker details — *How:* Tap B's dot on A's map. Leave B still for 20+ minutes first. — *Expect:* The details show "last seen" AND "position measured <time>" (the real fix time, not the heartbeat time).
- [ ] **g9** Positions refresh while the map is open — *How:* Move phone B a few hundred metres; watch A's map. — *Expect:* B's dot moves within a couple of map refreshes (unchanged positions are now served from memory; changed ones must still update).
- [ ] **g10** Join completing in the background — *How:* Repeat 1.1–1.3 with a third account or after leaving: on B, close the app right after the join request; approve on A; wait 10–15 min without opening B. — *Expect:* B's log: `join approved in the background`. Opening B shows the group, and positions decrypt.
- [ ] **g11** Exclude a member — *How:* A › Exclude B › confirm. — *Expect:* The confirmation names B. B disappears from the list; B can no longer read new positions.
- [ ] **g12** A member cannot add a device (strict MLS policy) — *Expect:* Nothing to do by hand: just confirm that normal approvals by the creator still work (1.3). If an approval fails with `non-admin` in the log, tell me.

## 2. Two groups at once A0-5

- [ ] **m1** Be in two groups on the same phone — *How:* Create (or join) a second group while the first exists. — *Expect:* Both appear in the group list.
- [ ] **m2** Switch back and forth — *How:* Tap group 1, check the map; tap group 2, check the map; restart the phone; check both again. — *Expect:* Each group still shows its members' positions. Before dev25 the first group became unreadable.
- [ ] **m3** Verify members in the non-active group — *Expect:* "Verify members…" works for both groups.
- [ ] **m4** Leave one group — *Expect:* The other group keeps working.

## 3. Sign-in and privacy

- [x] **s1** Murena sign-in still works — *How:* Account › sign out, then sign in again. — *Expect:* A "Page from: <host>" line follows each page. No "Blocked" message during a normal Murena sign-in. If one appears, note the host it names. — *Done 2026-12-09 (owner):* worked, no "Blocked" message.
- [x] **s2** The log has no personal data — *How:* Export the log; search it for your login, your e-mail and B's. — *Expect:* Not found. URLs carry no user name (`https://murena.io/remote.php/webdav/…`). — *Done 2026-12-09:* dev phone log (beta29-dev6, 3005 lines): no "@", no e-mail, no login=/user= values, no user segment in URLs. The exact login string was not searched.
- [x] **s3** A crash no longer copies the log to Downloads — *Expect:* Only if a crash happens: no `hopmap-crash…` file in Downloads; the log is still exportable from Settings. — *Checked 2026-12-09 (code review, dev7):* HopMapApp only logs the crash to hopmap.log; no code copies a crash file to Downloads. A real crash was not exercised.
- [x] **s4** "Delete all my trace" and "Unpair" warnings — *Expect:* Both confirmations mention that Murena keeps encrypted copies in Trash and Versions, and how to remove them. (Cancel if you don't want to delete.) — *Checked 2026-12-09 (code review, dev7):* delete_all_trace_confirm mentions Trash and Versions; unpair_confirm_msg mentioned only Trash, fixed in dev7.

## 4. Desktop app pairing

- [ ] **p1** Pair the desktop app — *How:* Desktop app shows a QR › phone Settings › Pair a desktop app… › scan. — *Expect:* Both screens show the same 6-digit code; after "Matches", the desktop app shows your trace.
- [ ] **p2** Unpair — *Expect:* The desktop copy is deleted; the desktop app stops updating.

## 5. Location

- [ ] **l1** Car trip: continuous GPS A2-3, never tested — *How:* App recording, drive 10+ minutes. — *Expect:* Log: `continuous GNSS on` once in vehicle mode, `continuous GNSS off` after parking. "My trace" shows a dense track of the drive (a point every few seconds), not one point per 15–30 s.
- [ ] **l2** Trip start detected quickly A2-2 — *How:* Phone still for 20 min, then start walking. — *Expect:* Movement state changes to walking within ~2 min (log: `movement state change: stopped->walking`), not after 5–15 min.
- [ ] **l3** Borrowing another app's fix A2-4 — *How:* Run a navigation app (Organic Maps, OsmAnd, CoMaps…) for a minute, then trigger a HopMap cycle (open the map, tap the live-position button). — *Expect:* Log: `borrowed a fix from another app … GPS not started`.
- [ ] **l4** Battery over a normal day — *Expect:* No worse than before. Note the % used per day with recording on.

## 6. Fixed upload schedule A1-12, optional

- [ ] **f1** Turn it on — *How:* Settings › "Upload on a fixed schedule". — *Expect:* Log every 3 min, on the clock (…:00, :03, :06…): `UploadPacer: upload slot done`. Between slots: `recorded; uploaded at the next fixed slot`.
- [ ] **f2** Group members still see you — *Expect:* Your position reaches phone B, at most one interval late.
- [ ] **f3** Turn it off again — *Expect:* Uploads go back to following your movement. (I turned it off on the dev phone after testing.)

## 7. Screens and wording

- [ ] **u1** Settings › advanced values — *Expect:* Collapsed by default ("Show advanced settings"). Typing a number saves it only when you leave the field ("Saved: …"); 0 or letters are refused. "Reset advanced settings" asks first.
- [ ] **u2** First-launch tour — *How:* Fresh install on a spare phone, or clear app data (this wipes the phone's HopMap data!). — *Expect:* The tour points at the right places: account and group icons top right, record button bottom right, "My trace" bottom left.
- [x] **u3** Account screen text — *Expect:* "What a Murena account brings" talks about backup and the desktop app paired by QR, not about a Murena password. — *Checked 2026-12-09 (code review):* account_benefits lists Backup, Desktop app (QR pairing), Share with others; no password wording.
- [x] **u4** Empty map — *How:* Fresh install, before recording. — *Expect:* A "No positions yet…" panel in the middle of the map, instead of a pop-up at every refresh. — *Checked 2026-12-09 (code review):* tvEmpty is a centred panel (no_positions_hint) toggled by MapActivity; no toast uses it.
- [x] **u5** Stuck join request explains itself — *How:* Request to join, then go offline (airplane mode) and open the Group screen. — *Expect:* The status line says why in plain words (e.g. "No connection to the server…"). — *Checked 2026-12-09 (code review):* checkPendingJoin shows "Join request waiting: No connection to the server. Check the network; HopMap retries by itself." for UnknownHost or Connect errors. Not run in airplane mode.

## 8. At the real release (beta27)

- [x] **r1** CI release signing (*Done 2026-12-09:* apksigner on the published v0.1.0-beta29 APK: SHA-256 `0dfc3f4cab58aee6…`, starts with 0dfc3f4c. The Actions log itself was not read.) — *How:* GitHub Actions log of the release run. — *Expect:* `release keystore restored`, and the APK certificate fingerprint starts with `0dfc3f4c`. — *Note 2026-12-09:* gh is not installed in the agent session, so no log was read. The workflow only printed "release keystore restored"; dev7 adds a step "Print APK signing certificate fingerprint" (SHA-256 digest), effective from the next release run. For past releases run apksigner verify --print-certs on the APK (digest must start with 0dfc3f4c).
- [ ] **r2** Update over the previous release — *Expect:* Installs over beta26 without uninstalling; groups, trace and pairing survive. — *How:* adb install -r the beta27 APK over beta26 (same signing key). A "signature mismatch" error means the CI key differs (see r1).
- [ ] **r3** Desktop app shows "position measured" — *Expect:* Viewer-side work: the desktop app should display the new `last_fix_ts` field. Ask the viewer agent. — *Note:* phone side done (dev23: the heartbeat sends last_fix_ts, an ISO-8601 UTC string). Viewer side done on branch `feat/last-fix-ts` (hopmap-viewer); test it with the viewer checklist.
