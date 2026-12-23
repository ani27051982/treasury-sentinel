# Author: Animesh Kumar Dubey
"""Sends the three feeds to Kafka: first the past of both companies, then what happens now.

``python -m app.feeds``. FEED_PAYMENT_SECONDS sets the pause between two live payments; every
FEED_SUSPICIOUS_EACH-th one is a suspicious pattern.
"""

from __future__ import annotations

import json
import logging
import os
import signal
import threading
from datetime import UTC, datetime

from confluent_kafka import Producer

from app import world

log = logging.getLogger("treasury.feeds")
PAYMENTS, BALANCES, MARKET = "treasury.feed.payments", "treasury.feed.balances", "treasury.feed.market"


def kafka_settings(env: dict[str, str]) -> dict:
    return {
        "bootstrap.servers": env.get("KAFKA_BOOTSTRAP_SERVERS", "localhost:19093"),
        "enable.idempotence": True,
    }


class Feeds:
    def __init__(self, producer, payment_seconds: float, suspicious_each: int, clock=lambda: datetime.now(UTC)) -> None:
        self.producer, self.clock = producer, clock
        self.payment_seconds, self.suspicious_each = payment_seconds, suspicious_each

    def send(self, topic: str, key: str, body: dict) -> None:
        self.producer.produce(topic, value=json.dumps(body).encode(), key=key.encode())
        self.producer.poll(0)

    def pay(self, payment: world.Payment) -> None:
        self.send(PAYMENTS, payment.payer, world.payment_message(payment))

    def past(self) -> None:
        now = self.clock()
        self.send(MARKET, "market", world.market(now))
        for body in world.past_balances(now.date(), 60):
            self.send(BALANCES, body["balance"]["accountId"], body)
        self.balances(now)
        # Balances have to be there before the first payment is judged by them.
        self.producer.flush(30)
        payments = world.past_payments(now, 20)
        for payment in payments:
            self.pay(payment)
        self.producer.flush(30)
        log.info("Sent 60 days of balances and %d past payments", len(payments))

    def balances(self, now: datetime) -> None:
        for account in world.ACCOUNTS:
            self.send(BALANCES, account.number, world.live_balance(account, now))

    def live(self, stop: threading.Event) -> None:
        number, minute = 0, self.clock().minute
        while not stop.wait(self.payment_seconds):
            now = self.clock()
            if now.minute != minute:
                minute = now.minute
                self.balances(now)
                self.send(MARKET, "market", world.market(now))
            number += 1
            account = world.ACCOUNTS[number % len(world.ACCOUNTS)]
            key = f"live-{account.number}-{now:%Y%m%d%H%M%S%f}"[:70]
            if number % self.suspicious_each:
                self.pay(world.ordinary(account, key, now))
            else:
                for payment in world.suspicious(account, key, now):
                    if payment.at <= now or not stop.wait(1):
                        self.pay(payment)
        self.producer.flush(10)


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    env = dict(os.environ)
    feeds = Feeds(
        Producer(kafka_settings(env)),
        float(env.get("FEED_PAYMENT_SECONDS", "4")),
        int(env.get("FEED_SUSPICIOUS_EACH", "25")),
    )
    stop = threading.Event()
    for number in (signal.SIGTERM, signal.SIGINT):
        signal.signal(number, lambda *_: stop.set())
    feeds.past()
    feeds.live(stop)


if __name__ == "__main__":
    main()
