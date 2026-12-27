# Author: Animesh Kumar Dubey
"""What-if runs over the liquidity forecast, in euros. Plain arithmetic, so every number can be checked."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass


@dataclass(frozen=True)
class Day:
    day: str
    low: float
    middle: float
    high: float


@dataclass(frozen=True)
class Change:
    """Money that comes in (or, below zero, goes out) on one day and stays."""

    day: int
    eur: float
    what: str


def simulate(
    available: float,
    minimum: float,
    days: Sequence[Day],
    changes: Sequence[Change] = (),
    exposure: dict[str, float] | None = None,
    rate_moves: dict[str, float] | None = None,
    outflow_percent: float = 0.0,
) -> dict:
    """``rate_moves`` says by how many percent each currency gains against the euro."""
    revalued = sum(
        (exposure or {}).get(currency, 0.0) * percent / 100
        for currency, percent in (rate_moves or {}).items()
        if currency != "EUR"  # it cannot move against itself
    )
    base, changed = [], []
    extra, before = 0.0, available
    for number, day in enumerate(days, start=1):
        # Of the expected moves only the outflows are stretched.
        extra -= max(before - day.middle, 0.0) * outflow_percent / 100
        before = day.middle
        shift = revalued + extra + sum(c.eur for c in changes if c.day <= number)
        base.append({"day": day.day, "low": day.low, "middle": day.middle, "high": day.high})
        changed.append(
            {
                "day": day.day,
                "low": round(day.low + shift, 2),
                "middle": round(day.middle + shift, 2),
                "high": round(day.high + shift, 2),
            }
        )
    worst = min(range(len(changed)), key=lambda i: changed[i]["low"])
    lowest = round(changed[worst]["low"] - minimum, 2)
    return {
        "base": base,
        "days": changed,
        "lowestHeadroomBaseEur": round(min(row["low"] for row in base) - minimum, 2),
        "lowestHeadroomEur": lowest,
        "lowestDay": changed[worst]["day"],
        "daysBelowMinimum": [row["day"] for row in changed if row["low"] < minimum],
        "revaluationEur": round(revalued, 2),
        "advice": _advice(changed, minimum, lowest),
    }


def _advice(days: list[dict], minimum: float, lowest: float) -> str:
    first = next((i for i, row in enumerate(days, start=1) if row["low"] < minimum), None)
    if first is None:
        return "Even the low line stays above the minimum on every day."
    likely = any(row["middle"] < minimum for row in days)
    chance = "is likely to fall" if likely else "could fall"
    return (
        f"The balance {chance} below the minimum from day {first} on. "
        f"About EUR {-lowest:,.0f} by then, or later payments of that size, would prevent it."
    )
