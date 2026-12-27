#!/usr/bin/env python3
# Author: Animesh Kumar Dubey
"""Failure tests on the running platform: break one thing, watch what people and operators get.

Start the platform with docker-compose.yml, docker-compose.test.yml and docker-compose.faults.yml.
After every failure the same must be true: no payment passed without its screening, nothing was lost
or done twice, and the right alert reached the operators' mailbox.
"""

from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "e2e"))
from platform_client import Answer, Person, call, check, compose, decide, held_case, rail, sql, stamp, wait_for

TOXIPROXY = "http://localhost:8474"
RUN = f"fault-{int(time.time())}"

aurora, ravi, mona = Person("aurora-payments"), Person("ravi"), Person("mona")


def toxiproxy(method: str, path: str, body: dict | None = None) -> None:
    request = urllib.request.Request(f"{TOXIPROXY}{path}", method=method)
    # Toxiproxy refuses callers that look like a browser.
    request.add_header("User-Agent", "treasury-fault-tests")
    request.data = json.dumps(body).encode() if body is not None else None
    urllib.request.urlopen(request, timeout=10).close()


class Broken:
    """One connection that is cut, or that swallows every answer, until the block ends."""

    def __init__(self, name: str, silent: bool = False) -> None:
        self.name, self.silent = name, silent

    def __enter__(self) -> None:
        if self.silent:
            swallow = {"name": "silence", "type": "timeout", "stream": "downstream", "attributes": {"timeout": 0}}
            toxiproxy("POST", f"/proxies/{self.name}/toxics", swallow)
        else:
            toxiproxy("POST", f"/proxies/{self.name}", {"enabled": False})
        print(f"\n-- {self.name} {'does not answer' if self.silent else 'is cut'}", flush=True)

    def __exit__(self, *exc: object) -> None:
        if self.silent:
            toxiproxy("DELETE", f"/proxies/{self.name}/toxics/silence")
        else:
            toxiproxy("POST", f"/proxies/{self.name}", {"enabled": True})
        print(f"-- {self.name} is back", flush=True)


def is_open(alert: dict, name: str, job: str | None) -> bool:
    labels = alert["labels"]
    return labels["alertname"] == name and labels.get("job") == job


def expect_alert(name: str, since: float, job: str | None = None, seconds: float = 200) -> None:
    """The alert started after ``since``, and the operators got a mail about it after that."""

    def after(moment: str) -> bool:
        return datetime.fromisoformat(moment).timestamp() >= since

    def mailed() -> bool:
        started = [a for a in alerts() if is_open(a, name, job) and after(a["startsAt"])]
        box = call("GET", "http://localhost:8025/api/v1/messages?limit=500").body["messages"]
        news = [mail for mail in box if name in mail["Subject"] and "FIRING" in mail["Subject"]]
        return bool(started and news) and after(news[0]["Created"])

    wait_for(mailed, f"alert {name} was mailed", seconds, 2)


def alerts() -> list[dict]:
    return call("GET", "http://localhost:9093/api/v2/alerts?active=true").body


def small(name: str, eur: float, **more: str) -> Answer:
    """An ordinary payment at home. Each comes from an account of its own: many in one hour from the same one
    look like a fraud to the model, above all at night and at weekends, and it would rightly hold them."""
    here = {"accountId": f"DEMO-AUR-{RUN}-{name}", "rail": "SWIFT", "beneficiaryCountry": "DE"}
    return aurora.pay(f"{RUN}-{name}-small", eur, f"DEMODE-{RUN}-{name}", **here, **more)


def ordinary(name: str) -> str:
    """A small payment to a receiver at home, which passes when everything works."""
    taken = small(name, 120.35)
    check(taken.status == 202, f"an ordinary payment was taken ({taken.status})", quiet=True)
    return taken["id"]


def status(payment: str) -> str:
    return sql(f"SELECT status FROM payment WHERE id = '{payment}'")


def outcome(case: str) -> str:
    return ravi.get(f"/cases/{case}")["outcome"] or ""


def model_away() -> None:
    """Without a score nothing passes, however harmless it looks."""
    since = time.time()
    with Broken("risk", silent=True):
        payments = [ordinary(f"unscored-{n}") for n in range(15)]
        wait_for(lambda: all(status(p) == "HELD" for p in payments), "15 ordinary payments were held", 60)
        why = ravi.get(f"/cases/{payments[0]}").text
        check("SCORING_UNAVAILABLE" in why, "and their cases say why")
        says = lambda: ravi.get("/overview").body.get("scoringAnswers") is False  # noqa: E731
        wait_for(says, "the console says that every payment is held", 200)
        expect_alert("ScoringBreakerOpen", since)
    check(all(status(p) == "HELD" for p in payments), "they still wait for people")
    left = iter(range(1000))
    passes = lambda: wait_status(ordinary(f"again-{next(left)}"), "PASSED")  # noqa: E731
    wait_for(passes, "new payments are scored again", 60)
    decide(payments[0], ravi, mona)
    wait_for(lambda: outcome(payments[0]) == "RELEASED", "and a held one can be released", 60)


def wait_status(payment: str, wanted: str) -> bool:
    for _ in range(10):
        if (now := status(payment)) != "RECEIVED":
            return now == wanted
        time.sleep(0.3)
    return False


