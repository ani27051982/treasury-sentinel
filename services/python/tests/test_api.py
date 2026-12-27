# Author: Animesh Kumar Dubey
"""The HTTP side: sign-in, scores, forecasts, scenarios, models and the report."""

from __future__ import annotations

import jwt
import pytest
import redis
from cryptography.hazmat.primitives.asymmetric import rsa
from fastapi.testclient import TestClient
from psycopg_pool import PoolTimeout

from app.config import Settings
from app.main import create_app
from app.registry import Registry
from app.warehouse import Warehouse
from tests.conftest import NOON, a_payment, event
from tests.test_models import shipped

PAYMENT = {
    "id": "p-1", "tenant": "aurora", "accountId": "acc-1", "beneficiaryKey": "b-1", "rail": "SWIFT",
    "amount": 1234.5, "currency": "EUR", "amountEur": 1234.5, "beneficiaryCountry": "DE",
    "requestedAt": "2026-12-09T12:00:00Z",
}  # fmt: skip


@pytest.fixture
def settings(database_url, redis_url, sign_in, snowflake_settings):
    env = {f"SNOWFLAKE_{key.upper()}": value for key, value in snowflake_settings.items()}
    redis.Redis.from_url(redis_url).flushall()
    return Settings.read(
        env | {"DATABASE_URL": database_url, "REDIS_URL": redis_url, "OIDC_JWK_SET_URI": sign_in.url,
               "OIDC_ISSUER_URI": "https://issuer"}
    )  # fmt: skip


@pytest.fixture
def api(settings, sign_in):
    with TestClient(create_app(settings), headers={"Authorization": f"Bearer {sign_in.token()}"}) as client:
        yield client


def test_only_the_treasury_api_gets_in(api, sign_in):
    def status(authorization: str | None) -> int:
        headers = {} if authorization is None else {"Authorization": authorization}
        api.headers.pop("Authorization", None)
        return api.get("/v1/models", headers=headers).status_code

    assert api.get("/health").json() == {"status": "ok"}
    assert api.get("/health/ready").json() == {"ready": True}
    assert status(None) == status("Basic abc") == status("Bearer rubbish") == 401
    assert status(f"Bearer {sign_in.token(aud='other')}") == 401
    assert status(f"Bearer {sign_in.token(iss='https://other')}") == 401
    assert status(f"Bearer {sign_in.token(exp=1)}") == 401
    stranger = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    forged = jwt.encode({"iss": "https://issuer", "aud": "risk-service", "exp": 9e9}, stranger, "RS256", {"kid": "k1"})
    assert status(f"Bearer {forged}") == 401
    assert status(f"Bearer {sign_in.token(realm_access={'roles': ['viewer']})}") == 403
    assert status(f"Bearer {sign_in.token(realm_access=None)}") == 403
    assert status(f"Bearer {sign_in.token()}") == 200


def test_sign_in_that_is_not_set_up_or_away_lets_nobody_in(database_url, redis_url, sign_in):
    base = {"DATABASE_URL": database_url, "REDIS_URL": redis_url, "OIDC_ISSUER_URI": "https://issuer"}
    headers = {"Authorization": f"Bearer {sign_in.token()}"}
    for address, detail in (("", "not set up"), ("http://127.0.0.1:1", "cannot be fetched")):
        with TestClient(create_app(Settings.read(base | {"OIDC_JWK_SET_URI": address}))) as client:
            answer = client.get("/v1/models", headers=headers)
            assert answer.status_code == 503 and detail in answer.json()["detail"]


def test_scores(api, settings):
    body = {
        "payments": [PAYMENT, PAYMENT | {"id": "p-2", "beneficiaryCountry": "IR", "amountEur": 900_000}],
        "perEur": {},
    }
    answer = api.post("/v1/scores", json=body).json()
    assert answer["modelVersion"] == "payment-risk:1"
    assert [s["id"] for s in answer["scores"]] == ["p-1", "p-2"]
    assert all(0 <= s["score"] <= 1 and s["complete"] and s["inputs"] for s in answer["scores"])
    # 0.40 Indian rupees are 0.00 euros. The others in the batch still get their score.
    tiny = api.post("/v1/scores", json={"payments": [PAYMENT, PAYMENT | {"id": "p-3", "amountEur": 0}], "perEur": {}})
    assert [s["id"] for s in tiny.json()["scores"]] == ["p-1", "p-3"]
    bad = api.post("/v1/scores", json={"payments": [PAYMENT | {"amountEur": -1}], "perEur": {}})
    assert bad.status_code == 422 and "payments.0.amountEur" in bad.json()["detail"]
    assert bad.headers["content-type"] == "application/problem+json"


