# Author: Animesh Kumar Dubey
"""The background parts: batches, broken messages, services that are away, drift and retraining."""

from __future__ import annotations

import json
import runpy
import threading
from pathlib import Path
from types import SimpleNamespace

import numpy as np
import pytest
import redis

from app import drift, worker
from app.config import Settings
from app.features import NAMES
from app.history import RedisHistory
from app.kafka import DeliveryError
from app.knowledge import PgKnowledge
from app.registry import Registry
from app.serving import ship
from app.warehouse import NotSetUpError, Warehouse
from tests.conftest import a_case, a_payment, event

TAKEN = {
    "paymentId": "p-1", "accountId": "acc-1", "beneficiaryKey": "b-1", "rail": "SWIFT", "currency": "EUR",
    "amountEur": 1234.5, "beneficiaryCountry": "DE", "requestedAt": "2026-12-09T12:00:00Z",
}  # fmt: skip


class Message:
    def __init__(self, body, offset=0, error=None):
        self.body = body if isinstance(body, bytes) or body is None else json.dumps(body).encode()
        self.number, self.problem = offset, error

    def error(self):
        return self.problem

    def value(self):
        return self.body

    def key(self):
        return b"k"

    def topic(self):
        return "t"

    def partition(self):
        return 0

    def offset(self):
        return self.number


class Consumer:
    def __init__(self, *batches):
        self.batches, self.commits, self.seeks, self.closed = list(batches), 0, [], False

    def subscribe(self, topics):
        self.topics = topics

    def consume(self, number, timeout):
        return self.batches.pop(0) if self.batches else []

    def commit(self, *, asynchronous):
        self.commits += 1

    def seek(self, partition):
        self.seeks.append(partition.offset)

    def close(self):
        self.closed = True


class Producer:
    def __init__(self, broken=False):
        self.sent, self.broken = [], broken

    def produce(self, topic, value, key, on_delivery):
        self.sent.append((topic, value, key))
        on_delivery("refused" if self.broken else None, None)

    def flush(self, timeout):
        return 0


def a_worker(handle, *batches, producer=None):
    consumer = Consumer(*batches)
    return worker.Worker("test", ["t"], handle, consumer, producer or Producer()), consumer


def test_a_batch_is_committed_after_its_work():
    seen, stop = [], threading.Event()
    part, consumer = a_worker(seen.append, [Message(event("x", {}))])
    really = part.round

    def once(stop):
        really(stop)
        if not consumer.batches:
            stop.set()

    part.round = once
    part.run(stop)
    assert [e["type"] for e in seen[0]] == ["x"] and consumer.commits == 1 and consumer.closed


def test_broken_messages_go_aside_and_the_others_go_on(caplog):
    seen, producer = [], Producer()

    def handle(events):
        if any(e["type"] == "bad" for e in events):
            raise ValueError("cannot use it")
        seen.extend(e["type"] for e in events)

    batch = [Message(b"{"), Message(event("good", {}), 1), Message(event("bad", {}), 2), Message(None, 3)]
    batch += [Message(None, 4, error="lost a partition"), Message({"type": "half"}, 5)]
    part, consumer = a_worker(handle, batch, [Message(b"[]")], producer=producer)
    part.round(threading.Event())
    assert seen == ["good"] and consumer.commits == 1
    assert [topic for topic, _, _ in producer.sent] == ["treasury.dead-letter"] * 4
    assert "lost a partition" in caplog.text
    part.round(threading.Event())  # nothing usable at all
    part.round(threading.Event())  # nothing there
    assert consumer.commits == 2


def test_a_service_that_is_away_is_waited_for():
    answers, waits = iter([OSError("away"), OSError("away"), None]), []

    def handle(events):
        if error := next(answers):
            raise error

    batch = [Message(event("x", {}), 8), Message(event("x", {}), 7)]
    part, consumer = a_worker(handle, batch, batch, batch)
    stop = SimpleNamespace(wait=waits.append)
    part.round(stop)
    part.round(stop)
    assert consumer.commits == 0 and consumer.seeks == [7, 7] and waits == [1.0, 2.0]
    part.round(stop)
    assert consumer.commits == 1 and part.pause == 1.0


def test_a_message_is_not_dropped_when_the_dead_letter_topic_is_away():
    part, consumer = a_worker(lambda _: None, [Message(b"{", 4)], producer=Producer(broken=True))
    part.round(SimpleNamespace(wait=lambda _: None))
    assert consumer.commits == 0 and consumer.seeks == [4]
    with pytest.raises(DeliveryError):
        worker.kafka.send_and_wait(Producer(broken=True), "t", b"", None)


def test_the_stream_records_history(redis_url):
    redis.Redis.from_url(redis_url).flushall()
    history = RedisHistory.connect(redis_url)
    handle = worker.record_history(history)
    handle([event("payment.taken", TAKEN), event("payment.taken", TAKEN)])
    found = history.look([a_payment(2, at=a_payment().at + 60)], {})[0]
    assert (found.payments, found.to_beneficiary) == (1, 1)


def test_cases_get_advice_and_closed_ones_teach(pool):
    producer, store = Producer(), PgKnowledge(pool)
    cases = worker.Cases(store, producer, pool)
    cases([event("case.opened", a_case()), event("case.other", {})])
    cases([event("case.opened", a_case())])  # delivered again
    cases([event("case.investigate", {"caseId": "c-1"})])
    assert len(producer.sent) == 3
    topic, value, key = producer.sent[-1]
    body = json.loads(value)
    assert (topic, key, body["tenant"], body["caseId"]) == ("treasury.recommendations", b"c-1", "aurora", "c-1")
    assert body["recommendation"]["action"] in ("ESCALATE", "REJECT")
    with pytest.raises(KeyError):  # a case of another company
        cases([event("case.investigate", {"caseId": "c-1"}, tenant="borealis")])
    decided = a_case(outcome="REJECTED", rationale="Fraud", byPeople=True)
    cases([event("case.closed", decided), event("case.closed", decided | {"caseId": "c-2", "byPeople": False})])
    found = store.search("aurora", "never paid this beneficiary", ["case"], 5)
    assert [f.document.id for f in found] == ["case-c-1"]


