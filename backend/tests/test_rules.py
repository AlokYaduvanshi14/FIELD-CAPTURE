from __future__ import annotations

import json
from datetime import date

from conftest import damage_out, nameplate_out, num, text
from fieldcapture_backend.config import REPO_DIR
from fieldcapture_backend.estimation import build_estimate
from fieldcapture_backend.extraction import extract_damage, extract_nameplate
from fieldcapture_backend.llm import ScriptedExtractor, strict_schema
from fieldcapture_backend.models import DamageLlm, NameplateLlm
from fieldcapture_backend.records import job_record_schema
from fieldcapture_backend.validators import decode_serial_date

CATALOGUE = REPO_DIR / "config" / "line_items.yaml"
TODAY = date(2026, 11, 28)


# --- serial decoding -------------------------------------------------------------------------


def test_ao_smith_serial_decodes_year_and_week():
    d = decode_serial_date("A.O. Smith", "1824A012345", TODAY)
    assert (d.year, d.month) == (2018, 6)


def test_bradford_white_letters_pick_the_most_recent_cycle():
    # 'L' = 2014 or 2034; 2034 is in the future, so 2014. 'C' = March.
    d = decode_serial_date("Bradford White", "LC1234567", TODAY)
    assert (d.year, d.month) == (2014, 3)


def test_unknown_brand_is_never_guessed():
    assert decode_serial_date("Rheem", "Q101912345", TODAY) is None
    assert decode_serial_date(None, "1824A012345", TODAY) is None


# --- nameplate validation --------------------------------------------------------------------


def run_nameplate(out: NameplateLlm):
    return extract_nameplate(ScriptedExtractor([out]), b"img", "laundry room", True, 0.9, TODAY).fields


def test_printed_date_agreeing_with_serial_gets_confidence_boost():
    f = run_nameplate(nameplate_out(manufacture_date=text("06/2018", 0.6)))
    assert f["manufacture_date"]["confidence"] >= 0.9
    assert any("agrees" in flag for flag in f["manufacture_date"]["flags"])


def test_printed_date_disagreeing_with_serial_is_penalised():
    f = run_nameplate(nameplate_out(manufacture_date=text("2011", 0.9)))
    assert f["manufacture_date"]["confidence"] < 0.5


def test_model_equal_to_serial_lowers_both():
    f = run_nameplate(nameplate_out(model_number=text("ABC12345"), serial_number=text("ABC12345")))
    assert f["model_number"]["confidence"] < 0.5 and f["serial_number"]["confidence"] < 0.5


def test_illegible_serial_has_zero_confidence_and_no_decode():
    f = run_nameplate(nameplate_out(serial_number=text(None, 0.2, status="illegible")))
    assert f["serial_number"]["value"] is None and f["serial_number"]["confidence"] == 0
    assert f["manufacture_date"]["value"] is None


def test_image_issues_lower_every_field():
    clean = run_nameplate(nameplate_out())
    glare = run_nameplate(nameplate_out(image_issues=["glare"]))
    assert glare["model_number"]["confidence"] < clean["model_number"]["confidence"]


def test_inferred_room_is_capped():
    f = run_nameplate(nameplate_out())
    assert f["room"]["status"] == "inferred" and f["room"]["confidence"] <= 0.7


# --- damage validation -----------------------------------------------------------------------


def run_damage(out: DamageLlm):
    return extract_damage(ScriptedExtractor([out]), b"img", "kitchen", "north wall").fields


def test_area_is_derived_when_missing():
    f = run_damage(damage_out(area_sqft=num(None)))
    assert f["area_sqft"]["value"] == 6.0 and f["area_sqft"]["status"] == "derived"


def test_inconsistent_area_is_flagged():
    f = run_damage(damage_out(area_sqft=num(30.0)))
    assert any("inconsistent" in flag for flag in f["area_sqft"]["flags"])


def test_no_reference_object_lowers_size_confidence():
    with_ref = run_damage(damage_out())
    without = run_damage(damage_out(reference_object=None))
    assert without["area_sqft"]["confidence"] < with_ref["area_sqft"]["confidence"]


