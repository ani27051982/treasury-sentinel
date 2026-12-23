<!-- Author: Animesh Kumar Dubey -->

# Design

![High-level design](architecture/hld.png)

## The rules it follows

1. **No score means hold.** The platform fails in the safe direction. A model that is slow, away or unsure
   never lets a payment pass.
2. **Two people, always.** The person who confirms is never the one who proposed. The service checks it, and
   a database constraint checks it again.
3. **Unknown is not failed.** When the rail does not answer, the payment may have left. So the rail is asked
   and the command is not sent again.
4. **Nothing is lost and nothing counts twice.** Every event has a key, every change is saved together with
   its message, and every message may be read again.
5. **A model never replaces itself.** A person approves each version, and not the one who asked for it.

## Parts

![Components](architecture/lld-components.png)

| Part | Does | Runs as |
|---|---|---|
| `gateway` | Checks tokens, limits companies and people, breaks the circuit when the API is away. Payment events have their own bulkhead, so a flood of them cannot stop people from deciding | Java, Spring Cloud Gateway |
| `treasury-api` | Intake, screening, cases, decisions, commands to the rail, liquidity, reports, audit | Java, Spring Boot |
| `risk-service` | Scores with reasons, forecasts, what-if runs, the model registry | Python, FastAPI |
| `stream-processor` | Adds each payment to the history of its account in Redis | Python worker |
| `investigator` | Gathers evidence for a held payment and gives advice | Python worker, LangGraph |
| `analytics-loader` | Brings events to Snowflake in batches | Python worker |
| `model-monitor` | Compares today's payments with the training data | Python worker |
| `trainer` | Trains a version when somebody asked for it | Python worker, PyTorch |
| `rail`, `feeds`, `warehouse` | Stand-ins for the payment rail, the banks' feeds and Snowflake | Local only |

The models are trained with PyTorch and saved as plain arrays. Serving needs only NumPy, so its image is
small and a score takes about a millisecond.

## A payment

![Payment](architecture/lld-payment-sequence.png)

A payment passes when its score is under 0.7, the history of its account is complete and the amount is under
5,000,000 EUR. Each company has its own limits in `tenant_policy`. Reasons come from asking the model again
with one input at a time set back to its usual value.

## A decision

![Decision](architecture/lld-decision-sequence.png)

The saga runs on DBOS, which keeps each finished step in PostgreSQL. A pod that restarts continues its own
sagas, and that is why the API is a StatefulSet in Kubernetes. `ActionBoundary` is the only way to the rail:
it takes only RELEASE and REJECT, and only for a proposal that somebody else confirmed.

The advice comes from a fixed graph of steps and not from a language model. It says what it found, how sure
it is and which of its own checks failed: is the evidence fresh, is there enough of it, does it agree with
the policy, is there enough money. People can decide without it.

## A new model version

![Model](architecture/lld-model-sequence.png)

The version that ships with this repository was tested on 16,010 payments that it never saw. It found 77% of
the bad ones and held 0.15% of the good ones. Average precision is 0.935, against 0.918 for a simple model.
All of these payments are synthetic, so real ones would need a model of their own.

## Data and events

![Tables](architecture/lld-data-model.png)

Account numbers are never stored. They become a fingerprint made with a secret, so the same account can be
recognised and nobody can find the number again. The audit trail is a chain: each entry holds the hash of the
one before it, a trigger refuses changes, and every five minutes new entries go to a file that object storage
locks for seven years.

## Limits, time-outs and breakers

| Call | Time limit | At once | Breaker opens at | When it is open |
|---|---|---|---|---|
| Gateway to API, people | 11 s | 100 | half of 20 calls failed | A plain message. Reads are tried again twice, writes never |
| Gateway to API, events | 11 s | 150 | half of 20 | 503, and the sender repeats with the same key |
| API to model, scores | 0.5 s | 20 | half of 20 | Every payment is held |
| API to model, forecasts | 2 s | 5 | half of 5 | The last good forecast, with its age |
| API to model, versions | 5 s | 5 | half of 10 | The Models page says so |
| API to rail | 5 s | 10 | half of 10 | Decisions wait and are carried out later |
| Reports from Snowflake | 20 s | 3 | three in a row | Reports are not available, and nothing else changes |

The workers have no breaker: when what they need is away, their messages wait in Kafka and are read again.
Each company may send 100 events a second, and each person 20 requests. Each address may send 500 requests.

## Watching it

Every service sends traces, metrics and logs to one OpenTelemetry Collector, which removes tokens and long
numbers. One trace shows a payment from the gateway to the model. Grafana has one dashboard. The
[17 alert rules](../clouds/chart/files/alerts.yml) say what happened and what to do, have tests of their own,
and are the same in Docker Compose and in Kubernetes.

## What is not in it

The pictures [aws.png](architecture/aws.png), [azure.png](architecture/azure.png) and
[gcp.png](architecture/gcp.png) are the target for a company that uses this for real payments. The platform
does everything in their middle part. These things around it are not built, because they only make sense with
a real cloud account or a real bank: a web application firewall, encryption keys of your own, mutual TLS
between services, and services that run in a second region. The copies of the data in a second region are
built. In place of SageMaker, Vertex AI or Azure ML, the platform brings its own registry, monitor and
trainer, so it is the same in every cloud.