def rail_silent() -> None:
    """The command arrives, the answer does not. The rail is asked, and never told twice to pay."""
    case = held_case(aurora, ravi, f"{RUN}-silent-line")
    before, since = rail(), time.time()
    with Broken("rail", silent=True):
        decide(case, ravi, mona)
        looks = lambda: ravi.get(f"/cases/{case}")["status"] == "CHECKING"  # noqa: E731
        wait_for(looks, "the case says that the rail is being asked", 60)
        check(rail()["done"] == before["done"] + 1, "the rail did it, but nobody here knows yet")
        expect_alert("RailUnknown", since)
    wait_for(lambda: outcome(case) == "RELEASED", "the answer was fetched and the case closed", 120)
    after = rail()
    check(after["done"] == before["done"] + 1, "the payment left once")
    check(after["paymentsDoneTwice"] == 0, "and nothing left twice")


def kafka_cut() -> None:
    """Kafka carries news to others. Screening and decisions do not need it."""
    since = time.time()
    with Broken("kafka"):
        case, other = (held_case(aurora, ravi, f"{RUN}-no-kafka-{n}") for n in range(2))
        check(wait_status(ordinary("no-kafka"), "PASSED"), "payments are screened")
        decide(case, ravi, mona)
        wait_for(lambda: outcome(case) == "RELEASED", "two people release a payment", 60)
        expect_alert("OutboxNotDraining", since)
    waiting = "SELECT count(*) FROM outbox_event WHERE status = 'PENDING'"
    wait_for(lambda: sql(waiting) == "0", "all waiting news went out", 120)
    advice = lambda: ravi.get(f"/cases/{other}")["recommendation"]  # noqa: E731
    wait_for(advice, "and the investigation of a held payment was written", 120)


def api_killed() -> None:
    """A hold and a decision are rows in the database, so a restart changes neither."""
    held = held_case(aurora, ravi, f"{RUN}-killed-hold")
    decided = held_case(aurora, ravi, f"{RUN}-killed-decision")
    before, since = rail(), time.time()
    with Broken("rail"):
        decide(decided, ravi, mona)
        compose("kill", "-s", "KILL", "treasury-api")
        print("-- the API is killed between a decision and the rail", flush=True)
        away = aurora.pay(f"{RUN}-while-away", 50)
        check(away.status in (502, 503, 504), f"payments are told to come again ({away.status})")
        expect_alert("ServiceDown", since, "treasury-api")
    compose("start", "treasury-api")
    print("-- the API is started again", flush=True)
    wait_for(lambda: ravi.get("/overview").status == 200, "the API answers", 120)
    check(ravi.get(f"/cases/{held}")["status"] == "OPEN", "the hold is still there")
    wait_for(lambda: outcome(decided) == "RELEASED", "the decision was carried out", 90)
    after = rail()
    check(after["done"] == before["done"] + 1 and after["paymentsDoneTwice"] == 0, "once")
    taken = aurora.pay(f"{RUN}-while-away", 50)
    check(taken.status == 202, "and the payment that came meanwhile was taken on the second try")


def redis_away() -> None:
    """Redis holds what is known about each account. A score without that is a guess, so people decide."""
    since = time.time()
    compose("stop", "redis")
    print("\n-- redis is stopped", flush=True)
    try:
        check(ravi.get("/overview").status == 200, "requests pass without being counted")
        small = ordinary("no-redis")
        check(wait_status(small, "HELD"), "an ordinary payment is held")
        why = lambda: "HISTORY_UNAVAILABLE" in ravi.get(f"/cases/{small}").text  # noqa: E731
        wait_for(why, "because nothing is known about its account", 20)
        expect_alert("RateLimitsOff", since)
    finally:
        compose("start", "redis")
        print("-- redis is back", flush=True)
    number = iter(range(1000))
    passes = lambda: wait_status(ordinary(f"redis-back-{next(number)}"), "PASSED")  # noqa: E731
    wait_for(passes, "payments pass again", 60)


def database_away() -> None:
    """The one thing that everything needs. Nobody is told that a payment was taken when it was not."""
    at = stamp()  # a repeat has to be the same in everything

    def send() -> list[Answer]:
        return [small(f"dark-{n}", 80.35, requestedAt=at) for n in range(3)]

    compose("stop", "postgres")
    print("\n-- the database is stopped", flush=True)
    try:
        answers = send()
        codes = sorted({answer.status for answer in answers})
        check(all(code >= 500 for code in codes), f"no payment is confirmed ({codes})")
    finally:
        compose("start", "postgres")
        print("-- the database is back", flush=True)

    def taken() -> list[str]:
        return [answer["id"] for answer in send() if answer.status in (200, 202)]

    wait_for(lambda: len(taken()) == 3, "the same payments are taken on another try", 90)
    check(sql(f"SELECT count(*) FROM payment WHERE event_key LIKE '{RUN}-dark-%'") == "3", "each of them once")
    wait_for(lambda: all(status(p) == "PASSED" for p in taken()), "and screened", 60)


# What to break, and the alert that must not be open before, because it would not be mailed again.
SCENARIOS = {
    "model": (model_away, "ScoringBreakerOpen", None),
    "rail": (rail_silent, "RailUnknown", None),
    "kafka": (kafka_cut, "OutboxNotDraining", None),
    "api": (api_killed, "ServiceDown", "treasury-api"),
    "redis": (redis_away, "RateLimitsOff", None),
    "database": (database_away, None, None),
}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--only", choices=list(SCENARIOS), nargs="*")
    for name in parser.parse_args().only or SCENARIOS:
        scenario, alert, job = SCENARIOS[name]
        quiet = lambda: not any(is_open(a, alert, job) for a in alerts())  # noqa: E731, B023
        wait_for(quiet, f"ready for the scenario {name}", 420, 3)
        scenario()
    print("\nAll failure tests passed.")


if __name__ == "__main__":
    main()
