# Status report: why a position is not updated (shared contract, phone and viewer)

Status: SPEC v1, written by the phone agent (F10), 2026-12-11. Readers: the phone app (own map screen,
group members) and the desktop viewer (task V-F9). Anything marked MUST is part of the contract. The wording
of the sentences (section 5) is a PROPOSAL: the owner's decision q3 is pending, so keep the sentences behind
the i18n keys below and change only the strings.

## 0. Principle

Only the phone knows why it is quiet, and it can say so only while it can still reach Murena. So the phone
announces its status in advance, with the time by which it promises news, and the reader interprets silence
against that promise. Silence alone can never tell "no network", "switched off" and "app killed": the
sentences never claim more than the data gives.

## 1. Where the status travels

| Mode | Carrier | Sealing |
|---|---|---|
| Solo, paired desktop viewer | `HopMap/solo/<deviceId>/status.sealed`, one small file, overwritten (one writer) | same as the watch request, `kind` 0x02: see `WATCH-REQUEST.md` section 2.1 (HKDF-SHA256 from the viewer passphrase, AES-256-GCM) |
| Group | optional property `hopmap_status` (the object of section 2) in the position payload of `pos/<memberId>.bin`, which is already an MLS message | MLS |

No pairing and no group: no status is written at all (nothing would read it).

The phone writes the status only when something changed, when the declared promise runs out (section 3), or
with a watch answer. Nothing changed and promise still valid: no request at all.

## 2. The status object (plaintext JSON, UTF-8, `_pad` allowed)

```json
{
  "v": 1,
  "kind": "status",
  "seq": 41,
  "at": 1797000000000,
  "app": "0.1.0-beta29-dev18",
  "state": "still",
  "stillSince": 1796980000000,
  "lastFixAt": 1796999000000,
  "lastFixAccM": 6.5,
  "declaredMs": 1800000,
  "nextNewsBy": 1797003200000,
  "mode": "normal",
  "reason": "still",
  "reasonSince": 1796980000000,
  "gasp": null,
  "watch": { "req": "<id>", "state": "active", "until": 1797000600000, "answeredAt": 1797000020000 },
  "fix": { "t": 1797000020000, "lat": 0.0, "lon": 0.0, "accM": 5.0 },
  "battery": { "pct": 41, "charging": false },
  "_pad": "  "
}
```

All times are epoch milliseconds by the phone's clock. Every field except `v`, `kind`, `seq`, `at`, `state`,
`declaredMs`, `nextNewsBy`, `mode` and `reason` is optional; a reader MUST ignore unknown fields and a
status with `v` above 1.

| Field | Meaning |
|---|---|
| `seq` | counter, increases with every write (a reader keeps the highest and ignores older, e.g. a replayed file). |
| `at` | when the phone wrote it ("checked at"). |
| `app` | app version string. |
| `state` | `still`, `walking` or `vehicle` (the movement state machine). |
| `stillSince` | when the state became `still` (only with `state = still`). |
| `lastFixAt`, `lastFixAccM` | time and accuracy (m) of the last accepted fix (not its coordinates). |
| `declaredMs` | the promise: "the next news within this long after `at`", the interval the phone itself plans (section 3). |
| `nextNewsBy` | `at + declaredMs + slack`: the latest time news is expected, the slack covering what Android allows. A reader says "overdue" only after this time. |
| `mode` | `normal`, `watched` (a watch lease is active) or `night` (night mode, F9-6, slots of 15 min). |
| `reason` | the current reason code, section 4. `none` when everything is normal. |
| `reasonSince` | when the reason started. |
| `gasp` | last-gasp detail when `reason` is `last_gasp`: `battery_low`, `shutdown`, `location_off`, `permission_revoked`. |
| `watch` | the answer to a watch request: `req` (echo of the request id), `state` one of `active`, `ended`, `refused`, `rate_limited`, `expired`, `until` (lease end), `answeredAt` (when the first fix of this lease was sent). |
| `fix` | the fresh fix, ONLY while `watch.state = active` (a status written for a watch answer). Coordinates inside the sealed file; never in clear. Accepted by the F2/F8 rules, never coarse. The viewer shows it as the current position. |
| `battery` | ONLY if the owner switched "Share battery level in the status" on (default OFF; per group in group mode). `pct` 0 to 100, `charging` boolean. |

