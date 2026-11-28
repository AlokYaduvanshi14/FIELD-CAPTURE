#!/usr/bin/env python3
"""Extraction evaluation on the labelled dataset.

Runs exactly the production extraction code (backend/fieldcapture_backend/extraction.py) over
eval/dataset/images, scores every field against eval/dataset/labels.csv and writes
eval/reports/<run>.json + .md: per-field accuracy / precision / recall, failure rate, confidence
calibration (raw model confidence vs. after validation rules), five worst failures, and cost and
latency per capture.

Model responses are cached in eval/cache (keyed by image hash, model, image size, variant and
prompt version), so re-scoring is free and the numbers can be reproduced without an API key.

  backend/.venv/bin/python eval/run_eval.py --dry-run                 # check labels, no API calls
  backend/.venv/bin/python eval/run_eval.py                           # Opus 5.5, full images
  backend/.venv/bin/python eval/run_eval.py --variant glasses         # simulate glasses stream frames
  backend/.venv/bin/python eval/run_eval.py --model claude-haiku-5-5 --max-side 1024
"""

from __future__ import annotations

import argparse
import csv
import hashlib
import io
import json
import math
import re
import statistics
import sys
import time
from dataclasses import asdict, dataclass, field
from datetime import datetime
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(REPO / "backend"))

from PIL import Image, ImageOps  # noqa: E402

from fieldcapture_backend.extraction import extract_damage, extract_nameplate  # noqa: E402
from fieldcapture_backend.llm import ClaudeExtractor, LlmResult  # noqa: E402
from fieldcapture_backend.prompts import PROMPT_VERSION  # noqa: E402

DATASET = REPO / "eval" / "dataset"
CACHE = REPO / "eval" / "cache"
REPORTS = REPO / "eval" / "reports"

NAMEPLATE_FIELDS = ["manufacturer", "model", "serial", "mfg_date", "appliance_type"]
FIELD_MAP = {"manufacturer": "manufacturer", "model": "model_number", "serial": "serial_number", "mfg_date": "manufacture_date", "appliance_type": "appliance_type"}
# Job composition used to project cost per job (assumption, stated in the report).
JOB_MIX = {"NAMEPLATE": 2, "DAMAGE": 6, "NOTE": 4}


# --------------------------------------------------------------------------------------------
# Data
# --------------------------------------------------------------------------------------------


def load_labels() -> list[dict[str, str]]:
    path = DATASET / "labels.csv"
    with path.open(newline="") as f:
        rows = [{k: (v or "").strip() for k, v in r.items()} for r in csv.DictReader(f)]
    return [r for r in rows if r.get("file")]


def validate_labels(rows: list[dict[str, str]]) -> list[str]:
    problems = []
    seen = set()
    for i, r in enumerate(rows, start=2):
        p = DATASET / "images" / r["file"]
        if not p.exists():
            problems.append(f"line {i}: missing image {r['file']}")
        if r["file"] in seen:
            problems.append(f"line {i}: duplicate {r['file']}")
        seen.add(r["file"])
        if r.get("kind") not in ("NAMEPLATE", "DAMAGE"):
            problems.append(f"line {i}: kind must be NAMEPLATE or DAMAGE")
        if r.get("usable") not in ("y", "n"):
            problems.append(f"line {i}: usable must be y or n")
    counts = {
        "frames": len(rows),
        "nameplates": sum(r.get("category") == "nameplate" or r.get("kind") == "NAMEPLATE" for r in rows),
        "low_light": sum(r.get("lighting") == "low" for r in rows),
    }
    if counts["frames"] < 40:
        problems.append(f"only {counts['frames']} frames (brief asks for >= 40)")
    if counts["nameplates"] < 10:
        problems.append(f"only {counts['nameplates']} nameplate frames (>= 10)")
    if counts["low_light"] < 10:
        problems.append(f"only {counts['low_light']} low-light frames (>= 10)")
    return problems


def image_bytes(path: Path, variant: str) -> bytes:
    """Apply EXIF orientation, then the variant transform, and return JPEG bytes.

    variant "phone": the photo as taken.
    variant "glasses": simulates a glasses frame. Long side 1280 (the DAT 720x1280 stream maximum)
    and heavy JPEG recompression (q=55), standing in for Bluetooth HEVC compression."""
    with Image.open(path) as img:
        img = ImageOps.exif_transpose(img).convert("RGB")
        quality = 92
        if variant == "glasses":
            img.thumbnail((1280, 1280), Image.LANCZOS)
            quality = 55
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality)
        return buf.getvalue()


