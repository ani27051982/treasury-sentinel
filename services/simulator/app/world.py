# Author: Animesh Kumar Dubey
"""Two made-up companies: their accounts, suppliers, balances and payments, and the messages about them.

Everything about a past day comes from a random generator that starts with that day, so the same day
always looks the same and a restarted feed only repeats what the treasury service already knows.
"""

from __future__ import annotations

import math
import random
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, date, datetime, time, timedelta
from xml.sax.saxutils import escape

FIRST = date(2026, 1, 1)
# What one euro buys. Close to real values, but made up.
RATES = {"EUR": 1.0, "USD": 1.09, "GBP": 0.86, "CHF": 0.95, "INR": 97.5, "SGD": 1.46}
HOLIDAYS = {
    (1, 1): "New Year's Day",
    (5, 1): "Labour Day",
    (12, 25): "Christmas Day",
    (12, 26): "Second day of Christmas",
}


@dataclass(frozen=True)
class Account:
    tenant: str
    id: str
    currency: str
    level: float  # the usual balance, in its currency
    credit: float
    usual: float  # the usual payment, in euros
    per_day: float
    home: str
    instant: float

    @property
    def number(self) -> str:
        return f"DEMO-{self.tenant[:3].upper()}-{self.id}"


ACCOUNTS = (
    Account("aurora", "operations-eur", "EUR", 4_200_000, 500_000, 24_000, 6, "DE", 0.4),
    Account("aurora", "payroll-eur", "EUR", 1_600_000, 0, 9_000, 3, "DE", 0.6),
    Account("aurora", "north-america-usd", "USD", 2_700_000, 250_000, 31_000, 3, "US", 0.0),
    Account("aurora", "london-gbp", "GBP", 900_000, 0, 14_000, 2, "GB", 0.0),
    Account("borealis", "main-eur", "EUR", 3_100_000, 1_000_000, 18_000, 5, "NL", 0.5),
    Account("borealis", "trade-usd", "USD", 1_900_000, 0, 42_000, 3, "US", 0.0),
    Account("borealis", "singapore-sgd", "SGD", 1_500_000, 0, 12_000, 2, "SG", 0.0),
    Account("borealis", "india-inr", "INR", 95_000_000, 0, 8_000, 3, "IN", 0.0),
)
SUPPLIERS = (
    "Nordlicht Metall",
    "Rivage Transport",
    "Halden Energy",
    "Brightwater Foods",
    "Castor Chemicals",
    "Lindqvist Tools",
    "Mirador Software",
    "Osprey Cleaning",
    "Tamarind Textiles",
    "Quarry Lane Office",
)
ABROAD = ("FR", "NL", "CH", "IT", "PL")


@dataclass(frozen=True)
class Payment:
    tenant: str
    key: str
    rail: str
    amount: float
    currency: str
    payer: str
    beneficiary: str
    beneficiary_account: str
    country: str
    purpose: str
    at: datetime


def _random(*parts: object) -> random.Random:
    return random.Random("/".join(map(str, parts)))


def rate(currency: str, day: date) -> float:
    """Moves a little from day to day and stays near its usual value."""
    if currency == "EUR":
        return 1.0
    number = (day - FIRST).days
    wave = math.sin(number / 17 + len(currency)) * 0.012 + _random("rate", currency, day).gauss(0, 0.003)
    return round(RATES[currency] * (1 + wave), 6)


def holidays(first: date, last: date) -> list[dict]:
    days = (first + timedelta(days=i) for i in range((last - first).days + 1))
    return [
        {"calendar": "TARGET", "day": day.isoformat(), "name": HOLIDAYS[day.month, day.day]}
        for day in days
        if (day.month, day.day) in HOLIDAYS
    ]


def market(now: datetime) -> dict:
    today = now.date()
    return {
        "asOf": stamp(now),
        "perEur": {currency: rate(currency, today) for currency in RATES},
        "holidays": holidays(today - timedelta(days=70), today + timedelta(days=30)),
    }


