# Author: Animesh Kumar Dubey
"""Knowledge search and the investigation: right advice, nothing hidden, and never stuck."""

from __future__ import annotations

import json
import time

import httpx
import pytest

from app.config import Settings
from app.investigation import Investigator
from app.knowledge import (
    SIZE,
    Document,
    Found,
    PgKnowledge,
    PineconeKnowledge,
    closed_case,
    embed,
    open_store,
    playbooks,
)
from tests.conftest import a_case

SEARCHES = {
    "call a new beneficiary back before the first payment": "policy-new-beneficiary",
    "supplier bank details changed, invoice fraud": "policy-changed-account",
    "who may approve large payments, two people": "policy-limits",
}


def past(number: int, outcome: str, tenant: str = "aurora", **changes) -> Document:
    return closed_case(tenant, a_case(caseId=f"old-{number}", number=f"PAY-{number}", outcome=outcome,
                                      rationale="Checked by telephone", **changes))  # fmt: skip


@pytest.fixture
def store(pool):
    store = PgKnowledge(pool)
    store.add(playbooks())
    return store


def test_search_finds_the_right_text(store):
    for words, expected in SEARCHES.items():
        found = store.search("aurora", words, ["policy", "playbook"], 3)
        assert expected in [f.document.id for f in found], words
        assert found[0].similarity >= found[-1].similarity > 0
    vector = embed("Payment to a NEW beneficiary")
    assert len(vector) == SIZE and sum(v * v for v in vector) == pytest.approx(1)
    assert embed("") == [0.0] * SIZE


def test_a_company_never_sees_the_cases_of_another(store):
    store.add([past(1, "REJECTED"), past(2, "RELEASED", tenant="borealis")])
    store.add([past(1, "RELEASED")])  # an updated case stays one case
    found = store.search("aurora", "never paid this beneficiary before", ["case"], 9)
    assert [(f.document.id, f.document.outcome) for f in found] == [("case-old-1", "RELEASED")]


def test_strong_signs_and_rejected_cases_give_a_rejection(store):
    store.add([past(i, "REJECTED") for i in range(4)])
    advice = Investigator(store).run("aurora", a_case())
    assert advice["action"] == "REJECT" and advice["confidence"] >= 0.6
    assert "People decided" in advice["summary"] and all(c["passed"] for c in advice["checks"])
    assert "Call the beneficiary back on a number from the contract" in advice["nextSteps"]
    assert {c["id"] for c in advice["similarCases"]} <= {f"case-old-{i}" for i in range(4)} and advice["similarCases"]
    assert advice["documents"] and advice["liquidity"]


def test_weak_signs_and_released_cases_give_a_release(store):
    reasons = [{"code": "ROUND_AMOUNT", "text": "The amount is a round number", "weight": 0.2}]
    store.add([past(i, "RELEASED", reasons=reasons) for i in range(5)])
    advice = Investigator(store).run("aurora", a_case(score=0.05, reasons=reasons))
    assert advice["action"] == "RELEASE" and "ordinary explanation" in advice["summary"]


def test_a_payment_that_breaks_the_minimum_is_not_released(store):
    reasons = [{"code": "BALANCE_PRESSURE", "text": "It uses most of the balance", "weight": 0.2}]
    store.add([past(i, "RELEASED", reasons=reasons) for i in range(5)])
    advice = Investigator(store).run(
        "aurora", a_case(score=0.05, reasons=reasons, amountEur=3_500_000, amount=3_500_000)
    )
    assert advice["action"] == "ESCALATE" and advice["liquidity"]["belowMinimum"] and failed(advice) == ["enough money"]


def test_what_leaves_tomorrow_counts(store):
    """The salaries take 2,500,000 tomorrow. A release of 100,000 more would break the minimum of 2,000,000."""
    days = [{"day": f"2026-12-{10 + i}", "low": 1_500_000, "middle": 1_500_000, "high": 1_500_000} for i in range(7)]
    forecast = {"currency": "EUR", "balance": 4_000_000, "days": days}
    advice = Investigator(store).run("aurora", a_case(amount=100_000, amountEur=100_000, forecasts=[forecast]))
    assert advice["liquidity"]["belowMinimum"] and advice["liquidity"]["lowestHeadroomEur"] == -600_000


