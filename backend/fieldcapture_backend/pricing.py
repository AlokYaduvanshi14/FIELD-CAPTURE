"""Per-token prices (USD per million tokens, Anthropic first-party API, as of 2026-11).

Used to turn each response's `usage` into a cost. Thinking tokens are billed as output tokens and
are included in `usage.output_tokens`.
"""

from __future__ import annotations

PRICES_PER_MTOK: dict[str, tuple[float, float]] = {
    "claude-opus-5-5": (4.00, 20.00),
    "claude-sonnet-5-5": (2.00, 10.00),
    "claude-haiku-5-5": (0.10, 0.50),  # prompts up to 100K tokens
    "fake": (0.0, 0.0),
}

# Message Batches API: 50% of standard price, results within 24 h (non-interactive work only).
BATCH_DISCOUNT = 0.5


def cost_usd(model: str, input_tokens: int, output_tokens: int, batch: bool = False) -> float:
    price_in, price_out = PRICES_PER_MTOK.get(model, PRICES_PER_MTOK["claude-opus-5-5"])
    cost = (input_tokens * price_in + output_tokens * price_out) / 1_000_000
    return round(cost * (BATCH_DISCOUNT if batch else 1.0), 6)
