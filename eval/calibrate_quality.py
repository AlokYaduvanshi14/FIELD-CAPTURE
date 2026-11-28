#!/usr/bin/env python3
"""Fit the on-device quality thresholds on the labelled dataset.

1. Runs the phone's own metric code over every image (android/quality-cli, the same Kotlin as
   the app).
2. For each check, picks the threshold that best separates frames labelled with that problem
   from frames labelled usable, subject to a false-retake cap: a prompt technicians learn to
   ignore is worse than none. The cap (default 10%) bounds how often a good photo gets a retake
   prompt.
3. Writes config/quality_thresholds.json (bundled into the app) and eval/reports/quality_calibration.md.

  backend/.venv/bin/python eval/calibrate_quality.py [--max-false-retake 0.10]
"""

from __future__ import annotations

import argparse
import os
import csv
import json
import subprocess
import sys
from datetime import date
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
DATASET = REPO / "eval" / "dataset"
METRICS_CSV = REPO / "eval" / "reports" / "quality_metrics.csv"
THRESHOLDS = REPO / "config" / "quality_thresholds.json"
# gradlew.bat on Windows, ./gradlew elsewhere
GRADLEW = str(REPO / "android" / "gradlew.bat") if os.name == "nt" else "./gradlew"

# check -> (metric column, direction, label issues it should catch, kinds it applies to)
CHECKS = {
    "minSharpness": ("sharpness", "min", {"blurry"}, {"NAMEPLATE", "DAMAGE"}),
    "minMeanLuma": ("mean_luma", "min", {"dark"}, {"NAMEPLATE", "DAMAGE"}),
    "maxDarkFraction": ("dark_fraction", "max", {"dark"}, {"NAMEPLATE", "DAMAGE"}),
    "maxGlareFraction": ("glare_fraction", "max", {"glare"}, {"NAMEPLATE"}),
    "minContrast": ("contrast", "min", {"no_detail"}, {"NAMEPLATE", "DAMAGE"}),
    "maxBorderEnergyRatio": ("border_energy_ratio", "max", {"cut_off"}, {"NAMEPLATE"}),
    "maxCentroidOffset": ("centroid_offset", "max", {"off_center"}, {"NAMEPLATE"}),
}


def run_quality_cli() -> None:
    METRICS_CSV.parent.mkdir(parents=True, exist_ok=True)
    cmd = [GRADLEW, "-q", ":quality-cli:run", f"--args={DATASET / 'images'} {METRICS_CSV}"]
    subprocess.run(cmd, cwd=REPO / "android", check=True)


def load() -> list[dict]:
    with (DATASET / "labels.csv").open(newline="") as f:
        labels = {r["file"].strip(): r for r in csv.DictReader(f) if r.get("file")}
    with METRICS_CSV.open(newline="") as f:
        metrics = list(csv.DictReader(f))
    rows = []
    for m in metrics:
        lab = labels.get(m["file"])
        if lab is None:
            print(f"  ! {m['file']} has no label, skipped")
            continue
        rows.append({**m, **{k: (v or "").strip() for k, v in lab.items()}})
    return rows


def fit(rows: list[dict], metric: str, direction: str, issues: set[str], kinds: set[str], max_false_retake: float) -> dict | None:
    rows = [r for r in rows if r["kind"] in kinds]
    pos = [float(r[metric]) for r in rows if r["issue"] in issues]  # should be flagged
    neg = [float(r[metric]) for r in rows if r["usable"] == "y"]  # should pass
    if not pos or not neg:
        return None
    candidates = sorted(set(pos + neg))
    best = None
    for t in candidates:
        flag = (lambda v: v < t) if direction == "min" else (lambda v: v > t)
        tpr = sum(flag(v) for v in pos) / len(pos)
        fpr = sum(flag(v) for v in neg) / len(neg)
        if fpr > max_false_retake:
            continue
        j = tpr - fpr
        if best is None or j > best["youden_j"] or (j == best["youden_j"] and fpr < best["false_retake_rate"]):
            best = {"threshold": t, "catch_rate": round(tpr, 3), "false_retake_rate": round(fpr, 3), "youden_j": round(j, 3), "n_problem": len(pos), "n_usable": len(neg)}
    if best is None:
        return None
    # Put the cut halfway to the next observed value so it doesn't sit exactly on a sample.
    nxt = [c for c in candidates if (c > best["threshold"] if direction == "min" else c < best["threshold"])]
    if nxt:
        neighbour = min(nxt) if direction == "min" else max(nxt)
        best["threshold"] = round((best["threshold"] + neighbour) / 2, 4)
    return best


