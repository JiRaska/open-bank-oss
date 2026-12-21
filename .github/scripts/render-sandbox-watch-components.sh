#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

# Materialize GitOps inputs to the two sandbox watches. Adopted Applications read
# pins on deploy/sandbox (ADR-0358); main carries only their reviewed source template.
set -euo pipefail

sandbox_ref="${1:?expected a local deploy/sandbox ref}"
output="${2:?expected the path of a new output directory}"
repo_root="$(git rev-parse --show-toplevel)"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Use the same Kustomize image transformation as Argo. A missing ref, missing
# pin, or render failure must fail the watch before it can close any issues.
git -C "$repo_root" archive "$sandbox_ref" pins/admin-ui | tar -x -C "$tmp"
kubectl kustomize "$tmp/pins/admin-ui" > "$tmp/admin-ui.yaml"

grep -Eq '^[[:space:]]*(-[[:space:]]+)?image:[[:space:]]*[^[:space:]]+/openbank-admin-ui:sandbox-[0-9a-f]{8,40}(-run[1-9][0-9]*)?@sha256:[0-9a-f]{64}$' "$tmp/admin-ui.yaml"

mkdir "$output"
cp -R "$repo_root/openbank-infra/gitops/components/." "$output"
rm -r "$output/admin-ui"
mkdir "$output/admin-ui"
mv "$tmp/admin-ui.yaml" "$output/admin-ui/admin-ui.yaml"

# Platform components become deploy-branch readers only when the reviewed Application
# explicitly targets its pin. A staged/dormant main source is still read from main.
policy="$repo_root/.github/scripts/platform-direct-pin-policy.json"
if [ -f "$policy" ]; then
  rows=$(jq -r 'to_entries[] | [.key, .value.application, .value.image] | @tsv' "$policy")
  while IFS=$'\t' read -r component application repository; do
    [ -n "$component" ] || continue
    [[ "$component" =~ ^[a-z0-9][a-z0-9-]*$ && "$application" =~ ^[a-z0-9][a-z0-9-]*$ ]]
    app="$repo_root/openbank-infra/gitops/apps/${application}.yaml"
    if [ ! -f "$app" ] || ! grep -Fxq '    targetRevision: deploy/sandbox' "$app"; then
      continue
    fi
    grep -Fxq "    path: pins/$component" "$app"
    git -C "$repo_root" archive "$sandbox_ref" "pins/$component" | tar -x -C "$tmp"
    pin="$tmp/pins/$component/pin.json"
    image="$(jq -er .image "$pin")"; tag="$(jq -er .tag "$pin")"; digest="$(jq -er .digest "$pin")"
    [[ "$image" == */"$repository" && "$tag" =~ ^[A-Za-z0-9._-]+$ && "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]
    kubectl kustomize "$tmp/pins/$component" > "$tmp/$component.yaml"
    refs="$(sed -nE 's/^[[:space:]]*(-[[:space:]]+)?image:[[:space:]]*//p' "$tmp/$component.yaml" | grep -F -e "$image:" -e "$image@")"
    [ -n "$refs" ]
    if grep -Fvxq "$image:$tag@$digest" <<<"$refs"; then
      echo "::error::$component rendered image differs from the exact pinned digest" >&2
      exit 1
    fi
    rm -r "${output:?}/${component:?}"
    mkdir "$output/$component"
    mv "$tmp/$component.yaml" "$output/$component/deployments.yaml"
  done <<<"$rows"
fi
