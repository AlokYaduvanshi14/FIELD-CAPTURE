"""Tests for the eval's scoring: wrong scoring would silently produce wrong accuracy numbers.
Run: backend/.venv/bin/python -m pytest eval/test_scoring.py -q"""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import run_eval as ev  # noqa: E402


def pred(kind, fields, file="a.jpg"):
    return ev.Prediction(file, kind, fields, None, "m", 100, 10, 1000, 0.01, 1000, True)


def f(value, conf=0.9, raw=0.95):
    return {"value": value, "confidence": conf, "model_confidence": raw, "flags": []}


def test_identifier_matching_ignores_spacing_and_punctuation():
    assert ev.same("serial", "1824 A012-345", "1824A012345")
    assert not ev.same("serial", "1824A012345", "1824A0I2345")


def test_dates_and_brands():
    assert ev.same("mfg_date", "2018-06", "06/2018")
    assert ev.same("mfg_date", "2018", "2018-06")  # year-only label: year match is enough
    assert not ev.same("mfg_date", "2018-06", "2018-07")
    assert ev.norm_date("MFG DATE 03/2017") == "2017-03"
    assert ev.norm_date("2017.03") == "2017-03"
    assert ev.same("manufacturer", "A.O. Smith", "AO SMITH")
    assert ev.same("appliance_type", "water heater", "Gas water heater")


def test_cer():
    assert ev.cer("ABCD", "ABCD") == 0
    assert ev.cer("ABCD", "ABXD") == 0.25


def test_unreadable_truth_rewards_abstaining_and_penalises_guessing():
    rows = [
        {"file": "a.jpg", "kind": "NAMEPLATE", "serial": "UNREADABLE", "manufacturer": "Rheem"},
        {"file": "b.jpg", "kind": "NAMEPLATE", "serial": "UNREADABLE", "manufacturer": ""},
    ]
    preds = {
        "a.jpg": pred("NAMEPLATE", {"serial_number": f(None, 0), "manufacturer": f("Rheem")}),
        "b.jpg": pred("NAMEPLATE", {"serial_number": f("XYZ123", 0.4)}, file="b.jpg"),
    }
    s = ev.score(rows, preds)["fields"]
    assert s["serial"]["accuracy"] == 0.5  # abstained right once, guessed once
    assert s["serial"]["precision"] == 0.0
    assert s["manufacturer"]["n"] == 1  # blank label = not on the plate, not scored


def test_calibration_metrics():
    c = ev.calibration([(0.9, True), (0.7, True), (0.2, False), (0.8, False)])  # 3 of 4 pairs ranked right
    assert c["auroc"] == 0.75
    assert 0 <= c["ece"] <= 1
    perfect = ev.calibration([(0.95, True), (0.1, False)])
    assert perfect["auroc"] == 1.0


def test_worst_failures_are_confident_wrong_answers_first():
    rows = [{"file": "a.jpg", "kind": "NAMEPLATE", "serial": "111"}, {"file": "b.jpg", "kind": "NAMEPLATE", "serial": "222"}]
    preds = {"a.jpg": pred("NAMEPLATE", {"serial_number": f("999", 0.3)}), "b.jpg": pred("NAMEPLATE", {"serial_number": f("888", 0.95)}, file="b.jpg")}
    worst = ev.score(rows, preds)["worst"]
    assert [w["file"] for w in worst] == ["b.jpg", "a.jpg"]


def test_area_within_fifty_percent_counts_as_correct():
    rows = [{"file": "d.jpg", "kind": "DAMAGE", "damage_type": "water_stain", "width_in": "24", "height_in": "12"}]
    preds = {"d.jpg": pred("DAMAGE", {"damage_type": f("water_stain"), "area_sqft": f(2.6), "reference_object": "outlet"}, file="d.jpg")}
    s = ev.score(rows, preds)
    assert s["fields"]["area_sqft"]["accuracy"] == 1.0
    assert s["area_errors"][0]["abs_pct_error"] == 30.0
