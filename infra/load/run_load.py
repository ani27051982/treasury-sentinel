#!/usr/bin/env python3
# Author: Animesh Kumar Dubey
"""Load test on the running platform: payment events and people together, then many decisions at once.

Start the platform with the test ports and LIMIT_EVENTS_RATE=400 LIMIT_EVENTS_BURST=800, because the
peak is more than one company may send. Afterwards the database must show that every event became one
payment, that each was screened, and that the rail did nothing twice. WARMUP, NORMAL and PEAK set the
length of the three stages.
"""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "e2e"))
from platform_client import (
    Person,
    browser_sign_in,
    check,
    decide,
    held_case,
    metric,
    rail,
    sql,
    wait_for,
)

RUN = f"load-{int(time.time())}"
DECISIONS = 40


def events_and_people(results: Path) -> None:
    names = ["ravi", "mona", "sana", "theo", "iris", "bruno", "bela"]
    signed_in = [{"refresh": browser_sign_in(name)["refresh_token"]} for name in names]
    (results / "people.json").write_text(json.dumps(signed_in))
    (results / "people.json").chmod(0o644)
    k6 = subprocess.run(
        ["docker", "run", "--rm", "--network", "host", "-e", "WARMUP", "-e", "NORMAL", "-e", "PEAK",
         "-e", f"RUN={RUN}", "-v", f"{Path(__file__).parent}:/load:ro", "-v", f"{results}:/results",
         "grafana/k6:2.4.0", "run", "--quiet", "/load/events.js"]
    )  # fmt: skip
    ended = time.monotonic()
    sent = json.loads((results / "summary.json").read_text())["sent"]
    ours = f"FROM payment WHERE purpose = '{RUN}'"
    check(int(sql(f"SELECT count(*) {ours}")) == sent, f"each of the {sent} events is one payment")
    wait_for(lambda: sql(f"SELECT count(*) {ours} AND status = 'RECEIVED'") == "0", "all of them were screened", 300)
    print(f"   the last one {time.monotonic() - ended:.0f} s after the stream ended")
    unscored = int(sql(f"SELECT count(*) {ours} AND score IS NULL"))
    check(unscored <= sent * 0.01, f"with a score ({unscored} without one were held, none passed)")
    check(sql(f"SELECT count(*) {ours} AND score IS NULL AND status = 'PASSED'") == "0", "nothing passed unscored")
    cases = int(sql(f"SELECT count(*) FROM risk_case c JOIN payment p ON p.id = c.id WHERE p.purpose = '{RUN}'"))
    held = int(sql(f"SELECT count(*) {ours} AND status <> 'PASSED'"))
    check(cases == held, f"each of the {held} held ones has one case")
    waiting = "SELECT count(*) FROM outbox_event WHERE status = 'PENDING'"
    wait_for(lambda: int(sql(waiting)) < 50, "the outbox went down to under 50 waiting events", 180)
    lag = 'sum(rate(treasury_worker_messages_total{worker="stream", result="done"}[1m]))'
    # The sum is there with a zero too, so its value counts.
    check(any(float(row["value"][1]) > 0 for row in metric(lag)), "and the workers kept reading")
    check(k6.returncode == 0, "the answers came in time")


def many_decisions() -> None:
    source, maker, checker = Person("aurora-payments"), Person("ravi"), Person("sana")
    before = rail()
    for person in (source, maker, checker):
        check(person.token, f"{person.name} is signed in", quiet=True)
    # Over the limit that always needs people, because the model soon finds many large payments usual.
    with ThreadPoolExecutor(5) as pool:
        cases = list(
            pool.map(lambda n: held_case(source, maker, f"{RUN}-decide-{n}", 5_100_000 + n, True), range(DECISIONS))
        )
        list(pool.map(lambda case: decide(case, maker, checker), cases))
    ids = ",".join(f"'{case}'" for case in cases)
    released = f"SELECT count(*) FROM risk_case WHERE id IN ({ids}) AND outcome = 'RELEASED'"
    wait_for(lambda: sql(released) == str(DECISIONS), f"all {DECISIONS} decided payments were released", 120)
    after = rail()
    check(after["done"] - before["done"] == DECISIONS, "the rail did each of them")
    check(after["paymentsDoneTwice"] == 0, "and none twice")


def main() -> None:
    for name, usual in (("WARMUP", "30s"), ("NORMAL", "3m"), ("PEAK", "1m")):
        os.environ.setdefault(name, usual)
    only = sys.argv[1:] or ["events", "decisions"]
    if "events" in only:
        with tempfile.TemporaryDirectory() as folder:
            results = Path(folder)
            results.chmod(0o777)
            events_and_people(results)
    if "decisions" in only:
        many_decisions()
    print("\nLoad test passed.")


if __name__ == "__main__":
    main()
