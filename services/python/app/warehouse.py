# Author: Animesh Kumar Dubey
"""The analytics store: raw events, a clean history of screenings and cases, and the report on them.

It is Snowflake. On a laptop and in the tests the same statements run on fakesnow, which answers the
Snowflake protocol on top of DuckDB, so no account is needed.
"""

from __future__ import annotations

import json
import threading
from collections.abc import Mapping, Sequence
from datetime import date
from typing import Any

import snowflake.connector

from app.drift import knows_history

BATCH = 200
_TABLES = (
    "CREATE SCHEMA IF NOT EXISTS RAW",
    "CREATE SCHEMA IF NOT EXISTS CURATED",
    "CREATE SCHEMA IF NOT EXISTS MART",
    "CREATE TABLE IF NOT EXISTS RAW.EVENTS (EVENT_ID VARCHAR NOT NULL, TYPE VARCHAR NOT NULL, "
    "TENANT VARCHAR NOT NULL, AT TIMESTAMP_TZ NOT NULL, DATA VARIANT)",
    "CREATE OR REPLACE VIEW CURATED.PAYMENTS AS SELECT TENANT, DATA:paymentId::VARCHAR AS PAYMENT_ID, "
    "DATA:accountId::VARCHAR AS ACCOUNT_ID, DATA:rail::VARCHAR AS RAIL, DATA:currency::VARCHAR AS CURRENCY, "
    "DATA:amountEur::FLOAT AS AMOUNT_EUR, AT AS TAKEN_AT FROM RAW.EVENTS WHERE TYPE = 'payment.taken'",
    "CREATE OR REPLACE VIEW CURATED.SCREENINGS AS SELECT TENANT, DATA:paymentId::VARCHAR AS PAYMENT_ID, "
    "DATA:result::VARCHAR AS RESULT, DATA:score::FLOAT AS SCORE, DATA:modelVersion::VARCHAR AS MODEL_VERSION, "
    "DATA:reasons AS REASONS, DATA:inputs AS INPUTS, AT AS SCREENED_AT "
    "FROM RAW.EVENTS WHERE TYPE = 'payment.screened'",
    "CREATE OR REPLACE VIEW CURATED.DECISIONS AS SELECT TENANT, DATA:caseId::VARCHAR AS PAYMENT_ID, "
    "DATA:outcome::VARCHAR AS OUTCOME, DATA:byPeople::BOOLEAN AS BY_PEOPLE, DATA:reasons AS REASONS, "
    "DATA:inputs AS INPUTS, AT AS CLOSED_AT FROM RAW.EVENTS WHERE TYPE = 'case.closed'",
    "CREATE OR REPLACE VIEW MART.HELD_PAYMENTS AS SELECT S.TENANT, TO_DATE(S.SCREENED_AT) AS DAY, P.RAIL, "
    "P.CURRENCY, P.AMOUNT_EUR, D.OUTCOME, DATEDIFF('minute', S.SCREENED_AT, D.CLOSED_AT) AS MINUTES "
    "FROM CURATED.SCREENINGS S JOIN CURATED.PAYMENTS P ON P.PAYMENT_ID = S.PAYMENT_ID "
    "LEFT JOIN CURATED.DECISIONS D ON D.PAYMENT_ID = S.PAYMENT_ID WHERE S.RESULT = 'HELD'",
)
_REPORT = """
SELECT DAY, RAIL, CURRENCY, COUNT(*) AS HELD, COUNT_IF(OUTCOME = 'RELEASED') AS RELEASED,
    COUNT_IF(OUTCOME = 'REJECTED') AS REJECTED, COUNT_IF(OUTCOME = 'EXPIRED') AS EXPIRED,
    COUNT_IF(OUTCOME = 'REFUSED') AS REFUSED, COUNT_IF(OUTCOME IS NULL) AS STILL_OPEN,
    SUM(AMOUNT_EUR) AS AMOUNT_EUR, MEDIAN(MINUTES) AS MEDIAN_MINUTES
FROM MART.HELD_PAYMENTS WHERE TENANT = %s AND DAY BETWEEN %s AND %s
GROUP BY DAY, RAIL, CURRENCY ORDER BY DAY, RAIL, CURRENCY
"""


