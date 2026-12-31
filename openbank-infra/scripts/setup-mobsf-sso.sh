#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Creates the MobSF sign-in in the LIVE operator realm (realm-template.json covers a cold start)
# and stores the two values the pods and the edge need in OpenBao. Run it BEFORE the change that
# references them is synced. Re-running is safe: nothing that exists is replaced or rotated.
#
# Usage:  VAULT_TOKEN=... bash openbank-infra/scripts/setup-mobsf-sso.sh   (or it asks)
# Needs kubectl access to the cluster, jq and openssl. Run seed-mobsf.sh first.
#
# It creates: realm roles ROLE_SECURITY and mobsf-maintainer, adds mobsf-maintainer to
# ROLE_ADMIN and ROLE_SECURITY, and the clients `mobsf-edge` and the MobSF SAML client.
# It assigns no role to any user.
set -euo pipefail

REALM=openbank
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEMPLATE="$ROOT/openbank-infra/gitops/components/keycloak/realm-template.json"

for tool in kubectl jq openssl; do command -v "$tool" >/dev/null || { echo "Missing tool: $tool" >&2; exit 1; }; done
if [[ -z "${VAULT_TOKEN:-}" ]]; then read -rsp "OpenBao operator token: " VAULT_TOKEN; echo; fi
[[ -n "$VAULT_TOKEN" ]] || { echo "No token given" >&2; exit 1; }

# Secrets travel on stdin, never in process arguments (those reach the API audit log).
bao() {
  { printf '%s\n' "$VAULT_TOKEN"; cat; } | kubectl -n vault exec -i openbao-0 -- sh -c '
    IFS= read -r VAULT_TOKEN
    export VAULT_TOKEN VAULT_ADDR=https://127.0.0.1:8200 VAULT_CACERT=/openbao/tls/ca.crt
    exec vault "$@"' vault "$@"
}
bao token lookup </dev/null >/dev/null || { echo "OpenBao rejected the token" >&2; exit 1; }
bao kv get -field=api-key openbank/mobsf </dev/null >/dev/null || { echo "Run seed-mobsf.sh first" >&2; exit 1; }

KC_POD="$(kubectl -n iam get pods -l app.kubernetes.io/name=keycloak -o jsonpath='{.items[0].metadata.name}')"
CFG=/tmp/kcadm-mobsf.config
kc() { kubectl -n iam exec -i "$KC_POD" -- /opt/keycloak/bin/kcadm.sh "$@" --config "$CFG"; }
trap 'kubectl -n iam exec "$KC_POD" -- rm -f "$CFG" >/dev/null 2>&1 || true' EXIT

admin_user="$(kubectl -n iam get secret keycloak-bootstrap -o jsonpath='{.data.admin-username}' | base64 -d)"
kubectl -n iam get secret keycloak-bootstrap -o jsonpath='{.data.admin-password}' | base64 -d |
  kubectl -n iam exec -i "$KC_POD" -- sh -c '
    PW="$(cat)"
    exec /opt/keycloak/bin/kcadm.sh config credentials --config "$1" \
      --server http://localhost:8080 --realm master --user "$2" --password "$PW"' sh "$CFG" "$admin_user" >/dev/null

for role in mobsf-maintainer ROLE_SECURITY; do
  if ! kc get "roles/$role" -r "$REALM" </dev/null >/dev/null 2>&1; then
    jq -c --arg n "$role" '.roles.realm[] | select(.name == $n) | {name, description}' "$TEMPLATE" |
      kc create roles -r "$REALM" -f -
    echo "Created role $role"
  fi
done
for parent in ROLE_ADMIN ROLE_SECURITY; do
  kc add-roles -r "$REALM" --rname "$parent" --rolename mobsf-maintainer </dev/null
  echo "$parent includes mobsf-maintainer"
done

client_uuid() {
  kc get clients -r "$REALM" -q clientId="$1" </dev/null | jq -r '.[0].id // empty'
}
for client in mobsf-edge https://mobsf.open-bank.tech/sso/acs/; do
  if [[ -z "$(client_uuid "$client")" ]]; then
    jq -c --arg c "$client" '.clients[] | select(.clientId == $c) | del(.secret)' "$TEMPLATE" | kc create clients -r "$REALM" -f -
    echo "Created client $client"
  else
    echo "Client $client exists, left as is"
  fi
done

if ! bao kv get -field=client_secret openbank/keycloak/mobsf-edge </dev/null >/dev/null 2>&1; then
  secret="$(kc get "clients/$(client_uuid mobsf-edge)/client-secret" -r "$REALM" </dev/null | jq -r '.value // empty')"
  [[ -n "$secret" ]] || { echo "Keycloak returned no client secret for mobsf-edge" >&2; exit 1; }
  printf '%s' "$secret" | bao kv put openbank/keycloak/mobsf-edge client_secret=- >/dev/null
  echo "Stored openbank/keycloak/mobsf-edge"
fi
if ! bao kv get -field=secret-key openbank/mobsf </dev/null >/dev/null 2>&1; then
  openssl rand -hex 32 | tr -d '\n' | bao kv patch openbank/mobsf secret-key=- >/dev/null
  echo "Stored secret-key"
fi

for es in mobsf-credentials mobsf-edge-oidc; do
  kubectl -n mobsf annotate externalsecret "$es" force-sync="$(date +%s)" --overwrite >/dev/null 2>&1 || true
done
echo "Done. Give people ROLE_SECURITY (or ROLE_ADMIN) in the openbank realm to let them in."
