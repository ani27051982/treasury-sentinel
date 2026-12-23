#!/usr/bin/env python3
# Author: Animesh Kumar Dubey
"""Uses the platform in the kind cluster like its people do, through two forwarded ports: the gateway on
localhost:3000 and Keycloak on localhost:8083."""

from __future__ import annotations

import secrets
import subprocess
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "infra/e2e"))
from platform_client import Person, call, check, decide, held_case, wait_for


def main() -> None:
    wait_for(lambda: call("GET", "/").status == 200, "the gateway serves the console", 60)
    check(call("GET", "/api/v1/cases").status == 401, "the API asks for a sign-in")
    aurora, ravi, mona = Person("aurora-payments"), Person("ravi"), Person("mona")
    first = held_case(aurora, ravi, f"kind-{secrets.token_hex(4)}")
    second = held_case(aurora, ravi, f"kind-{secrets.token_hex(4)}")
    wait_for(lambda: ravi.get(f"/cases/{first}")["recommendation"], "the investigation gave advice", 90)
    decide(first, ravi, mona)
    released = lambda case: ravi.get(f"/cases/{case}")["outcome"] == "RELEASED"  # noqa: E731
    wait_for(lambda: released(first), "two people released a payment", 60)

    decide(second, ravi, mona)
    kubectl = ["kubectl", "--context", "kind-kind", "-n", "treasury"]
    pod = "pod/treasury-sentinel-treasury-api-0"
    subprocess.run([*kubectl, "delete", pod, "--grace-period=0", "--force"], check=True)
    wait_for(lambda: released(second), "one more, though a pod of the API was killed meanwhile", 180)
    refused = subprocess.run(
        [*kubectl, "exec", "deploy/redis", "--", "wget", "-T", "5", "-qO-",
         "http://treasury-sentinel-risk-service:8000/health"], capture_output=True
    )  # fmt: skip
    check(refused.returncode != 0, "and no stranger in the cluster reaches the risk service")


if __name__ == "__main__":
    main()