def is_bank_day(day: date) -> bool:
    return day.weekday() < 5 and (day.month, day.day) not in HOLIDAYS


def closing_balance(account: Account, day: date) -> float:
    """Weekly rhythm, salaries and taxes around the usual level, and nothing on free days."""
    while not is_bank_day(day):
        day -= timedelta(days=1)
    rhythm = (0.02, 0.05, 0.01, -0.03, -0.05)[day.weekday()]
    month = 0.10 - 0.20 * min(max(day.day - 20, 0), 8) / 8  # high at first, low once salaries are paid
    if day.day >= 10:
        month -= 0.03
    noise = _random("balance", account.number, day).gauss(0, 0.012)
    return round(account.level * (1 + rhythm + month + noise), 2)


def balance_message(account: Account, balance: float, at: datetime, key: str) -> dict:
    return {
        "tenant": account.tenant,
        "key": key,
        "balance": {
            "accountId": account.number,
            "currency": account.currency,
            "balance": balance,
            "creditLimit": account.credit,
            "asOf": stamp(at),
        },
    }


def past_balances(today: date, days: int) -> Iterator[dict]:
    for back in range(days, 0, -1):
        day = today - timedelta(days=back)
        at = datetime.combine(day, time(22), UTC)
        for account in ACCOUNTS:
            yield balance_message(account, closing_balance(account, day), at, f"close-{account.number}-{day}")


def live_balance(account: Account, now: datetime) -> dict:
    """Yesterday's closing balance with the first moves of today."""
    minute = now.replace(second=0, microsecond=0)
    wave = 1 + 0.004 * math.sin(minute.timestamp() / 900 + len(account.id))
    balance = round(closing_balance(account, now.date() - timedelta(days=1)) * wave, 2)
    return balance_message(account, balance, minute, f"live-{account.number}-{minute:%Y%m%d%H%M}")


def _payment(
    account: Account, key: str, at: datetime, eur: float, to: tuple[str, str, str], purpose: str, instant: float
) -> Payment:
    name, number, country = to
    fast = account.currency == "EUR" and _random("rail", key).random() < instant
    return Payment(
        tenant=account.tenant,
        key=key,
        rail="SEPA_INSTANT" if fast else "SWIFT",
        amount=round(eur * rate(account.currency, at.date()), 2),
        currency=account.currency,
        payer=account.number,
        beneficiary=name,
        beneficiary_account=number,
        country=country,
        purpose=purpose,
        at=at,
    )


def ordinary(account: Account, key: str, at: datetime) -> Payment:
    """A payment to one of the account's own suppliers."""
    random_ = _random("payment", key)
    which = random_.randrange(len(SUPPLIERS))
    country = account.home if which < 7 else ABROAD[which % len(ABROAD)]
    number = f"DEMO{country}{_random(account.number, which).randrange(10**12):012d}"
    eur = max(account.usual * math.exp(random_.gauss(-0.1, 0.45)), 50.0)
    invoice = f"Invoice {at:%Y}-{random_.randrange(1000, 9999)}"
    return _payment(account, key, at, eur, (SUPPLIERS[which], number, country), invoice, account.instant)


def suspicious(account: Account, key: str, at: datetime) -> list[Payment]:
    """One of the patterns that the risk model should notice."""
    random_ = _random("suspicious", key)
    number = f"DEMO{random_.randrange(10**12):012d}"
    kind = random_.choice(("changed supplier", "takeover", "burst"))
    if kind == "changed supplier":
        name, eur = random_.choice(SUPPLIERS), account.usual * random_.uniform(12, 40)
        return [_payment(account, key, at, eur, (name, number, "TR"), "Invoice, please note our new account", 0.0)]
    if kind == "takeover":
        eur = account.level / RATES[account.currency] * random_.uniform(0.3, 0.6)
        return [_payment(account, key, at, eur, ("K. Falkner", number, "AE"), "Urgent transfer", 0.9)]
    return [
        _payment(account, f"{key}-{i}", at + timedelta(seconds=20 * i), account.usual * random_.uniform(1, 3),
                 ("Silverline Trading", number, "TR"), f"Order part {i + 1}", 1.0)
        for i in range(8)
    ]  # fmt: skip


