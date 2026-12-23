# Author: Animesh Kumar Dubey
"""Keeps the approved version of each model in memory and changes it when another one is approved."""

from __future__ import annotations

import json
import logging
import threading
from dataclasses import dataclass
from pathlib import Path

from app.forecast_model import NAME as LIQUIDITY
from app.forecast_model import ForecastModel
from app.registry import Registry
from app.risk_model import NAME as RISK
from app.risk_model import RiskModel

log = logging.getLogger("treasury.models")
SHIPPED = Path(__file__).parent.parent / "models"
KINDS = {RISK: RiskModel, LIQUIDITY: ForecastModel}


@dataclass(frozen=True)
class Loaded:
    label: str
    version: int
    model: RiskModel | ForecastModel


def ship(registry: Registry, folder: Path = SHIPPED) -> None:
    for name in KINDS:
        report = json.loads((folder / f"{name}.json").read_text())
        if registry.ship(name, (folder / f"{name}.npz").read_bytes(), report):
            log.info("Registered the version of %s that came with this release", name)


class Models:
    def __init__(self, registry: Registry) -> None:
        self.registry = registry
        self.loaded: dict[str, Loaded] = {}
        self._stop = threading.Event()

    def refresh(self) -> None:
        """A version that cannot be loaded leaves the last good one in place."""
        for name, version in self.registry.serving_versions().items():
            before = self.loaded.get(name)
            if before and before.version == version:
                continue
            number, network, _ = self.registry.serving(name)
            self.loaded[name] = Loaded(f"{name}:{number}", number, KINDS[name](network))
            log.info("Now serving %s:%s", name, number)

    def risk(self) -> Loaded:
        return self.loaded[RISK]

    def liquidity(self) -> Loaded:
        return self.loaded[LIQUIDITY]

    @property
    def ready(self) -> bool:
        return set(self.loaded) == set(KINDS)

    def watch(self, every: float) -> threading.Thread:
        def loop() -> None:
            while not self._stop.wait(every):
                try:
                    self.refresh()
                except Exception:
                    log.exception("Could not look for approved versions; the last ones go on")

        thread = threading.Thread(target=loop, name="models", daemon=True)
        thread.start()
        return thread

    def stop(self) -> None:
        self._stop.set()
