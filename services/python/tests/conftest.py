# Author: Animesh Kumar Dubey
"""Real servers for the tests: PostgreSQL with pgvector, Redis, Kafka (Redpanda) and a stand-in for Snowflake."""

from __future__ import annotations

import json
import socket
import subprocess
import sys
import threading
import time
from datetime import UTC, datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import jwt
import psycopg
import pytest
import redis
import snowflake.connector
from cryptography.hazmat.primitives.asymmetric import rsa
from testcontainers.core.container import DockerContainer

from app import database
from app.features import Payment
from app.registry import Registry
from app.warehouse import Warehouse


def reachable(probe, seconds: float = 60.0) -> None:
    deadline = time.monotonic() + seconds
    while True:
        try:
            probe()
            return
        except Exception:
            if time.monotonic() > deadline:
                raise
            time.sleep(0.2)


@pytest.fixture(scope="session")
def redis_url():
    with DockerContainer("redis:8-alpine").with_exposed_ports(6379) as box:
        url = f"redis://{box.get_container_host_ip()}:{box.get_exposed_port(6379)}"
        reachable(redis.Redis.from_url(url).ping)
        yield url


@pytest.fixture(scope="session")
def postgres_url():
    box = (
        DockerContainer("pgvector/pgvector:pg16")
        .with_env("POSTGRES_PASSWORD", "test-only")
        .with_command("postgres -c fsync=off")
        .with_exposed_ports(5432)
    )
    with box:
        url = f"postgresql://postgres:test-only@{box.get_container_host_ip()}:{box.get_exposed_port(5432)}/postgres"
        reachable(lambda: psycopg.connect(url, connect_timeout=2).close())
        yield url


@pytest.fixture
def database_url(postgres_url):
    """An empty database for each test."""
    name = f"test_{time.monotonic_ns()}"
    with psycopg.connect(postgres_url, autocommit=True) as db:
        db.execute(f"CREATE DATABASE {name}")
    return postgres_url.rsplit("/", 1)[0] + f"/{name}"


@pytest.fixture
def pool(database_url):
    with database.connect(database_url) as pool:
        database.prepare(pool)
        yield pool


@pytest.fixture
def registry(pool):
    return Registry(pool)


@pytest.fixture(scope="session")
def snowflake_port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        port = probe.getsockname()[1]
    server = subprocess.Popen(
        [sys.executable, "-m", "fakesnow", "-s", "-p", str(port)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
    )
    reachable(lambda: socket.create_connection(("127.0.0.1", port), 1).close())
    yield port
    server.terminate()
    server.wait(10)


@pytest.fixture
def snowflake_settings(snowflake_port):
    name = f"TEST_{time.monotonic_ns()}"
    settings = {
        "account": "local",
        "user": "test",
        "password": "test-only",
        "host": "127.0.0.1",
        "port": str(snowflake_port),
        "protocol": "http",
    }
    with snowflake.connector.connect(**settings) as setup:
        setup.cursor().execute(f"CREATE DATABASE {name}")
    return settings | {"database": name}


@pytest.fixture
def warehouse(snowflake_settings):
    return Warehouse(snowflake_settings)


class SignIn:
    """A small identity provider."""

    def __init__(self) -> None:
        self.key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        public = json.loads(jwt.algorithms.RSAAlgorithm.to_jwk(self.key.public_key())) | {"kid": "k1"}
        keys = json.dumps({"keys": [public]}).encode()

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.end_headers()
                self.wfile.write(keys)

            def log_message(self, *_):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"

    def token(self, **changes) -> str:
        claims = {
            "iss": "https://issuer",
            "aud": "risk-service",
            "exp": time.time() + 60,
            "realm_access": {"roles": ["risk-caller"]},
        }
        return jwt.encode(claims | changes, self.key, algorithm="RS256", headers={"kid": "k1"})


@pytest.fixture(scope="session")
def sign_in():
    return SignIn()


NOON = datetime(2026, 12, 9, 12, tzinfo=UTC).timestamp()  # a Wednesday


def a_payment(number: int = 1, **changes) -> Payment:
    values = {
        "id": f"p-{number}",
        "tenant": "aurora",
        "account": "acc-1",
        "beneficiary": "b-1",
        "rail": "SWIFT",
        "amount_eur": 1234.5,
        "country": "DE",
        "at": NOON,
    }
    return Payment(**values | changes)


def a_case(**changes) -> dict:
    """What the treasury API sends when it opens a case."""
    days = [
        {"day": f"2026-12-{10 + i}", "low": 4_000_000 - i * 1000, "middle": 4_000_000, "high": 4_100_000}
        for i in range(7)
    ]
    return {
        "caseId": "c-1",
        "number": "PAY-20001",
        "accountId": "acc-1",
        "beneficiaryKey": "b-1",
        "rail": "SEPA_INSTANT",
        "amount": 50_000,
        "currency": "EUR",
        "amountEur": 50_000,
        "beneficiaryCountry": "TR",
        "purpose": "Invoice",
        "requestedAt": (datetime.now(UTC) - timedelta(minutes=5)).isoformat(),
        "score": 0.97,
        "modelVersion": "payment-risk:1",
        "reasons": [
            {"code": "NEW_BENEFICIARY", "text": "This account never paid this beneficiary before", "weight": 2}
        ],
        "inputs": {"amount_z": 3.0},
        "availableEur": 4_000_000,
        "accountAvailableEur": 200_000,
        "minimumEur": 2_000_000,
        "forecasts": [{"currency": "EUR", "days": days}],
    } | changes


def event(kind: str, data: dict, number: int = 1, tenant: str = "aurora", at: str = "2026-12-09T12:00:00Z") -> dict:
    return {"eventId": f"{kind}-{number}", "type": kind, "at": at, "tenant": tenant, "data": data}
