# Author: Animesh Kumar Dubey
"""The background work, each part a process of its own: ``python -m app.worker <part>``.

- stream: keeps the payment history in Redis up to date
- investigations: gives advice on held payments and remembers closed cases
- analytics: loads events into the analytics store
- monitor: checks the risk model for drift and asks for a new training when it is time
"""

from __future__ import annotations

import json
import logging
import signal
import sys
import threading
from collections.abc import Callable
from datetime import datetime

from confluent_kafka import TopicPartition

from app import database, drift, kafka, telemetry
from app.config import Settings
from app.features import Payment
from app.history import RedisHistory
from app.investigation import Investigator
from app.knowledge import KnowledgeStore, closed_case, open_store, playbooks
from app.registry import RefusedError, Registry
from app.risk_model import NAME as RISK
from app.warehouse import Warehouse

log = logging.getLogger("treasury.worker")
PAYMENTS, SCREENINGS, CASES = "treasury.payments", "treasury.screenings", "treasury.cases"
RECOMMENDATIONS, DEAD_LETTER = "treasury.recommendations", "treasury.dead-letter"
BROKEN = (ValueError, KeyError, TypeError)  # a message like this never gets better


class Worker:
    """Reads batches and commits them once they are done.

    A batch that fails because something is away is read again after a pause. A message that is
    wrong in itself goes to the dead-letter topic, so that it cannot hold up the others.
    """

    def __init__(
        self,
        name: str,
        topics: list[str],
        handle: Callable[[list[dict]], None],
        consumer: kafka.Consumer,
        producer: kafka.Producer,
        batch: int = 1,
    ) -> None:
        self.name, self.handle, self.batch = name, handle, batch
        self.consumer, self.producer = consumer, producer
        self.heartbeat = telemetry.Heartbeat(name)
        # An alert on a counter that starts at its first event would miss that event.
        telemetry.messages.add(0, {"worker": name, "result": "dead"})
        self.pause = 1.0
        consumer.subscribe(topics)

    def run(self, stop: threading.Event) -> None:
        try:
            while not stop.is_set():
                self.round(stop)
        finally:
            self.consumer.close()

    def round(self, stop: threading.Event) -> None:
        batch = self.consumer.consume(self.batch, 1.0)
        messages = [message for message in batch if self._usable(message)]
        try:
            if messages:
                self._handle(messages)
                self._done(messages)
                telemetry.messages.add(len(messages), {"worker": self.name, "result": "done"})
            self.pause = 1.0
            self.heartbeat.beat()
        except Exception:
            log.exception("%s could not work through a batch; it tries again in %.0f s", self.name, self.pause)
            telemetry.messages.add(len(messages), {"worker": self.name, "result": "again"})
            self._back_to(messages)
            stop.wait(self.pause)
            self.pause = min(self.pause * 2, 30.0)

    def _usable(self, message: kafka.Message) -> bool:
        if message.error():
            log.warning("Kafka says: %s", message.error())
            return False
        return True

    def _handle(self, messages: list[kafka.Message]) -> None:
        events = [(message, event) for message in messages if (event := self._read(message)) is not None]
        if not events:
            return
        try:
            self.handle([event for _, event in events])
        except BROKEN:
            # One of them is wrong. Alone, each shows whether it is the one.
            for message, event in events:
                try:
                    self.handle([event])
                except BROKEN as error:
                    self._dead(message, error)

    def _read(self, message: kafka.Message) -> dict | None:
        try:
            event = json.loads(message.value() or b"")
            return {key: event[key] for key in ("eventId", "type", "at", "tenant", "data")}
        except BROKEN as error:
            self._dead(message, error)
            return None

    def _dead(self, message: kafka.Message, error: Exception) -> None:
        log.warning("A message on %s cannot be used: %r", message.topic(), error)
        kafka.send_and_wait(self.producer, DEAD_LETTER, message.value() or b"", message.key())
        telemetry.messages.add(1, {"worker": self.name, "result": "dead"})

    def _done(self, messages: list[kafka.Message]) -> None:
        """Commits these messages and nothing else. A plain commit would take everything that was read, also
        a message of another partition that failed before and still has to be read again."""
        after: dict[tuple[str, int], int] = {}
        for message in messages:
            place = (message.topic(), message.partition())
            after[place] = max(after.get(place, 0), message.offset() + 1)
        self.consumer.commit(offsets=[TopicPartition(*place, offset) for place, offset in after.items()],
                             asynchronous=False)  # fmt: skip

    def _back_to(self, messages: list[kafka.Message]) -> None:
        first: dict[tuple[str, int], int] = {}
        for message in messages:
            place = (message.topic(), message.partition())
            first[place] = min(first.get(place, message.offset()), message.offset())
        for (topic, partition), offset in first.items():
            self.consumer.seek(TopicPartition(topic, partition, offset))


def record_history(history: RedisHistory) -> Callable[[list[dict]], None]:
    def handle(events: list[dict]) -> None:
        payments = [
            Payment(
                id=d["paymentId"],
                tenant=event["tenant"],
                account=d["accountId"],
                beneficiary=d["beneficiaryKey"],
                rail=d["rail"],
                amount_eur=float(d["amountEur"]),
                country=d["beneficiaryCountry"],
                at=datetime.fromisoformat(d["requestedAt"]).timestamp(),
            )
            for event in events
            for d in [event["data"]]
        ]
        history.record(payments)

    return handle