# --------------------------------------------------------------------------------------------
# Running with cache
# --------------------------------------------------------------------------------------------


@dataclass
class Prediction:
    file: str
    kind: str
    fields: dict | None
    error: str | None
    model: str
    input_tokens: int
    output_tokens: int
    latency_ms: int
    cost_usd: float
    image_bytes: int
    cached: bool


def run_one(row: dict, args, extractor: ClaudeExtractor | None) -> Prediction:
    data = image_bytes(DATASET / "images" / row["file"], args.variant)
    key = hashlib.sha256(data + f"|{args.model}|{args.max_side}|{args.effort}|{PROMPT_VERSION}|{row['kind']}|{row.get('room')}|{row.get('surface')}".encode()).hexdigest()[:24]
    cache_file = CACHE / f"{key}.json"
    if cache_file.exists():
        d = json.loads(cache_file.read_text())
        return Prediction(**{**d, "cached": True})
    if extractor is None:
        raise SystemExit(f"no cached result for {row['file']} and --no-api given")
    if row["kind"] == "NAMEPLATE":
        ex = extract_nameplate(extractor, data, row.get("room") or None)
    else:
        ex = extract_damage(extractor, data, row.get("room") or None, row.get("surface") or None)
    llm: LlmResult = ex.llm
    pred = Prediction(row["file"], row["kind"], ex.fields, llm.error, llm.model, llm.input_tokens, llm.output_tokens,
                      llm.latency_ms, llm.cost_usd, llm.image_bytes_sent or len(data), False)
    CACHE.mkdir(parents=True, exist_ok=True)
    cache_file.write_text(json.dumps({k: v for k, v in asdict(pred).items() if k != "cached"}, indent=1))
    return pred


# --------------------------------------------------------------------------------------------
# Scoring
# --------------------------------------------------------------------------------------------


def norm(s: str | None) -> str:
    return re.sub(r"[\s\-./_]", "", (s or "").upper())


def norm_brand(s: str | None) -> str:
    return re.sub(r"[^A-Z]", "", (s or "").upper()).replace("CORPORATION", "").replace("INC", "")


def norm_date(s: str | None) -> str:
    s = s or ""
    # MM/YYYY first, else "06/2018" would be read as year-only 2018.
    m = re.search(r"(?<!\d)(\d{1,2})\D((?:19|20)\d{2})(?!\d)", s)
    if m and 1 <= int(m.group(1)) <= 12:
        return f"{m.group(2)}-{int(m.group(1)):02d}"
    m = re.search(r"((?:19|20)\d{2})(?:\D(\d{1,2}))?(?!\d)", s)
    if m:
        month = m.group(2)
        return f"{m.group(1)}-{int(month):02d}" if month and 1 <= int(month) <= 12 else m.group(1)
    return norm(s)


def cer(truth: str, pred: str) -> float:
    a, b = norm(truth), norm(pred)
    if not a:
        return 0.0 if not b else 1.0
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1] / len(a)


def same(field_name: str, truth: str, pred: str) -> bool:
    if field_name == "mfg_date":
        t, p = norm_date(truth), norm_date(pred)
        return t == p or (len(t) == 4 and p.startswith(t))  # labelled year only: year match counts
    if field_name == "manufacturer":
        return norm_brand(truth) == norm_brand(pred) or (len(norm_brand(truth)) > 3 and norm_brand(truth) in norm_brand(pred))
    if field_name == "appliance_type":
        return norm(truth) in norm(pred) or norm(pred) in norm(truth)
    return norm(truth) == norm(pred)


@dataclass
class FieldScore:
    name: str
    n: int = 0
    correct: int = 0
    predicted: int = 0
    correct_predicted: int = 0
    readable: int = 0
    cer_sum: float = 0.0
    cer_n: int = 0
    points: list = field(default_factory=list)  # (confidence, raw_confidence, correct, file, truth, pred)

    def summary(self) -> dict:
        return {
            "n": self.n,
            "accuracy": ratio(self.correct, self.n),
            "precision": ratio(self.correct_predicted, self.predicted),
            "recall": ratio(self.correct_predicted, self.readable),
            "abstain_rate": ratio(self.n - self.predicted, self.n),
            "mean_cer": round(self.cer_sum / self.cer_n, 3) if self.cer_n else None,
        }


