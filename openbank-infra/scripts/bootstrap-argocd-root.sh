#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Create the Argo CD root Application on a NEW cluster. An existing root is never changed.
#
# Usage: bootstrap-argocd-root.sh <kube-context>
#
# `create` is one POST: the API server refuses it when root exists, whatever its state. Do not
# replace it with `apply`: root-app.yaml declares automated sync with prune and selfHeal, so an
# apply would undo a deliberate pause of root. The CRD schema still validates the object on the
# server; --validate=false only skips the extra client-side round trip.
set -euo pipefail

context="${1:?usage: bootstrap-argocd-root.sh <kube-context>}"
manifest="$(cd "$(dirname "${BASH_SOURCE[0]}")/../gitops/bootstrap" && pwd)/root-app.yaml"

if output="$(kubectl --context "$context" create --validate=false -f "$manifest" 2>&1)"; then
  printf '%s\n' "$output"
elif grep -Eq '^Error from server \(AlreadyExists\): .*applications\.argoproj\.io "root" already exists$' <<<"$output"; then
  echo "root already exists on $context; nothing was changed"
else
  printf '%s\n' "$output" >&2
  exit 1
fi