class Cases:
    """Advises on opened cases and learns from closed ones."""

    def __init__(self, store: KnowledgeStore, producer: kafka.Producer, pool) -> None:
        self.store, self.producer, self.pool = store, producer, pool
        self.investigator = Investigator(store)

    def __call__(self, events: list[dict]) -> None:
        for event in events:
            kind, tenant, data = event["type"], event["tenant"], event["data"]
            if kind == "case.opened":
                self._remember(tenant, data)
                self._advise(tenant, data)
            elif kind == "case.investigate":
                self._advise(tenant, self._opened(tenant, data["caseId"]))
            elif kind == "case.closed":
                if data["byPeople"]:  # nobody can learn from a case that nobody looked at
                    self.store.add([closed_case(tenant, data)])

    def _remember(self, tenant: str, case: dict) -> None:
        with self.pool.connection() as db:
            db.execute(
                "INSERT INTO intelligence.opened_case (id, tenant, body) VALUES (%s, %s, %s) ON CONFLICT DO NOTHING",
                [case["caseId"], tenant, json.dumps(case)],
            )

    def _opened(self, tenant: str, case_id: str) -> dict:
        with self.pool.connection() as db:
            row = db.execute(
                "SELECT body FROM intelligence.opened_case WHERE id = %s AND tenant = %s",
                [case_id, tenant],
            ).fetchone()
        if row is None:
            raise KeyError(f"case {case_id} was never opened")
        return row["body"]

    def _advise(self, tenant: str, case: dict) -> None:
        advice = self.investigator.run(tenant, case)
        body = {"tenant": tenant, "caseId": case["caseId"], "recommendation": advice}
        kafka.send_and_wait(self.producer, RECOMMENDATIONS, json.dumps(body).encode(), case["caseId"].encode())


class Monitor:
    """Looks at what the risk model saw in the last week."""

    def __init__(self, registry: Registry, warehouse: Warehouse, settings: Settings) -> None:
        self.registry, self.warehouse, self.settings = registry, warehouse, settings
        self.drift = 0.0
        telemetry.gauge("treasury_model_drift", RISK, lambda: self.drift)

    def check(self) -> dict:
        version, _, report = self.registry.serving(RISK)
        rows = self.warehouse.screenings(f"{RISK}:{version}", days=7)
        found = drift.check(report["reference"], rows, self.settings.drift_limit)
        self.drift = max(found["features"].values(), default=0.0)
        self.registry.add_health(RISK, version, found["status"], found)
        if found["status"] == "DRIFT":
            # A version that waits for its decision is the answer to this drift. Without this, every check
            # would ask for one more of the same.
            if self.registry.waits_for_approval(RISK):
                log.info("The model drifts; a new version already waits for approval")
            else:
                self._train(RISK, "DRIFT")
        for name in (RISK, "liquidity"):
            if self.registry.last_trained(name) > self.settings.retrain_every_days:
                self._train(name, "SCHEDULE")
        return found

    def _train(self, name: str, reason: str) -> None:
        try:
            self.registry.request_training(name, reason, "monitor", "Monitoring")
            log.info("Asked for a new training of %s: %s", name, reason)
        except RefusedError:
            log.info("A training of %s is already on its way", name)

    def run(self, stop: threading.Event) -> None:
        heartbeat = telemetry.Heartbeat("monitor")
        while not stop.is_set():
            wait = self.settings.monitor_seconds
            try:
                self.check()
            except Exception:
                log.exception("The model could not be checked; it is tried again in a minute")
                wait = min(wait, 60.0)
            heartbeat.beat()
            stop.wait(wait)


def build(part: str, settings: Settings):
    """Everything one part needs, ready to run."""
    if part == "stream":
        history = RedisHistory.connect(settings.redis_url)
        return Worker(part, [PAYMENTS], record_history(history), kafka.consumer("treasury-stream"),
                      kafka.producer(), batch=200)  # fmt: skip
    if part == "investigations":
        pool = database.connect(settings.database_url)
        database.prepare(pool)
        store = open_store(settings, pool)
        store.add(playbooks())
        producer = kafka.producer()
        return Worker(part, [CASES], Cases(store, producer, pool), kafka.consumer("treasury-investigations"),
                      producer)  # fmt: skip
    if part == "analytics":
        load = Warehouse(settings.warehouse).load
        return Worker(part, [PAYMENTS, SCREENINGS, CASES], load, kafka.consumer("treasury-analytics"),
                      kafka.producer(), batch=500)  # fmt: skip
    if part == "monitor":
        pool = database.connect(settings.database_url)
        database.prepare(pool)
        return Monitor(Registry(pool), Warehouse(settings.warehouse), settings)
    raise SystemExit(f"There is no part called {part!r}")


def main(arguments: list[str] | None = None) -> None:
    part = (sys.argv[1:] if arguments is None else arguments)[0]
    telemetry.configure(f"treasury-{part}")
    stop = threading.Event()
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: stop.set())
    try:
        build(part, Settings.read()).run(stop)
    finally:
        telemetry.shut_down()


if __name__ == "__main__":
    main()
