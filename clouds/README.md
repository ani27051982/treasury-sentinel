<!-- Author: Animesh Kumar Dubey -->

# Kubernetes and the clouds

| Folder | Holds |
|---|---|
| `chart/` | The Helm chart, the same for every cluster |
| `<cloud>/terraform/` | Network, cluster, PostgreSQL, Redis, Kafka, the locked store for audit files, secrets, identities, image registry |
| `<cloud>/helm/values.yaml` | What the chart needs to know about that cloud |
| `<cloud>/kubernetes/` | What the chart makes from it, for people who do not use Helm |
| `kind/` | The platform without its trainer in a cluster on your own machine |

**CI validates all of this on every push, and uses the chart in a kind cluster. Nothing here has been applied
to a real cloud account, and doing so costs money.** The defaults make a small environment for development.

## On your own machine

```bash
kind create cluster
for part in api:services/java gateway:services/gateway risk:services/python console:frontend simulator:services/simulator warehouse:infra/warehouse; do
  docker build -t "treasury-${part%%:*}:ci" "${part#*:}" && kind load docker-image "treasury-${part%%:*}:ci"
done
clouds/kind/install.sh
```

## In a cloud

1. `cd clouds/<cloud>/terraform`, copy `terraform.tfvars.example` to `terraform.tfvars` and change it. Then
   `terraform init`, `terraform plan`, `terraform apply`. Read [backend.tf](aws/terraform/backend.tf) first:
   the state holds passwords.
2. Install in the cluster: External Secrets Operator, the Prometheus Operator (or set `monitoring.enabled` to
   false), a controller for the Kubernetes Gateway API (Azure and AWS), an OpenTelemetry Collector and a Keycloak.
   The top of `helm/values.yaml` names them. On Azure and Google Cloud, give the service account of External
   Secrets the identity `external-secrets` from the `terraform output`. Keycloak needs a database: Terraform makes
   `keycloak` on Azure and Google Cloud, on AWS make it yourself.
3. Give the secrets `rail-signing-secret` and `snowflake-password` their values in the cloud's secret store.
   Terraform makes all the others.
4. Import [the realm](../infra/keycloak/treasury-realm.json) into Keycloak after four changes. Its passwords and
   secrets are public, so none of them may stay:
   - take out the seven people. Keep the three users that start with `service-account-`, because they carry the
     roles of the systems: without `risk-caller` the API gets no scores and holds every payment
   - give the client `treasury-api` the secret `service-client-secret`
   - give `aurora-payments` and `borealis-payments` new secrets, or put clients for your own companies in their place
   - put the address of your console into the redirect addresses and web origins of `treasury-console`, and set
     `sslRequired` to `external`
5. Build the images and push them to `registry_url` with the tag `0.2.0`. In `helm/values.yaml` replace each
   `<placeholder>` with the `terraform output` of that name, `<account>` with your Snowflake account, and the
   `example.com` addresses with your own. Set `publicRoute.host`, and put its certificate into the Secret
   `treasury-tls` (on AWS into ACM).
6. `helm upgrade --install treasury-sentinel clouds/chart -n treasury --create-namespace -f clouds/<cloud>/helm/values.yaml`

After a change to the chart run `clouds/check_chart.sh write`. CI refuses manifests that are out of date.

## Audit files

| Cloud | Lock | Before real use |
|---|---|---|
| AWS | The API locks each file for seven years (S3 Object Lock, compliance mode) | nothing |
| Azure | The storage account locks each new version | set `audit_lock = "Locked"` in a second apply |
| Google Cloud | The bucket locks each new file | set `audit_locked = true` |

Until then, an administrator could still take the rule away in Azure and Google Cloud. Afterwards nobody can.

## A second region

`standby_region` (AWS) and `geo_redundant` (Azure) keep copies of the database and of the audit files elsewhere.
On Google Cloud `standby_region` copies the database, and `audit_location` (such as `EU`) the audit files. The
services do not run there. To move, apply the Terraform again in that region, restore or promote the copy, and
install the chart.
