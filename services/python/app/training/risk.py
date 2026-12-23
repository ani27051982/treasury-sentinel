# Author: Animesh Kumar Dubey
"""Trains the payment risk network with PyTorch."""

from __future__ import annotations

import numpy as np
import torch
from sklearn.linear_model import LogisticRegression
from sklearn.preprocessing import StandardScaler
from torch import nn

from app import synthetic
from app.evaluation import risk_metrics, risk_verdict
from app.features import NAMES, vector
from app.history import MemoryHistory
from app.network import Network
from app.risk_model import RiskModel

BINS = 10


def dataset(accounts: int, days: int, seed: int) -> tuple[np.ndarray, np.ndarray]:
    rows, available = synthetic.payments(accounts, days, seed)
    history = MemoryHistory()
    history.available = available
    inputs, labels = [], []
    for number, (payment, bad) in enumerate(rows):
        inputs.append(vector(payment, history.look(payment)))
        labels.append(bad)
        history.record(payment)
        if number % 500 == 0:  # balances change
            history.available = {k: v * 1.01 for k, v in history.available.items()}
    return np.stack(inputs), np.array(labels)


def as_module(sizes: list[int]) -> nn.Sequential:
    layers: list[nn.Module] = []
    for i, (before, after) in enumerate(zip(sizes, sizes[1:], strict=False)):
        layers += [nn.Linear(before, after), *([nn.ReLU()] if i < len(sizes) - 2 else [])]
    return nn.Sequential(*layers)


def to_network(module: nn.Sequential, mean: np.ndarray, scale: np.ndarray, about: dict) -> Network:
    layers = [
        (layer.weight.detach().numpy().copy(), layer.bias.detach().numpy().copy())
        for layer in module
        if isinstance(layer, nn.Linear)
    ]
    return Network(layers, mean, scale, about)


def fit(
    module: nn.Sequential, x: torch.Tensor, y: torch.Tensor, loss: nn.Module, epochs: int, seed: int,
    batch: int = 256,
) -> None:  # fmt: skip
    order = torch.Generator().manual_seed(seed)
    optimizer = torch.optim.AdamW(module.parameters(), lr=3e-3, weight_decay=1e-4)
    schedule = torch.optim.lr_scheduler.CosineAnnealingLR(optimizer, epochs)
    for _ in range(epochs):
        for rows in torch.randperm(len(x), generator=order).split(batch):
            optimizer.zero_grad()
            loss(module(x[rows]), y[rows]).backward()
            optimizer.step()
        schedule.step()


def honest(logits: np.ndarray, labels: np.ndarray) -> list[float]:
    """Slope and shift that turn raw scores into probabilities (Platt scaling, by Newton's method)."""
    rows = np.stack([logits, np.ones_like(logits)], axis=1).astype(float)
    found = np.array([1.0, 0.0])
    for _ in range(25):
        p = 1 / (1 + np.exp(-np.clip(rows @ found, -30, 30)))
        curve = (rows * (p * (1 - p))[:, None]).T @ rows + 1e-6 * np.eye(2)
        found -= np.linalg.solve(curve, rows.T @ (p - labels))
    return found.tolist()


def reference(values: np.ndarray) -> dict[str, list[float]]:
    """What the training data looked like, so that the monitoring can tell when it has changed."""
    edges = np.unique(np.quantile(values, np.linspace(0, 1, BINS + 1)))
    if len(edges) < 3:  # a yes-or-no value, or a constant
        edges = np.array([values.min(), (values.min() + values.max()) / 2, values.max() + 1e-6])
    counts, _ = np.histogram(values, edges)
    return {"edges": edges.tolist(), "shares": (counts / len(values)).tolist()}


def train(
    learned: tuple[np.ndarray, np.ndarray] | None = None, serving: Network | None = None,
    accounts: int = 120, days: int = 60, epochs: int = 12, seed: int = 7,
) -> tuple[Network, dict]:  # fmt: skip
    """``learned`` holds inputs and outcomes of payments that two people decided about."""
    torch.manual_seed(seed)
    x, y = dataset(accounts, days, seed)
    if learned is not None and len(learned[1]):
        x, y = np.concatenate([x, learned[0]]), np.concatenate([y, learned[1]])
    check_x, check_y = dataset(accounts, days, seed + 1)  # other companies than in the training
    test_x, test_y = dataset(accounts, days, seed + 2)

    mean, scale = x.mean(axis=0), np.maximum(x.std(axis=0), 1e-3)
    module = as_module([len(NAMES), 32, 16, 1])
    weight = torch.tensor(float(np.sqrt((y == 0).sum() / max(y.sum(), 1))))
    fit(module, torch.from_numpy((x - mean) / scale), torch.from_numpy(y[:, None].astype(np.float32)),
        nn.BCEWithLogitsLoss(pos_weight=weight), epochs, seed)  # fmt: skip

    plain = to_network(module, mean, scale, {})
    # The weight above makes the raw scores too high; this turns them into honest probabilities.
    calibration = honest(plain(check_x)[:, 0], check_y)
    about = {
        "features": list(NAMES),
        "usual": np.median(x[y == 0], axis=0).tolist(),
        "calibration": calibration,
        "framework": f"PyTorch {torch.__version__.split('+')[0]}",
        "decided": 0 if learned is None else int(len(learned[1])),
    }
    network = to_network(module, mean, scale, about)
    model = RiskModel(network)
    scores = model.probabilities(test_x)

    scaler = StandardScaler().fit(x)
    simple = LogisticRegression(max_iter=1000).fit(scaler.transform(x), y)
    simple_metrics = risk_metrics(test_y, simple.predict_proba(scaler.transform(test_x))[:, 1])
    metrics = risk_metrics(test_y, scores)
    now = risk_metrics(test_y, RiskModel(serving).probabilities(test_x)) if serving else None
    shares = {name: reference(test_x[:, i]) for i, name in enumerate(NAMES)}
    return network, {
        "metrics": metrics,
        "simple": simple_metrics,
        "serving": now,
        "problems": risk_verdict(metrics, simple_metrics, now),
        "reference": {**shares, "score": reference(scores)},
    }
