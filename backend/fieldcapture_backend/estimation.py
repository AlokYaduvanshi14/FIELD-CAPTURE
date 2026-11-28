"""Observations -> draft line items. Deterministic rules, no model call: an estimator must be able to
see exactly why each line is there (`rationale`) and which observation caused it.

Quantities are visual estimates (`quantity_basis: visual_estimate`) or defaults (`allowance`),
never measurements.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import yaml

from .models import Estimate, LineItem

DISCLAIMER = (
    "Draft generated from glasses photos and voice notes. Sizes are visual estimates from a single "
    "photo using reference objects, not measurements; verify on site before submitting."
)

WATER_TYPES = {"water_stain", "active_leak", "mold_suspected", "swelling", "rot", "ceiling_sag", "drywall_damage"}
REMOVAL_CODES = {"DRY-RR", "CEIL-RR", "INS-REM", "SUBFL-REP", "FLR-REM", "BASE-RR"}


@dataclass
class CatalogueItem:
    code: str
    description: str
    unit: str
    waste: float = 0.0
    min: float = 0.0
    allowance: float | None = None


def load_catalogue(path: Path) -> tuple[str, dict[str, CatalogueItem]]:
    data = yaml.safe_load(path.read_text())
    items = {i["code"]: CatalogueItem(**i) for i in data["items"]}
    return data["version"], items


def _v(field: dict[str, Any] | None) -> Any:
    return field.get("value") if isinstance(field, dict) else None


def _c(field: dict[str, Any] | None) -> float:
    return float(field.get("confidence", 0.0)) if isinstance(field, dict) else 0.0


class _Builder:
    def __init__(self, catalogue: dict[str, CatalogueItem]):
        self.catalogue = catalogue
        self.lines: dict[str, LineItem] = {}

    def add(self, code: str, quantity: float | None, basis: str, confidence: float, source: str, rationale: str) -> None:
        item = self.catalogue[code]
        if quantity is None:
            if item.allowance is None:
                quantity, basis = 1.0, "count"
            else:
                quantity, basis = item.allowance, "allowance"
        elif basis == "visual_estimate":
            quantity = max(item.min, quantity * (1 + item.waste))
        quantity = float(math.ceil(quantity)) if item.unit in ("SF", "LF") else float(quantity)
        existing = self.lines.get(code)
        if existing is None:
            self.lines[code] = LineItem(
                code=code, description=item.description, unit=item.unit, quantity=quantity, quantity_basis=basis,  # type: ignore[arg-type]
                confidence=round(confidence, 2), source_observation_ids=[source], rationale=rationale,
            )
            return
        # Same code from several observations: per-job items (EA allowance) don't stack; areas do.
        if item.unit in ("SF", "LF"):
            existing.quantity += quantity
        if source not in existing.source_observation_ids:
            existing.source_observation_ids.append(source)
        existing.confidence = round(min(existing.confidence, confidence), 2)
        existing.rationale += f"; {rationale}"


def build_estimate(observations: dict[str, list[dict[str, Any]]], catalogue_path: Path) -> Estimate:
    version, catalogue = load_catalogue(catalogue_path)
    b = _Builder(catalogue)
    damages = observations.get("damages", [])
    notes = observations.get("notes", [])
    rooms_with_water: set[str] = set()

    for d in damages:
        oid = d["observation_id"]
        dtype = _v(d.get("damage_type"))
        if dtype in (None, "none"):
            continue
        surface = (_v(d.get("surface")) or "").lower()
        material = _v(d.get("surface_material"))
        severity = _v(d.get("severity")) or "moderate"
        area = _v(d.get("area_sqft"))
        width = _v(d.get("width_ft"))
        conf = min(_c(d.get("damage_type")), max(_c(d.get("area_sqft")), 0.3))
        basis = "visual_estimate" if area is not None else "allowance"
        room = _v(d.get("room")) or "unknown room"
        where = f"{room}, {surface or 'surface not given'}"
        is_ceiling = "ceiling" in surface
        is_floor = "floor" in surface
        is_wall = not is_ceiling and not is_floor

        if dtype in WATER_TYPES:
            rooms_with_water.add(room)
        if (is_wall or is_ceiling) and material in (None, "drywall", "plaster", "unknown"):
            small = area is not None and float(area) < 4
            if dtype in ("water_stain", "peeling_paint") and severity == "minor":
                b.add("STAIN-SEAL", area, basis, conf, oid, f"minor {dtype} on {where}")
                b.add("PAINT", area, basis, conf, oid, f"repaint after spot seal, {where}")
            elif small and dtype not in ("mold_suspected", "ceiling_sag"):
                b.add("DRY-PATCH", None, "count", conf, oid, f"small {dtype} (~{area} SF) on {where}")
                b.add("PAINT", area, basis, conf, oid, f"repaint patch, {where}")
            else:
                code = "CEIL-RR" if is_ceiling else "DRY-RR"
                b.add(code, area, basis, conf, oid, f"{severity} {dtype} on {where}")
                b.add("PAINT", area, basis, conf, oid, f"paint replaced drywall, {where}")
                if dtype in WATER_TYPES and severity in ("moderate", "severe"):
                    b.add("INS-REM", area, basis, conf * 0.7, oid, f"cavity behind {severity} water damage likely wet, {where}")
                    b.add("INS-INST", area, basis, conf * 0.7, oid, f"replace insulation removed at {where}")
            if dtype in ("mold_suspected", "active_leak") or (dtype in WATER_TYPES and severity == "severe"):
                b.add("ANTI-MIC", area, basis, conf, oid, f"{dtype} at {where}")
            if is_wall and width is not None and dtype in WATER_TYPES and severity in ("moderate", "severe"):
                b.add("BASE-RR", float(width), "visual_estimate", conf * 0.8, oid, f"baseboard below wet wall, {where}")
        elif is_floor:
            b.add("FLR-REM", area, basis, conf, oid, f"{dtype} on floor, {where}")
            if dtype in ("rot", "swelling") or severity == "severe":
                b.add("SUBFL-REP", area, basis, conf * 0.7, oid, f"possible subfloor damage under {where}")
        elif "baseboard" in surface:
            b.add("BASE-RR", width, "visual_estimate" if width is not None else "allowance", conf, oid, f"{dtype} on baseboard, {where}")

    for n in notes:
        oid = n["observation_id"]
        text = f"{n.get('original_text', '')} {_v(n.get('observation')) or ''}".lower()
        dtype = _v(n.get("damage_type"))
        conf = max(_c(n.get("observation")) * 0.8, 0.3)
        room = _v(n.get("room")) or "unknown room"
        if dtype in WATER_TYPES:
            rooms_with_water.add(room)
        if "subfloor" in text and any(w in text for w in ("soft", "spongy", "rot", "give", "bounce", "flex")):
            b.add("SUBFL-REP", None, "allowance", conf, oid, f"note: '{n.get('original_text')}' (size not stated, default allowance)")
        if "insulation" in text and any(w in text for w in ("wet", "damp", "soaked")):
            b.add("INS-REM", None, "allowance", conf, oid, f"note: '{n.get('original_text')}'")
        if "baseboard" in text and any(w in text for w in ("swell", "wet", "damag", "rot")):
            b.add("BASE-RR", None, "allowance", conf, oid, f"note: '{n.get('original_text')}'")
        if any(w in text for w in ("mold", "mould", "musty")):
            b.add("ANTI-MIC", None, "allowance", conf, oid, f"note: '{n.get('original_text')}'")

    if rooms_with_water:
        sources = [o["observation_id"] for o in damages + notes]
        b.add("WTR-INSP", None, "count", 0.9, sources[0], "water damage observed")
        for room in sorted(rooms_with_water):
            b.add("MOIST-MAP", None, "count", 0.8, sources[0], f"moisture mapping, {room}")
        b.lines["MOIST-MAP"].quantity = float(len(rooms_with_water))
        b.add("DEHU", None, "allowance", 0.6, sources[0], "drying equipment for water damage (default 3 days)")
    if any(code in b.lines for code in REMOVAL_CODES):
        first = next(line for code, line in b.lines.items() if code in REMOVAL_CODES)
        b.add("DEBRIS", None, "count", 0.8, first.source_observation_ids[0], "haul-off for removed materials")

    order = list(catalogue.keys())
    return Estimate(catalogue_version=version, line_items=sorted(b.lines.values(), key=lambda li: order.index(li.code)), disclaimer=DISCLAIMER)
