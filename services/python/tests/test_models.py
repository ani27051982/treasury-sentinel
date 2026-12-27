# Author: Animesh Kumar Dubey
"""The models: the shipped ones, their training, and the rules that let one be approved."""

from __future__ import annotations

import json
from datetime import date

import numpy as np
import pytest
import torch

from app import evaluation, trainer
from app.features import NAMES, History
from app.forecast_model import AHEAD, BACK, QUANTILES, ForecastModel, calendar, inputs, is_bank_day, simple_forecast
from app.network import Network
from app.risk_model import RiskModel
from app.serving import SHIPPED
from app.training import liquidity, risk
from tests.conftest import NOON, a_payment

SMALL = {"payment-risk": {"accounts": 40, "days": 40, "epochs": 8}, "liquidity": {"companies": 60, "epochs": 12}}


@pytest.fixture(scope="session")
def small_risk():
    return risk.train(**SMALL["payment-risk"])


@pytest.fixture(scope="session")
def small_liquidity():
    return liquidity.train(**SMALL["liquidity"])


def shipped(name: str) -> Network:
    return Network.from_bytes((SHIPPED / f"{name}.npz").read_bytes())


def test_the_shipped_risk_model_still_does_what_its_report_says():
    x, y = risk.dataset(60, 40, seed=99)
    found = evaluation.risk_metrics(y, RiskModel(shipped("payment-risk")).probabilities(x))
    report = json.loads((SHIPPED / "payment-risk.json").read_text())
    assert found["averagePrecision"] > report["metrics"]["averagePrecision"] - 0.06
    assert found["caught"] > 0.7 and found["wronglyHeld"] < 0.01
    assert report["problems"] == []


def test_the_shipped_forecast_beats_the_simple_one():
    x, moves, simple = liquidity.dataset(30, 90, seed=99)
    model = ForecastModel(shipped("liquidity"))
    found = evaluation.forecast_metrics(moves, model.moves(x), QUANTILES)
    assert found["pinball"] < evaluation.forecast_metrics(moves, simple, QUANTILES)["pinball"] * 0.9
    assert 0.65 < found["insideTheBand"] < 0.9


def test_an_ordinary_payment_scores_low_and_a_taken_over_account_high():
    model = RiskModel(shipped("payment-risk"))
    usual = History(payments=60, mean_log=np.log(5000), var_log=0.3, last_day=2, to_beneficiary=8, to_country=20,
                    available_eur=300_000)  # fmt: skip
    night = NOON - 9 * 3600
    ordinary, stolen = model.score(
        [a_payment(amount_eur=5200), a_payment(2, amount_eur=150_000, at=night, rail="SEPA_INSTANT", country="TR")],
        [usual, History(**{**usual.__dict__, "to_beneficiary": 0, "to_country": 0})],
    )
    assert ordinary["score"] < 0.05 and stolen["score"] > 0.9
    assert ordinary["complete"] and set(ordinary["inputs"]) == set(NAMES)
    codes = [reason["code"] for reason in stolen["reasons"]]
    assert "UNUSUAL_AMOUNT" in codes and 2 <= len(codes) <= 4
    weights = [reason["weight"] for reason in stolen["reasons"]]
    assert weights == sorted(weights, reverse=True)


def test_a_larger_amount_to_a_new_account_never_looks_safer():
    model = RiskModel(shipped("payment-risk"))
    for spread in (0.05, 0.3, 1.0):
        history = History(payments=30, mean_log=np.log(1000), var_log=spread, to_country=30, available_eur=300_000)
        known = History(**{**history.__dict__, "to_beneficiary": 9})
        amounts = [1000, 5000, 20_000, 80_000, 250_000]
        new = [s["score"] for s in model.score([a_payment(amount_eur=a) for a in amounts], [history] * 5)]
        old = [s["score"] for s in model.score([a_payment(amount_eur=a) for a in amounts], [known] * 5)]
        assert new[0] < 0.05 and new[-1] > 0.7, new
        assert all(b >= a - 0.02 for a, b in zip(new, new[1:], strict=False)), new
        assert all(o <= n for o, n in zip(old, new, strict=True))


def test_reasons_carry_the_numbers_of_the_payment():
    model = RiskModel(shipped("payment-risk"))
    history = History(payments=40, mean_log=7, var_log=0.2, last_hour=9, last_day=12, last_day_eur=40_000, to_country=1)
    reasons = model.score([a_payment(rail="SEPA_INSTANT")], [history])[0]["reasons"]
    assert any("9 other payments left this account in the last hour" == reason["text"] for reason in reasons)


def test_no_reason_claims_what_is_not_known():
    """Neither the history nor the balance could be read, or nothing is raised: then no sentence says so."""
    model = RiskModel(shipped("payment-risk"))
    payments = [a_payment(amount_eur=a, country=c, rail="SEPA_INSTANT") for a in (50, 9000) for c in ("DE", "IR")]
    blind = model.score(payments, [History(complete=False)] * 4)
    codes = {reason["code"] for one in blind for reason in one["reasons"]}
    assert "INSTANT_RAIL" in codes and codes <= {"LARGE_AMOUNT", "COUNTRY_RISK", "INSTANT_RAIL"}
    known = History(payments=60, mean_log=np.log(5000), var_log=0.3, to_beneficiary=8, to_country=20)
    codes = {reason["code"] for one in model.score(payments, [known] * 4) for reason in one["reasons"]}
    assert not codes & {"BALANCE_PRESSURE", "DAY_TOTAL", "VELOCITY_DAY"}, codes


