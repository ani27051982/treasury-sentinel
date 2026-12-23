# Author: Animesh Kumar Dubey
"""Compares what the risk model sees now with what it was trained on."""

from __future__ import annotations

import math

import numpy as np

LEAST_SAMPLES = 200


def stability_index(reference: dict[str, list[float]], values: np.ndarray) -> float:
    """Population stability index: below 0.1 nothing changed, above 0.25 a lot did."""
    edges = np.array(reference["edges"], dtype=float)
    edges[0], edges[-1] = -np.inf, np.inf
    counts, _ = np.histogram(values, edges)
    now = np.maximum(counts / len(values), 1e-4)
    before = np.maximum(np.array(reference["shares"]), 1e-4)
    return float(np.sum((now - before) * np.log(now / before)))


def check(reference: dict[str, dict], rows: list[dict], limit: float) -> dict:
    """``rows`` are screenings with ``score``, ``complete`` and ``inputs``.

    The training data is made up and holds far more bad payments than a normal week, so the score is
    reported and only the inputs decide whether the model drifts.
    """
    usable = [row for row in rows if row["score"] is not None and row["inputs"]]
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
