# Author: Animesh Kumar Dubey
"""Payment history per account, in Redis for serving and in memory for training.

The stream processor writes it, the scoring reads it. Both stores follow the same rules: windows go
by the time of the payment and not by when it arrived, and a repeated payment is counted once.
"""

from __future__ import annotations

import json
from collections import defaultdict
from dataclasses import replace

import redis

from app.features import DAY, HOUR, History, Payment

WEEK = 7 * DAY
KEEP = 90 * DAY


def _without(count: int, mean: float, squares: float, value: float) -> tuple[int, float, float]:
    """Takes one value out of a running mean and variance again (Welford's method backwards)."""
    if count <= 1:
        return 0, 0.0, 0.0
    before = (count * mean - value) / (count - 1)
    return count - 1, before, max(squares - (value - before) * (value - mean), 0.0)


class MemoryHistory:
    """For training: payments must come in the order of their time."""

    def __init__(self) -> None:
        self.seen: set[str] = set()
        self.stats: dict[str, list[float]] = defaultdict(lambda: [0, 0.0, 0.0])
        self.recent: dict[str, list[tuple[float, float]]] = defaultdict(list)
        self.beneficiaries: dict[tuple[str, str], int] = defaultdict(int)
        self.countries: dict[tuple[str, str], int] = defaultdict(int)
        self.payers: dict[str, dict[str, float]] = defaultdict(dict)
        self.available: dict[str, float] = {}

    def look(self, payment: Payment) -> History:
        account = payment.account
        count, mean, squares = self.stats[account]
        day = [(at, eur) for at, eur in self.recent[account] if at > payment.at - DAY]
        self.recent[account] = day
        payers = self.payers[payment.beneficiary]
        return History(
            payments=int(count),
            mean_log=mean,
            var_log=squares / count if count else 0.0,
            last_hour=sum(1 for at, _ in day if at > payment.at - HOUR),
            last_day=len(day),
            last_day_eur=sum(eur for _, eur in day),
            to_beneficiary=self.beneficiaries[account, payment.beneficiary],
            to_country=self.countries[account, payment.country],
            payers_of_beneficiary=sum(1 for who, at in payers.items() if who != account and at > payment.at - WEEK),
            available_eur=self.available.get(account),
        )

    def record(self, payment: Payment) -> bool:
        if payment.id in self.seen:
            return False
        self.seen.add(payment.id)
        account, stats = payment.account, self.stats[payment.account]
        stats[0] += 1
        step = payment.log_amount - stats[1]
        stats[1] += step / stats[0]
        stats[2] += step * (payment.log_amount - stats[1])
        self.recent[account].append((payment.at, payment.amount_eur))
        self.beneficiaries[account, payment.beneficiary] += 1
        self.countries[account, payment.country] += 1
        self.payers[payment.beneficiary][account] = payment.at
        return True


# One script, so a payment is recorded completely or not at all, and never twice.
_RECORD = """
if not redis.call('SET', KEYS[1], '1', 'NX', 'EX', ARGV[8]) then return 0 end
redis.call('ZADD', KEYS[2], ARGV[2], ARGV[1] .. ':' .. ARGV[3])
redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', ARGV[2] - 172800)
local n = redis.call('HINCRBY', KEYS[3], 'n', 1)
local x = tonumber(ARGV[4])
local mean = tonumber(redis.call('HGET', KEYS[3], 'mean') or '0')
local step = x - mean
mean = mean + step / n
local squares = tonumber(redis.call('HGET', KEYS[3], 'squares') or '0') + step * (x - mean)
redis.call('HSET', KEYS[3], 'mean', string.format('%.17g', mean), 'squares', string.format('%.17g', squares))
if redis.call('HINCRBY', KEYS[3], 'b:' .. ARGV[5], 1) == 1 then
  redis.call('HSET', KEYS[3], 'bf:' .. ARGV[5], ARGV[1]) end
if redis.call('HINCRBY', KEYS[3], 'c:' .. ARGV[6], 1) == 1 then
  redis.call('HSET', KEYS[3], 'cf:' .. ARGV[6], ARGV[1]) end
redis.call('ZADD', KEYS[4], 'GT', ARGV[2], ARGV[7])
redis.call('ZREMRANGEBYSCORE', KEYS[4], '-inf', ARGV[2] - 604800)
redis.call('EXPIRE', KEYS[2], 172800)
redis.call('EXPIRE', KEYS[3], ARGV[8])
redis.call('EXPIRE', KEYS[4], 604800)
return 1
"""


