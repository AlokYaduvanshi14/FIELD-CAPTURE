# Evaluation report

> Status: **the method and tooling are done and tested; the numbers are pending.** Nothing in this file is estimated. Every number will come from `eval/run_eval.py` / `eval/calibrate_quality.py` runs on my own photos, and the generated reports are committed in `eval/reports/` with the cached model answers in `eval/cache/`.

## Test set
| | target | actual |
|---|---|---|
| frames | ≥ 40 (aiming for 48) | ⏳ |
| nameplates (distinct appliances) | ≥ 10 | ⏳ |
| low-light frames | ≥ 10 | ⏳ |
| damage / surfaces (≥ 6 tape-measured) | ≥ 12 | ⏳ |
| blur and framing failures | ≥ 8 | ⏳ |

All frames are my own photos of spaces I'm allowed to film. Labels are copied by hand from the physical plate, and `UNREADABLE` is used where a human can't read the photo. Shot list: `docs/capture_shot_list.md`. Label format: `eval/dataset/README.md`.

Every photo is evaluated twice:
- **phone:** as taken.
- **glasses:** long side 1280 px (the DAT stream maximum) and JPEG q=55, standing in for Bluetooth HEVC.

The gap between the two is the evidence for the hardware recommendation in the memo.

## How fields are scored
- **Accuracy:** right value, or an empty answer when the truth is `UNREADABLE`.
  - Identifiers are compared after removing spaces and punctuation.
  - Brands are compared on letters only.
  - Dates are normalised to `YYYY[-MM]`; a year-only label accepts any month.
- **Precision:** the share of non-empty answers that are right. This is the number that matters for a claim: a confident wrong serial is worse than none.
- **Recall:** the share of readable fields found and right.
- **Extraction failure rate:** the API call failed, was refused, or returned output that didn't validate against the schema.
- **Damage area:** counted correct within ±50% of the tape measure. MAPE is also reported.
- **Calibration:** reliability bins, ECE, Brier and AUROC, for the raw model confidence and again after the validation rules. The question is whether confidence drops when the answer is wrong. A rule that doesn't improve AUROC or ECE gets removed.

The scoring functions have their own tests (`eval/test_scoring.py`). They caught one bug: `06/2018` was being read as year-only.

## Results
⏳ Pending the dataset. The table is generated in `eval/reports/<run>.md`.

| field | n | accuracy | precision | recall | abstain | CER |
|---|---|---|---|---|---|---|
| manufacturer | | | | | | |
| model | | | | | | |
| serial | | | | | | |
| mfg_date | | | | | | |
| appliance_type | | | | | | |
| damage_type | | | | | | |
| area_sqft (±50%) | | | | | | |

## Capture-quality thresholds
- **Method** (`eval/calibrate_quality.py`): run the phone's own Kotlin metrics over every frame (`android/quality-cli`). For each check, choose the threshold that maximises catch rate minus false-retake rate, with false retakes on usable frames capped at 10%. A retake prompt that fires on good photos gets ignored, then switched off.
- **Current state:** `config/quality_thresholds.json` holds provisional defaults set from synthetic tests. A first CLI run on test images showed the darkness threshold was too lenient: a −0.6 brightness frame (mean luma 58) passed. That's exactly why the values must be fitted on real frames.
- ⏳ Fitted thresholds, catch rates and the combined false-retake rate: `eval/reports/quality_calibration.md`.

## Five worst failures
⏳ Generated as the five most confidently wrong answers (then hard failures), with the image, truth, prediction and the validation flags that fired. Root causes are written here by hand after looking at each image:

1. ⏳
2. ⏳
3. ⏳
4. ⏳
5. ⏳
