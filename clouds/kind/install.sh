#!/usr/bin/env bash
# Author: Animesh Kumar Dubey
# Installs the whole chart into a kind cluster and uses it. Needs a cluster (kind create cluster) with
# the images treasury-gateway, treasury-api, treasury-risk, treasury-console, treasury-simulator and
# treasury-warehouse in it, all with the tag "ci" (kind load docker-image).
set -Eeuo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
kc() { kubectl --context "${KUBE_CONTEXT:-kind-kind}" -n treasury "$@"; }

failed() {
  kc get pods -o wide || true
  kc get events --sort-by=.lastTimestamp | tail -n 30 || true
  for pod in $(kc get pods -o name); do echo "== $pod"; kc logs "$pod" --all-containers --tail=40 || true; done
}
trap failed ERR

echo "== neighbours"
kubectl --context "${KUBE_CONTEXT:-kind-kind}" create namespace treasury
kc create configmap treasury-realm --from-file="$ROOT/infra/keycloak/treasury-realm.json"
kc create configmap archive-keys --from-file="$ROOT/infra/archive/s3.json"
kc apply -f "$HERE/neighbours.yaml"
for name in postgres redis kafka archive keycloak; do kc rollout status "deploy/$name" --timeout=300s; done
kc exec deploy/archive -- sh -c "echo 's3.bucket.create -name=treasury-audit -withLock' | weed shell -master=127.0.0.1:9333"

echo "== the chart"
helm upgrade --install treasury-sentinel "$ROOT/clouds/chart" --kube-context "${KUBE_CONTEXT:-kind-kind}" \
  -n treasury -f "$HERE/values.yaml" --wait --timeout 8m
kc get pods -o wide

echo "== used from outside"
kc port-forward svc/treasury-sentinel-gateway 3000:8080 >/dev/null & FORWARDS=($!)
kc port-forward svc/keycloak 8083:8080 >/dev/null & FORWARDS+=($!)
trap 'kill "${FORWARDS[@]}" 2>/dev/null || true' EXIT
python3 "$HERE/check_cluster.py"