class NotSetUpError(RuntimeError):
    pass


class Warehouse:
    """One connection, used by one thread at a time, and opened again after an error."""

    def __init__(self, settings: Mapping[str, str]) -> None:
        self.settings = settings
        self.lock = threading.Lock()
        self.connection: Any = None

    def _connect(self) -> Any:
        if "account" not in self.settings:
            raise NotSetUpError("The analytics store is not set up")
        options: dict[str, Any] = {
            "login_timeout": 10,
            "network_timeout": 20,
            "session_parameters": {"QUERY_TAG": "treasury-sentinel"},
            **self.settings,
        }
        connection = snowflake.connector.connect(**options)
        cursor = connection.cursor()
        for statement in _TABLES:
            cursor.execute(statement)
        return connection

    def _run(self, statement: str, values: Sequence[Any] = ()) -> list[tuple]:
        with self.lock:
            try:
                self.connection = self.connection or self._connect()
                cursor = self.connection.cursor()
                cursor.execute(statement, tuple(values))
                return cursor.fetchall()
            except NotSetUpError:
                raise
            except Exception:
                self.connection = None  # the next call opens a new one
                raise

    def load(self, events: list[dict[str, Any]]) -> None:
        """Adds events; one that is already there, by its id, is left out."""
        known: dict[str, dict] = {event["eventId"]: event for event in events}
        rows = [(e["eventId"], e["type"], e["tenant"], e["at"], json.dumps(e["data"])) for e in known.values()]
        for start in range(0, len(rows), BATCH):
            part = rows[start : start + BATCH]
            self._run(
                "MERGE INTO RAW.EVENTS T USING (SELECT COLUMN1 AS EVENT_ID, COLUMN2 AS TYPE, COLUMN3 AS TENANT, "
                "COLUMN4::TIMESTAMP_TZ AS AT, PARSE_JSON(COLUMN5) AS DATA FROM VALUES "
                + ",".join(["(%s, %s, %s, %s, %s)"] * len(part))
                + ") S ON T.EVENT_ID = S.EVENT_ID WHEN NOT MATCHED THEN INSERT (EVENT_ID, TYPE, TENANT, AT, DATA) "
                "VALUES (S.EVENT_ID, S.TYPE, S.TENANT, S.AT, S.DATA)",
                [value for row in part for value in row],
            )

    def held_payments(self, tenant: str, first: date, last: date) -> list[dict[str, Any]]:
        names = ("day", "rail", "currency", "held", "released", "rejected", "expired", "refused")
        names += ("stillOpen", "amountEur", "medianMinutesToDecide")
        rows = self._run(_REPORT, [tenant, first.isoformat(), last.isoformat()])
        return [dict(zip(names, (_plain(value) for value in row), strict=True)) for row in rows]

    def screenings(self, model_version: str, days: int, limit: int = 20_000) -> list[dict[str, Any]]:
        """What the model saw lately, for the drift check. All companies together, with no names."""
        rows = self._run(
            "SELECT SCORE, INPUTS, REASONS FROM CURATED.SCREENINGS WHERE (MODEL_VERSION = %s OR MODEL_VERSION "
            "IS NULL) AND SCREENED_AT > DATEADD('day', %s, CURRENT_TIMESTAMP()) ORDER BY SCREENED_AT DESC LIMIT %s",
            [model_version, -days, limit],
        )
        return [
            {"score": score, "inputs": json.loads(inputs), "reasons": json.loads(reasons)}
            for score, inputs, reasons in rows
        ]

    def decided(self, limit: int = 50_000) -> list[tuple[dict[str, float], int]]:
        """Inputs of payments that two people decided about, with 1 where they rejected it."""
        rows = self._run(
            "SELECT INPUTS, OUTCOME, REASONS FROM CURATED.DECISIONS WHERE BY_PEOPLE "
            "AND OUTCOME IN ('RELEASED', 'REJECTED') ORDER BY CLOSED_AT DESC LIMIT %s",
            [limit],
        )
        return [
            (values, int(outcome == "REJECTED"))
            for text, outcome, reasons in rows
            if (values := json.loads(text)) and knows_history(json.loads(reasons or "[]"))
        ]


def _plain(value: Any) -> Any:
    return value.isoformat() if isinstance(value, date) else value
