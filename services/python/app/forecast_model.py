# Author: Animesh Kumar Dubey
"""Seven days of balance for one currency, as a low, a middle and a high line.

The network reads the net flows of the last 28 days and the calendar of the next seven, and predicts
how far the balance will have moved after each day. The lines are the 10%, 50% and 90% quantiles.
Today counts as booked: the balance that comes in is taken as today's closing balance.
"""

from __future__ import annotations

from datetime import date, timedelta

import numpy as np

from app.network import Network

NAME = "liquidity"
BACK, AHEAD = 28, 7
QUANTILES = (0.1, 0.5, 0.9)


def is_bank_day(day: date, holidays: set[date]) -> bool:
    return day.weekday() < 5 and day not in holidays


def _month_end(day: date) -> bool:
    return (day + timedelta(days=3)).month != day.month


def calendar(start: date, holidays: set[date]) -> list[float]:
    """For each of the coming days: whether banks work, whether the month ends, and the weekday."""
    values: list[float] = []
    for ahead in range(1, AHEAD + 1):
        day = start + timedelta(days=ahead)
        angle = 2 * np.pi * day.weekday() / 7
        values += [
            float(is_bank_day(day, holidays)),
            float(_month_end(day)),
            float(24 <= day.day <= 28),  # the usual days for salaries
            float(np.sin(angle)),
            float(np.cos(angle)),
        ]
    return values


def size_of(flows: np.ndarray) -> float:
    """What a usual day moves; everything is measured in this, so large and small companies look alike."""
    return max(float(np.mean(np.abs(flows))), 1.0)


def inputs(flows: np.ndarray, start: date, holidays: set[date]) -> np.ndarray:
    """``flows`` holds the net flow of the last 28 days, up to the day before ``start``."""
    weeks = flows.reshape(4, 7) / size_of(flows)
    # The same weekdays of the four weeks, averaged, tell the weekly rhythm.
    return np.concatenate([weeks.ravel(), weeks.mean(axis=0), calendar(start, holidays)]).astype(np.float32)


class ForecastModel:
    def __init__(self, network: Network) -> None:
        if network.about.get("kind") != "liquidity-quantiles":
            raise ValueError("this is not a liquidity model")
        self.network = network

    def moves(self, rows: np.ndarray) -> np.ndarray:
        """Shape (rows, days, quantiles). Sorted, because a low line above a high one means nothing."""
        return np.sort(self.network(rows).reshape(-1, AHEAD, len(QUANTILES)), axis=2)

    def forecast(self, balance: float, flows: np.ndarray, start: date, holidays: set[date]) -> list[dict]:
        recent = flows[-BACK:]
        moves = self.moves(inputs(recent, start, holidays)[None])[0] * size_of(recent)
        return [
            {
                "day": (start + timedelta(days=i + 1)).isoformat(),
                "low": round(balance + float(low), 2),
                "middle": round(balance + float(middle), 2),
                "high": round(balance + float(high), 2),
            }
            for i, (low, middle, high) in enumerate(moves)
        ]


def simple_forecast(flows: np.ndarray) -> np.ndarray:
    """The yardstick: each coming day moves like the same weekday did on average. Cumulated."""
    weeks = np.roll(flows[-BACK:].reshape(4, 7), -1, axis=1)  # the first column is today's weekday
    drift = np.cumsum(weeks.mean(axis=0))
    wide = 1.28 * np.sqrt(np.cumsum(weeks.var(axis=0)))
    return np.stack([drift - wide, drift, drift + wide], axis=1)
