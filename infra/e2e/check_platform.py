#!/usr/bin/env python3
# Author: Animesh Kumar Dubey
"""End-to-end check of the running platform, from the browser's address to the payment rail and back.

Start it first with the test ports: docker compose -f docker-compose.yml -f docker-compose.test.yml
up -d --build --wait. The check signs in like the console, sends payments, takes them through two
people, looks at liquidity, scenarios, models, reports and the audit trail, and then looks for the
same requests in the traces, metrics and logs. It can be repeated on the same platform.
"""

from __future__ import annotations

import csv
import io
import json
import secrets
import time
import urllib.parse
from concurrent.futures import ThreadPoolExecutor

from platform_client import (
    KEYCLOAK,
    ROOT,
    Person,
    call,
    check,
    claims,
    compose,
    decide,
    held_case,
    metric,
    rail,
    sign_in,
    sql,
    stamp,
    wait_for,
)

RUN = secrets.token_hex(4)
ravi, mona, sana, theo, iris = (Person(n) for n in ("ravi", "mona", "sana", "theo", "iris"))
bruno, bela = Person("bruno"), Person("bela")
aurora, borealis = Person("aurora-payments"), Person("borealis-payments")


def the_front_door() -> None:
    page = call("GET", "/")
    check(page.status == 200 and '<div id="root">' in page.text, "the gateway serves the console")
    policy = page.headers.get("content-security-policy", "")
    check(KEYCLOAK in policy and "default-src 'self'" in policy, "with a content security policy")
    check(f'oidcUrl: "{KEYCLOAK}"' in call("GET", "/config.js").text, "and the address of the sign-in service")
    check(call("GET", "/api/v1/cases").status == 401, "the API asks for a sign-in")
    check(call("GET", "/api/v1/cases", ravi.token[:-8] + "AAAAAAAA").status == 401, "and refuses a forged token")
    check(call("GET", "/actuator/health").text == page.text, "health is not on the public address")
    direct = call("POST", "http://localhost:8001/v1/scores", ravi.token, {"payments": [], "perEur": {}})
    check(direct.status == 401, "the risk service takes no token of a person")


def signing_in() -> None:
    for person, tenant, role in ((ravi, "aurora", "risk-officer"), (bela, "borealis", "senior-approver")):
        told = claims(person.token)
        right = told["tenant"] == tenant and role in told["realm_access"]["roles"]
        check(right and "treasury-api" in told["aud"], f"{person.name} signed in for {tenant} as {role}")
    check(ravi.pay(f"e2e-{RUN}-person", 5).status == 403, "a person cannot send payment events")
    check(aurora.get("/cases").status == 403, "and a payment system cannot read cases")
    check(ravi.get("/audit").status == 403, "only an auditor reads the audit trail")


def events_count_once() -> None:
    key = f"e2e-{RUN}-many"
    with ThreadPoolExecutor(50) as pool:
        body = {"beneficiary": "DEMOTR000000000042", "requestedAt": stamp()}
        answers = list(pool.map(lambda _: aurora.pay(key, 850_000, **body), range(50)))
    ids = {answer["id"] for answer in answers}
    check({a.status for a in answers} == {202} and len(ids) == 1, "the same event 50 times at once is one payment")
    check(sum(not a["repeated"] for a in answers) == 1, "and only one answer calls it new")
    changed = aurora.pay(key, 1, "DEMOTR000000000042", requestedAt=body["requestedAt"])
    check(changed.status in (409, 422), f"the same key with another amount is refused ({changed.status})")
    check(aurora.pay("x", 1).status == 422, "a key that is too short is refused")
    check(aurora.pay(f"e2e-{RUN}-bad", -1).status == 400, "and so is a negative amount")
    case = ids.pop()
    wait_for(lambda: ravi.get(f"/cases/{case}").status == 200, "it became one case", 30)
    check(bruno.get(f"/cases/{case}").status == 404, "which the other company cannot see")
    decide(case, ravi, mona, "REJECT")
    wait_for(lambda: ravi.get(f"/cases/{case}")["status"] == "CLOSED", "two people rejected it", 30)
    count = sql(f"SELECT count(*) FROM rail_command WHERE case_id = '{case}'")
    check(count == "1", "and the rail got one command")


def an_ordinary_payment_passes() -> None:
    known = sql(
        "SELECT beneficiary_account FROM payment WHERE account_id = 'DEMO-AUR-operations-eur' AND status = 'PASSED' "
        "AND beneficiary_country = 'DE' GROUP BY 1 ORDER BY count(*) DESC LIMIT 1"
    )
    key = f"e2e-{RUN}-usual"
    aurora.pay(key, 21_000, known, beneficiaryCountry="DE", rail="SWIFT")
    passed = lambda: aurora.get(f"/payment-events/{key}")["status"] == "PASSED"  # noqa: E731
    wait_for(passed, "an ordinary payment to a known supplier passes by itself", 30, 0.5)