## 3. The declared quiet period

- `declaredMs` is what the phone really plans: the next upload slot while moving or watched (default 5 minutes),
  the status heartbeat while still (default 30 minutes, setting `status_heartbeat_ms`), the night slot in night
  mode (default 15 minutes).
- `nextNewsBy = at + declaredMs + slack`, `slack = max(2 min, 75 percent of declaredMs)` (setting
  `status_slack_percent`), because Android may delay an inexact alarm by up to its window (about 75 percent of the
  requested delay) even in the best case, and by the standby bucket quota in the worst case (see the F5 notes).
- A still phone writes ONE status ("still, next news within 30 min") and then nothing, until the heartbeat is
  due (one tiny PUT) or something changes. A moving phone's news is its normal slot uploads.
- In group mode the status rides on `pos/<memberId>.bin`, which the slot rewrites every slot anyway: `at`
  advances every slot, so the group heartbeat is the slot.
- A reader decides "overdue" with: `now > nextNewsBy` (compare to its own clock; allow its clock skew).

## 4. Reason codes (plain codes, English wording keys in section 5)

| Code | When the phone sets it | Sentence key |
|---|---|---|
| `none` | normal operation | (moving, or fresh) |
| `still` | still since `stillSince`, location works, announced quiet | `status_still` |
| `night_quiet` | still and night mode is shortening the schedule | `status_night_quiet` |
| `location_off` | the system location switch is off | `status_location_off` |
| `no_network` | the last upload attempt failed for lack of network (written on reconnect: "offline from .. to ..", `reasonSince` = start) | `status_no_network` |
| `battery_saver` | the system battery saver is on (updates may be late) | `status_battery_saver` |
| `permission_missing` | the location permission is missing or was revoked | `status_permission_missing` |
| `recording_disabled` | the user switched recording off | `status_recording_disabled` |
| `last_gasp` | the last message before an expected silence; `gasp` says why | `status_last_gasp_<gasp>` |

When several apply, the phone reports the most informative one in this order: `last_gasp`, `permission_missing`,
`location_off`, `recording_disabled`, `battery_saver`, `no_network`, `night_quiet`, `still`, `none`.

Last-gasp and recovery: the phone writes a status with `reason = last_gasp` and `gasp` = `battery_low` or `shutdown` when it receives low battery
(the system low-battery broadcast, about 15 percent on most phones; setting `battery_low_pct` is the level shown), shutdown (best effort, a second or two); location switched off and a revoked permission are NOT gasps: they are the reasons `location_off` and `permission_missing` of every later status. (Previously planned: gasp values `location_off`, `permission_revoked`; readers still accept them.) The old sentence continues: location permission
revoked, as long as it can still reach Murena; after the problem ends it writes a normal status.
"Offline" cannot be announced in advance: on reconnect the phone writes `no_network` with `reasonSince` set to
the start, then a normal status.

## 5. Sentences (PROPOSAL, owner decision q3 pending) and i18n keys

English only for now. `{since}`, `{at}`, `{next}`, `{ago}`, `{every}` are local clock times or durations
formatted by the reader (for example `02:10`, `~15 min`). Keys are the names the viewer and the phone use.

