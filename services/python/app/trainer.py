# Author: Animesh Kumar Dubey
"""Trains models that somebody, or the monitoring, asked for. The result is a candidate, never more.

``python -m app.trainer`` waits for requests. ``python -m app.trainer --ship`` writes the versions that
come with a release into the folder models/.
"""

from __future__ import annotations

import json
import logging
import signal
import sys
import threading
from collections.abc import Callable
from pathlib import Path

import numpy as np

from app import database, telemetry
from app.config import Settings
from app.features import NAMES
from app.forecast_model import NAME as LIQUIDITY
from app.network import Network
from app.registry import NotFoundError, Registry
from app.risk_model import NAME as RISK
from app.serving import SHIPPED
from app.training import liquidity, risk
from app.warehouse import Warehouse

log = logging.getLogger("treasury.trainer")
WAIT = 5.0


class Trainer:
    def __init__(self, registry: Registry, warehouse: Warehouse, sizes: dict | None = None) -> None:
        self.registry, self.warehouse = registry, warehouse
        self.sizes = sizes or {}

    def _learned(self) -> tuple[np.ndarray, np.ndarray] | None:
        """Decisions of people. Without the analytics store the training goes on with made-up data."""
        try:
            rows = self.warehouse.decided()
        except Exception as error:
            log.warning("Training without past decisions: %s", error)
            return None
        rows = [(inputs, label) for inputs, label in rows if set(NAMES) <= set(inputs)]
        if not rows:
            return None
        inputs = np.array([[row[name] for name in NAMES] for row, _ in rows], dtype=np.float32)
        return inputs, np.array([label for _, label in rows])

    def once(self) -> bool:
        """Does one waiting training. Returns False when there is none."""
        run = self.registry.next_training()
        if run is None:
            return False
        name = run["model"]
        log.info("Training %s, asked for by %s", name, run["requested_name"])
        try:
            serving = self._serving(name)
            train: dict[str, Callable[[], tuple[Network, dict]]] = {
                RISK: lambda: risk.train(self._learned(), serving, **self.sizes.get(RISK, {})),
                LIQUIDITY: lambda: liquidity.train(serving, **self.sizes.get(LIQUIDITY, {})),
            }
            network, report = train[name]()
            version = self.registry.add(name, network, report, run["requested_by"], run["requested_name"])
            self.registry.finish_training(run["id"], version, None)
            log.info("%s:%s waits for approval; problems: %s", name, version, report["problems"] or "none")
        except Exception as error:
            log.exception("The training of %s failed", name)
            self.registry.finish_training(run["id"], None, f"{type(error).__name__}: {error}"[:500])
        return True

    def _serving(self, name: str) -> Network | None:
        try:
            return self.registry.serving(name)[1]
        except NotFoundError:
            return None

    def run(self, stop: threading.Event) -> None:
        heartbeat = telemetry.Heartbeat("trainer")
        while not stop.is_set():
            try:
                busy = self.once()
            except Exception:
                log.exception("The trainer could not look for work")
                busy = False
            heartbeat.beat()
            if not busy:
                stop.wait(WAIT)


def write_shipped(folder: Path = SHIPPED, sizes: dict | None = None) -> None:
    sizes = sizes or {}
    folder.mkdir(exist_ok=True)
    for name, (network, report) in {
        RISK: risk.train(**sizes.get(RISK, {})),
        LIQUIDITY: liquidity.train(**sizes.get(LIQUIDITY, {})),
    }.items():
        if report["problems"]:
            raise SystemExit(f"{name} is not good enough to ship: {report['problems']}")
        (folder / f"{name}.npz").write_bytes(network.to_bytes())
        (folder / f"{name}.json").write_text(json.dumps(report, indent=1) + "\n")


def main(arguments: list[str] | None = None) -> None:
    if "--ship" in (sys.argv[1:] if arguments is None else arguments):
        write_shipped()
        return
    telemetry.configure("treasury-trainer")
    settings = Settings.read()
    pool = database.connect(settings.database_url)
    database.prepare(pool)
    stop = threading.Event()
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: stop.set())
    try:
        Trainer(Registry(pool), Warehouse(settings.warehouse)).run(stop)
    finally:
        telemetry.shut_down()


if __name__ == "__main__":
    main()
