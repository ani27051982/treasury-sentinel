# Author: Animesh Kumar Dubey
"""Model versions and their approval.

A trained version is a candidate. It serves only after a person approved it who did not ask for its
training, and only when its evaluation found no problem. A retired version can be approved again,
which is how a bad one is taken back.
"""

from __future__ import annotations

import hashlib
from typing import Any

from psycopg.errors import UniqueViolation
from psycopg.types.json import Jsonb
from psycopg_pool import ConnectionPool

from app.network import Network

MODELS = ("payment-risk", "liquidity")
_VIEW = "name, version, status, sha256, report, problems, requested_name, created_at, decided_name, decided_at, note"


class NotFoundError(LookupError):
    pass


class RefusedError(RuntimeError):
    """The request is understood and may not be done now."""


def _newest(versions: list[dict], limit: int = 10) -> list[dict]:
    """The last ones, and always the one that serves, however old it is."""
    return [row for i, row in enumerate(versions) if i < limit or row["status"] == "SERVING"]


class Registry:
    def __init__(self, pool: ConnectionPool) -> None:
        self.pool = pool

    def add(self, name: str, network: Network, report: dict[str, Any], by: str, by_name: str) -> int:
        content = network.to_bytes()
        problems = report["problems"]
        with self.pool.connection() as db:
            db.execute("SELECT pg_advisory_xact_lock(hashtext(%s))", [f"model:{name}"])
            return db.execute(
                "INSERT INTO intelligence.model_version (name, version, status, artifact, sha256, "
                "report, problems, requested_by, requested_name) SELECT %s, coalesce(max(version), 0) + 1, "
                "'CANDIDATE', %s, %s, %s, %s, %s, %s FROM intelligence.model_version WHERE name = %s "
                "RETURNING version",
                [name, content, hashlib.sha256(content).hexdigest(), Jsonb(report), Jsonb(problems)]
                + [by, by_name, name],
            ).fetchone()["version"]

    def ship(self, name: str, content: bytes, report: dict[str, Any]) -> bool:
        """Registers the version that came with this release, when there is none at all."""
        with self.pool.connection() as db:
            return (
                db.execute(
                    "INSERT INTO intelligence.model_version (name, version, status, artifact, sha256, "
                    "report, problems, requested_by, requested_name, decided_by, decided_name, "
                    "decided_at, note) SELECT %s, 1, 'SERVING', %s, %s, %s, '[]', 'build', 'Build', "
                    "'release', 'Release', now(), 'Came with the release and its review' WHERE NOT EXISTS "
                    "(SELECT 1 FROM intelligence.model_version WHERE name = %s) ON CONFLICT DO NOTHING",
                    [name, content, hashlib.sha256(content).hexdigest(), Jsonb(report), name],
                ).rowcount
                == 1
            )

    def serving(self, name: str) -> tuple[int, Network, dict[str, Any]]:
        with self.pool.connection() as db:
            row = db.execute(
                "SELECT version, artifact, sha256, report FROM intelligence.model_version "
                "WHERE name = %s AND status = 'SERVING'",
                [name],
            ).fetchone()
        if row is None:
            raise NotFoundError(f"No version of {name} serves")
        if hashlib.sha256(row["artifact"]).hexdigest() != row["sha256"]:
            raise RefusedError(f"The file of {name}:{row['version']} was changed after its registration")
        return row["version"], Network.from_bytes(row["artifact"]), row["report"]

    def serving_versions(self) -> dict[str, int]:
        with self.pool.connection() as db:
            rows = db.execute(
                "SELECT name, version FROM intelligence.model_version WHERE status = 'SERVING'"
            ).fetchall()
        return {row["name"]: row["version"] for row in rows}

    def decide(self, name: str, version: int, approve: bool, by: str, by_name: str, note: str) -> dict:
        with self.pool.connection() as db:
            db.execute("SELECT pg_advisory_xact_lock(hashtext(%s))", [f"model:{name}"])
            row = db.execute(
                "SELECT status, problems, requested_by FROM intelligence.model_version "
                "WHERE name = %s AND version = %s",
                [name, version],
            ).fetchone()
            if row is None:
                raise NotFoundError("There is no such model version")
            if row["requested_by"] == by:
                raise RefusedError("Another person has to decide: you asked for this version yourself")
            if row["status"] != "CANDIDATE" and not (row["status"] == "RETIRED" and approve):
                raise RefusedError("This version is already decided")
            if approve and row["problems"]:
                raise RefusedError(f"This version did not pass its evaluation: {row['problems'][0]}")
            if approve:
                db.execute(
                    "UPDATE intelligence.model_version SET status = 'RETIRED' WHERE name = %s AND status = 'SERVING'",
                    [name],
                )
            return db.execute(
                "UPDATE intelligence.model_version SET status = %s, decided_by = %s, decided_name = %s, "
                f"decided_at = now(), note = %s WHERE name = %s AND version = %s RETURNING {_VIEW}",
                ["SERVING" if approve else "REJECTED", by, by_name, note, name, version],
            ).fetchone()

    def overview(self) -> list[dict]:
        with self.pool.connection() as db:
            versions = db.execute(
                f"SELECT {_VIEW} FROM intelligence.model_version ORDER BY name, version DESC"
            ).fetchall()
            runs = db.execute(
                "SELECT DISTINCT ON (model) model, id, reason, status, requested_name, created_at, "
                "finished_at, version, error FROM intelligence.training_run ORDER BY model, id DESC"
            ).fetchall()
            health = db.execute(
                "SELECT DISTINCT ON (model) model, at, version, status, detail "
                "FROM intelligence.model_health ORDER BY model, at DESC"
            ).fetchall()
        for row in versions:
            row["report"].pop("reference", None)  # only the monitoring needs it
        return [
            {
                "name": name,
                "versions": _newest([row for row in versions if row["name"] == name]),
                "training": next((run for run in runs if run["model"] == name), None),
                "health": next((row for row in health if row["model"] == name), None),
            }
            for name in MODELS
        ]

    def request_training(self, name: str, reason: str, by: str, by_name: str) -> dict:
        if name not in MODELS:
            raise NotFoundError("There is no such model")
        try:
            with self.pool.connection() as db:
                return db.execute(
                    "INSERT INTO intelligence.training_run (model, reason, requested_by, requested_name) "
                    "VALUES (%s, %s, %s, %s) RETURNING id, model, reason, status, created_at",
                    [name, reason, by, by_name],
                ).fetchone()
        except UniqueViolation as error:
            raise RefusedError("A training for this model is already waiting or running") from error

    def next_training(self) -> dict | None:
        """Takes the oldest waiting run, or one whose trainer has stopped halfway."""
        with self.pool.connection() as db:
            return db.execute(
                "UPDATE intelligence.training_run SET status = 'RUNNING', started_at = now() WHERE id = ("
                "SELECT id FROM intelligence.training_run WHERE status = 'WAITING' "
                "OR status = 'RUNNING' AND started_at < now() - interval '1 hour' "
                "ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *"
            ).fetchone()

    def finish_training(self, run: int, version: int | None, error: str | None) -> None:
        with self.pool.connection() as db:
            db.execute(
                "UPDATE intelligence.training_run SET status = %s, finished_at = now(), version = %s, "
                "error = %s WHERE id = %s",
                ["FAILED" if error else "DONE", version, error, run],
            )

    def last_trained(self, name: str) -> float:
        """Days since the newest version of a model was made."""
        with self.pool.connection() as db:
            return db.execute(
                "SELECT coalesce(extract(epoch FROM now() - max(created_at)) / 86400, 1e9)::float AS days "
                "FROM intelligence.model_version WHERE name = %s",
                [name],
            ).fetchone()["days"]

    def waits_for_approval(self, name: str) -> bool:
        """Whether a version newer than the one that serves has not been decided yet."""
        with self.pool.connection() as db:
            return db.execute(
                "SELECT EXISTS (SELECT 1 FROM intelligence.model_version WHERE name = %(name)s "
                "AND status = 'CANDIDATE' AND version > (SELECT coalesce(max(version), 0) "
                "FROM intelligence.model_version WHERE name = %(name)s AND status = 'SERVING')) AS waits",
                {"name": name},
            ).fetchone()["waits"]

    def add_health(self, model: str, version: int, status: str, detail: dict) -> None:
        with self.pool.connection() as db:
            db.execute(
                "INSERT INTO intelligence.model_health (model, version, status, detail) VALUES (%s, %s, %s, %s)",
                [model, version, status, Jsonb(detail)],
            )
            db.execute("DELETE FROM intelligence.model_health WHERE at < now() - interval '90 days'")
