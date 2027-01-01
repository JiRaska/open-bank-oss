#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Seeds openbank/mobsf in OpenBao (es-mobsf.yaml) and hands the API key to the app repository's
# Actions secrets. Re-running keeps the existing key, so it never rotates it under CI.
#
# Usage:  APP_REPO=owner/name bash openbank-infra/scripts/seed-mobsf.sh
# Asks for an operator token with write access to openbank/* (or reads VAULT_TOKEN).
# Needs kubectl access to the cluster and an authenticated gh. No local vault CLI.
set -euo pipefail

: "${APP_REPO:?Set APP_REPO to the app repository as owner/name}"
MOBSF_URL="https://mobsf.open-bank.tech"

for tool in kubectl gh openssl; do
  command -v "$tool" >/dev/null || { echo "Missing tool: $tool" >&2; exit 1; }
done
gh auth status >/dev/null 2>&1 || { echo "Run 'gh auth login' first" >&2; exit 1; }

if [[ -z "${VAULT_TOKEN:-}" ]]; then
  read -rsp "OpenBao operator token: " VAULT_TOKEN
  echo
fi
[[ -n "$VAULT_TOKEN" ]] || { echo "No token given" >&2; exit 1; }

# The token travels on stdin, not in process arguments.
bao() { # vault arguments...; further stdin is passed through
  { printf '%s\n' "$VAULT_TOKEN"; cat; } | kubectl -n vault exec -i openbao-0 -- sh -c '
    IFS= read -r VAULT_TOKEN
    export VAULT_TOKEN VAULT_ADDR=https://127.0.0.1:8200 VAULT_CACERT=/openbao/tls/ca.crt
    exec vault "$@"' vault "$@"
}

bao token lookup </dev/null >/dev/null || { echo "OpenBao rejected the token" >&2; exit 1; }

api_key="$(bao kv get -field=api-key openbank/mobsf </dev/null 2>/dev/null || true)"
if [[ -z "$api_key" ]]; then
  api_key="$(openssl rand -hex 32)"
  printf '{"api-key":"%s","password":"%s"}' "$api_key" "$(openssl rand -hex 24)" |
    bao kv put openbank/mobsf - >/dev/null
  echo "Seeded openbank/mobsf"
else
  echo "openbank/mobsf already seeded, keeping the key"
fi

printf '%s' "$api_key" | gh secret set MOBSF_API_KEY --repo "$APP_REPO"
gh secret set MOBSF_HOST --repo "$APP_REPO" --body "$MOBSF_URL"

kubectl -n mobsf annotate externalsecret mobsf-credentials force-sync="$(date +%s)" --overwrite \
  >/dev/null 2>&1 || echo "ExternalSecret not deployed yet; it syncs after the merge"
echo "Done."