| Key | English text |
|---|---|
| `status_still` | Probably here: still since {since}. Checked {at}, next news expected by {next}. |
| `status_night_quiet` | Probably here: night mode, still since {since}. Checked {at}, next news expected by {next}. |
| `status_moving` | Moving, updated {ago} ago. |
| `status_overdue` | No news since {at} (expected every {every}). Last known: {laststate}. It may be in a tunnel or without network. Do not assume this is the current position. |
| `status_overdue_still` | No news since {at} (expected every {every}). Last known: still at this place since {since}. |
| `status_location_off` | Location is switched off on this phone since {since}. |
| `status_permission_missing` | HopMap has no location permission on this phone since {since}. |
| `status_recording_disabled` | Recording is switched off on this phone since {since}. |
| `status_battery_saver` | Battery saver is on since {since}: updates may be late. |
| `status_no_network` | The phone had no network from {since}; positions are kept on the phone and sent when it reconnects. |
| `status_last_gasp_battery_low` | Last message at {at}: battery low (about {pct} %). The phone may have switched off. |
| `status_last_gasp_battery_low_nopct` | Last message at {at}: battery low. The phone may have switched off. (used when the status carries no battery level) |
| `status_own_still` | Probably here, still since {since}; next check in about {minutes} min. (the phone's own screen only) |
| `status_own_moving` | Moving; next position in about {seconds} s. (the phone's own screen only) |
| `status_last_gasp_shutdown` | Last message at {at}: the phone was shutting down. |
| `status_last_gasp_location_off` | Last message at {at}: location was switched off. |
| `status_last_gasp_permission_revoked` | Last message at {at}: the location permission was revoked. |
| `status_unknown_old_phone` | Last seen {at}. (This phone does not announce its status.) |
| `watch_sent` | Request sent at {at}; the phone checks at the latest every {every}. |
| `watch_answered` | Answered at {at}. |
| `watch_no_answer` | No answer after {minutes} min. The phone may be asleep, offline or running an older version. |
| `watch_refused` | This phone refuses watch requests (setting on the phone). |
| `watch_rate_limited` | The phone limits how long it can be watched; try again later. |

Rules for the reader (MUST):

1. The sentence is chosen by the first matching case: a status newer than the last news with a `reason` other than
   `none`/`still`/`night_quiet`, then overdue (`now > nextNewsBy`), then `still`/`night_quiet`, then `moving`.
2. "Overdue" always carries the do-not-assume line; the last known state (`laststate`: moving, walking, still,
   at a speed if known) comes from the last status, never from silence.
3. A phone without status (old version, no `status.sealed` / no `hopmap_status`): show `status_unknown_old_phone`
   and keep today's "last seen" behaviour. Never "phone dead".
4. A reason reported by the phone (location off, permission, recording disabled, last gasp, battery saver) is shown
   with a visible difference from "as announced" and "overdue" (for example a warning colour).

## 6. Group mode detail

The object of section 2 is the value of the optional property `hopmap_status` of the position GeoJSON feature
properties, inside the MLS-encrypted `pos/<memberId>.bin`. `fix` is never present there (the position is the
feature itself). `battery` follows the phone-wide switch "Share the battery level in the status" (default off); a per-group switch is not implemented yet. Old phones ignore the unknown property.

## 7. Phone map screen

The phone shows the same sentence for its own state on the map screen (keys prefixed `status_` in
`strings.xml`), and for group members from their `hopmap_status`.

## 8. What the viewer agent must do (summary)

1. Read `status.sealed` with a conditional GET, open it (WATCH-REQUEST.md section 2.1), keep the highest `seq`.
2. Compute the sentence with the rules of section 5 from the status and the age of the last news; keep the keys.
3. Show the watch request state from `watch` (sent, waiting, answered, no answer, refused, rate limited).
4. Old phones: fall back to "last seen".

## 9. Privacy: what a reader learns (F10-5)

The status is sealed like the other data; the server sees only that a small file changed, its size (padded to a
multiple of 256 bytes) and the time. A reader (the paired viewer, or a group member) learns: whether the phone is
still, walking or in a vehicle, since when it has been still, when it last measured, when it promises news, whether
location, permission or recording are off, whether battery saver is on, that it lost the network and since when,
and a last gasp (battery low, shutdown). It does NOT learn the battery level unless the owner switches on
"Share the battery level in the status" (default off), and it never learns coordinates from the status, except the
single `fix` of a watch answer, which only the requester who asked can read (solo: sealed with the viewer passphrase;
group: it is the position the members already share). The owner can refuse watch requests and can stop sharing with a
group, which removes the group position and its status. Nothing in the status is written when no viewer is paired and
no group is joined.
