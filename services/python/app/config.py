# Author: Animesh Kumar Dubey
"""Settings from the environment. The defaults fit the local platform."""

from __future__ import annotations

import os
from collections.abc import Mapping
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    database_url: str
    redis_url: str
    jwks_url: str
    issuer: str
    audience: str
    vector_store: str
    pinecone_index: str
    pinecone_api_key: str
    warehouse: Mapping[str, str]
    model_check_seconds: float
    monitor_seconds: float
    drift_limit: float
    retrain_every_days: float

    @classmethod
    def read(cls, env: Mapping[str, str] | None = None) -> Settings:
        env = os.environ if env is None else env
        warehouse = {
            key.removeprefix("SNOWFLAKE_").lower(): value
            for key, value in env.items()
            if key.startswith("SNOWFLAKE_") and value
        }
        return cls(
            database_url=env.get("DATABASE_URL", "postgresql://treasury:treasury-local-only@localhost:5436/treasury"),
            redis_url=env.get("REDIS_URL", "redis://localhost:6382"),
            jwks_url=env.get("OIDC_JWK_SET_URI", ""),
            issuer=env.get("OIDC_ISSUER_URI", ""),
            audience=env.get("OIDC_AUDIENCE", "") or "risk-service",
            vector_store=env.get("VECTOR_STORE", "") or "pgvector",
            pinecone_index=env.get("PINECONE_INDEX", ""),
            pinecone_api_key=env.get("PINECONE_API_KEY", ""),
            warehouse=warehouse,
            model_check_seconds=float(env.get("MODEL_CHECK_SECONDS", "15")),
            monitor_seconds=float(env.get("MONITOR_SECONDS", "3600")),
            drift_limit=float(env.get("DRIFT_LIMIT", "0.25")),
            retrain_every_days=float(env.get("RETRAIN_EVERY_DAYS", "30")),
        )