def ratio(a: int, b: int) -> float | None:
    return round(a / b, 3) if b else None


def score(rows: list[dict], preds: dict[str, Prediction]) -> dict:
    fields = {f: FieldScore(f) for f in NAMEPLATE_FIELDS + ["damage_type", "area_sqft"]}
    failures = []
    area_errors = []
    for r in rows:
        p = preds.get(r["file"])
        if p is None:
            continue
        if p.fields is None:
            failures.append({"file": r["file"], "error": p.error})
            continue
        if r["kind"] == "NAMEPLATE":
            for f in NAMEPLATE_FIELDS:
                truth = r.get(f, "")
                if truth == "":
                    continue  # not on the plate: not scored
                out = p.fields.get(FIELD_MAP[f], {})
                pred = out.get("value")
                pred_s = None if pred is None else str(pred)
                s = fields[f]
                s.n += 1
                unreadable = truth.upper() == "UNREADABLE"
                if not unreadable:
                    s.readable += 1
                if pred_s is not None:
                    s.predicted += 1
                ok = (pred_s is None) if unreadable else (pred_s is not None and same(f, truth, pred_s))
                if ok:
                    s.correct += 1
                    if pred_s is not None:
                        s.correct_predicted += 1
                if not unreadable and pred_s is not None:
                    s.cer_sum += cer(truth, pred_s)
                    s.cer_n += 1
                if pred_s is not None:
                    s.points.append((out.get("confidence", 0.0), out.get("model_confidence"), ok, r["file"], truth, pred_s, out.get("flags", [])))
        else:
            truth = r.get("damage_type", "")
            if truth:
                out = p.fields.get("damage_type", {})
                pred = out.get("value")
                s = fields["damage_type"]
                s.n += 1
                s.readable += 1
                ok = pred is not None and pred == truth
                if pred is not None:
                    s.predicted += 1
                    s.points.append((out.get("confidence", 0.0), out.get("model_confidence"), ok, r["file"], truth, pred, out.get("flags", [])))
                if ok:
                    s.correct += 1
                    s.correct_predicted += 1
            if r.get("width_in") and r.get("height_in"):
                true_area = float(r["width_in"]) * float(r["height_in"]) / 144
                out = p.fields.get("area_sqft", {})
                pred = out.get("value")
                s = fields["area_sqft"]
                s.n += 1
                s.readable += 1
                if pred is not None:
                    s.predicted += 1
                    rel = abs(float(pred) - true_area) / true_area
                    area_errors.append({"file": r["file"], "true_sqft": round(true_area, 2), "pred_sqft": pred, "abs_pct_error": round(100 * rel, 1),
                                        "reference": p.fields.get("reference_object")})
                    ok = rel <= 0.5  # "within 50%": rough size is the requirement
                    s.points.append((out.get("confidence", 0.0), out.get("model_confidence"), ok, r["file"], f"{true_area:.1f}", str(pred), out.get("flags", [])))
                    if ok:
                        s.correct += 1
                        s.correct_predicted += 1
    all_points = [pt for s in fields.values() for pt in s.points]
    return {
        "fields": {k: v.summary() for k, v in fields.items() if v.n},
        "extraction_failures": failures,
        "calibration_final": calibration([(c, ok) for c, _, ok, *_ in all_points]),
        "calibration_raw_model": calibration([(raw, ok) for _, raw, ok, *_ in all_points if raw is not None]),
        "area_errors": area_errors,
        "area_mape_pct": round(statistics.mean(e["abs_pct_error"] for e in area_errors), 1) if area_errors else None,
        "worst": worst(all_points, failures),
    }


