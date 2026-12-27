# Author: Animesh Kumar Dubey
"""The risk service: scores, forecasts, what-if runs, its models and the report. For the treasury API only."""

from __future__ import annotations

import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from datetime import UTC, date, datetime
from typing import Annotated

import numpy as np
from fastapi import Depends, FastAPI, Query, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from psycopg import OperationalError
from psycopg_pool import PoolTimeout
from pydantic import BaseModel, Field

from app import database, scenarios, telemetry
from app.config import Settings
from app.features import Payment
from app.forecast_model import BACK
from app.history import RedisHistory
from app.registry import NotFoundError, RefusedError, Registry
from app.resilience import Guard, Unavailable
from app.security import ServiceAuth
from app.serving import Models, ship
from app.warehouse import Warehouse

log = logging.getLogger("treasury.risk")


class Camel(BaseModel):
    model_config = {
        "alias_generator": lambda name: name.split("_")[0] + "".join(part.title() for part in name.split("_")[1:]),
        "populate_by_name": True,
    }


class PaymentIn(Camel):
    id: str
    tenant: str
    account_id: str
    beneficiary_key: str
    rail: str
    # A small amount in another currency can round to nothing. Refusing it would refuse the whole batch.
    amount_eur: float = Field(ge=0)
    beneficiary_country: str = Field(pattern="^[A-Z]{2}$")
    requested_at: datetime


class ScoresIn(Camel):
    payments: list[PaymentIn] = Field(min_length=1, max_length=500)
    per_eur: dict[str, float]


class Flow(BaseModel):
    day: date
    net: float


class Series(BaseModel):
    currency: str
    balance: float
    flows: list[Flow]


class ForecastsIn(Camel):
    from_: date = Field(alias="from")
    holidays: list[date] = []
    series: list[Series] = Field(max_length=50)


class DayIn(Camel):
    day: str
    low_eur: float
    middle_eur: float
    high_eur: float


class ChangeIn(BaseModel):
    day: int
    eur: float
    what: str


class RateMove(BaseModel):
    currency: str
    percent: float


class ScenarioIn(Camel):
    available_eur: float
    minimum_eur: float
    days: list[DayIn] = Field(min_length=1)
    changes: list[ChangeIn] = []
    exposure: dict[str, float] = {}
    rate_moves: list[RateMove] = []
    outflow_percent: float = 0.0


class Person(BaseModel):
    by: str = Field(min_length=1)
    name: str


