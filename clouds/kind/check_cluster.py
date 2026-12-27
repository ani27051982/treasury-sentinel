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
    # The rail does this one without an answer and is asked for about 20 seconds, so its saga is under way.
    second = held_case(aurora, ravi, f"kind-silent-{secrets.token_hex(4)}")
    wait_for(lambda: ravi.get(f"/cases/{first}")["recommendation"], "the investigation gave advice", 90)
    decide(first, ravi, mona)
    released = lambda case: ravi.get(f"/cases/{case}").body.get("outcome") == "RELEASED"  # noqa: E731
    wait_for(lambda: released(first), "two people released a payment", 60)

    decide(second, ravi, mona)
    kubectl = ["kubectl", "--context", "kind-kind", "-n", "treasury"]
    # Either pod may hold the saga, so both have to go.
    pods = ["pods", "-l", "app.kubernetes.io/component=treasury-api"]
    subprocess.run([*kubectl, "delete", *pods, "--grace-period=0", "--force"], check=True)
    wait_for(lambda: released(second), "one more, though the pods of the API were killed meanwhile", 300)

    def stranger(url: str) -> bool:
        command = ["exec", "deploy/redis", "--", "wget", "-T", "5", "-qO", "/dev/null", url]
        return subprocess.run([*kubectl, *command], capture_output=True).returncode == 0

    check(stranger("http://keycloak:8080/realms/treasury"), "another pod of the cluster reaches what is open")
    check(not stranger("http://treasury-sentinel-risk-service:8000/health"), "but not the risk service")


if __name__ == "__main__":
    main()
