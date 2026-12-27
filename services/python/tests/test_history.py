# Author: Animesh Kumar Dubey
"""Features and history. The most important test here: training and serving see the same numbers."""

from __future__ import annotations

import json

import numpy as np
import pytest
import redis

from app import synthetic
from app.features import DAY, HOUR, NAMES, History, vector
from app.history import MemoryHistory, RedisHistory
from tests.conftest import NOON, a_payment


@pytest.fixture
def store(redis_url):
    client = redis.Redis.from_url(redis_url, decode_responses=True)
    client.flushall()
    return RedisHistory(client)


def features(payment, history) -> dict[str, float]:
    return dict(zip(NAMES, vector(payment, history).tolist(), strict=True))


def test_memory_and_redis_give_the_model_the_same_numbers(store):
    rows, available = synthetic.payments(accounts=6, days=25, seed=3)
    memory = MemoryHistory()
    memory.available = available
    for account, eur in available.items():
        hot = {"currency": "USD", "balance": eur * 1.1 - 10, "creditLimit": 10}
        store.redis.hset("position:synthetic", account, json.dumps(hot))
    for number, (payment, _) in enumerate(rows):
        expected = vector(payment, memory.look(payment))
        memory.record(payment)
        fast_stream = number % 2 == 0  # sometimes the stream is faster than the scoring
        if fast_stream:
            assert store.record([payment]) == 1
        found = vector(payment, store.look([payment], {"USD": 1.1})[0])
        if not fast_stream:
            store.record([payment])
        np.testing.assert_allclose(found, expected, rtol=2e-3, atol=2e-3, err_msg=f"{number} {payment}")


def test_two_quick_payments_to_a_new_beneficiary(store):
    """The stream recorded both before the first was scored. The first is still the first."""
    first, second = a_payment(1, beneficiary="new"), a_payment(2, beneficiary="new", at=NOON + 5)
    store.record([first, second])
    found = store.look([first, second], {})
    assert [vector(p, h)[NAMES.index("new_beneficiary")] for p, h in zip((first, second), found, strict=True)] == [1, 0]
    assert found[0].to_country == 0


def test_a_repeated_payment_counts_once(store):
    payment = a_payment()
    assert store.record([payment, payment]) == 1
    assert store.record([payment]) == 0
    later = store.look([a_payment(2, at=NOON + 60)], {})[0]
    assert (later.payments, later.last_hour, later.to_beneficiary) == (1, 1, 1)
    memory = MemoryHistory()
    assert memory.record(payment) and not memory.record(payment)


def test_windows_go_by_the_time_of_the_payment(store):
    store.record([a_payment(1, at=NOON - 2 * HOUR), a_payment(2, at=NOON - 30 * HOUR), a_payment(3, at=NOON - 600)])
    found = store.look([a_payment(9)], {})[0]
    assert (found.last_hour, found.last_day, found.last_day_eur) == (1, 2, 2469.0)
    other_company = store.look([a_payment(9, tenant="borealis")], {})[0]
    assert other_company == History()


def test_other_payers_of_a_beneficiary(store):
    store.record([a_payment(i, account=f"acc-{i}", at=NOON - DAY) for i in range(1, 5)])
    assert store.look([a_payment(9)], {})[0].payers_of_beneficiary == 3


def test_an_unknown_balance_says_nothing(store):
    store.redis.hset("position:aurora", "acc-1", json.dumps({"currency": "XXX", "balance": 1, "creditLimit": 0}))
    assert store.look([a_payment()], {"EUR": 1.0})[0].available_eur is None
    assert features(a_payment(), History())["balance_share"] == pytest.approx(0.0144)


def test_all_keys_of_one_script_lie_in_one_slot():
    """A clustered Redis (ElastiCache Serverless, Azure Managed Redis) refuses a script over several slots."""
    keys = RedisHistory._keys(a_payment(tenant="aurora"))
    assert {key[key.index("{") : key.index("}") + 1] for key in keys} == {"{aurora}"}


def test_without_redis_the_history_is_marked_as_not_complete():
    away = RedisHistory.connect("redis://127.0.0.1:1")
    assert away.look([a_payment(), a_payment(2)], {}) == [History(complete=False)] * 2


def test_what_the_features_mean():
    usual = History(payments=50, mean_log=np.log(1000), var_log=0.25, to_beneficiary=3, to_country=9, available_eur=1e6)
    calm = features(a_payment(amount_eur=1000), usual)
    assert calm["amount_z"] == pytest.approx(0) and calm["round_amount"] == 1
    assert calm["new_beneficiary"] == calm["new_country"] == calm["outside_hours"] == calm["thin_history"] == 0
    assert calm["country_risk"] == pytest.approx(0.05)
    at_night = a_payment(amount_eur=2_000_000, at=NOON + 11 * HOUR, country="IR", rail="SEPA_INSTANT")
    odd = features(at_night, History(complete=True))
    assert odd["outside_hours"] == odd["instant"] == odd["new_beneficiary"] == odd["thin_history"] == 1
    assert odd["country_risk"] == 1 and odd["amount_z"] == 0
    assert features(at_night, usual)["amount_z"] == 8  # cut off
    assert features(at_night, usual)["balance_share"] == 2  # cut off
    assert features(a_payment(at=NOON + 3 * DAY), usual)["outside_hours"] == 1  # a Saturday
    assert features(a_payment(country="BR"), usual)["country_risk"] == pytest.approx(0.25)


def test_made_up_payments_are_the_same_each_time():
    rows, available = synthetic.payments(accounts=8, days=12, seed=5)
    again, _ = synthetic.payments(accounts=8, days=12, seed=5)
    assert rows == again and len(available) == 8
    assert 0 < sum(bad for _, bad in rows) < len(rows) / 4