def screened(count: int, shift: float, spread: float = 1.0) -> list[dict]:
    random = np.random.default_rng(4)
    report = json.loads((Path(__file__).parent.parent / "models" / "payment-risk.json").read_text())
    rows = []
    for number in range(count):
        inputs = {}
        for name in NAMES:
            part = report["reference"][name]
            bucket = random.choice(len(part["shares"]), p=np.array(part["shares"]) / sum(part["shares"]))
            low, high = part["edges"][bucket], part["edges"][bucket + 1]
            inputs[name] = float(random.uniform(low, high)) + (shift if name == "amount_z" else 0)
        rows.append(event("payment.screened", {"paymentId": f"p{number}", "result": "RELEASED", "score": 0.1,
                                               "modelVersion": "payment-risk:1", "reasons": [], "inputs": inputs},
                          number, at=f"{np.datetime64('now')}Z"))  # fmt: skip
    return rows


def test_drift_asks_for_a_training_and_a_normal_week_does_not(registry, warehouse):
    ship(registry)
    monitor = worker.Monitor(registry, warehouse, Settings.read({}))
    assert monitor.check()["status"] == "TOO_FEW" and monitor.drift == 0
    warehouse.load(screened(400, 0))
    healthy = monitor.check()
    assert healthy["status"] == "HEALTHY", healthy
    assert registry.overview()[0]["training"] is None
    warehouse.load([row | {"eventId": f"later-{i}"} for i, row in enumerate(screened(900, 3))])
    found = monitor.check()
    assert found["status"] == "DRIFT" and found["worst"] == "amount_z" and monitor.drift > 0.25
    assert registry.overview()[0]["training"]["reason"] == "DRIFT"
    monitor.check()  # one training is enough
    assert registry.overview()[0]["health"]["status"] == "DRIFT"


def test_an_old_model_is_trained_again(registry, warehouse):
    ship(registry)
    with registry.pool.connection() as db:
        db.execute("UPDATE intelligence.model_version SET created_at = now() - interval '40 days'")
    worker.Monitor(registry, warehouse, Settings.read({})).check()
    assert [m["training"]["reason"] for m in registry.overview()] == ["SCHEDULE", "SCHEDULE"]


def test_the_monitor_goes_on_without_the_analytics_store(registry, caplog):
    ship(registry)
    waits = []
    stop = SimpleNamespace(is_set=lambda: len(waits) > 1, wait=waits.append)
    monitor = worker.Monitor(registry, Warehouse({}), Settings.read({}))
    monitor.run(stop)
    monitor.check = lambda: None
    monitor.run(SimpleNamespace(is_set=lambda: len(waits) > 2, wait=waits.append))
    assert waits == [60.0, 60.0, 3600.0] and "could not be checked" in caplog.text


def test_drift_numbers():
    reference = {"x": {"edges": [0, 1, 2], "shares": [0.5, 0.5]}, "score": {"edges": [0, 0.5, 1], "shares": [0.9, 0.1]}}
    rows = [{"score": 0.2, "inputs": {"x": i % 2 + 0.5, "new": 1}} for i in range(300)]
    found = drift.check(reference, [*rows, {"score": None, "inputs": None}], 0.25)
    assert found["features"] == {"x": 0.0} and found["status"] == "HEALTHY" and found["withoutScore"] > 0
    assert drift.check(reference, [], 0.25)["withoutScore"] == 0


def test_the_analytics_store_opens_again_after_an_error(warehouse, snowflake_settings):
    with pytest.raises(NotSetUpError):
        Warehouse({}).decided()
    warehouse.load([event("payment.taken", TAKEN, i) for i in range(450)])
    warehouse.connection.close()
    with pytest.raises(Exception, match=".*"):
        warehouse.decided()
    assert warehouse.connection is None and warehouse.decided() == []
    count = warehouse.connection.cursor().execute("SELECT COUNT(*) FROM RAW.EVENTS").fetchone()
    assert count == (450,)


def test_every_part_can_be_built_and_started(monkeypatch, database_url, redis_url, snowflake_settings):
    monkeypatch.setattr(worker.kafka, "consumer", lambda group: Consumer())
    monkeypatch.setattr(worker.kafka, "producer", Producer)
    monkeypatch.setenv("DATABASE_URL", database_url)
    monkeypatch.setenv("REDIS_URL", redis_url)
    ran = []
    monkeypatch.setattr(worker.Worker, "run", lambda self, stop: ran.append((self.name, self.consumer.topics)))
    monkeypatch.setattr(worker.Monitor, "run", lambda self, stop: ran.append(("monitor", stop.is_set())))
    for part in ("stream", "investigations", "analytics", "monitor"):
        worker.main([part])
    assert ran == [
        ("stream", ["treasury.payments"]),
        ("investigations", ["treasury.cases"]),
        ("analytics", ["treasury.payments", "treasury.screenings", "treasury.cases"]),
        ("monitor", False),
    ]
    monkeypatch.setattr("sys.argv", ["worker", "nothing"])
    with pytest.raises(SystemExit, match="no part"):
        runpy.run_path(worker.__file__, run_name="__main__")
    assert Registry
