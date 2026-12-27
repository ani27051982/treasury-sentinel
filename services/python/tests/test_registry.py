# Author: Animesh Kumar Dubey
"""Model versions, their approval, the trainer and the versions that serve."""

from __future__ import annotations

import runpy
import threading
import time

import numpy as np
import psycopg
import pytest

from app import trainer as trainer_module
from app.features import NAMES
from app.registry import NotFoundError, RefusedError
from app.serving import Models, ship
from app.trainer import Trainer
from app.warehouse import Warehouse
from tests.conftest import event
from tests.test_models import SMALL, shipped, small_liquidity, small_risk  # noqa: F401

FINE = {"problems": [], "metrics": {}, "reference": {"score": {}}}


def test_the_release_ships_a_first_version(registry):
    with pytest.raises(NotFoundError):
        registry.serving("payment-risk")
    models = Models(registry)
    models.refresh()
    assert not models.ready
    ship(registry)
    ship(registry)  # a second replica changes nothing
    models.refresh()
    models.refresh()
    assert models.ready and models.risk().label == "payment-risk:1" and models.liquidity().version == 1
    assert registry.serving_versions() == {"payment-risk": 1, "liquidity": 1}


def test_two_people_and_a_good_evaluation(registry):
    ship(registry)
    network = shipped("payment-risk")
    good = registry.add("payment-risk", network, FINE, "u-ravi", "ravi")
    weak = registry.add("payment-risk", network, FINE | {"problems": ["It misses too much"]}, "u-ravi", "ravi")
    assert (good, weak) == (2, 3)
    with pytest.raises(RefusedError, match="asked for this version yourself"):
        registry.decide("payment-risk", good, True, "u-ravi", "ravi", "x")
    with pytest.raises(RefusedError, match="It misses too much"):
        registry.decide("payment-risk", weak, True, "u-mona", "mona", "x")
    with pytest.raises(NotFoundError):
        registry.decide("payment-risk", 99, True, "u-mona", "mona", "x")
    assert registry.decide("payment-risk", weak, False, "u-mona", "mona", "x")["status"] == "REJECTED"
    with pytest.raises(RefusedError, match="already decided"):
        registry.decide("payment-risk", weak, False, "u-mona", "mona", "x")
    with pytest.raises(RefusedError, match="already decided"):  # a no stays a no
        registered = registry.add("payment-risk", network, FINE, "u-ravi", "ravi")
        registry.decide("payment-risk", registered, False, "u-mona", "mona", "x")
        registry.decide("payment-risk", registered, True, "u-theo", "theo", "x")
    assert registry.decide("payment-risk", good, True, "u-mona", "mona", "Better")["status"] == "SERVING"
    with pytest.raises(RefusedError, match="already decided"):
        registry.decide("payment-risk", good, True, "u-mona", "mona", "x")
    assert registry.serving("payment-risk")[0] == 2
    # Back to the first version: a retired one can serve again.
    assert registry.decide("payment-risk", 1, True, "u-mona", "mona", "Go back")["status"] == "SERVING"
    view = registry.overview()[0]
    assert [v["status"] for v in view["versions"]] == ["REJECTED", "REJECTED", "RETIRED", "SERVING"]
    assert "reference" not in view["versions"][0]["report"]
    with registry.pool.connection() as db, pytest.raises(psycopg.errors.CheckViolation):
        db.execute("UPDATE intelligence.model_version SET decided_by = requested_by WHERE version = 2")


def test_the_version_that_serves_is_always_shown(registry):
    ship(registry)
    for _ in range(12):
        registry.add("payment-risk", shipped("payment-risk"), FINE, "u-ravi", "ravi")
    shown = [row["version"] for row in registry.overview()[0]["versions"]]
    assert shown == [*range(13, 3, -1), 1]


def test_a_changed_file_does_not_serve(registry):
    ship(registry)
    with registry.pool.connection() as db:
        db.execute("UPDATE intelligence.model_version SET artifact = 'other'")
    with pytest.raises(RefusedError, match="was changed"):
        registry.serving("liquidity")


def test_a_running_service_takes_over_an_approved_version(registry, monkeypatch, caplog):
    ship(registry)
    models = Models(registry)
    models.refresh()
    version = registry.add("payment-risk", shipped("payment-risk"), FINE, "a", "a")
    registry.decide("payment-risk", version, True, "b", "b", "x")
    calls = iter([RuntimeError("away")])
    really = models.refresh

    def sometimes():
        for error in calls:
            raise error
        really()

    monkeypatch.setattr(models, "refresh", sometimes)
    thread = models.watch(0.02)
    for _ in range(200):
        if models.risk().version == version:
            break
        time.sleep(0.02)
    models.stop()
    thread.join(5)
    assert models.risk().label == f"payment-risk:{version}"
    assert "the last ones go on" in caplog.text


