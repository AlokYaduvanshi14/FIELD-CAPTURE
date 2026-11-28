# Demo script (five minutes, one take)

**Setup before recording:**
- Back office running with a real key.
- `adb reverse tcp:8000 tcp:8000`.
- App open on the **Session** tab, mock glasses paired (Device → Pair + wear).
- Phone in a chest mount or head strap, back camera forward.
- Screen recording on the phone (scrcpy on the laptop shows it alongside).

| Time | Say / do | What the viewer sees and hears |
|---|---|---|
| 0:00 | Intro, one sentence: "Mock Device Kit stands in for the glasses; the phone camera is the glasses camera." | Device tab: simulated Ray-Ban Meta, connected |
| 0:15 | *"Start walk-through"* | "Glasses connected. Ready to capture." Status turns green |
| 0:30 | At the water heater: *"capture nameplate"* | Beep, then "Nameplate captured." Capture appears with quality PASS |
| 0:50 | **Failure 1, bad frame:** in the dark cupboard, *"capture nameplate"* | "Lighting is insufficient. Move closer to a light source. Saved, but say retake…" Flagged RETAKE_SUGGESTED |
| 1:10 | Turn on a light: *"retake"* | New capture PASS; old one marked "replaced, kept as evidence" |
| 1:30 | At the wall: *"capture damage, kitchen, north wall"* | "Damage captured: kitchen, north wall." |
| 1:50 | *"capture damage ceiling"* | "…still in kitchen": the room is inferred |
| 2:05 | **Failure 2, disconnect:** Device tab → Power off | "Glasses disconnected. Reconnecting. You can still dictate notes." Status red, reconnecting |
| 2:20 | *"capture nameplate"* | "Glasses not connected. Photo not taken. Notes still work." |
| 2:30 | *"note: subfloor soft by the cabinet"* | "Note saved." (no camera needed) |
| 2:45 | Power on → Unfold → Don | "Glasses reconnected. Ready to capture." Same walk-through; the journal shows DEVICE_LOST → RECONNECTED |
| 3:00 | **Failure 3, no signal:** airplane mode on, *"capture damage bathroom floor"* | Saved; Captures tab shows "Offline · waiting to upload" |
| 3:20 | *"end walk-through"*, airplane mode off | Pending count drains to "All synced" |
| 3:40 | Home → the walk-through → Observations | Serial/model/date with confidence and flags; damage type and size marked visual estimate; structured note |
| 4:15 | Estimate tab | Line items with quantities (≈ visual estimate / allowance) and the reason for each |
| 4:35 | Record tab, scroll | Validated JSON: sessions with pause/disconnect, captures with quality and processing cost |
| 4:50 | Close: "All data shown came from this build, live." | |
