# Author: Animesh Kumar Dubey
"""A payment rail that holds payments and lets one go, or sends it back, on a signed command.

It remembers every command in a file, also over a restart. How it behaves can be chosen for tests with
the payment's key: "refuse" says no, "lost" loses the first command, "silent" does it without an answer.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import sqlite3
import threading
import time
from pathlib import Path

import uvicorn
from fastapi import FastAPI, HTTPException, Request

FRESH_SECONDS = 300


class Book:
    """What became of each command. One id has one result, for ever."""

    def __init__(self, path: str) -> None:
        self.lock = threading.Lock()
        self.db = sqlite3.connect(path, check_same_thread=False, isolation_level=None)
        self.db.execute("PRAGMA journal_mode = WAL")
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS command (id TEXT PRIMARY KEY, tenant TEXT, payment TEXT, action TEXT, "
            "status TEXT, silent_for INTEGER NOT NULL DEFAULT 0, received INTEGER NOT NULL DEFAULT 0)"
        )
        self.db.execute("CREATE TABLE IF NOT EXISTS lost (tenant TEXT, payment TEXT, PRIMARY KEY (tenant, payment))")

    def _one(self, statement: str, *values) -> tuple | None:
        with self.lock:
            return self.db.execute(statement, values).fetchone()

    def receive(self, command: dict, status: str, silent_for: int) -> None:
        """A command that was already done or voided keeps its first result."""
        self._one(
            "INSERT INTO command (id, tenant, payment, action, status, silent_for, received) "
            "VALUES (?, ?, ?, ?, ?, ?, 1) ON CONFLICT (id) DO UPDATE SET received = received + 1",
            command["commandId"], command["tenant"], command["paymentKey"], command["action"], status, silent_for,
        )  # fmt: skip

    def earlier(self, tenant: str, payment: str) -> int:
        """How many commands this payment had before."""
        return self._one("SELECT COUNT(*) FROM command WHERE tenant = ? AND payment = ?", tenant, payment)[0]

    def loses(self, tenant: str, payment: str) -> bool:
        """True for the first command of a payment, and only for that one."""
        added = self._one("INSERT INTO lost VALUES (?, ?) ON CONFLICT DO NOTHING RETURNING 1", tenant, payment)
        return added is not None

    def find(self, command_id: str) -> tuple[str, int] | None:
        return self._one("SELECT status, silent_for FROM command WHERE id = ?", command_id)

    def one_question_less(self, command_id: str) -> None:
        self._one("UPDATE command SET silent_for = silent_for - 1 WHERE id = ?", command_id)

    def void(self, command_id: str) -> None:
        self._one("INSERT INTO command (id, status) VALUES (?, 'VOID') ON CONFLICT DO NOTHING", command_id)

    def summary(self) -> dict:
        """For the load and failure tests: did any payment leave twice?"""
        commands, again = self._one("SELECT COUNT(*), COALESCE(SUM(received > 1), 0) FROM command")
        twice = self._one(
            "SELECT COUNT(*) FROM (SELECT 1 FROM command WHERE status = 'DONE' GROUP BY tenant, payment "
            "HAVING COUNT(*) > 1)"
        )[0]
        done = self._one("SELECT COUNT(*) FROM command WHERE status = 'DONE'")[0]
        return {"commands": commands, "sentAgain": again, "done": done, "paymentsDoneTwice": twice}


def create_app(path: str | None = None, secret: str | None = None, clock=time.time) -> FastAPI:
    book = Book(path or os.getenv("RAIL_BOOK", "/data/rail.db"))
    key = (secret or os.getenv("RAIL_SIGNING_SECRET", "local-rail-secret")).encode()
    app = FastAPI(title="Simulated payment rail", docs_url=None, redoc_url=None)

    async def signed(request: Request) -> bytes:
        """The signature covers time, path and body."""
        body = await request.body()
        at = request.headers.get("X-Signed-At", "")
        if not at.isdigit() or abs(clock() - int(at)) > FRESH_SECONDS:
            raise HTTPException(401, "The request is not signed, or too old")
        expected = hmac.new(key, f"{at}.{request.url.path}.".encode() + body, hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, request.headers.get("X-Signature", "")):
            raise HTTPException(401, "The signature is not valid")
        return body

    def answer(command_id: str) -> dict:
        found = book.find(command_id)
        if found is None:
            raise HTTPException(404, "This command never arrived")
        status, silent_for = found
        if silent_for > 0:
            book.one_question_less(command_id)
            raise HTTPException(503, "Try again later")
        return {"status": status, "reference": f"RAIL-{command_id[:8].upper()}", "detail": None}

    @app.post("/commands")
    async def command(request: Request) -> dict:
        body = json.loads(await signed(request))
        payment, first = body["paymentKey"], book.earlier(body["tenant"], body["paymentKey"]) == 0
        if "refuse" in payment:
            raise HTTPException(422, "The payment was already called back by the sender")
        if "lost" in payment and book.loses(body["tenant"], payment):
            raise HTTPException(503, "Try again later")
        silent = first and "silent" in payment
        book.receive(body, "DONE", 2 if silent else 0)
        return answer(body["commandId"])

    @app.get("/commands/{command_id}")
    async def state(command_id: str, request: Request) -> dict:
        await signed(request)
        return answer(command_id)

    @app.post("/commands/{command_id}/void")
    async def void(command_id: str, request: Request) -> dict:
        await signed(request)
        book.void(command_id)
        return answer(command_id)

    @app.get("/health")
    def health() -> dict:
        return {"status": "ok"}

    @app.get("/test/summary")
    def summary() -> dict:
        return book.summary()

    return app


def main() -> None:
    Path(os.getenv("RAIL_BOOK", "/data/rail.db")).parent.mkdir(parents=True, exist_ok=True)
    uvicorn.run(create_app(), host="0.0.0.0", port=int(os.getenv("PORT", "8091")), access_log=False)


if __name__ == "__main__":
    main()
