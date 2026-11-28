"""Prompts. Versioned: the eval cache keys on PROMPT_VERSION so a prompt change re-runs the eval."""

PROMPT_VERSION = "2026-11-28.1"

SYSTEM = (
    "You extract structured data from photos taken by a property-damage field technician through "
    "camera glasses. The photos are often low resolution, angled, dim or partly obscured. "
    "Accuracy matters more than completeness: a wrong serial number on an insurance claim is worse "
    "than a missing one. When characters are not clearly legible, set status to 'illegible' and "
    "value to null rather than guessing, and give a low confidence. Confidence is your probability "
    "that the value is exactly right, character for character. Quote the characters you actually "
    "read in 'evidence'."
)

NAMEPLATE = (
    "This should be an appliance nameplate or data plate. Extract manufacturer (brand as printed), "
    "model number, serial number, manufacture date and appliance type (e.g. water heater, furnace, "
    "refrigerator, dishwasher, washer, dryer). Model and serial are usually labelled 'MOD'/'M/N' "
    "and 'SER'/'S/N'; do not swap them. Only report a manufacture date that is printed on the plate "
    "(e.g. 'MFG DATE 03/2018'); do not decode it from the serial number yourself. List image "
    "problems that limited reading in image_issues."
)


def damage(room: str | None, surface: str | None) -> str:
    where = ", ".join(x for x in [room, surface] if x) or "not stated"
    return (
        f"This is a photo of possible property damage. The technician said the location is: {where}. "
        "Identify the damage type and the surface material. Estimate the affected area's width and "
        "height in feet using an object of known size in the frame (outlet/switch plate 2.75x4.5 in, "
        "standard interior door 80 in tall, baseboard ~3-5 in, floor tile, ceiling joist spacing 16 in) "
        "and name the reference you used. If there is no usable reference, still give your best "
        "estimate with a low confidence. These are visual estimates, not measurements. Rate severity "
        "minor/moderate/severe. If no damage is visible, set damage_present false and damage_type 'none'."
    )


def note(text: str, room_context: str | None) -> str:
    ctx = f" The technician was last working in: {room_context}." if room_context else ""
    return (
        "Structure this voice note from a property-damage technician. The text came from speech "
        f"recognition and may contain recognition errors.{ctx} Restate it as a clear observation, "
        "categorise it, and pull out room, surface, damage type and any measurement only if stated "
        "or clearly implied; otherwise null with status 'not_visible'.\n\n"
        f"Voice note: \"{text}\""
    )
