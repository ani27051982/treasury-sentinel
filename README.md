<!-- Author: Animesh Kumar Dubey -->

# Treasury Sentinel

[![CI](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)
[![Java coverage](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/ani27051982/treasury-sentinel/badges/coverage-java.json)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)
[![Gateway coverage](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/ani27051982/treasury-sentinel/badges/coverage-gateway.json)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)
[![Python coverage](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/ani27051982/treasury-sentinel/badges/coverage-python.json)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)
[![Simulator coverage](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/ani27051982/treasury-sentinel/badges/coverage-simulator.json)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)
[![Frontend coverage](https://img.shields.io/endpoint?url=https://raw.githubusercontent.com/ani27051982/treasury-sentinel/badges/coverage-frontend.json)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)

A company's payments pass through Treasury Sentinel before they leave. A model scores each one. A risky
payment, or one that could not be scored, is held, and then **two people decide**: one proposes, another
confirms. The platform also forecasts the company's money for the next seven days and tries what-if
changes. **It never moves money on its own.**

**Author:** Animesh Kumar Dubey · [GitHub profile](https://github.com/ani27051982)

> The companies, payments, payment rail and feeds are made up. Nothing here is connected to a bank.

![A held payment with the reasons, the advice and the decision](https://raw.githubusercontent.com/ani27051982/treasury-sentinel/pictures/case.png)

## Run it

You need Docker with about 8 GB of memory, and nothing else: no key and no account.

```bash
docker compose up --build --wait
```

Open <http://localhost:3000>. Everyone's password is `local-demo-only`.

| Sign in as | Company | May |
|---|---|---|
| `ravi` | Aurora | propose what to do with a held payment, ask for a new model |
| `mona` | Aurora | confirm or decline a proposal |
| `sana` | Aurora | the same, also for payments from 1,000,000 EUR |
| `theo` | Aurora | approve or reject a new model version |
| `iris` | Aurora | read the audit trail and the reports |
| `bruno`, `bela` | Borealis | propose and confirm for the other company, and see nothing of Aurora |

Payments arrive on their own, one in 25 of them suspicious. Take one as `ravi`, then confirm it as `mona`
in a private window. Grafana is on <http://localhost:3001>, Jaeger on <http://localhost:16686>, and the
operators' mailbox on <http://localhost:8025>.

## What it does

| | |
|---|---|
| **Takes payments and balances** | Over HTTP or from Kafka, where payments are ISO 20022 messages. Each one is stored once. The account number of a receiver stays in the treasury API: other parts get a fingerprint, people the last four digits |
| **Scores and holds** | A PyTorch model with reasons for each score. No score, no complete history or a very large amount also means hold |
| **Investigates** | A LangGraph run gathers the evidence, looks for similar cases and playbooks (pgvector or Pinecone), checks the money, and gives advice with its limits |
| **Lets two people decide** | The database itself refuses the same person twice. After 24 hours without a decision the payment is rejected |
| **Tells the payment rail once** | A saga survives restarts. While the rail is silent it is asked, never told again |
| **Looks ahead** | A forecast with a likely range, minimum balances, bank holidays, and what-if runs with money in, delays, exchange rates and releases |
| **Watches its models** | Drift checks, new trainings that add what people decided, and a person who approves each version |
| **Keeps the records** | A chained audit trail, locked files in object storage, and reports from Snowflake |

## How it is built

![Architecture](docs/architecture/hld.png)

Java 21 and Spring Boot 4.2 for the gateway and the treasury API, Python 3.12 for models and workers, React
for the console. [docs/design.md](docs/design.md) explains the parts, the tables, each flow and why it is
made this way, with a low-level diagram for each.

**When something breaks**, this happens. Each row is a failure test that runs on every push to `main`:

| Broken | What people get |
|---|---|
| Risk model silent | Every payment is held, the console says so, and operators get a mail |
| Payment rail silent after a command | The case shows "Asking the rail". The payment leaves once |
| API killed between a decision and the rail | The hold is still there, and the decision is carried out once |
| Kafka away | Screening and decisions go on. News waits in the outbox |
| Redis away | Requests pass without limits, and payments are held, because nothing is known about their accounts |
| Database away | No payment is confirmed that was not stored. The same key works again afterwards |

## Tests

| Kind | What | Where |
|---|---|---|
| Unit, integration and regression | 234 tests against real PostgreSQL, Redis, Kafka and a Snowflake stand-in | `services/*`, `frontend/src` |
| Coverage | At least 99% of lines and branches in each of the five parts, or the build fails | badges above |
| End to end | The whole platform, 77 checks, and four stories in a browser with the WCAG 2.2 AA rules on each page | `infra/e2e`, `frontend/e2e` |
| Load | 100 payments a second for three minutes, then 300, with people working at the same time. Afterwards the database must hold each payment once | `infra/load` |
| Failure | The table above, with cut and silent connections | `infra/faults` |
| Security | The six images of the platform, with every library in them, against known weaknesses, on each push and each Monday | `infra/scan` |
| Kubernetes | The chart in a kind cluster, with the pods of the API killed in the middle of a decision | `clouds/kind` |

The last full load run on a four-core machine took 37,434 payments: half within 8 ms and 95% within 20 ms
at 100 a second, 95% within 236 ms at 300 a second, none lost and none twice.

Coverage leaves nothing out but the tests themselves.

```bash
mvn -f services/java/pom.xml verify          # and services/gateway
cd services/python && pip install -r requirements-dev.txt && pytest       # and services/simulator
cd frontend && npm ci && npm run coverage

# On the running platform (docker compose -f docker-compose.yml -f docker-compose.test.yml up --build --wait)
python3 infra/e2e/check_platform.py
```

The top of `infra/load/run_load.py` and `infra/faults/run_faults.py` says how to start the platform for them.

## In the cloud

One Helm chart, and Terraform, values and ready manifests for [AWS](clouds/aws), [Azure](clouds/azure) and
[Google Cloud](clouds/gcp). CI validates them on every push. They have not been applied to a real account.
[clouds/README.md](clouds/README.md) has the steps.

## Repository layout

```text
services/gateway/     API gateway (Spring Cloud Gateway)
services/java/        Treasury API: intake, screening, cases, commands, audit
services/python/      Models, investigation, stream and analytics workers, trainer
services/simulator/   Made-up payment rail and feeds
frontend/             Console (React, TypeScript)
clouds/               Helm chart, Terraform and manifests for three clouds, kind cluster
infra/                Keycloak, observability, end-to-end, load and failure tests, scans
docs/                 Design and diagrams
```

## Security

Every service checks the token itself: signature, issuer, audience and expiry. The company comes from the
token and never from the request. Services sign in to each other as themselves, and commands to the rail are
signed. The passwords and secrets in this repository are for your own machine only. In a cluster they come
from the cloud's secret store.

MIT, see [LICENSE](LICENSE).