def test_training_runs_one_at_a_time(registry):
    with pytest.raises(NotFoundError):
        registry.request_training("other", "REQUESTED", "a", "a")
    run = registry.request_training("liquidity", "REQUESTED", "u-ravi", "ravi")
    with pytest.raises(RefusedError, match="already waiting or running"):
        registry.request_training("liquidity", "DRIFT", "monitor", "Monitoring")
    assert registry.next_training()["id"] == run["id"]
    assert registry.next_training() is None
    with registry.pool.connection() as db:  # its trainer stopped two hours ago
        db.execute("UPDATE intelligence.training_run SET started_at = now() - interval '2 hours'")
    assert registry.next_training()["id"] == run["id"]
    assert registry.last_trained("liquidity") > 1e8


def test_the_trainer_makes_candidates(registry, warehouse, small_risk):  # noqa: F811
    trainer = Trainer(registry, warehouse, SMALL)
    assert trainer.once() is False
    inputs = dict.fromkeys(NAMES, 0.5)
    closed = {"caseId": "c", "outcome": "REJECTED", "byPeople": True, "inputs": inputs}
    warehouse.load([event("case.closed", closed), event("case.closed", closed | {"inputs": {"old": 1}}, 2)])
    registry.request_training("payment-risk", "REQUESTED", "u-ravi", "ravi")
    registry.request_training("liquidity", "SCHEDULE", "monitor", "Monitoring")
    assert trainer.once() and trainer.once() and not trainer.once()
    risk_view, liquidity_view = registry.overview()
    assert risk_view["training"]["status"] == liquidity_view["training"]["status"] == "DONE"
    assert risk_view["versions"][0]["status"] == "CANDIDATE"
    assert risk_view["versions"][0]["requested_name"] == "ravi"
    with registry.pool.connection() as db:
        content = db.execute("SELECT artifact FROM intelligence.model_version WHERE name = 'payment-risk'").fetchone()
    assert trainer_module.Network.from_bytes(content["artifact"]).about["decided"] == 1


def test_a_failed_training_says_why(registry, monkeypatch):
    trainer = Trainer(registry, Warehouse({}))
    assert trainer._learned() is None  # without the analytics store
    ship(registry)

    def broken(*_, **__):
        raise ValueError("no luck")

    monkeypatch.setattr(trainer_module.risk, "train", broken)
    registry.request_training("payment-risk", "DRIFT", "monitor", "Monitoring")
    assert trainer.once()
    run = registry.overview()[0]["training"]
    assert (run["status"], run["error"]) == ("FAILED", "ValueError: no luck")


def test_the_trainer_ignores_an_empty_history(registry, warehouse):
    assert Trainer(registry, warehouse)._learned() is None


def test_the_trainer_goes_on_after_an_error(registry, monkeypatch, caplog):
    trainer, stop = Trainer(registry, Warehouse({})), threading.Event()
    answers = iter([RuntimeError("away"), True, False])

    def once():
        answer = next(answers)
        if isinstance(answer, Exception):
            raise answer
        if answer is False:
            stop.set()
        return answer

    monkeypatch.setattr(trainer, "once", once)
    monkeypatch.setattr(trainer_module, "WAIT", 0.01)
    trainer.run(stop)
    assert "could not look for work" in caplog.text


def _refuse(**_):
    raise RuntimeError("not in a test")


def test_the_trainer_starts_as_a_program(monkeypatch, database_url):
    monkeypatch.setenv("DATABASE_URL", database_url)
    ran = []
    monkeypatch.setattr(Trainer, "run", lambda self, stop: ran.append(stop))
    trainer_module.main([])
    assert len(ran) == 1
    monkeypatch.setattr(trainer_module, "write_shipped", lambda: ran.append("shipped"))
    trainer_module.main(["--ship"])
    assert ran[-1] == "shipped"
    monkeypatch.setattr("sys.argv", ["trainer", "--ship"])
    monkeypatch.setattr(trainer_module.risk, "train", _refuse)
    with pytest.raises(RuntimeError):
        runpy.run_path(trainer_module.__file__, run_name="__main__")
    assert np.isfinite(shipped("liquidity").mean).all()
