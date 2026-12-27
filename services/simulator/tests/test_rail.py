# Author: Animesh Kumar Dubey
from __future__ import annotations

import hashlib
import hmac
import json
import runpy
import time

import pytest
from fastapi.testclient import TestClient

from app import rail

SECRET = "test-secret"


class Caller:
    def __init__(self, path):
        self.http = TestClient(rail.create_app(str(path), SECRET))

    def __call__(self, method: str, path: str, body: str = "", at: str | None = None, signature: str | None = None):
        at = at or str(int(time.time()))
        good = hmac.new(SECRET.encode(), f"{at}.{path}.{body}".encode(), hashlib.sha256).hexdigest()
        headers = {"X-Signed-At": at, "X-Signature": good if signature is None else signature}
        return self.http.request(method, path, content=body, headers=headers)

    def command(self, command_id: str, payment: str = "pay-1"):
        body = {"commandId": command_id, "tenant": "aurora", "paymentKey": payment, "action": "RELEASE"}
        return self("POST", "/commands", json.dumps(body))


@pytest.fixture
def call(tmp_path):
    return Caller(tmp_path / "rail.db")


def test_a_command_is_done_once_and_remembered(call, tmp_path):
    first = call.command("c-1").json()
    assert first["status"] == "DONE" and first["reference"] == "RAIL-C-1"
    assert call.command("c-1").json() == first == call("GET", "/commands/c-1").json()
    after_restart = Caller(tmp_path / "rail.db")
    assert after_restart("GET", "/commands/c-1").json() == first
    assert call.http.get("/test/summary").json() == {
        "commands": 1, "sentAgain": 1, "done": 1, "paymentsDoneTwice": 0,
    }  # fmt: skip
    call.command("c-2")
    assert call.http.get("/test/summary").json()["paymentsDoneTwice"] == 1
    assert call.http.get("/health").json() == {"status": "ok"}


def test_only_fresh_and_correct_signatures_count(call):
    assert call("GET", "/commands/c", signature="0" * 64).status_code == 401
    assert call("GET", "/commands/c", at="soon").status_code == 401
    assert call("GET", "/commands/c", at=str(int(time.time()) - 301)).status_code == 401
    assert call("GET", "/commands/c").status_code == 404


def test_a_voided_command_never_happens(call):
    assert call("POST", "/commands/c-9/void", "{}").json()["status"] == "VOID"
    assert call.command("c-9").json()["status"] == "VOID"
    call.command("c-1")
    assert call("POST", "/commands/c-1/void", "{}").json()["status"] == "DONE", "too late"


def test_refused_lost_and_silent_payments(call):
    assert call.command("r", "pay-refuse").status_code == 422
    assert call.command("l", "pay-lost").status_code == 503
    assert call("GET", "/commands/l").status_code == 404
    assert call("POST", "/commands/l/void", "{}").json()["status"] == "VOID"
    assert call.command("l2", "pay-lost").json()["status"] == "DONE", "only the first one is lost"
    assert call.command("s", "pay-silent").status_code == 503
    assert call("GET", "/commands/s").status_code == 503
    assert call("GET", "/commands/s").json()["status"] == "DONE"
    assert call.command("s2", "pay-silent").json()["status"] == "DONE", "only the first one is silent"


def test_starts_as_a_program(monkeypatch, tmp_path):
    started = []
    monkeypatch.setenv("RAIL_BOOK", str(tmp_path / "new" / "rail.db"))
    monkeypatch.setattr("uvicorn.run", lambda app, **options: started.append(options["port"]))
    runpy.run_path(rail.__file__, run_name="__main__")
    assert started == [8091]
