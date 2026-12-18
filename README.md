<!-- Author: Animesh Kumar Dubey -->

# Treasury Sentinel

[![CI](https://img.shields.io/github/actions/workflow/status/ani27051982/treasury-sentinel/ci.yml?branch=main&label=CI)](https://github.com/ani27051982/treasury-sentinel/actions/workflows/ci.yml)
[![Coverage gate](https://img.shields.io/badge/coverage-gate%2090%25-blue)](https://github.com/ani27051982/treasury-sentinel/actions)
[![Java 21](https://img.shields.io/badge/Java-21-orange?logo=openjdk)](https://openjdk.org/)
[![Python 3.12](https://img.shields.io/badge/Python-3.12-blue?logo=python&logoColor=white)](https://python.org/)
[![Docker](https://img.shields.io/badge/Docker-supported-2496ED?logo=docker&logoColor=white)](https://docker.com/)
[![Kubernetes](https://img.shields.io/badge/Kubernetes-supported-326CE5?logo=kubernetes&logoColor=white)](https://kubernetes.io/)
[![Frontend](https://img.shields.io/badge/Frontend-React%20%2B%20TypeScript-61DAFB?logo=react&logoColor=black)](frontend/README.md)

Real-time liquidity and payment-risk intelligence. Java services enforce tenant authorization, idempotent intake, case workflows, human approval, and strict action boundaries. Python services score synthetic payment and balance events and provide explainable recommendations. **The system never moves money autonomously.**

## Author

**Animesh Kumar Dubey** · [GitHub profile](https://github.com/ani27051982)

> Portfolio implementation. Use synthetic data only; this repository is not connected to real payment rails or financial accounts.

## Cloud implementations

| Cloud | Architecture | Deployment code |
|---|---|---|
| AWS | [View architecture](docs/architecture/aws.png) | [Terraform, Kubernetes, and Helm](clouds/aws/) |
| Google Cloud | [View architecture](docs/architecture/gcp.png) | [Terraform, Kubernetes, and Helm](clouds/gcp/) |
| Microsoft Azure | [View architecture](docs/architecture/azure.png) | [Terraform, Kubernetes, and Helm](clouds/azure/) |

## Architecture at a glance

- **Java:** Spring Boot APIs for authorization, payment and balance intake, risk cases, maker/checker approvals, audit, and permitted-action enforcement.
- **Frontend:** React/TypeScript treasury console for liquidity, risk cases, model health, and human approvals. [Frontend setup and local run guide](frontend/README.md).
- **Python:** FastAPI agent/model APIs, PyTorch model adapters, scenario simulation, and model evaluation/monitoring.
- **Identity:** Keycloak OIDC for local development; cloud deployments use managed identity/secrets integrations.
- **Data:** PostgreSQL for operational records, Redis for hot state and deduplication, Pinecone for vector retrieval, and Snowflake for analytics. Kafka carries events.
- **Controls:** Tenant and role checks, idempotency, guardrails, human approval, audit evidence, and model approval gates.

## Repository layout

```text
frontend/                      React and TypeScript operations console
services/java/                 Spring Boot API
services/python/               FastAPI and model/agent services
clouds/aws/                    AWS infrastructure and deployment
clouds/gcp/                    Google Cloud infrastructure and deployment
clouds/azure/                  Azure infrastructure and deployment
tests/                         Shared contract and end-to-end test plans
docs/architecture/             Supplied cloud architecture diagrams
```

The runnable starter adapters are in `services/java/` and `services/python/`; each cloud folder contains its own deployment entry points and service mapping. The adapters are intentionally transparent about demo behavior and do not claim live provider integrations.

## Run locally

Requirements: Docker Compose, Java 21, Maven, Python 3.12, Node.js 22 LTS, and npm 10+.

```bash
docker compose up --build
```

Run the React console in a second terminal:

```bash
cd frontend
npm install
npm run dev
```

For the full frontend guide, including tests and production build, see [frontend/README.md](frontend/README.md).

Python checks:

```bash
cd services/python
pip install -r requirements-dev.txt
ruff check app tests
pytest --cov=app --cov-report=term-missing --cov-fail-under=90
```

Java checks:

```bash
mvn -B -f services/java/pom.xml verify
```

## CI and badges

GitHub Actions runs Python lint/tests with an 90% coverage gate, Java verification, frontend tests and production build, and container builds on pushes and pull requests. The CI badge reflects the latest workflow result; the coverage badge describes the configured threshold.

## Security and safe behavior

- Never commit credentials or real financial/customer data.
- Keep secrets in environment variables locally and in the cloud secret manager in deployments.
- Require explicit human approval for any proposed action; this demo exposes no autonomous payment execution.
- Use tenant-scoped authorization and immutable audit records in production integrations.

## License

MIT. See [LICENSE](LICENSE).
