# Fix

- [x] Trace mode not live-updated: when the app is in "trace" mode, a new point acquired by the service cycle or a manual refresh is NOT added to the displayed trace (heatmap + timeline) until the mode is re-entered. Fix: on each new recorded point (service cycle or manual refresh), if traceMode is active, redraw the heatmap + timeline from the updated filtered trace.
- [x] Location request strategy: on some devices (Fairphone 6) the fused provider reports accuracy stuck at exactly ±50 m for COARSE (network) fixes, which have only timestamp+accuracy+provider (no altitude/speed/bearing). Current code accepts the first fix with accuracy <= threshold → coarse points published as "sharp 50 m". Fix like navigation apps: do NOT early-stop on a single accuracy value; accept as soon as a fix is "complete" (speed+bearing present) with accuracy < threshold, otherwise take the best fix at the end of a max-wait window (default 5 s — a ceiling, not a fixed wait; warm GPS refines in 1–3 s). Display the provisional fix immediately but visually marked as provisional (larger circle / "fixing…"), update the marker in place when the refined fix arrives; the FILTERED trace only gets the qualified fix, the coarse one goes to RAW verbatim. Raw trace must stay verbatim sensor data. All these values (max wait, accuracy threshold) must be user SETTINGS (see AGENTS.md rule), not constants.
- [x] Reused last-known points: when getFreshLocation reuses the last-known fix (age < maxLastKnownAgeMs), copy the point into the RAW trace with properties.reused_last_known=true (keep the original sensor timestamp in a separate field); adjust raw dedupe so these entries are kept.
- [x] DECIDED: remove the maxLastKnownAgeMs parameter from getFreshLocation entirely — it makes the effective refresh cadence never better than 2 min even when settings ask for 15 s. End state: getFreshLocation ALWAYS requests a fresh fix (keeping only the on-FAILURE fallback to last-known inside it); last-known reuse serves ONLY the instant map display (lastKnown()/drawLastKnownOwnPosition). RAW trace always gets the fresh fix. FILTERED trace: fresh fix kept unless PositionPolicy says the previous point (more accurate, inside the new accuracy circle) wins — the AGE of the previous point is irrelevant to that decision. Later (battery): reuse only when no movement is detected, and mark such points reused_last_known=true in RAW.
- [x] Daemon (app closed) currently uses a fixed 5 min alarm (INTERVAL_SHARING_MS) ignoring settings. Expected behavior: daemon uses the STOPPED interval when no movement is detected, and the interval matching the detected movement (vehicle/walking) when movement is detected — same whether the app is open or not. Battery optimization later.
- [x] Audit the whole codebase and externalize all hardcoded reference constants into user settings (LocationProvider GOOD_ACCURACY_M / LAST_KNOWN_MAX_AGE_MS / LOCATION_TIMEOUT_S, SyncScheduler INTERVAL_SHARING_MS, PositionFilter MAX_ACCURACY_M / MAX_SPEED_MPS, PositionPolicy thresholds, etc.). Rule for future code is in AGENTS.md. Later: split into a developer mode (all settings editable) and a nominal mode (only user-facing ones).


# improvements
make different icons for different users (propose different icons but by defaut use different ones for the different users of a group)

see list of people in group and click on one or click on the map

make different colors for different groups

most of the group administration actions are linked to a group, so, as an admin, i should first pick a group name, and then see actions to do in this group (add,exclude users, delete group). The "join a group" section in the groups panel, which is only information should be removed.


in documentation add explanation on the fact that the app is server free and rely on murena workspace, explain why this choice and what it means for group participation.