def two_people_and_the_rail() -> None:
    # The first forecast comes a minute after the start, and the advice says so when there is none.
    wait_for(lambda: ravi.get("/liquidity").body.get("days"), "the first forecast is there", 150)
    case = held_case(aurora, ravi, f"e2e-{RUN}-large", 1_400_000)
    seen = ravi.get(f"/cases/{case}").body
    check(seen["needsSenior"] and seen["score"] >= 0.7 and seen["reasons"], "with a score and reasons")
    check(seen["beneficiary"].startswith("••••"), "and without the whole account number")
    advice = wait_for(lambda: ravi.get(f"/cases/{case}")["recommendation"], "the investigation gave advice", 30)
    check(advice["nextSteps"] and advice["documents"] and advice["checks"], "with next steps, policies and checks")
    check(advice["liquidity"] is not None, "and what a release would do to the liquidity")
    early = {"action": "RELEASE", "rationale": "Checked with the supplier by telephone"}
    check(mona.post(f"/cases/{case}/proposals", early).status == 403, "an approver cannot propose")
    proposal = ravi.post(f"/cases/{case}/proposals", early)
    check(proposal.status == 201, "ravi proposed to release it")
    answer = {"proposalId": proposal["id"], "answer": "CONFIRM", "note": None}
    check(ravi.post(f"/cases/{case}/confirmations", answer).status == 403, "ravi cannot confirm it")
    small = mona.post(f"/cases/{case}/confirmations", answer)
    check(small.status == 403 and "senior" in small["detail"], "mona may not, because it is large")
    check(sana.post(f"/cases/{case}/confirmations", answer).status == 200, "sana, a senior approver, confirmed it")
    done = wait_for(lambda: closed(case), "and the rail released it", 30)
    check(done["outcome"] == "RELEASED" and done["commands"][0]["reference"], "with a reference from the rail")

    before = rail()
    lost = held_case(aurora, ravi, f"e2e-{RUN}-silent")
    decide(lost, ravi, mona)
    done = wait_for(lambda: closed(lost), "a payment whose rail stayed silent was asked about, and closed", 90)
    check(done["commands"][0]["statusChecks"] >= 1 and done["outcome"] == "RELEASED", "after asking again")
    refused = held_case(aurora, ravi, f"e2e-{RUN}-refuse")
    decide(refused, ravi, mona)
    done = wait_for(lambda: closed(refused), "a payment that the rail refuses was closed", 60)
    check(done["outcome"] == "REFUSED", "as refused")
    after = rail()
    check(after["paymentsDoneTwice"] == 0 and after["done"] == before["done"] + 1, "nothing left twice")


def closed(case: str) -> dict | None:
    found = ravi.get(f"/cases/{case}").body
    return found if found["status"] == "CLOSED" else None


def money_and_scenarios() -> None:
    view = wait_for(lambda: v if (v := ravi.get("/liquidity").body).get("days") else None, "there is a forecast", 60)
    check(len(view["days"]) == 7 and len(view["currencies"]) == 3, "for seven days and three currencies")
    check(all(d["lowEur"] <= d["middleEur"] <= d["highEur"] for d in view["days"]), "with its lines in order")
    request = {
        "name": f"Check {RUN}",
        "fundings": [{"currency": "USD", "amount": 1_000_000, "day": 2}],
        "delays": [],
        "rateMoves": [{"currency": "USD", "percent": -10}],
        "releases": [],
        "outflowPercent": 20,
    }
    run = ravi.post("/scenarios", request)
    check(run.status == 201 and len(run["result"]["days"]) == 7, "a what-if run answers at once")
    check(run["result"]["revaluationEur"] < 0, "and a weaker dollar costs money")
    check(any(r["id"] == run["id"] for r in mona.get("/scenarios").body), "colleagues can see it")
    check(all(r["id"] != run["id"] for r in bruno.get("/scenarios").body), "the other company cannot")
    first = ravi.get("/overview").body
    check(first["scoringAnswers"] and first["railAnswers"] and first["payments"] > 0, "the first page has numbers")


def models_need_a_second_person() -> None:
    models = {m["name"]: m for m in ravi.get("/models")["models"]}
    check(set(models) == {"payment-risk", "liquidity"}, "both models are in use")
    serving = next(v for v in models["payment-risk"]["versions"] if v["status"] == "SERVING")
    better = serving["report"]["metrics"]["averagePrecision"] > serving["report"]["simple"]["averagePrecision"]
    check(better, "with an evaluation against a simple model")
    if "trainer" not in compose("ps", "--services", "--status", "running").split():
        print("   no trainer runs here, so no training was tried")
        return
    asked = ravi.post("/models/liquidity/training-runs")
    check(asked.status in (202, 409), "ravi asked for a training")
    newest = lambda: next(m for m in theo.get("/models")["models"] if m["name"] == "liquidity")  # noqa: E731
    ready = lambda: newest()["training"]["status"] in ("DONE", "FAILED") and newest()  # noqa: E731
    model = wait_for(ready, "the trainer finished", 300, 3)
    check(model["training"]["status"] == "DONE", f"with a new version ({model['training']['error']})")
    candidate = model["versions"][0]
    check(candidate["status"] == "CANDIDATE", "which nobody uses yet")
    path = f"/models/liquidity/versions/{candidate['version']}/decisions"
    decision = {"decision": "APPROVE", "note": "As good as the one before, checked end to end"}
    check(ravi.post(path, decision).status == 403, "ravi cannot approve it")
    if candidate["problems"]:
        check(theo.post(path, decision).status == 409, "theo cannot either, because it did not pass its evaluation")
        return
    check(theo.post(path, decision).status == 200, "theo can")
    label = f"liquidity:{candidate['version']}"
    sql("UPDATE liquidity_forecast SET made_at = made_at - interval '2 hours'")
    used = lambda: any(  # noqa: E731
        c["forecast"] and c["forecast"]["modelVersion"] == label for c in ravi.get("/liquidity")["currencies"]
    )
    wait_for(used, "and the next forecast comes from it", 60)


