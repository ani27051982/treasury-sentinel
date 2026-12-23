# Author: Animesh Kumar Dubey
"""What the end-to-end check, the load test and the failure tests share: signing in the way the
console does, calling the API through the gateway, and looking at the platform from the outside.

Standard library only, so it runs anywhere Python 3 does.
"""

from __future__ import annotations

import base64
import hashlib
import html
import http.cookiejar
import json
import re
import secrets
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
REALM_FILE = ROOT / "infra/keycloak/treasury-realm.json"
CONSOLE = "http://localhost:3000"
KEYCLOAK = "http://localhost:8083"
REDIRECT_URI = f"{CONSOLE}/"
CLIENT_ID = "treasury-console"


class _StopAtConsole(urllib.request.HTTPRedirectHandler):
    """Follow Keycloak's own redirects, but stop at the console redirect that carries the code."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if newurl.startswith(REDIRECT_URI):
            raise _CodeRedirect(newurl)
        return super().redirect_request(req, fp, code, msg, headers, newurl)


class _CodeRedirect(Exception):
    def __init__(self, location: str) -> None:
        super().__init__(location)
        self.location = location


class _BrowserCookiePolicy(http.cookiejar.DefaultCookiePolicy):
    """Browsers treat http://localhost as a secure context and send Secure cookies there."""

    def return_ok_secure(self, cookie, request):
        return urllib.parse.urlparse(request.get_full_url()).hostname == "localhost"


def realm_password(username: str) -> str:
    realm = json.loads(REALM_FILE.read_text(encoding="utf-8"))
    user = next(item for item in realm["users"] if item["username"] == username)
    return user["credentials"][0]["value"]


def sign_in(username: str, password: str | None = None) -> str:
    """The access token of a user of the local realm."""
    return browser_sign_in(username, password)["access_token"]


def browser_sign_in(username: str, password: str | None = None) -> dict:
    """Authorization Code flow with PKCE, like the browser. Returns all tokens."""
    verifier = secrets.token_urlsafe(48)
    digest = hashlib.sha256(verifier.encode()).digest()
    state = secrets.token_urlsafe(16)
    base = f"{KEYCLOAK}/realms/treasury/protocol/openid-connect"
    cookies = http.cookiejar.CookieJar(_BrowserCookiePolicy())
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies), _StopAtConsole())
    query = {
        "client_id": CLIENT_ID,
        "redirect_uri": REDIRECT_URI,
        "response_type": "code",
        "scope": "openid",
        "state": state,
        "code_challenge": base64.urlsafe_b64encode(digest).rstrip(b"=").decode(),
        "code_challenge_method": "S256",
    }
    page = opener.open(f"{base}/auth?{urllib.parse.urlencode(query)}", timeout=30).read().decode()
    match = re.search(r'<form[^>]*id="kc-form-login"[^>]*action="([^"]+)"', page)
    if not match:
        raise SystemExit("Keycloak did not show its login form")
    form = {
        "username": username,
        "password": password or realm_password(username),
        "credentialId": "",
    }
    try:
        action = html.unescape(match.group(1))
        opener.open(action, data=urllib.parse.urlencode(form).encode(), timeout=30)
        raise SystemExit(f"Sign-in as {username} did not redirect back to the console")
    except _CodeRedirect as redirect:
        params = urllib.parse.parse_qs(urllib.parse.urlparse(redirect.location).query)
    if params.get("state") != [state] or "code" not in params:
        raise SystemExit("The console redirect had no code or a wrong state")
    exchange = {
        "grant_type": "authorization_code",
        "client_id": CLIENT_ID,
        "code": params["code"][0],
        "redirect_uri": REDIRECT_URI,
        "code_verifier": verifier,
    }
    body = urllib.parse.urlencode(exchange).encode()
    with urllib.request.urlopen(f"{base}/token", data=body, timeout=30) as response:
        return json.loads(response.read())


def claims(token: str) -> dict:
    payload = token.split(".")[1]
    return json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))


class Answer:
    """Status, headers with lower-case names, and the body: JSON when it is JSON, or text."""

    def __init__(self, status: int, headers: Any, raw: bytes) -> None:
        self.status = status
        self.headers = {name.lower(): value for name, value in headers.items()}
        self.text = raw.decode("utf-8", "replace")
        try:
            self.body = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            self.body = {}

    def __getitem__(self, name: str) -> Any:
        return self.body[name]


def call(
    method: str,
    url: str,
    token: str | None = None,
    body: Any = None,
    headers: dict | None = None,
    timeout: float = 30,
) -> Answer:
    """Call any address. A path alone goes to the gateway."""
    url = f"{CONSOLE}{url}" if url.startswith("/") else url
    request = urllib.request.Request(url, method=method, headers=dict(headers or {}))
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    if body is not None:
        request.data = json.dumps(body).encode()
        request.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return Answer(response.status, response.headers, response.read())
    except urllib.error.HTTPError as error:
        return Answer(error.code, error.headers, error.read())
    except (urllib.error.URLError, TimeoutError, ConnectionError) as error:
        return Answer(0, {}, str(error).encode())


