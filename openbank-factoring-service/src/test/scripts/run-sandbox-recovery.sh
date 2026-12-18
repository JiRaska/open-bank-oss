#!/usr/bin/env bash
# Controlled sandbox denial and explicit recovery; restores the ledger policy on every normal exit path.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../../../.." && pwd)"
K=(kubectl --context openbank-sandbox)
PIDS=()
cleanup() {
    for pid in "${PIDS[@]:-}"; do kill "$pid" 2>/dev/null || true; done
    wait 2>/dev/null || true
}
trap cleanup EXIT INT TERM
"${K[@]}" -n factoring port-forward svc/factoring-service 18160:8160 >/dev/null 2>&1 & PIDS+=("$!")
"${K[@]}" -n iam port-forward svc/keycloak 18080:8080 >/dev/null 2>&1 & PIDS+=("$!")
for port in 18160 18080; do
    ready=0
    for _ in $(seq 1 30); do
        if curl -s --max-time 2 -o /dev/null "http://127.0.0.1:${port}/"; then ready=1; break; fi
        sleep 1
    done
    [ "$ready" -eq 1 ] || { echo "Port-forward ${port} is not ready" >&2; exit 1; }
done
secret() { "${K[@]}" -n factoring get secret "$1" -o "jsonpath={.data.$2}" | base64 --decode; }
TOKEN_URL='http://127.0.0.1:18080/realms/openbank/protocol/openid-connect/token'
user_token() {
    curl -sf --max-time 15 "$TOKEN_URL" \
        --data-urlencode grant_type=password \
        --data-urlencode client_id=admin-cli \
        --data-urlencode "username=$(secret factoring-demo-credentials "$1-username")" \
        --data-urlencode "password=$(secret factoring-demo-credentials "$1-password")" | jq -er '.access_token'
}
MAKER_TOKEN="$(user_token maker)"
export MAKER_TOKEN
CHECKER_TOKEN="$(user_token checker)"
export CHECKER_TOKEN
MACHINE_TOKEN="$(curl -sf --max-time 15 "$TOKEN_URL" \
    --data-urlencode grant_type=client_credentials \
    --data-urlencode client_id=openbank-factoring \
    --data-urlencode "client_secret=$(secret factoring-service-m2m-oidc OIDC_M2M_CLIENT_SECRET)" | jq -er '.access_token')"
export MACHINE_TOKEN
export FACTORING_RECOVERY_STATE_FILE="$ROOT/openbank-factoring-service/build/sandbox-recovery-state.json"
export LEDGER_URL='http://127.0.0.1:18101'
python3 "$ROOT/openbank-factoring-service/src/test/scripts/sandbox_failure_recovery.py"