def test_unclear_signs_go_to_a_closer_look(store):
    advice = Investigator(store).run("aurora", a_case(score=0.5))
    assert advice["action"] == "ESCALATE" and "do not settle it" in advice["summary"]


@pytest.mark.parametrize(
    "changes", [{"score": None}, {"reasons": [{"code": "HISTORY_UNAVAILABLE", "text": "No history", "weight": 1}]}]
)
def test_without_a_usable_score_a_person_looks(store, changes):
    advice = Investigator(store).run("aurora", a_case(**changes))
    assert advice["action"] == "ESCALATE" and "no usable score" in advice["summary"]


def test_without_a_forecast_the_advice_says_so(store):
    advice = Investigator(store).run("aurora", a_case(forecasts=[]))
    assert advice["liquidity"] is None and gap(advice) == "There is no liquidity forecast yet"
    other = Investigator(store).run("aurora", a_case(currency="USD"))
    assert gap(other) == "There is no forecast for USD" and other["action"] == "ESCALATE"


def test_old_payments_and_risky_countries_are_never_waved_through(store):
    reasons = [{"code": "COUNTRY_RISK", "text": "The country has a raised risk", "weight": 0.2}]
    advice = Investigator(store).run("aurora", a_case(score=0.05, reasons=reasons, requestedAt="2026-01-01T00:00:00Z"))
    assert advice["action"] == "ESCALATE" and failed(advice) == ["fresh", "within the policies"]


def failed(advice: dict) -> list[str]:
    return [check["name"] for check in advice["checks"] if not check["passed"]]


def gap(advice: dict) -> str:
    return next(c["detail"] for c in advice["checks"] if c["name"] == "complete evidence" and not c["passed"])


class Broken:
    def __init__(self, wait: float) -> None:
        self.wait = wait

    def search(self, *_):
        time.sleep(self.wait)
        raise RuntimeError("away")


def test_a_failed_search_is_a_gap_not_the_end():
    advice = Investigator(Broken(0)).run("aurora", a_case())
    assert advice["action"] == "ESCALATE"
    assert gap(advice) == "The search for similar cases did not work"
    assert "Part of the evidence is missing" in advice["summary"]


def test_a_slow_search_does_not_hold_up_the_advice():
    start = time.monotonic()
    advice = Investigator(Broken(5), step_seconds=0.5).run("aurora", a_case())
    assert time.monotonic() - start < 3
    assert gap(advice) == "The search for similar cases did not work"


def test_broken_liquidity_numbers_are_a_gap(store):
    advice = Investigator(store).run("aurora", a_case(availableEur="a lot"))
    assert gap(advice) == "The liquidity could not be worked out" and advice["liquidity"] is None


def test_pinecone_gets_the_same_calls(monkeypatch):
    sent = []

    def answer(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content)
        sent.append((request.url.path, body, request.headers["Api-Key"]))
        if request.url.path == "/query":
            stored = sent[0][1]["vectors"][0]
            return httpx.Response(200, json={"matches": [{"id": stored["id"], "score": 0.87654,
                                                          "metadata": stored["metadata"]}]})  # fmt: skip
        return httpx.Response(200, json={"upsertedCount": 1})

    store = PineconeKnowledge("https://index.example/", "key", httpx.Client(transport=httpx.MockTransport(answer)))
    document = Document("policy-1", "*", "policy", "Title", "Body")
    store.add([document])
    assert store.search("aurora", "title", ["policy"], 3) == [Found(document, 0.877)]
    path, query, key = sent[1]
    assert (path, key, query["topK"], len(query["vector"])) == ("/query", "key", 3, SIZE)
    assert query["filter"] == {"tenant": {"$in": ["aurora", "*"]}, "kind": {"$in": ["policy"]}}


def test_the_setting_picks_the_store():
    chosen = open_store(Settings.read({"VECTOR_STORE": "pinecone", "PINECONE_INDEX": "https://x"}), None)
    assert isinstance(chosen, PineconeKnowledge)
    assert isinstance(open_store(Settings.read({}), None), PgKnowledge)