def machine_sign_in(client: str) -> str:
    """The access token of a system that signs in as itself (client credentials)."""
    realm = json.loads(REALM_FILE.read_text(encoding="utf-8"))
    secret = next(item["secret"] for item in realm["clients"] if item["clientId"] == client)
    form = {"grant_type": "client_credentials", "client_id": client, "client_secret": secret}
    url = f"{KEYCLOAK}/realms/treasury/protocol/openid-connect/token"
    body = urllib.parse.urlencode(form).encode()
    with urllib.request.urlopen(url, data=body, timeout=30) as response:
        return json.loads(response.read())["access_token"]


class Person:
    """Somebody (or some system) who calls the API and signs in again when the token gets old."""

    def __init__(self, name: str) -> None:
        self.name, self.since, self._token = name, 0.0, ""

    @property
    def token(self) -> str:
        if time.time() - self.since > 200:  # Tokens live for five minutes.
            machine = self.name.endswith("-payments")
            self._token = machine_sign_in(self.name) if machine else sign_in(self.name)
            self.since = time.time()
        return self._token

    def get(self, path: str, **more: Any) -> Answer:
        return call("GET", f"/api/v1{path}", self.token, **more)

    def post(self, path: str, body: Any = None, **more: Any) -> Answer:
        return call("POST", f"/api/v1{path}", self.token, body, **more)

    def pay(self, key: str, eur: float, beneficiary: str | None = None, **more: Any) -> Answer:
        """A payment event. A large one to a new account abroad is held, an ordinary one passes."""
        body = {
            "accountId": f"DEMO-{self.name[:3].upper()}-operations-eur",
            "rail": "SEPA_INSTANT",
            "amount": eur,
            "currency": "EUR",
            "beneficiaryAccount": beneficiary or f"DEMOTR{secrets.randbelow(10**12):012d}",
            "beneficiaryCountry": "TR",
            "purpose": "Invoice 7",
            "requestedAt": stamp(),
        } | more
        return self.post("/payment-events", body, headers={"Idempotency-Key": key})


def stamp() -> str:
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def held_case(source: Person, officer: Person, key: str, eur: float = 900_000, quiet: bool = False) -> str:
    """Sends a payment that has to be held, and waits until its case is there."""
    taken = source.pay(key, eur)
    check(taken.status == 202, f"a payment was taken ({taken.status})", quiet=True)
    found = lambda: officer.get(f"/cases/{taken['id']}").status == 200  # noqa: E731
    wait_for(found, f"{key} was held for people", 30, 0.5, quiet)
    return taken["id"]


def decide(case: str, maker: Person, checker: Person, action: str = "RELEASE") -> None:
    reason = {"action": action, "rationale": "Checked with the supplier by telephone"}
    proposal = maker.post(f"/cases/{case}/proposals", reason)
    check(proposal.status == 201, f"{maker.name} proposed it ({proposal.status})", quiet=True)
    answer = {"proposalId": proposal["id"], "answer": "CONFIRM", "note": "I called them too"}
    done = checker.post(f"/cases/{case}/confirmations", answer)
    check(done.status == 200, f"{checker.name} confirmed it ({done.status})", quiet=True)


def compose(*command: str, stdin: str | None = None) -> str:
    """Run something inside one of the containers of this project."""
    done = subprocess.run(["docker", "compose", *command], cwd=ROOT, input=stdin, capture_output=True, text=True)
    if done.returncode:
        raise SystemExit(f"docker compose {' '.join(command)} failed: {done.stderr[-500:]}")
    return done.stdout.strip()


def sql(query: str) -> str:
    client = ["postgres", "psql", "-U", "treasury", "-d", "treasury", "-Atc"]
    return compose("exec", "-T", *client, query)


def rail() -> dict:
    """What the made-up payment rail counted."""
    return call("GET", "http://localhost:8091/test/summary").body


def metric(expression: str) -> list[dict]:
    """What Prometheus answers to an expression."""
    query = urllib.parse.urlencode({"query": expression})
    answer = call("GET", f"http://localhost:9090/api/v1/query?{query}")
    return answer["data"]["result"] if answer.status == 200 else []


def check(condition: Any, message: str, quiet: bool = False) -> None:
    if not condition:
        print(f"FAILED: {message}", flush=True)
        sys.exit(1)
    if not quiet:
        print(f"ok: {message}", flush=True)


def wait_for(
    look: Callable[[], Any], message: str, seconds: float = 90, every: float = 1.0, quiet: bool = False
) -> Any:
    """Ask again until there is a result, and stop everything when there is none in time."""
    until = time.monotonic() + seconds
    while not (found := look()):
        if time.monotonic() > until:
            check(False, f"{message} (waited {seconds:.0f} s)")
        time.sleep(every)
    check(True, message, quiet)
    return found
