"""Settings from environment variables (and an optional backend/.env). Secrets never live in code."""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path

BACKEND_DIR = Path(__file__).resolve().parent.parent
REPO_DIR = BACKEND_DIR.parent


def _load_dotenv(path: Path) -> None:
    """Minimal .env loader: KEY=VALUE lines, no override of variables already set."""
    if not path.exists():
        return
    for line in path.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        os.environ.setdefault(key.strip(), value.strip().strip('"').strip("'"))


_load_dotenv(BACKEND_DIR / ".env")


@dataclass(frozen=True)
class Settings:
    data_dir: Path = field(default_factory=lambda: Path(os.environ.get("FIELDCAPTURE_DATA_DIR", BACKEND_DIR / "data")))
    api_token: str = field(default_factory=lambda: os.environ.get("FIELDCAPTURE_TOKEN", "dev-token"))
    model: str = field(default_factory=lambda: os.environ.get("FIELDCAPTURE_MODEL", "claude-opus-5-5"))
    effort: str = field(default_factory=lambda: os.environ.get("FIELDCAPTURE_EFFORT", "low"))
    # Longest image side sent to the model. None = as captured. Downscaling is the main cost lever
    # (image tokens scale with pixel count); see docs/cost_latency.md.
    max_image_side: int | None = field(
        default_factory=lambda: int(v) if (v := os.environ.get("FIELDCAPTURE_MAX_IMAGE_SIDE")) else None
    )
    # Server-side refusal fallbacks (beta). On by default for Opus 5.5; set 0 to disable.
    fallbacks: bool = field(default_factory=lambda: os.environ.get("FIELDCAPTURE_FALLBACKS", "1") != "0")
    # "fake" runs the deterministic offline extractor (tests, demos without a key).
    extractor: str = field(default_factory=lambda: os.environ.get("FIELDCAPTURE_EXTRACTOR", "claude"))
    catalogue_path: Path = field(default_factory=lambda: REPO_DIR / "config" / "line_items.yaml")

    @property
    def db_path(self) -> Path:
        return self.data_dir / "fieldcapture.sqlite3"

    @property
    def evidence_dir(self) -> Path:
        return self.data_dir / "evidence"


def settings() -> Settings:
    return Settings()
