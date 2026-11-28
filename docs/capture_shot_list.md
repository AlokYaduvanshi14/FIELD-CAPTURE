# Evaluation dataset: shot list

The brief requires every frame to be your own capture. Never generate, download or edit images. Only film spaces you have permission to film, and keep people out of frame.

**Target: at least 48 frames**, so a few can be dropped and the set still meets the minimum of 40. Shoot each one **with the phone held where glasses would be** (eye level, at arm's length or closer, no zoom). Use the default camera app at normal resolution. The eval script makes the glasses-resolution copies itself.

## A. Nameplates: at least 12 distinct appliances (≥10 required)
Examples: water heater, furnace or boiler, fridge, dishwasher, washer, dryer, microwave, oven, AC/heat-pump outdoor unit, dehumidifier, router/modem, TV or monitor back label, power tool label.
For each appliance:
1. **A1 normal:** good light, plate fills about half the frame, held steady.
2. **A2 low light:** same plate, room lights off or plate in shadow (flashlight off).
3. Optional **A3 angled:** about 45° off-axis.

## B. Low light: at least 10 (≥10 required; the A2 shots count)
Dark cupboard, under-sink cabinet, attic or crawlspace entrance, closet with the door nearly shut.

## C. Damage or surfaces: at least 12
Real marks only: water stains, peeling paint, cracks, scuffs, mould spots, a swollen baseboard. If there's no real damage, photograph real wall, ceiling and floor surfaces and label them `no_damage`. **Don't stage damage.**
For at least **6** of them, **tape-measure** the marked area (width × height in inches) and note a reference object in frame (an outlet plate, a door, a tile).

## D. Failure cases: at least 8
- **Blur:** move the phone while the shutter fires (4 shots).
- **Bad framing:** plate cut off at the edge, or too far away to read (4 shots).

## Labels
Fill in `eval/dataset/labels.csv` (the template comes in Phase 9). Copy nameplate fields **exactly as printed**, and write `UNREADABLE` when you can't read a field yourself.

| file | category | appliance | manufacturer | model | serial | mfg_date | room | surface | damage_type | width_in | height_in | usable (y/n) | notes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|

Name files like `np_waterheater_normal.jpg`, `np_waterheater_dark.jpg`, `dmg_kitchen_northwall.jpg`, `blur_01.jpg`. Copy them to `eval/dataset/images/`.