def test_numpy_and_pytorch_agree():
    torch.manual_seed(1)
    module = risk.as_module([5, 8, 3, 2])
    network = risk.to_network(module, np.zeros(5), np.ones(5), {"kind": "test"})
    rows = np.random.default_rng(1).normal(size=(50, 5)).astype(np.float32)
    np.testing.assert_allclose(network(rows), module(torch.from_numpy(rows)).detach().numpy(), atol=1e-5)
    copy = Network.from_bytes(network.to_bytes())
    np.testing.assert_array_equal(copy(rows), network(rows))
    assert copy.about == {"kind": "test"}
    for model in (RiskModel, ForecastModel):
        with pytest.raises(ValueError):
            model(copy)


def test_the_training_makes_an_approvable_model(small_risk, small_liquidity):
    network, report = small_risk
    assert report["metrics"]["averagePrecision"] > 0.85 and report["serving"] is None
    assert set(report["reference"]) == {*NAMES, "score"}
    # Honest probabilities: about as many bad payments as the scores add up to.
    x, y = risk.dataset(40, 40, seed=123)
    assert RiskModel(network).probabilities(x).sum() == pytest.approx(y.sum(), rel=0.25)
    assert small_liquidity[1]["metrics"]["pinball"] < small_liquidity[1]["simple"]["pinball"]


def test_a_new_version_is_compared_with_the_one_in_use_and_learns_from_decisions(small_risk, small_liquidity):
    learned = np.zeros((3, len(NAMES)), dtype=np.float32), np.array([0, 0, 1])
    network, report = risk.train(learned, small_risk[0], accounts=10, days=20, epochs=1)
    assert network.about["decided"] == 3 and report["serving"]["samples"] == report["metrics"]["samples"]
    assert report["problems"]  # one short round is not enough
    _, weak = liquidity.train(small_liquidity[0], companies=6, days=60, epochs=1)
    assert "The version in use forecasts better" in weak["problems"]


def test_forecast_lines_do_not_cross_and_start_tomorrow():
    model = ForecastModel(shipped("liquidity"))
    flows = np.tile([100.0, -20, 30, -90, 10, 0, 0], 4)
    days = model.forecast(1_000_000, flows, date(2026, 12, 23), {date(2026, 12, 25)})
    assert [d["day"] for d in days] == [f"2026-12-{24 + i}" for i in range(7)]
    assert all(d["low"] <= d["middle"] <= d["high"] for d in days)
    larger = model.forecast(1_000_000, flows * 100, date(2026, 12, 23), {date(2026, 12, 25)})
    assert larger[-1]["high"] - 1_000_000 == pytest.approx(100 * (days[-1]["high"] - 1_000_000), rel=1e-2)


def test_calendar_and_simple_forecast():
    assert not is_bank_day(date(2026, 12, 26), set())
    assert not is_bank_day(date(2026, 12, 25), {date(2026, 12, 25)})
    assert len(calendar(date(2026, 12, 23), set())) == 5 * AHEAD
    flows = np.tile(np.arange(7.0), 4)  # today is a day that moves 0, tomorrow 1
    assert simple_forecast(flows)[:, 1].tolist() == np.cumsum([1, 2, 3, 4, 5, 6, 0]).tolist()
    assert inputs(np.zeros(BACK), date(2026, 12, 23), set()).shape == (BACK + 7 + 5 * AHEAD,)


def test_verdicts_name_every_problem():
    good = {"caught": 0.9, "wronglyHeld": 0.001, "averagePrecision": 0.9}
    bad = {"caught": 0.1, "wronglyHeld": 0.5, "averagePrecision": 0.2}
    assert evaluation.risk_verdict(good, good, None) == evaluation.risk_verdict(good, good, good) == []
    assert len(evaluation.risk_verdict(bad, good, good)) == 4
    fine, poor = {"insideTheBand": 0.8, "pinball": 1.0}, {"insideTheBand": 0.2, "pinball": 9.0}
    assert evaluation.forecast_verdict(fine, fine, fine) == []
    assert len(evaluation.forecast_verdict(poor, fine, fine)) == 3
    nothing_held = evaluation.risk_metrics(np.array([0, 1]), np.array([0.1, 0.2]))
    assert nothing_held["precisionOfHolds"] == 0
    assert evaluation.average_precision(np.array([1, 0, 1]), np.array([0.9, 0.8, 0.7])) == pytest.approx(5 / 6)


def test_reference_of_a_constant():
    assert risk.reference(np.ones(5))["shares"] == [1.0, 0.0] or sum(risk.reference(np.ones(5))["shares"]) == 1


def test_shipping_writes_files_and_refuses_a_weak_model(tmp_path, monkeypatch, small_risk, small_liquidity):
    monkeypatch.setattr(risk, "train", lambda **_: (small_risk[0], small_risk[1] | {"problems": []}))
    monkeypatch.setattr(liquidity, "train", lambda **_: (small_liquidity[0], small_liquidity[1] | {"problems": []}))
    trainer.write_shipped(tmp_path / "new")
    assert sorted(p.name for p in (tmp_path / "new").iterdir()) == [
        "liquidity.json", "liquidity.npz", "payment-risk.json", "payment-risk.npz",
    ]  # fmt: skip
    monkeypatch.setattr(risk, "train", lambda **_: (small_risk[0], {"problems": ["weak"]}))
    with pytest.raises(SystemExit, match="not good enough"):
        trainer.write_shipped(tmp_path)