def calibration(points: list[tuple[float, bool]]) -> dict:
    """Reliability bins, expected calibration error, Brier score and AUROC (does confidence rank
    right answers above wrong ones?)."""
    if not points:
        return {}
    bins = []
    edges = [0, 0.2, 0.4, 0.6, 0.8, 0.9, 1.0001]
    ece = 0.0
    for lo, hi in zip(edges, edges[1:]):
        b = [(c, ok) for c, ok in points if lo <= c < hi]
        if not b:
            continue
        acc = sum(ok for _, ok in b) / len(b)
        conf = sum(c for c, _ in b) / len(b)
        ece += len(b) / len(points) * abs(acc - conf)
        bins.append({"range": f"{lo:.1f}-{min(hi, 1):.1f}", "n": len(b), "mean_confidence": round(conf, 3), "accuracy": round(acc, 3)})
    brier = sum((c - ok) ** 2 for c, ok in points) / len(points)
    pos = [c for c, ok in points if ok]
    neg = [c for c, ok in points if not ok]
    auroc = None
    if pos and neg:
        wins = sum((p > n) + 0.5 * (p == n) for p in pos for n in neg)
        auroc = round(wins / (len(pos) * len(neg)), 3)
    return {"n": len(points), "ece": round(ece, 3), "brier": round(brier, 3), "auroc": auroc, "bins": bins,
            "mean_conf_correct": round(statistics.mean(pos), 3) if pos else None, "mean_conf_wrong": round(statistics.mean(neg), 3) if neg else None}


def worst(points: list, failures: list) -> list[dict]:
    """Five worst: confidently wrong answers first (they're the dangerous ones), then hard failures."""
    wrong = sorted((pt for pt in points if not pt[2]), key=lambda pt: -pt[0])
    out = [{"file": f, "confidence": round(c, 3), "truth": t, "predicted": p, "flags": flags} for c, _, _, f, t, p, flags in wrong[:5]]
    for fl in failures:
        if len(out) >= 5:
            break
        out.append({"file": fl["file"], "confidence": None, "truth": None, "predicted": None, "flags": [f"extraction failed: {fl['error']}"]})
    return out


def costs(preds: list[Prediction]) -> dict:
    live = [p for p in preds if p.input_tokens]
    if not live:
        return {}
    by_kind = {}
    for kind in ("NAMEPLATE", "DAMAGE"):
        ks = [p for p in live if p.kind == kind]
        if ks:
            by_kind[kind] = {
                "n": len(ks),
                "mean_cost_usd": round(statistics.mean(p.cost_usd for p in ks), 5),
                "mean_input_tokens": round(statistics.mean(p.input_tokens for p in ks)),
                "mean_output_tokens": round(statistics.mean(p.output_tokens for p in ks)),
                "latency_ms_p50": statistics.median(p.latency_ms for p in ks),
                "latency_ms_p95": sorted(p.latency_ms for p in ks)[max(0, math.ceil(0.95 * len(ks)) - 1)],
                "mean_image_kb": round(statistics.mean(p.image_bytes for p in ks) / 1024, 1),
            }
    per_job = None
    if "NAMEPLATE" in by_kind and "DAMAGE" in by_kind:
        per_job = round(JOB_MIX["NAMEPLATE"] * by_kind["NAMEPLATE"]["mean_cost_usd"] + JOB_MIX["DAMAGE"] * by_kind["DAMAGE"]["mean_cost_usd"], 4)
    return {"by_kind": by_kind, "total_cost_usd": round(sum(p.cost_usd for p in live), 4),
            "projected_photo_cost_per_job_usd": per_job, "job_mix_assumed": JOB_MIX,
            "note": "Voice-note structuring is text-only and excluded; it is measured from the back-office metrics."}


# --------------------------------------------------------------------------------------------
# Report
# --------------------------------------------------------------------------------------------