class RedisHistory:
    def __init__(self, client: redis.Redis) -> None:
        self.redis = client
        self._record = client.register_script(_RECORD)

    @classmethod
    def connect(cls, url: str) -> RedisHistory:
        return cls(redis.Redis.from_url(url, decode_responses=True, socket_timeout=0.3, socket_connect_timeout=0.3))

    @staticmethod
    def _keys(payment: Payment) -> list[str]:
        # A clustered Redis runs a script only when all its keys lie in one slot. The part in braces chooses it.
        tenant = f"{{{payment.tenant}}}"
        return [
            f"history:seen:{tenant}:{payment.id}",
            f"history:recent:{tenant}:{payment.account}",
            f"history:stats:{tenant}:{payment.account}",
            f"history:payers:{tenant}:{payment.beneficiary}",
        ]

    def record(self, payments: list[Payment]) -> int:
        """Records payments and returns how many of them were new."""
        with self.redis.pipeline(transaction=False) as pipe:
            for payment in payments:
                self._record(
                    keys=self._keys(payment),
                    args=[
                        payment.id,
                        payment.at,
                        payment.amount_eur,
                        repr(payment.log_amount),
                        payment.beneficiary,
                        payment.country,
                        payment.account,
                        int(KEEP),
                    ],
                    client=pipe,
                )
            return sum(pipe.execute())

    def look(self, payments: list[Payment], per_eur: dict[str, float]) -> list[History]:
        """Never raises: without Redis the histories are empty and marked as not complete."""
        try:
            return self._look(payments, per_eur)
        except redis.RedisError:
            return [History(complete=False)] * len(payments)

    def _look(self, payments: list[Payment], per_eur: dict[str, float]) -> list[History]:
        with self.redis.pipeline(transaction=False) as pipe:
            for p in payments:
                _, recent, stats, payers = self._keys(p)
                pipe.zrangebyscore(recent, f"({p.at - DAY}", p.at, withscores=True)
                names = [f"b:{p.beneficiary}", f"bf:{p.beneficiary}", f"c:{p.country}", f"cf:{p.country}"]
                pipe.hmget(stats, ["n", "mean", "squares", *names])
                pipe.zrangebyscore(payers, f"({p.at - WEEK}", "+inf")
                pipe.hget(f"position:{p.tenant}", p.account)
            answers = pipe.execute()
        return [self._history(payment, *answers[4 * i : 4 * i + 4], per_eur) for i, payment in enumerate(payments)]

    @staticmethod
    def _history(p: Payment, recent, stats, payers, position, per_eur: dict[str, float]) -> History:
        n, mean, squares, to_b, first_b, to_c, first_c = stats
        others = [(member.split(":"), at) for member, at in recent]
        others = [(float(parts[1]), at) for parts, at in others if parts[0] != p.id]
        history = History(
            payments=int(n or 0),
            mean_log=float(mean or 0),
            var_log=float(squares or 0),
            last_hour=sum(1 for _, at in others if at > p.at - HOUR),
            last_day=len(others),
            last_day_eur=sum(eur for eur, _ in others),
            # The stream may have been faster than the scoring: then the payment itself is counted, and perhaps
            # later ones too. Before the first payment to a beneficiary there was none.
            to_beneficiary=0 if first_b == p.id else int(to_b or 0),
            to_country=0 if first_c == p.id else int(to_c or 0),
            payers_of_beneficiary=len([who for who in payers if who != p.account]),
            available_eur=_available(position, per_eur),
        )
        count, mean_log, total = history.payments, history.mean_log, history.var_log
        if len(others) < len(recent):
            count, mean_log, total = _without(count, mean_log, total, p.log_amount)
        return replace(history, payments=count, mean_log=mean_log, var_log=total / count if count else 0.0)


def _available(position: str | None, per_eur: dict[str, float]) -> float | None:
    if position is None:
        return None
    hot = json.loads(position)
    rate = per_eur.get(hot["currency"])
    if rate is None:
        return None
    return (float(hot["balance"]) + float(hot["creditLimit"])) / rate