def test_forecasts(api):
    flows = [{"day": f"2026-11-{1 + i:02}", "net": 100.0 * (i % 5)} for i in range(28)]
    body = {
        "from": "2026-11-28",
        "holidays": ["2026-12-01"],
        "series": [
            {"currency": "EUR", "balance": 1000, "flows": flows},
            {"currency": "USD", "balance": 1000, "flows": flows[:5]},
        ],
    }
    found = api.post("/v1/forecasts", json=body).json()["forecasts"]
    assert [(f["currency"], f["modelVersion"], len(f["days"])) for f in found] == [("EUR", "liquidity:1", 7)]
    assert found[0]["days"][0]["day"] == "2026-11-29" and found[0]["balance"] == 1000


def test_scenarios(api):
    days = [{"day": f"2026-12-{10 + i}", "lowEur": 90 - i, "middleEur": 100 - i, "highEur": 110} for i in range(3)]
    body = {"availableEur": 100, "minimumEur": 50, "days": days}
    calm = api.post("/v1/scenarios", json=body).json()
    assert calm["days"] == calm["base"] and calm["daysBelowMinimum"] == []
    assert "stays above" in calm["advice"]
    hard = body | {
        "changes": [{"day": 2, "eur": -45, "what": "Large payment"}],
        "exposure": {"USD": 50},
        "rateMoves": [{"currency": "USD", "percent": -10}],
        "outflowPercent": 100,
    }
    result = api.post("/v1/scenarios", json=hard).json()
    # Day 2: 89 low, less 5 from the rate, 45 paid and 1 more flowing out.
    assert result["days"][1]["low"] == 38 and result["revaluationEur"] == -5
    assert result["daysBelowMinimum"] == ["2026-12-11", "2026-12-12"]
    assert result["lowestHeadroomEur"] == -14 and "is likely to fall" in result["advice"]
    # Two moves of one currency add up, and the euro cannot move against itself.
    moves = [{"currency": "USD", "percent": -5}, {"currency": "USD", "percent": -4}, {"currency": "EUR", "percent": 50}]
    several = body | {"exposure": {"USD": 50, "EUR": 50}, "rateMoves": moves}
    assert api.post("/v1/scenarios", json=several).json()["revaluationEur"] == -4.5
    narrow = body | {"changes": [{"day": 3, "eur": -40, "what": "Payment"}]}
    assert "could fall below the minimum from day 3" in api.post("/v1/scenarios", json=narrow).json()["advice"]


def test_models_and_their_approval(api, settings):
    fine = {"problems": [], "metrics": {}, "reference": {"score": {}}}
    registry: Registry = api.app.state.models.registry
    version = registry.add("payment-risk", shipped("payment-risk"), fine, "u-ravi", "ravi")
    decide = f"/v1/models/payment-risk/versions/{version}/decisions"
    ravi, mona = {"by": "u-ravi", "name": "ravi"}, {"by": "u-mona", "name": "mona"}
    own = api.post(decide, json=ravi | {"approve": True, "note": "x"})
    assert own.status_code == 409 and "yourself" in own.json()["detail"]
    done = api.post(decide, json=mona | {"approve": True, "note": "Better"}).json()
    assert done["status"] == "SERVING" and "reference" not in done["report"]
    body = {"payments": [PAYMENT], "perEur": {}}
    assert api.post("/v1/scores", json=body).json()["modelVersion"] == f"payment-risk:{version}"
    missing = api.post("/v1/models/payment-risk/versions/77/decisions", json=mona | {"approve": True, "note": "x"})
    assert missing.status_code == 404
    assert api.post("/v1/models/liquidity/training-runs", json=ravi).status_code == 202
    assert api.post("/v1/models/liquidity/training-runs", json=ravi).status_code == 409
    names = [m["name"] for m in api.get("/v1/models").json()["models"]]
    assert names == ["payment-risk", "liquidity"]


