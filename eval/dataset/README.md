# Evaluation dataset

Every image here must be your own photo of a place you're allowed to film, with no people in it. Never add generated, downloaded or edited images. The shot list is in `docs/capture_shot_list.md`.

1. Copy the photos into `images/` (JPEG or PNG; subfolders are fine).
2. Add one row per image to `labels.csv`. Column meanings:

| column | values |
|---|---|
| `file` | path relative to `images/` |
| `category` | `nameplate`, `damage`, `surface`, `blur`, `framing`, `lowlight` |
| `kind` | `NAMEPLATE` or `DAMAGE`: which prompt the app would use |
| `lighting` | `normal` or `low` |
| `usable` | `y` if a careful human would accept this photo for the job record, else `n` |
| `issue` | main problem: `none`, `blurry`, `dark`, `glare`, `cut_off`, `no_detail`, `off_center` |
| `appliance_type`, `manufacturer`, `model`, `serial`, `mfg_date` | nameplates only, **copied exactly as printed**. Write `UNREADABLE` if you can't read it in the photo, and leave it blank if the plate doesn't have that field. `mfg_date` as `YYYY-MM` or `YYYY`. |
| `room`, `surface` | what you'd say in the voice command |
| `damage_type` | one of `water_stain, active_leak, mold_suspected, drywall_damage, swelling, peeling_paint, crack, ceiling_sag, rot, other, none` |
| `width_in`, `height_in` | tape-measured size of the damaged area in inches (optional) |
| `notes` | anything that explains the label |

3. Check the labels without spending anything:
   `backend/.venv/bin/python eval/run_eval.py --dry-run`
