"""Rule checks applied after the model. They never change a value silently: they lower confidence
and record why in `flags`. The eval measures whether these rules improve calibration (confidence
should drop when the answer is wrong); rules that don't help get removed.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import date
from difflib import get_close_matches

from .models import ExtractedField, LlmNumber, LlmText

MAX_CONFIDENCE = 0.98

KNOWN_BRANDS = [
    "A.O. Smith", "AO Smith", "State", "Bradford White", "Rheem", "Ruud", "Richmond", "American Standard",
    "Whirlpool", "GE", "General Electric", "Samsung", "LG", "Bosch", "Kenmore", "Frigidaire", "Maytag",
    "KitchenAid", "Electrolux", "Carrier", "Trane", "Lennox", "Goodman", "Daikin", "York", "Rinnai",
    "Navien", "Noritz", "Takagi", "Bryant", "Amana", "Haier", "Hotpoint", "Miele", "Speed Queen",
    "Insinkerator", "Honeywell", "Panasonic", "Sharp", "Toshiba", "Midea", "Mitsubishi", "Fujitsu",
]


def text_field(f: LlmText, source: str = "vision_llm") -> ExtractedField:
    value = f.value.strip() if isinstance(f.value, str) and f.value.strip() else None
    status = f.status if value is not None or f.status != "extracted" else "not_visible"
    confidence = min(f.confidence, MAX_CONFIDENCE) if value is not None else 0.0
    return ExtractedField(value=value, confidence=round(confidence, 3), model_confidence=f.confidence, status=status, source=source, evidence=f.evidence)


def number_field(f: LlmNumber) -> ExtractedField:
    confidence = min(f.confidence, MAX_CONFIDENCE) if f.value is not None else 0.0
    status = f.status if f.value is not None else ("not_visible" if f.status == "extracted" else f.status)
    return ExtractedField(value=f.value, confidence=round(confidence, 3), model_confidence=f.confidence, status=status, source="vision_llm", evidence=f.evidence)


def penalise(field: ExtractedField, factor: float, flag: str) -> None:
    field.confidence = round(field.confidence * factor, 3)
    field.flags.append(flag)


# --------------------------------------------------------------------------------------------
# Nameplates
# --------------------------------------------------------------------------------------------

_ID_RE = re.compile(r"^[A-Z0-9][A-Z0-9\-/. ]{2,29}$")


def normalise_id(value: str) -> str:
    return re.sub(r"\s+", "", value.upper())


def check_identifier(field: ExtractedField, label: str) -> None:
    if field.value is None:
        return
    raw = str(field.value).upper()
    if not _ID_RE.match(raw):
        penalise(field, 0.6, f"{label}: unusual format")
    # Characters the model often guesses on low-res plates.
    ambiguous = sum(raw.count(c) for c in "O0I1S5B8")
    if len(raw) and ambiguous / len(raw) > 0.5:
        penalise(field, 0.9, f"{label}: many look-alike characters (O/0, I/1, S/5, B/8)")
    if not field.evidence:
        penalise(field, 0.8, f"{label}: no verbatim evidence quoted")


def normalise_brand(field: ExtractedField) -> None:
    if field.value is None:
        return
    match = get_close_matches(str(field.value).strip(), KNOWN_BRANDS, n=1, cutoff=0.8)
    if match:
        field.flags.append(f"brand matches known manufacturer '{match[0]}'")
    else:
        penalise(field, 0.85, "brand not in known-manufacturer list")


@dataclass
class DecodedDate:
    year: int
    month: int | None
    rule: str


def _ao_smith(serial: str, today: date) -> DecodedDate | None:
    # A.O. Smith family (A.O. Smith, State, Reliance, American), 2008+: serial starts YYWW.
    m = re.match(r"^(\d{2})(\d{2})[A-Z]", serial)
    if not m:
        return None
    yy, ww = int(m.group(1)), int(m.group(2))
    year = 2000 + yy
    if not (2008 <= year <= today.year and 1 <= ww <= 53):
        return None
    month = min(12, (ww - 1) * 12 // 52 + 1)
    return DecodedDate(year, month, "A.O. Smith YYWW (2008+)")


_BW_YEARS = "ABCDEFGHJKLMNPSTWXYZ"  # 20-year cycle, letters I O Q R U V skipped; A = 2004/2024
_BW_MONTHS = "ABCDEFGHJKLM"  # A = January ... M = December (no I)


def _bradford_white(serial: str, today: date) -> DecodedDate | None:
    # Bradford White: first letter = year (20-year cycle), second letter = month.
    m = re.match(r"^([A-Z])([A-Z])\d", serial)
    if not m or m.group(1) not in _BW_YEARS or m.group(2) not in _BW_MONTHS:
        return None
    base = 2004 + _BW_YEARS.index(m.group(1))
    while base + 20 <= today.year:
        base += 20
    if base > today.year:
        base -= 20
    return DecodedDate(base, _BW_MONTHS.index(m.group(2)) + 1, "Bradford White year+month letters")


SERIAL_DECODERS = {
    "a.o. smith": _ao_smith,
    "ao smith": _ao_smith,
    "state": _ao_smith,
    "reliance": _ao_smith,
    "american": _ao_smith,
    "bradford white": _bradford_white,
}


def decode_serial_date(manufacturer: str | None, serial: str | None, today: date | None = None) -> DecodedDate | None:
    """Manufacture date from the serial number, for brands with a published, stable scheme.
    Returns None for anything else: guessing a decode is worse than not decoding."""
    if not manufacturer or not serial:
        return None
    key = manufacturer.strip().lower().replace("’", "'")
    decoder = next((d for name, d in SERIAL_DECODERS.items() if key.startswith(name)), None)
    return decoder(normalise_id(serial), today or date.today()) if decoder else None


_DATE_RE = re.compile(r"(?P<y>(?:19|20)\d{2})(?:[-/.](?P<m>\d{1,2}))?|(?P<m2>\d{1,2})[-/.](?P<y2>(?:19|20)\d{2})")


def parse_year_month(value: str) -> tuple[int, int | None] | None:
    m = _DATE_RE.search(value)
    if not m:
        return None
    year = int(m.group("y") or m.group("y2"))
    month_s = m.group("m") or m.group("m2")
    month = int(month_s) if month_s and 1 <= int(month_s) <= 12 else None
    return year, month


def check_manufacture_date(date_field: ExtractedField, manufacturer: ExtractedField, serial: ExtractedField, today: date | None = None) -> ExtractedField:
    today = today or date.today()
    decoded = decode_serial_date(manufacturer.value, serial.value, today)
    if date_field.value is not None:
        parsed = parse_year_month(str(date_field.value))
        if parsed is None:
            penalise(date_field, 0.6, "date not in a recognisable format")
        else:
            year, month = parsed
            if not (1950 <= year <= today.year):
                penalise(date_field, 0.3, f"implausible year {year}")
            if decoded:
                if decoded.year == year:
                    date_field.confidence = round(max(date_field.confidence, 0.9), 3)
                    date_field.flags.append(f"agrees with serial decode ({decoded.rule})")
                else:
                    penalise(date_field, 0.5, f"disagrees with serial decode {decoded.year} ({decoded.rule})")
        return date_field
    if decoded:
        value = f"{decoded.year}-{decoded.month:02d}" if decoded.month else str(decoded.year)
        # Inherits the serial's own uncertainty: a misread serial decodes to a wrong date.
        return ExtractedField(
            value=value,
            confidence=round(min(0.75, serial.confidence * 0.8), 3),
            status="inferred",
            source="serial_decode",
            evidence=f"decoded from serial {serial.value}",
            flags=[decoded.rule],
        )
    return date_field


def check_model_serial_swap(model: ExtractedField, serial: ExtractedField) -> None:
    if model.value and serial.value and normalise_id(str(model.value)) == normalise_id(str(serial.value)):
        penalise(model, 0.5, "model equals serial: one of them is probably wrong")
        penalise(serial, 0.5, "model equals serial: one of them is probably wrong")


def apply_image_issues(fields: list[ExtractedField], issues: list[str]) -> None:
    if issues:
        for f in fields:
            if f.value is not None:
                penalise(f, 0.85, f"image issues: {', '.join(issues)}")


# --------------------------------------------------------------------------------------------
# Damage
# --------------------------------------------------------------------------------------------


def check_dimensions(width: ExtractedField, height: ExtractedField, area: ExtractedField, reference: str | None) -> ExtractedField:
    """Keeps width x height and area consistent. Returns the (possibly derived) area field."""
    if not reference:
        for f in (width, height, area):
            if f.value is not None:
                penalise(f, 0.7, "no reference object for scale")
    for f in (width, height):
        if f.value is not None and not (0.05 <= float(f.value) <= 40):
            penalise(f, 0.3, "implausible dimension")
    if width.value is not None and height.value is not None:
        product = float(width.value) * float(height.value)
        if area.value is None:
            return ExtractedField(
                value=round(product, 1),
                confidence=round(min(width.confidence, height.confidence), 3),
                status="derived",
                source="rule",
                evidence="width_ft x height_ft",
                flags=["area derived from width and height"],
            )
        if product > 0 and abs(float(area.value) - product) / product > 0.35:
            penalise(area, 0.6, f"area {area.value} inconsistent with width x height {product:.1f}")
    if area.value is not None and float(area.value) > 400:
        penalise(area, 0.4, "area over 400 sq ft from a single photo is implausible")
    return area


def voice_field(value: str | None, asr_confidence: float | None, inferred: bool) -> ExtractedField:
    """Room/surface spoken by the technician: authoritative but subject to recognition errors."""
    if value is None:
        return ExtractedField(value=None, confidence=0.0, status="not_visible", source="voice_command")
    base = asr_confidence if asr_confidence is not None and asr_confidence > 0 else 0.9
    if inferred:
        return ExtractedField(value=value, confidence=round(min(base, 0.7), 3), status="inferred", source="context",
                              evidence="carried over from the previous capture", flags=["room not spoken for this capture"])
    return ExtractedField(value=value, confidence=round(min(base, MAX_CONFIDENCE), 3), status="from_voice", source="voice_command")
