# Author: Animesh Kumar Dubey
from __future__ import annotations

import json
import runpy
import signal
import threading
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from xml.etree import ElementTree

from app import feeds, world

NOW = datetime(2026, 12, 9, 15, 30, tzinfo=UTC)
SAMPLE = Path(__file__).parents[2] / "java" / "src" / "test" / "resources" / "pacs008.xml"


class Producer:
    def __init__(self, settings=None):
        self.sent, self.flushes = [], 0

    def produce(self, topic, value, key):
        self.sent.append((topic, key.decode(), json.loads(value)))

    def poll(self, seconds):
        pass

    def flush(self, seconds):
        self.flushes += 1


def test_the_past_is_the_same_each_time():
    first, again = Producer(), Producer()
    feeds.Feeds(first, 1, 5, lambda: NOW).past()
    feeds.Feeds(again, 1, 5, lambda: NOW).past()
    assert first.sent == again.sent
    topics = [topic for topic, _, _ in first.sent]
    assert topics[0] == feeds.MARKET and topics.count(feeds.BALANCES) == 61 * len(world.ACCOUNTS)
    assert topics.index(feeds.PAYMENTS) > topics.count(feeds.BALANCES)
    keys = [body["key"] for topic, _, body in first.sent if topic != feeds.MARKET]
    assert len(set(keys)) == len(keys) and all(8 <= len(key) <= 80 for key in keys)
    # A day later, the days that both know are the same.
    later = {p.key: p for p in world.past_payments(NOW + timedelta(days=1), 20)}
    shared = [p for p in world.past_payments(NOW, 20) if p.key in later]
    assert len(shared) > 100 and all(later[p.key] == p for p in shared)


def test_a_feed_that_restarts_repeats_the_suspicious_payments_too():
    """The treasury service refuses a known key with another content, so a repeat has to be exact."""
    first, again = ({p.key: p for p in world.past_payments(NOW + timedelta(minutes=m), 20)} for m in (0, 95))
    odd = [key for key in first if key.startswith("odd-")]
    assert odd and all(again[key] == first[key] for key in first)
    ages = [NOW - first[key].at for key in odd]
    assert timedelta(0) < min(ages) and max(ages) < timedelta(days=1)


def test_free_days_have_no_payments_and_no_moves():
    account = world.ACCOUNTS[0]
    assert world.closing_balance(account, date(2026, 12, 6)) == world.closing_balance(account, date(2026, 12, 4))
    days = {p.at.date() for p in world.past_payments(NOW, 20) if p.key.startswith("pay-")}
    assert days and all(world.is_bank_day(day) for day in days)
    assert not world.is_bank_day(date(2026, 12, 25))
    names = [h["name"] for h in world.holidays(date(2026, 12, 1), date(2027, 1, 2))]
    assert names == ["Christmas Day", "Second day of Christmas", "New Year's Day"]


def test_rates_stay_near_their_usual_value():
    for currency, usual in world.RATES.items():
        for number in range(0, 360, 30):
            assert abs(world.rate(currency, world.FIRST + timedelta(days=number)) / usual - 1) < 0.03


def test_each_suspicious_pattern_shows_up():
    found = [world.suspicious(world.ACCOUNTS[0], f"key-{i}", NOW) for i in range(30)]
    assert {payments[0].purpose for payments in found} == {
        "Invoice, please note our new account", "Urgent transfer", "Order part 1",
    }  # fmt: skip
    burst = next(payments for payments in found if len(payments) > 1)
    assert len({p.beneficiary_account for p in burst}) == 1 and len({p.key for p in burst}) == 8


def test_the_message_is_the_one_the_treasury_service_is_tested_with():
    """The Java tests read the same file, so neither side can change it alone."""
    payment = world.ordinary(world.ACCOUNTS[0], "sample-payment-1", NOW)
    payment = world.Payment(**{**payment.__dict__, "purpose": "Invoice <7> & freight"})
    assert world.pacs008(payment) == SAMPLE.read_text().strip()
    ElementTree.fromstring(world.pacs008(payment))


def test_live_feed():
    producer, waits = Producer(), []
    times = iter([NOW + timedelta(seconds=20 * i) for i in range(40)])

    class Stop:
        def wait(self, seconds):
            waits.append(seconds)
            return len(producer.sent) > 60

    feeds.Feeds(producer, 4, 3, lambda: next(times)).live(Stop())
    payments = [body for topic, _, body in producer.sent if topic == feeds.PAYMENTS]
    assert len(payments) > 10 and producer.flushes == 1 and waits[0] == 4
    assert any("Order part 8" in p["message"] for p in payments)
    minutes = {body["key"][-4:] for topic, _, body in producer.sent if topic == feeds.BALANCES}
    assert len(minutes) >= 2
    assert any(topic == feeds.MARKET for topic, _, _ in producer.sent)


def test_a_stop_during_a_burst_ends_it():
    producer, stop = Producer(), threading.Event()
    feed = feeds.Feeds(producer, 0, 1, lambda: NOW)

    class Stop:
        calls = 0

        def wait(self, seconds):
            if seconds == 1:
                return True
            self.calls += 1
            return self.calls > 12

    feed.live(Stop())
    assert not stop.is_set() and any("Order part 1" in b["message"] for _, _, b in producer.sent)
    assert not any("Order part 2" in b["message"] for _, _, b in producer.sent)


def test_starts_as_a_program(monkeypatch):
    producers, handlers = [], []

    def make(settings):
        assert settings["bootstrap.servers"] == "localhost:19093"
        producers.append(Producer())
        return producers[-1]

    monkeypatch.setattr("confluent_kafka.Producer", make)
    monkeypatch.setattr(signal, "signal", lambda number, handler: handlers.append(handler) or handler())
    monkeypatch.delenv("KAFKA_BOOTSTRAP_SERVERS", raising=False)
    runpy.run_path(feeds.__file__, run_name="__main__")
    assert len(handlers) == 2 and producers[0].flushes == 3