def test_unknown_damage_type_maps_to_other():
    f = run_damage(damage_out(damage_type=text("efflorescence")))
    assert f["damage_type"]["value"] == "other"


# --- estimation ------------------------------------------------------------------------------


def obs(oid, **fields):
    def fld(v, c=0.8):
        return {"value": v, "confidence": c, "status": "extracted", "source": "vision_llm", "flags": []}

    base = {"observation_id": oid, "capture_id": oid, "room": fld("kitchen"), "surface": fld("north wall"), "damage_type": fld("water_stain"),
            "surface_material": fld("drywall"), "width_ft": fld(3.0), "height_ft": fld(2.0), "area_sqft": fld(6.0), "severity": fld("moderate")}
    base.update({k: fld(v) for k, v in fields.items()})
    return base


def codes(est):
    return {li.code: li for li in est.line_items}


def test_moderate_wall_water_damage():
    est = codes(build_estimate({"damages": [obs("d1")], "notes": []}, CATALOGUE))
    assert {"DRY-RR", "PAINT", "INS-REM", "INS-INST", "BASE-RR", "WTR-INSP", "MOIST-MAP", "DEHU", "DEBRIS"} <= set(est)
    assert est["DRY-RR"].quantity == 8  # 6 SF * 1.25 = 7.5 -> 8 (min 8)
    assert est["DRY-RR"].quantity_basis == "visual_estimate"
    assert est["DEHU"].quantity_basis == "allowance"


def test_minor_stain_is_seal_and_paint_not_replacement():
    est = codes(build_estimate({"damages": [obs("d1", severity="minor")], "notes": []}, CATALOGUE))
    assert "STAIN-SEAL" in est and "DRY-RR" not in est and "DEBRIS" not in est


def test_ceiling_sag_uses_ceiling_code_and_antimicrobial_for_mold():
    est = codes(build_estimate({"damages": [obs("d1", surface="ceiling", damage_type="ceiling_sag"), obs("d2", damage_type="mold_suspected")], "notes": []}, CATALOGUE))
    assert "CEIL-RR" in est and "ANTI-MIC" in est


def test_subfloor_note_adds_allowance():
    note = {"observation_id": "n1", "capture_id": "n1", "original_text": "subfloor soft by the cabinet",
            "observation": {"value": "soft subfloor", "confidence": 0.9}, "damage_type": {"value": "rot", "confidence": 0.6}, "room": {"value": "kitchen"}}
    est = codes(build_estimate({"damages": [], "notes": [note]}, CATALOGUE))
    assert est["SUBFL-REP"].quantity == 16 and est["SUBFL-REP"].quantity_basis == "allowance"
    assert "WTR-INSP" in est  # rot counts as water damage


def test_areas_from_two_walls_add_up_and_cite_both():
    est = codes(build_estimate({"damages": [obs("d1"), obs("d2", area_sqft=20.0)], "notes": []}, CATALOGUE))
    assert est["DRY-RR"].quantity == 8 + 25
    assert est["DRY-RR"].source_observation_ids == ["d1", "d2"]


def test_no_damage_means_no_lines():
    est = build_estimate({"damages": [obs("d1", damage_type="none")], "notes": []}, CATALOGUE)
    assert est.line_items == []


def test_catalogue_has_10_to_15_codes():
    import yaml

    items = yaml.safe_load(CATALOGUE.read_text())["items"]
    assert 10 <= len(items) <= 15
    assert len({i["code"] for i in items}) == len(items)


# --- schemas ---------------------------------------------------------------------------------


def test_strict_schema_closes_every_object():
    schema = strict_schema(DamageLlm)

    def walk(node):
        if isinstance(node, dict):
            if node.get("type") == "object" and "properties" in node:
                assert node["additionalProperties"] is False
                assert set(node["required"]) == set(node["properties"])
            assert "$ref" not in node and "minimum" not in node
            for v in node.values():
                walk(v)
        elif isinstance(node, list):
            for v in node:
                walk(v)

    walk(schema)


def test_committed_job_record_schema_is_current():
    committed = json.loads((REPO_DIR / "schema" / "job_record.schema.json").read_text())
    assert committed == job_record_schema(), "run: python -m fieldcapture_backend.export_schema"
