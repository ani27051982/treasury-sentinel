# Author: Animesh Kumar Dubey
"""Made-up payments and cash flows for training and tests. Nothing here comes from a real company.

Ordinary accounts have habits: a few suppliers, usual amounts, office hours. The bad payments follow
patterns that treasurers know: a taken-over account that empties itself at night, a changed supplier
account, a burst of instant payments, and one collecting account that many others suddenly pay.
"""

from __future__ import annotations

import math
import random
from collections import Counter
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta

import numpy as np

from app.features import DAY, HOUR, Payment
from app.forecast_model import is_bank_day

COUNTRIES = ["DE", "FR", "NL", "GB", "CH", "IT", "ES", "PL", "US", "IN", "SG", "TR", "AE", "BR"]
START = datetime(2026, 1, 5, tzinfo=UTC).timestamp()
PATTERNS = ("takeover", "changed_supplier", "changed_supplier", "burst", "collector")


@dataclass
class Account:
    id: str
    usual_log: float
    spread: float
    suppliers: list[tuple[str, str]]
    per_day: float
    available: float
    instant: float


def _account(number: int, rng: random.Random) -> Account:
    usual = rng.uniform(math.log(300), math.log(120_000))
    home = rng.choice(COUNTRIES[:7])
    suppliers = [
        (f"b{number}-{i}", home if rng.random() < 0.75 else rng.choice(COUNTRIES)) for i in range(rng.randint(4, 25))
    ]
    return Account(
        id=f"acc-{number}",
        usual_log=usual,
        spread=rng.uniform(0.3, 1.0),
        suppliers=suppliers,
        per_day=rng.uniform(0.4, 5.0),
        available=math.exp(usual) * rng.uniform(15, 120),
        instant=rng.uniform(0, 0.6),
    )


def _office_hour(day: float, rng: random.Random) -> float:
    return day + rng.gauss(13, 2.5) * HOUR


def _ordinary(account: Account, day: float, rng: random.Random) -> Iterator[Payment]:
    weekend = datetime.fromtimestamp(day, UTC).weekday() >= 5
    expected = account.per_day * (0.15 if weekend else 1.0)
    for _ in range(np.random.default_rng(rng.getrandbits(32)).poisson(expected)):
        if rng.random() < 0.06:  # a new supplier is ordinary too
            account.suppliers.append((f"{account.id}-n{rng.getrandbits(32):x}", rng.choice(COUNTRIES)))
            beneficiary, country = account.suppliers[-1]
        else:
            beneficiary, country = rng.choice(account.suppliers)
        eur = math.exp(rng.gauss(account.usual_log, account.spread))
        if rng.random() < 0.02:  # a yearly bill or a machine: large, and fine
            eur *= rng.uniform(4, 12)
        if rng.random() < 0.15:
            eur = max(round(eur, -3), 100.0)
        yield _payment(account, beneficiary, country, eur, _office_hour(day, rng), rng, account.instant)


def _payment(
    account: Account, beneficiary: str, country: str, eur: float, at: float, rng: random.Random,
    instant: float,
) -> Payment:  # fmt: skip
    return Payment(
        id=f"{rng.getrandbits(64):016x}",
        tenant="synthetic",
        account=account.id,
        beneficiary=beneficiary,
        rail="SEPA_INSTANT" if rng.random() < instant else "SWIFT",
        amount_eur=round(eur, 2),
        country=country,
        at=at,
    )


def _bad(pattern: str, account: Account, day: float, rng: random.Random) -> list[Payment]:
    usual = math.exp(account.usual_log)
    home = Counter(country for _, country in account.suppliers).most_common(1)[0][0]
    fresh = f"mule-{rng.getrandbits(40):x}"
    abroad = rng.choice(["TR", "AE", "BR", "MM", "IR", *COUNTRIES[:4]])
    if pattern == "takeover":
        at = day + rng.choice([rng.uniform(0, 5), rng.uniform(20, 24)]) * HOUR
        return [
            _payment(account, fresh, abroad, account.available * rng.uniform(0.2, 0.7), at + i * 300, rng, 0.8)
            for i in range(rng.randint(1, 3))
        ]
    if pattern == "changed_supplier":
        # Often in the same country and by day, so only the amount and the new account show it.
        at, eur = _office_hour(day, rng), min(usual * rng.uniform(4, 60), account.available)
        eur = max(round(eur, -3), 1000.0) if rng.random() < 0.4 else eur
        return [_payment(account, fresh, home if rng.random() < 0.5 else abroad, eur, at, rng, 0.3)]
    if pattern == "burst":
        at = day + rng.uniform(0, 23) * HOUR
        return [
            _payment(account, fresh, abroad, usual * rng.uniform(0.8, 3), at + i * rng.uniform(20, 300), rng, 0.95)
            for i in range(rng.randint(5, 12))
        ]
    # collector: the caller sends the same beneficiary from many accounts
    at = day + rng.uniform(6, 22) * HOUR
    return [_payment(account, "collector", abroad, usual * rng.uniform(1.5, 8), at, rng, 0.7)]


def payments(accounts: int = 120, days: int = 60, seed: int = 7) -> tuple[list[tuple[Payment, int]], dict[str, float]]:
    """Payments in the order of their time, each with 1 for a bad one, and each account's money."""
    rng = random.Random(seed)
    book = [_account(i, rng) for i in range(accounts)]
    rows: list[tuple[Payment, int]] = []
    for number in range(days):
        day = START + number * DAY
        for account in book:
            rows += [(payment, 0) for payment in _ordinary(account, day, rng)]
        if number < 10:
            continue  # first the accounts get a history
        for _ in range(max(1, accounts // 40)):
            pattern = rng.choice(PATTERNS)
            if pattern != "collector":
                rows += [(p, 1) for p in _bad(pattern, rng.choice(book), day, rng)]
                continue
            name = f"collector-{rng.getrandbits(40):x}"
            for victim in rng.sample(book, min(6, accounts)):
                for p in _bad(pattern, victim, day, rng):
                    rows.append((Payment(**{**p.__dict__, "beneficiary": name}), 1))
    rows.sort(key=lambda row: row[0].at)
    return rows, {account.id: account.available for account in book}


def cash_flows(days: int, rng: np.random.Generator, first: date) -> tuple[np.ndarray, set[date]]:
    """Net flows per day of one company in one currency, with its bank holidays."""
    size = float(np.exp(rng.uniform(np.log(2_000), np.log(3_000_000))))
    rhythm = rng.normal(0, 0.8, 5)
    salary, taxes = rng.uniform(2, 7), rng.uniform(0, 4)
    salary_day, noise = int(rng.integers(24, 29)), rng.uniform(0.15, 0.7)
    trend = rng.normal(0.25, 0.25)
    holidays = {first + timedelta(days=int(i)) for i in rng.choice(days, max(1, days // 45), replace=False)}
    flows = np.zeros(days)
    waiting = 0.0
    for i in range(days):
        day = first + timedelta(days=i)
        planned = 0.0
        if day.day == salary_day:
            planned -= salary
        if day.day == 10:
            planned -= taxes
        waiting += planned
        if is_bank_day(day, holidays):  # what falls on a free day is paid on the next bank day
            income = trend + rhythm[day.weekday()] + rng.normal(0, noise) + (salary + taxes) / 21
            flows[i] = (income + waiting) * size
            waiting = 0.0
    return flows, holidays
