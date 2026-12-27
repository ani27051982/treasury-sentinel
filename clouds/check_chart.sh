#!/usr/bin/env bash
# Author: Animesh Kumar Dubey
# Lints the chart, renders it for every cloud and with every option, and checks each object against
# its schema. The manifests in clouds/<cloud>/kubernetes are what the chart makes, for people who do not
# use Helm: "check_chart.sh write" writes them again, and without that they must be up to date.
# Needs helm and kubeconform.
set -euo pipefail
cd "$(dirname "$0")"
OUT="$(mktemp)"
CRDS='https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

check() {
  echo "== $1"; shift
  helm lint chart "$@" >/dev/null
  helm template treasury-sentinel chart --namespace treasury "$@" > "$OUT"
  kubeconform -strict -summary -schema-location default -schema-location "$CRDS" < "$OUT"
  # A setting that no values file has becomes an empty value, which the schemas accept.
  if grep -nE 'value: *(null|<no value>)?\}?$' "$OUT"; then echo "a variable has no value"; exit 1; fi
}

for cloud in aws azure gcp; do
  check "$cloud" -f "$cloud/helm/values.yaml"
  FILE="$cloud/kubernetes/treasury-sentinel.yaml"
  if [[ "${1:-}" == write ]]; then { echo "# Author: Animesh Kumar Dubey"; echo "# Made by clouds/check_chart.sh write. Change the chart, not this file."; cat "$OUT"; } > "$FILE"; fi
  tail -n +3 "$FILE" | diff -q - "$OUT" >/dev/null || { echo "$FILE is old: run clouds/check_chart.sh write"; exit 1; }
done
check "a cluster on your own machine" -f kind/values.yaml
check "every other option" --set config.railUrl=http://rail,config.vectorStore.kind=pinecone \
  --set config.vectorStore.pineconeIndex=https://cases.example.com,config.audit.keysFromSecret=true \
  --set config.kafka.securityProtocol=SASL_SSL,config.kafka.mechanism=SCRAM-SHA-512 \
  --set publicRoute.enabled=true,publicRoute.gatewayClassName=eg,publicRoute.tlsSecret= \
  --set networkPolicy.enabled=false,imagePullSecrets[0].name=registry
kubeconform -strict -summary -schema-location default kind/neighbours.yaml