def records() -> None:
    entries = iris.get("/audit").body
    actions = {e["action"] for e in entries}
    check({"decision.proposed", "decision.confirmed"} <= actions, "the audit trail has the decisions")
    check(iris.get("/audit/check")["intact"], "and it fits together")
    whole = iris.get("/audit/export").text.splitlines()
    check(len(whole) >= len(entries) and json.loads(whole[0])["seq"] == 1, "it can be taken away as a file")
    file = wait_for(lambda: iris.get("/audit/archive").body, "and it is archived in locked files", 60, 2)[0]
    kept = compose("exec", "-T", "archive", "sh", "-c", f"wget -qO- {signed_out(file['objectKey'])} || echo refused")
    check("refused" in kept, "which nobody reads without a key")
    month = time.strftime("%Y-%m", time.gmtime())
    rows = wait_for(
        lambda: iris.get(f"/reports/held-payments?month={month}")["rows"], "the monthly report has rows", 60
    )
    check(sum(r["released"] for r in rows) >= 1, "with released payments in it")
    table = iris.get(f"/reports/held-payments/file?month={month}")
    header = next(csv.reader(io.StringIO(table.text)))
    check("attachment" in table.headers["content-disposition"] and header[0] == "day", "and comes as a file")


def signed_out(key: str) -> str:
    return f"http://127.0.0.1:8333/treasury-audit/{urllib.parse.quote(key)}"


def limits() -> None:
    with ThreadPoolExecutor(60) as pool:
        codes = list(pool.map(lambda _: bela.get("/scenarios").status, range(160)))
    check(429 in codes and codes.count(200) >= 40, f"one person is limited ({codes.count(429)} of 160 refused)")
    check(ravi.get("/overview").status == 200, "and others are not affected")


def seen_from_outside() -> None:
    answer = ravi.get("/cases")
    trace = answer.headers["x-trace-id"]
    names = {"treasury-gateway", "treasury-api"}

    def services() -> set[str]:
        found = call("GET", f"http://localhost:16686/api/traces/{trace}").body.get("data") or [{"processes": {}}]
        return {p["serviceName"] for p in found[0]["processes"].values()}

    wait_for(lambda: names <= services(), "one trace shows the gateway and the API", 60)
    jobs = lambda: {m["metric"]["job"] for m in metric('count by (job) ({job=~"treasury-.+"})')}  # noqa: E731
    wanted = {f"treasury-{n}" for n in ("gateway", "api", "risk", "stream", "investigations", "analytics", "monitor")}
    wait_for(lambda: wanted <= jobs(), "every service sends metrics", 90, 3)
    logs = "http://localhost:3100/loki/api/v1/query_range?limit=5&query="
    line = urllib.parse.quote('{service_name=~"treasury-.+"}')
    wait_for(lambda: call("GET", logs + line).body.get("data", {}).get("result"), "log lines are kept together", 60)
    account = urllib.parse.quote('{service_name=~"treasury-.+"} |~ "DEMO[A-Z]{2}[0-9]{8}"')
    check(not call("GET", logs + account)["data"]["result"], "and none holds an account number")
    dashboards = call("GET", "http://localhost:3001/api/search?query=Treasury").body
    check(any(d["uid"] == "treasury-sentinel" for d in dashboards), "Grafana has the dashboard")
    broken = [r["name"] for g in call("GET", "http://localhost:9090/api/v1/rules")["data"]["groups"]
              for r in g["rules"] if r["health"] == "err"]  # fmt: skip
    check(not broken, f"every alert rule works {broken or ''}")


def main() -> None:
    check(ROOT.exists() and sign_in("ravi"), "the sign-in service works")
    for part in (
        the_front_door,
        signing_in,
        events_count_once,
        an_ordinary_payment_passes,
        two_people_and_the_rail,
        money_and_scenarios,
        models_need_a_second_person,
        records,
        limits,
        seen_from_outside,
    ):
        print(f"\n== {part.__name__.replace('_', ' ')}", flush=True)
        part()
    print("\nEverything works together.")


if __name__ == "__main__":
    main()