def past_payments(now: datetime, days: int) -> list[Payment]:
    """Ordinary days, and two suspicious patterns on each of four accounts since yesterday.

    Those go by the last half day and not by the minute, so a feed that restarts repeats them exactly.
    """
    found = []
    for back in range(days, 0, -1):
        day = now.date() - timedelta(days=back)
        for account in ACCOUNTS if is_bank_day(day) else ():
            random_ = _random("day", account.number, day)
            for number in range(max(round(random_.gauss(account.per_day, 1)), 1)):
                at = datetime.combine(day, time(8), UTC) + timedelta(seconds=random_.randrange(9 * 3600))
                found.append(ordinary(account, f"pay-{account.number}-{day}-{number}", at))
    half = now.replace(hour=now.hour // 12 * 12, minute=0, second=0, microsecond=0)
    for account in (ACCOUNTS[0], ACCOUNTS[2], ACCOUNTS[4], ACCOUNTS[5]):
        for number in range(2):
            key = f"odd-{account.number}-{half:%Y-%m-%d-%H}-{number}"
            found += suspicious(account, key, half - timedelta(hours=9 * number + 1))
    return sorted((p for p in found if p.at <= now), key=lambda p: p.at)


def stamp(at: datetime) -> str:
    return at.astimezone(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def pacs008(p: Payment) -> str:
    """The payment as an ISO 20022 credit transfer between banks."""
    at = stamp(p.at)
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        '<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08"><FIToFICstmrCdtTrf>'
        f"<GrpHdr><MsgId>{escape(p.key[-35:])}</MsgId><CreDtTm>{at}</CreDtTm><NbOfTxs>1</NbOfTxs>"
        "<SttlmInf><SttlmMtd>CLRG</SttlmMtd></SttlmInf></GrpHdr>"
        f"<CdtTrfTxInf><PmtId><EndToEndId>{escape(p.key[-35:])}</EndToEndId></PmtId>"
        f'<IntrBkSttlmAmt Ccy="{p.currency}">{p.amount:.2f}</IntrBkSttlmAmt>'
        f"<IntrBkSttlmDt>{p.at.date()}</IntrBkSttlmDt><AccptncDtTm>{at}</AccptncDtTm><ChrgBr>SHAR</ChrgBr>"
        f"<Dbtr><Nm>{escape(p.tenant.title())} Group (made up)</Nm></Dbtr>"
        f"<DbtrAcct><Id><Othr><Id>{escape(p.payer)}</Id></Othr></Id></DbtrAcct>"
        "<DbtrAgt><FinInstnId><BICFI>DEMODEFFXXX</BICFI></FinInstnId></DbtrAgt>"
        "<CdtrAgt><FinInstnId><BICFI>DEMOGB2LXXX</BICFI></FinInstnId></CdtrAgt>"
        f"<Cdtr><Nm>{escape(p.beneficiary)}</Nm><PstlAdr><Ctry>{p.country}</Ctry></PstlAdr></Cdtr>"
        f"<CdtrAcct><Id><Othr><Id>{p.beneficiary_account}</Id></Othr></Id></CdtrAcct>"
        f"<RmtInf><Ustrd>{escape(p.purpose)}</Ustrd></RmtInf>"
        "</CdtTrfTxInf></FIToFICstmrCdtTrf></Document>"
    )


def payment_message(p: Payment) -> dict:
    return {"tenant": p.tenant, "key": p.key, "rail": p.rail, "message": pacs008(p)}
