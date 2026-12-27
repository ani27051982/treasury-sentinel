# Author: Animesh Kumar Dubey
"""Turns a payment and the history of its account into the numbers that the risk model reads.

Training and serving use this one function, so the model never sees a feature that was worked out in
another way. No account number and no name is a feature.
"""

from __future__ import annotations

import math
from dataclasses import dataclass
from datetime import UTC, datetime

import numpy as np

HOUR = 3600.0
DAY = 24 * HOUR
ENOUGH = 5  # payments that an account needs before its usual amounts mean something
# What an ordinary payment, and an ordinary day, takes of the account's money in the training data.
USUAL_SHARE, USUAL_DAY_SHARE = 0.0144, 0.0645

# Illustrative weights, not an official list. The three highest are the countries that the Financial
# Action Task Force asks its members to act against.
COUNTRY_RISK = {"KP": 1.0, "IR": 1.0, "MM": 0.9}
NEAR = {"AT", "BE", "CH", "DE", "DK", "ES", "FI", "FR", "GB", "IE", "IT", "LU", "NL", "NO", "PT", "SE"}


@dataclass(frozen=True)
class Payment:
    id: str
    tenant: str
    account: str
    beneficiary: str
    rail: str
    amount_eur: float
    country: str
    at: float  # seconds since 1970

    @property
    def log_amount(self) -> float:
        return math.log(max(self.amount_eur, 0.01))


@dataclass(frozen=True)
class History:
    """What was known about the account just before the payment, without the payment itself."""

    payments: int = 0
    mean_log: float = 0.0
    var_log: float = 0.0
    last_hour: int = 0
    last_day: int = 0
    last_day_eur: float = 0.0
    to_beneficiary: int = 0
    to_country: int = 0
    payers_of_beneficiary: int = 0
    available_eur: float | None = None
    complete: bool = True


def _outside_hours(at: float) -> float:
    local = datetime.fromtimestamp(at, UTC)
    return float(local.weekday() >= 5 or not 6 <= local.hour < 19)


def _amount_z(payment: Payment, history: History) -> float:
    if history.payments < ENOUGH:
        return 0.0
    spread = max(math.sqrt(max(history.var_log, 0.0)), 0.25)
    return float(np.clip((payment.log_amount - history.mean_log) / spread, -4, 8))


def _share(eur: float, history: History, usual: float) -> float:
    if history.available_eur is None:
        return usual  # so an unknown balance says nothing
    return min(eur / max(history.available_eur, 1.0), 2.0)


@dataclass(frozen=True)
class Feature:
    name: str
    code: str
    explain: str  # shown to people, with the payment's own numbers


FEATURES = (
    Feature("amount_z", "UNUSUAL_AMOUNT", "The amount is far above what this account usually pays"),
    Feature("log_amount", "LARGE_AMOUNT", "The amount is large"),
    Feature("last_hour", "VELOCITY_HOUR", "{last_hour} other payments left this account in the last hour"),
    Feature("last_day", "VELOCITY_DAY", "{last_day} other payments left this account in the last 24 hours"),
    Feature("new_beneficiary", "NEW_BENEFICIARY", "This account never paid this beneficiary before"),
    Feature(
        "payers",
        "SHARED_BENEFICIARY",
        "{payers_of_beneficiary} other accounts paid this beneficiary this week",
    ),
    Feature("new_country", "NEW_COUNTRY", "This account never paid into this country before"),
    Feature("country_risk", "COUNTRY_RISK", "The beneficiary's country has a raised risk"),
    Feature("outside_hours", "OUTSIDE_HOURS", "It was asked for outside business hours"),
    Feature("instant", "INSTANT_RAIL", "An instant payment cannot be called back"),
    Feature("balance_share", "BALANCE_PRESSURE", "It would take a large part of the account's money"),
    Feature("day_share", "DAY_TOTAL", "Together with today's payments it takes much of the account's money"),
    Feature("round_amount", "ROUND_AMOUNT", "The amount is a round number"),
    Feature("thin_history", "THIN_HISTORY", "There are only {payments} earlier payments to compare with"),
)
NAMES = tuple(feature.name for feature in FEATURES)
# These need no history. The others mean nothing when it could not be read.
WITHOUT_HISTORY = {"log_amount", "country_risk", "outside_hours", "instant", "round_amount"}


def vector(payment: Payment, history: History) -> np.ndarray:
    return np.array(
        [
            _amount_z(payment, history),
            payment.log_amount,
            math.log1p(history.last_hour),
            math.log1p(history.last_day),
            float(history.to_beneficiary == 0),
            math.log1p(history.payers_of_beneficiary),
            float(history.to_country == 0),
            COUNTRY_RISK.get(payment.country, 0.05 if payment.country in NEAR else 0.25),
            _outside_hours(payment.at),
            float(payment.rail == "SEPA_INSTANT"),
            _share(payment.amount_eur, history, USUAL_SHARE),
            _share(payment.amount_eur + history.last_day_eur, history, USUAL_DAY_SHARE),
            float(payment.amount_eur >= 1000 and payment.amount_eur % 1000 == 0),
            float(history.payments < ENOUGH),
        ],
        dtype=np.float32,
    )
