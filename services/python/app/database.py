# Author: Animesh Kumar Dubey
"""The part of PostgreSQL that belongs to this service: its models and what it knows."""

from __future__ import annotations

from psycopg.rows import dict_row
from psycopg_pool import ConnectionPool

SCHEMA = """
SELECT pg_advisory_xact_lock(727001);
CREATE SCHEMA IF NOT EXISTS intelligence;
CREATE TABLE IF NOT EXISTS intelligence.model_version (
    name            text        NOT NULL,
    version         integer     NOT NULL,
    status          text        NOT NULL CHECK (status IN ('CANDIDATE', 'SERVING', 'REJECTED', 'RETIRED')),
    artifact        bytea       NOT NULL,
    sha256          text        NOT NULL,
    report          jsonb       NOT NULL,
    problems        jsonb       NOT NULL,
    requested_by    text        NOT NULL,
    requested_name  text        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    decided_by      text,
    decided_name    text,
    decided_at      timestamptz,
    note            text,
    PRIMARY KEY (name, version),
    -- The rule of two people holds in the database too.
    CHECK (decided_by IS NULL OR decided_by <> requested_by)
);
CREATE UNIQUE INDEX IF NOT EXISTS one_serving_version
    ON intelligence.model_version (name) WHERE status = 'SERVING';
CREATE TABLE IF NOT EXISTS intelligence.training_run (
    id             bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    model          text        NOT NULL,
    reason         text        NOT NULL,
    status         text        NOT NULL DEFAULT 'WAITING',
    requested_by   text        NOT NULL,
    requested_name text        NOT NULL,
    created_at     timestamptz NOT NULL DEFAULT now(),
    started_at     timestamptz,
    finished_at    timestamptz,
    version        integer,
    error          text
);
CREATE UNIQUE INDEX IF NOT EXISTS one_open_training
    ON intelligence.training_run (model) WHERE status IN ('WAITING', 'RUNNING');
CREATE TABLE IF NOT EXISTS intelligence.model_health (
    model   text        NOT NULL,
    at      timestamptz NOT NULL DEFAULT now(),
    version integer     NOT NULL,
    status  text        NOT NULL,
    detail  jsonb       NOT NULL,
    PRIMARY KEY (model, at)
);
CREATE TABLE IF NOT EXISTS intelligence.opened_case (
    id     text PRIMARY KEY,
    tenant text        NOT NULL,
    body   jsonb       NOT NULL,
    at     timestamptz NOT NULL DEFAULT now()
);
CREATE EXTENSION IF NOT EXISTS vector;
CREATE TABLE IF NOT EXISTS intelligence.knowledge (
    id        text PRIMARY KEY,
    tenant    text NOT NULL,
    kind      text NOT NULL,
    title     text NOT NULL,
    body      text NOT NULL,
    outcome   text,
    embedding vector(384) NOT NULL
);
CREATE INDEX IF NOT EXISTS knowledge_by_tenant ON intelligence.knowledge (tenant, kind);
"""


def connect(url: str, size: int = 5) -> ConnectionPool:
    """Opens without waiting, so the service starts while the database is still coming up."""
    return ConnectionPool(
        url,
        min_size=1,
        max_size=size,
        timeout=5,
        open=True,
        kwargs={"row_factory": dict_row, "options": "-c statement_timeout=10000"},
        check=ConnectionPool.check_connection,
    )


def prepare(pool: ConnectionPool) -> None:
    with pool.connection() as db:
        db.execute(SCHEMA)
