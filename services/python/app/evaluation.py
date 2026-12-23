# Author: Animesh Kumar Dubey
"""How good a model is, and whether it may be offered for approval at all."""

from __future__ import annotations

import numpy as np

HOLD_FROM = 0.7


def average_precision(labels: np.ndarray, scores: np.ndarray) -> float:
    order = np.argsort(-scores, kind="stable")
    hits = labels[order]
    precision = np.cumsum(hits) / np.arange(1, len(hits) + 1)
    return float((precision * hits).sum() / max(hits.sum(), 1))


def risk_metrics(labels: np.ndarray, scores: np.ndarray) -> dict[str, float]:
    held = scores >= HOLD_FROM
    bad = labels == 1
    return {
        "averagePrecision": round(average_precision(labels, scores), 4),
        "caught": round(float(held[bad].mean()), 4),
        "wronglyHeld": round(float(held[~bad].mean()), 4),
        "precisionOfHolds": round(float(bad[held].mean()) if held.any() else 0.0, 4),
        "brier": round(float(np.mean((scores - labels) ** 2)), 4),
        "samples": int(len(labels)),
    }


def risk_verdict(new: dict, simple: dict, serving: dict | None) -> list[str]:
    """Why this version may not be approved; empty when it may."""
    why = []
    if new["caught"] < 0.75:
        why.append(f"It holds only {new['caught']:.0%} of the bad payments; at least 75% is asked")
    if new["wronglyHeld"] > 0.01:
        why.append(f"It holds {new['wronglyHeld']:.1%} of the good payments; at most 1% is allowed")
    if new["averagePrecision"] < simple["averagePrecision"] - 0.005:
        why.append("A simple logistic regression ranks payments better")
    if serving and new["averagePrecision"] < serving["averagePrecision"] - 0.02:
        why.append("The version in use ranks payments better")
    return why


def pinball(actual: np.ndarray, predicted: np.ndarray, quantiles: tuple[float, ...]) -> float:
    """The usual loss of quantile forecasts: the lower the better."""
    error = actual[..., None] - predicted
    q = np.array(quantiles)
    return float(np.mean(np.maximum(q * error, (q - 1) * error)))


def forecast_metrics(actual: np.ndarray, predicted: np.ndarray, quantiles: tuple[float, ...]) -> dict:
    inside = (actual >= predicted[..., 0]) & (actual <= predicted[..., -1])
    return {
        "pinball": round(pinball(actual, predicted, quantiles), 4),
        "insideTheBand": round(float(inside.mean()), 4),
        "meanError": round(float(np.mean(np.abs(actual - predicted[..., 1]))), 4),
        "samples": int(len(actual)),
    }


def forecast_verdict(new: dict, simple: dict, serving: dict | None) -> list[str]:
    why = []
    if not 0.7 <= new["insideTheBand"] <= 0.92:
        why.append(f"{new['insideTheBand']:.0%} of the days fall inside the band; it should be about 80%")
    if new["pinball"] > simple["pinball"]:
        why.append("The average of the same weekdays forecasts better")
    if serving and new["pinball"] > serving["pinball"] * 1.05:
        why.append("The version in use forecasts better")
    return why
