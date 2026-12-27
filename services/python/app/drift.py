# Author: Animesh Kumar Dubey
"""Compares what the risk model sees now with what it was trained on."""

from __future__ import annotations

import math

import numpy as np

LEAST_SAMPLES = 200
NO_HISTORY = "HISTORY_UNAVAILABLE"  # the treasury API adds this reason when the history could not be read


def stability_index(reference: dict[str, list[float]], values: np.ndarray) -> float:
    """Population stability index: below 0.1 nothing changed, above 0.25 a lot did."""
    # The inputs were rounded to 4 places when they were stored. Counts such as "one payment today" lie on an
    # edge, so the edges are rounded in the same way, or all of them would fall into the bin below.
    edges = np.round(np.array(reference["edges"], dtype=float), 4)
    edges[0], edges[-1] = -np.inf, np.inf
    counts, _ = np.histogram(values, edges)
    now = np.maximum(counts / len(values), 1e-4)
    before = np.maximum(np.array(reference["shares"]), 1e-4)
    return float(np.sum((now - before) * np.log(now / before)))


def knows_history(reasons: list[dict] | None) -> bool:
    """Without the history the inputs are placeholders, not what the payment looked like."""
    return all(reason["code"] != NO_HISTORY for reason in reasons or [])


def check(reference: dict[str, dict], rows: list[dict], limit: float) -> dict:
    """``rows`` are screenings with ``score``, ``reasons`` and ``inputs``.

    The training data is made up and holds far more bad payments than a normal week, so the score is
    reported and only the inputs decide whether the model drifts.
    """
    usable = [r for r in rows if r["score"] is not None and r["inputs"] and knows_history(r.get("reasons"))]
    detail: dict = {
        "samples": len(rows),
        "withoutScore": round(1 - len(usable) / len(rows), 4) if rows else 0.0,
        "limit": limit,
    }
    if len(usable) < LEAST_SAMPLES:
        return detail | {"status": "TOO_FEW", "features": {}}
    found = {
        name: round(stability_index(reference[name], np.array([r["inputs"][name] for r in usable])), 4)
        for name in usable[0]["inputs"]
        if name in reference
    }
    score = stability_index(reference["score"], np.array([float(row["score"]) for row in usable]))
    worst = max(found, key=found.get)
    drifted = found[worst] > limit
    return detail | {
        "status": "DRIFT" if drifted else "HEALTHY",
        "features": dict(sorted(found.items(), key=lambda item: -item[1])),
        "worst": worst,
        "score": round(score, 4),
        "held": round(sum(float(r["score"]) >= 0.7 for r in usable) / len(usable), 4),
        "middle": round(math.fsum(float(r["score"]) for r in usable) / len(usable), 4),
    }