def markdown(run: dict) -> str:
    lines = [f"# Extraction eval: {run['run_id']}", "",
             f"Model `{run['model']}`, effort `{run['effort']}`, variant `{run['variant']}`, max image side `{run['max_side'] or 'full'}`, prompt `{run['prompt_version']}`.",
             f"{run['frames']} frames; {run['cached']} answers from cache.", "",
             "## Per-field results", "", "| field | n | accuracy | precision | recall | abstain | mean CER |", "|---|---|---|---|---|---|---|"]
    for k, v in run["scores"]["fields"].items():
        lines.append(f"| {k} | {v['n']} | {v['accuracy']} | {v['precision']} | {v['recall']} | {v['abstain_rate']} | {v['mean_cer']} |")
    lines += ["", "Accuracy: the answer is right, and an unreadable field correctly comes back empty. Precision: the share of given values that are right. Recall: the share of readable values found and right. area_sqft counts as correct within ±50% of the tape-measured area.", ""]
    fails = run["scores"]["extraction_failures"]
    lines += [f"Extraction failure rate: {len(fails)}/{run['frames']}" + (f" ({', '.join(f['error'] or '?' for f in fails)})" if fails else ""), ""]
    if run["scores"].get("area_mape_pct") is not None:
        lines += [f"Damage area MAPE vs tape measure: {run['scores']['area_mape_pct']}% (n={len(run['scores']['area_errors'])})", ""]
    for label, key in (("after validation rules", "calibration_final"), ("raw model confidence", "calibration_raw_model")):
        c = run["scores"][key]
        if c:
            lines += [f"## Calibration ({label})", "", f"ECE {c['ece']} · Brier {c['brier']} · AUROC {c['auroc']} · mean confidence when right {c['mean_conf_correct']}, when wrong {c['mean_conf_wrong']}", "",
                      "| confidence | n | mean conf | accuracy |", "|---|---|---|---|"]
            lines += [f"| {b['range']} | {b['n']} | {b['mean_confidence']} | {b['accuracy']} |" for b in c["bins"]]
            lines.append("")
    lines += ["## Five worst failures (root causes analysed in docs/eval_report.md)", ""]
    for w in run["scores"]["worst"]:
        lines.append(f"- `{w['file']}`: truth `{w['truth']}`, predicted `{w['predicted']}`, confidence {w['confidence']}; flags: {'; '.join(w['flags']) or 'none'}")
    c = run["costs"]
    if c:
        lines += ["", "## Cost and latency", "", "| kind | n | mean $ | in tok | out tok | p50 ms | p95 ms | image KB |", "|---|---|---|---|---|---|---|---|"]
        for k, v in c["by_kind"].items():
            lines.append(f"| {k} | {v['n']} | {v['mean_cost_usd']} | {v['mean_input_tokens']} | {v['mean_output_tokens']} | {v['latency_ms_p50']} | {v['latency_ms_p95']} | {v['mean_image_kb']} |")
        lines += ["", f"Projected photo-extraction cost per job ({c['job_mix_assumed']}): ${c['projected_photo_cost_per_job_usd']}. Total spent this run: ${c['total_cost_usd']}."]
    return "\n".join(lines) + "\n"


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model", default="claude-opus-5-5")
    ap.add_argument("--effort", default="low")
    ap.add_argument("--max-side", type=int, default=None)
    ap.add_argument("--variant", choices=["phone", "glasses"], default="phone")
    ap.add_argument("--dry-run", action="store_true", help="validate labels only")
    ap.add_argument("--no-api", action="store_true", help="score cached answers only")
    ap.add_argument("--limit", type=int, default=None)
    args = ap.parse_args()

    rows = load_labels()
    problems = validate_labels(rows)
    print(f"{len(rows)} labelled frames")
    for p in problems:
        print("  !", p)
    if args.dry_run:
        sys.exit(1 if any("missing" in p or "must" in p for p in problems) else 0)
    rows = [r for r in rows if (DATASET / "images" / r["file"]).exists()][: args.limit]
    extractor = None if args.no_api else ClaudeExtractor(model=args.model, effort=args.effort, fallbacks=True, max_image_side=args.max_side)

    preds: dict[str, Prediction] = {}
    started = time.monotonic()
    for i, r in enumerate(rows, 1):
        p = run_one(r, args, extractor)
        preds[r["file"]] = p
        print(f"[{i}/{len(rows)}] {r['file']}: {'cache' if p.cached else f'{p.latency_ms} ms ${p.cost_usd:.4f}'}{' ERROR ' + p.error if p.error else ''}")
    run_id = f"{datetime.now():%Y%m%d-%H%M}-{args.model}-{args.variant}-{args.max_side or 'full'}"
    run = {
        "run_id": run_id, "model": args.model, "effort": args.effort, "variant": args.variant, "max_side": args.max_side,
        "prompt_version": PROMPT_VERSION, "frames": len(rows), "cached": sum(p.cached for p in preds.values()),
        "wall_seconds": round(time.monotonic() - started, 1),
        "scores": score(rows, preds), "costs": costs(list(preds.values())),
        "predictions": {k: asdict(v) for k, v in preds.items()},
    }
    REPORTS.mkdir(parents=True, exist_ok=True)
    (REPORTS / f"{run_id}.json").write_text(json.dumps(run, indent=1))
    (REPORTS / f"{run_id}.md").write_text(markdown(run))
    print(markdown(run))
    print(f"wrote eval/reports/{run_id}.md")


if __name__ == "__main__":
    main()