def held(number: int, tenant: str = "aurora") -> list[dict]:
    taken = {"paymentId": f"p{number}", "accountId": "a", "rail": "SWIFT", "currency": "EUR", "amountEur": 100.0}
    screened = {"paymentId": f"p{number}", "result": "HELD", "score": 0.9, "modelVersion": "payment-risk:1",
                "reasons": [], "inputs": {"amount_z": 1.0}}  # fmt: skip
    return [event("payment.taken", taken, number, tenant), event("payment.screened", screened, number, tenant)]


def closed(number: int, outcome: str, at: str) -> dict:
    data = {"caseId": f"p{number}", "outcome": outcome, "byPeople": outcome != "EXPIRED", "inputs": {}}
    return event("case.closed", data, number, at=at)


def test_the_report_on_held_payments(api, snowflake_settings):
    events = [*held(1), *held(2), *held(3), *held(4), *held(5, "borealis")]
    events += [closed(1, "RELEASED", "2026-12-09T12:10:00Z"), closed(2, "REJECTED", "2026-12-09T12:30:00Z")]
    events += [closed(3, "EXPIRED", "2026-12-10T12:00:00Z")]
    store = Warehouse(snowflake_settings)
    store.load(events)
    store.load(events)  # delivered twice, counted once
    query = {"tenant": "aurora", "from": "2026-12-01", "to": "2026-12-31"}
    assert api.get("/v1/reports/held-payments", params=query).json()["rows"] == [
        {"day": "2026-12-09", "rail": "SWIFT", "currency": "EUR", "held": 4, "released": 1, "rejected": 1,
         "expired": 1, "refused": 0, "stillOpen": 1, "amountEur": 400.0, "medianMinutesToDecide": 30.0}
    ]  # fmt: skip


def test_an_analytics_store_that_is_away_rests_behind_its_breaker(database_url, redis_url, sign_in, monkeypatch):
    calls = []

    def away(*_):
        calls.append(1)
        raise OSError("no route")

    monkeypatch.setattr(Warehouse, "held_payments", away)
    settings = Settings.read({"DATABASE_URL": database_url, "REDIS_URL": redis_url, "OIDC_JWK_SET_URI": sign_in.url,
                              "OIDC_ISSUER_URI": "https://issuer"})  # fmt: skip
    query = {"tenant": "aurora", "from": "2026-12-01", "to": "2026-12-31"}
    with TestClient(create_app(settings), headers={"Authorization": f"Bearer {sign_in.token()}"}) as client:
        answers = [client.get("/v1/reports/held-payments", params=query) for _ in range(6)]
        assert {a.status_code for a in answers} == {503} and len(calls) == 3
        scores = client.post("/v1/scores", json={"payments": [PAYMENT], "perEur": {}})
        assert scores.status_code == 200, "scoring does not need the analytics store"


def test_a_database_that_is_away_is_a_clear_answer(api, monkeypatch):
    def away():
        raise PoolTimeout("no connection")

    monkeypatch.setattr(api.app.state.models.registry, "overview", away)
    answer = api.get("/v1/models")
    assert answer.status_code == 503 and answer.json()["detail"] == "Something this service needs does not answer"


def test_history_that_redis_holds_changes_the_score(api, redis_url):
    from app.history import RedisHistory

    history = RedisHistory.connect(redis_url)
    body = {"payments": [PAYMENT | {"id": "p-x", "amountEur": 80_000, "beneficiaryKey": "new"}], "perEur": {}}
    before = api.post("/v1/scores", json=body).json()["scores"][0]
    history.record([a_payment(i, amount_eur=1000 + i, at=NOON - 86400 * 3 - i * 5000) for i in range(30)])
    after = api.post("/v1/scores", json=body).json()["scores"][0]
    assert after["inputs"]["amount_z"] > before["inputs"]["amount_z"] and after["score"] > before["score"]