def overall(rows: list[dict], thresholds: dict) -> dict:
    """Retake prompts the app would give with the fitted thresholds (uses quality-cli's verdict columns after a rerun)."""
    usable = [r for r in rows if r["usable"] == "y"]
    bad = [r for r in rows if r["usable"] == "n"]
    def flagged(r):
        col = "issues_nameplate" if r["kind"] == "NAMEPLATE" else "issues_damage"
        return bool(r.get(col))
    return {
        "false_retake_rate": round(sum(flagged(r) for r in usable) / len(usable), 3) if usable else None,
        "bad_frames_caught": round(sum(flagged(r) for r in bad) / len(bad), 3) if bad else None,
        "n_usable": len(usable),
        "n_bad": len(bad),
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--max-false-retake", type=float, default=0.10)
    ap.add_argument("--skip-cli", action="store_true", help="reuse eval/reports/quality_metrics.csv")
    args = ap.parse_args()
    if not args.skip_cli:
        run_quality_cli()
    rows = load()
    if len(rows) < 10:
        sys.exit(f"only {len(rows)} labelled frames with metrics; label the dataset first")
    current = json.loads(THRESHOLDS.read_text())
    fitted, report = {}, []
    for key, (metric, direction, issues, kinds) in CHECKS.items():
        res = fit(rows, metric, direction, issues, kinds, args.max_false_retake)
        if res is None:
            report.append(f"| {key} | {metric} | – | – | – | not enough labelled examples; kept {current.get(key)} |")
            continue
        fitted[key] = res["threshold"]
        report.append(f"| {key} | {metric} | {res['threshold']} | {res['catch_rate']} ({res['n_problem']}) | {res['false_retake_rate']} ({res['n_usable']}) | Youden J {res['youden_j']} |")
    out = {**current, **fitted, "source": f"fitted on {len(rows)} labelled frames, {date.today()} (max false retake {args.max_false_retake})"}
    THRESHOLDS.write_text(json.dumps(out, indent=2) + "\n")
    # Re-score with the new thresholds so the overall numbers reflect what ships.
    subprocess.run([GRADLEW, "-q", ":quality-cli:run", f"--args={DATASET / 'images'} {METRICS_CSV} {THRESHOLDS}"], cwd=REPO / "android", check=True)
    totals = overall(load(), out)
    md = ["# Capture-quality calibration", "", f"{len(rows)} labelled frames. Thresholds fitted per check to maximise catch rate minus false-retake rate, with false retakes capped at {args.max_false_retake:.0%}.", "",
          "| check | metric | threshold | catch rate (n problem) | false retake (n usable) | note |", "|---|---|---|---|---|---|", *report, "",
          f"**With all checks combined:** {totals['false_retake_rate']} of usable frames get a retake prompt (n={totals['n_usable']}); {totals['bad_frames_caught']} of unusable frames are caught (n={totals['n_bad']}).", ""]
    (REPO / "eval" / "reports" / "quality_calibration.md").write_text("\n".join(md))
    print("\n".join(md))
    print(f"wrote {THRESHOLDS.relative_to(REPO)}; rebuild the app to ship them")


if __name__ == "__main__":
    main()
