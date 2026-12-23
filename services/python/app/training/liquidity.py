# Author: Animesh Kumar Dubey
"""Trains the liquidity network with PyTorch."""

from __future__ import annotations

from datetime import date, timedelta

import numpy as np
import torch
from torch import nn

from app.evaluation import forecast_metrics, forecast_verdict
from app.forecast_model import AHEAD, BACK, QUANTILES, ForecastModel, inputs, simple_forecast, size_of
from app.network import Network
from app.synthetic import cash_flows
from app.training.risk import as_module, fit, to_network


def dataset(companies: int, days: int, seed: int) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Inputs, what really happened, and the simple forecast; all in units of a usual day."""
    rng = np.random.default_rng(seed)
    rows, moves, simple = [], [], []
    for _ in range(companies):
        first = date(2025, 1, 1) + timedelta(days=int(rng.integers(0, 300)))
        flows, holidays = cash_flows(days, rng, first)
        for today in range(BACK, days - AHEAD):
            recent = flows[today - BACK : today]
            size = size_of(recent)
            rows.append(inputs(recent, first + timedelta(days=today), holidays))
            moves.append(np.cumsum(flows[today + 1 : today + 1 + AHEAD]) / size)
            simple.append(simple_forecast(recent) / size)
    return np.stack(rows), np.stack(moves).astype(np.float32), np.stack(simple)


class QuantileLoss(nn.Module):
    def __init__(self) -> None:
        super().__init__()
        self.register_buffer("quantiles", torch.tensor(QUANTILES))

    def forward(self, predicted: torch.Tensor, actual: torch.Tensor) -> torch.Tensor:
        error = actual[..., None] - predicted.reshape(-1, AHEAD, len(QUANTILES))
        return torch.maximum(self.quantiles * error, (self.quantiles - 1) * error).mean()


def train(
    serving: Network | None = None, companies: int = 160, days: int = 150, epochs: int = 25,
    seed: int = 11,
) -> tuple[Network, dict]:  # fmt: skip
    torch.manual_seed(seed)
    x, y, _ = dataset(companies, days, seed)
    test_x, test_y, test_simple = dataset(max(companies // 3, 2), days, seed + 1)
    mean, scale = x.mean(axis=0), np.maximum(x.std(axis=0), 1e-2)
    module = as_module([x.shape[1], 64, 32, AHEAD * len(QUANTILES)])
    fit(module, torch.from_numpy((x - mean) / scale), torch.from_numpy(y), QuantileLoss(), epochs, seed)
    about = {"kind": "liquidity-quantiles", "framework": f"PyTorch {torch.__version__.split('+')[0]}"}
    network = to_network(module, mean, scale, about)
    metrics = forecast_metrics(test_y, ForecastModel(network).moves(test_x), QUANTILES)
    simple = forecast_metrics(test_y, test_simple, QUANTILES)
    now = forecast_metrics(test_y, ForecastModel(serving).moves(test_x), QUANTILES) if serving else None
    return network, {
        "metrics": metrics,
        "simple": simple,
        "serving": now,
        "problems": forecast_verdict(metrics, simple, now),
        "reference": {},
    }