class DecisionIn(Person):
    approve: bool
    note: str


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or Settings.read()
    pool = database.connect(settings.database_url)
    registry = Registry(pool)
    models = Models(registry)
    history = RedisHistory.connect(settings.redis_url)
    warehouse = Warehouse(settings.warehouse)
    analytics = Guard("warehouse", failures=3, open_for=60, at_once=3)
    telemetry.gauge("treasury_breaker_open", "warehouse", lambda: float(analytics.open))

    @asynccontextmanager
    async def life(app: FastAPI) -> AsyncIterator[None]:
        database.prepare(pool)
        ship(registry)
        models.refresh()
        for name in models.loaded:
            telemetry.gauge("treasury_model_version", name, lambda n=name: models.loaded[n].version)
        models.watch(settings.model_check_seconds)
        yield
        models.stop()
        pool.close()
        telemetry.shut_down()

    app = FastAPI(title="Treasury Sentinel risk service", version="1.0.0", lifespan=life)
    telemetry.configure("treasury-risk", app)
    app.state.models = models
    Checked = Depends(ServiceAuth(settings.jwks_url, settings.issuer, settings.audience))

    def problem(status: int, detail: str) -> JSONResponse:
        return JSONResponse({"status": status, "detail": detail}, status, media_type="application/problem+json")

    @app.exception_handler(NotFoundError)
    def not_found(_: Request, error: NotFoundError) -> JSONResponse:
        return problem(404, str(error))

    @app.exception_handler(RefusedError)
    def refused(_: Request, error: RefusedError) -> JSONResponse:
        return problem(409, str(error))

    @app.exception_handler(RequestValidationError)
    def unusable(_: Request, error: RequestValidationError) -> JSONResponse:
        first = error.errors()[0]
        return problem(422, f"{'.'.join(map(str, first['loc'][1:]))}: {first['msg']}")

    @app.exception_handler(Unavailable)
    @app.exception_handler(PoolTimeout)
    @app.exception_handler(OperationalError)
    def away(_: Request, error: Exception) -> JSONResponse:
        log.warning("Something this service needs is away: %s", error)
        return problem(503, "Something this service needs does not answer")

    @app.get("/health")
    def health() -> dict:
        return {"status": "ok"}

    @app.get("/health/ready")
    def ready() -> JSONResponse:
        return JSONResponse({"ready": models.ready}, 200 if models.ready else 503)

    @app.post("/v1/scores", dependencies=[Checked])
    def scores(body: ScoresIn) -> dict:
        serving = models.risk()
        payments = [
            Payment(
                id=p.id,
                tenant=p.tenant,
                account=p.account_id,
                beneficiary=p.beneficiary_key,
                rail=p.rail,
                amount_eur=p.amount_eur,
                country=p.beneficiary_country,
                at=p.requested_at.timestamp(),
            )
            for p in body.payments
        ]
        result = serving.model.score(payments, history.look(payments, body.per_eur))
        telemetry.scored.add(len(result), {"complete": str(result[0]["complete"]).lower()})
        return {"modelVersion": serving.label, "scores": result}

    @app.post("/v1/forecasts", dependencies=[Checked])
    def forecasts(body: ForecastsIn) -> dict:
        serving = models.liquidity()
        holidays = set(body.holidays)
        return {
            "forecasts": [
                {
                    "currency": series.currency,
                    "modelVersion": serving.label,
                    "balance": series.balance,  # what the days start from
                    "days": serving.model.forecast(
                        series.balance,
                        np.array([flow.net for flow in series.flows]),
                        body.from_,
                        holidays,
                    ),
                }
                for series in body.series
                if len(series.flows) >= BACK
            ]
        }

    @app.post("/v1/scenarios", dependencies=[Checked])
    def scenario(body: ScenarioIn) -> dict:
        moves: dict[str, float] = {}
        for move in body.rate_moves:  # two moves of one currency add up
            moves[move.currency] = moves.get(move.currency, 0.0) + move.percent
        return scenarios.simulate(
            body.available_eur,
            body.minimum_eur,
            [scenarios.Day(d.day, d.low_eur, d.middle_eur, d.high_eur) for d in body.days],
            [scenarios.Change(c.day, c.eur, c.what) for c in body.changes],
            body.exposure,
            moves,
            body.outflow_percent,
        )

    @app.get("/v1/models", dependencies=[Checked])
    def overview() -> dict:
        return {"at": datetime.now(UTC), "models": registry.overview()}

    @app.post("/v1/models/{name}/versions/{version}/decisions", dependencies=[Checked])
    def decide(name: str, version: int, body: DecisionIn) -> dict:
        decided = registry.decide(name, version, body.approve, body.by, body.name, body.note)
        decided["report"].pop("reference", None)
        models.refresh()  # this replica at once, the others at their next look
        return decided

    @app.post("/v1/models/{name}/training-runs", status_code=202, dependencies=[Checked])
    def train(name: str, body: Person) -> dict:
        return registry.request_training(name, "REQUESTED", body.by, body.name)

    @app.get("/v1/reports/held-payments", dependencies=[Checked])
    def held_payments(tenant: str, first: Annotated[date, Query(alias="from")], to: date) -> dict:
        def read() -> list[dict]:
            try:
                return warehouse.held_payments(tenant, first, to)
            except Exception as error:  # the connector raises many kinds
                raise ValueError(str(error)) from error

        return {"from": first, "to": to, "rows": analytics.call(read)}

    return app
