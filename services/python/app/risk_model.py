# Author: Animesh Kumar Dubey
"""Scores a payment and says why."""

from __future__ import annotations

from dataclasses import asdict

import numpy as np

from app.features import FEATURES, NAMES, History, Payment, vector
from app.network import Network

NAME = "payment-risk"
_LEAST = 0.15  # a push below this, on the log-odds scale, is not worth a reason


def probability(logits: np.ndarray, calibration: list[float]) -> np.ndarray:
    slope, shift = calibration
    return 1.0 / (1.0 + np.exp(-(slope * logits + shift)))


class RiskModel:
    def __init__(self, network: Network) -> None:
        if network.about.get("features") != list(NAMES):
            raise ValueError("this model was trained on other features")
        self.network = network
        self.usual = np.array(network.about["usual"], dtype=np.float32)
        self.calibration = network.about["calibration"]

    def probabilities(self, inputs: np.ndarray) -> np.ndarray:
        return probability(self.network(inputs)[:, 0], self.calibration)

    def pushes(self, inputs: np.ndarray) -> np.ndarray:
        """How much each feature raises the log-odds, compared with its usual value.

        Each feature is set back to what is usual, one at a time, and the network is asked again.
        """
        rows, columns = inputs.shape
        changed = np.repeat(inputs[:, None, :], columns, axis=1)
        diagonal = np.arange(columns)
        changed[:, diagonal, diagonal] = self.usual
        without = self.network(changed.reshape(rows * columns, columns)).reshape(rows, columns)
        return self.calibration[0] * (self.network(inputs) - without)

    def score(self, payments: list[Payment], histories: list[History]) -> list[dict]:
        inputs = np.stack([vector(p, h) for p, h in zip(payments, histories, strict=True)])
        scores, pushes = self.probabilities(inputs), self.pushes(inputs)
        return [
            {
                "id": payment.id,
                "score": round(float(score), 4),
                "complete": history.complete,
                "reasons": _reasons(row, history),
                "inputs": {name: round(float(value), 4) for name, value in zip(NAMES, values, strict=True)},
            }
            for payment, history, score, row, values in zip(payments, histories, scores, pushes, inputs, strict=True)
        ]


def _reasons(pushes: np.ndarray, history: History) -> list[dict]:
    order = np.argsort(-pushes)[:4]
    return [
        {
            "code": FEATURES[i].code,
            "text": FEATURES[i].explain.format(**asdict(history)),
            "weight": round(float(pushes[i]), 3),
        }
        for i in order
        if pushes[i] >= _LEAST
    ]
