#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

# Materialize the GitOps inputs to the two sandbox watches. Admin UI is served
# by pins/admin-ui on deploy/sandbox (ADR-0358). Its manifest on main is the
# source template and can still carry a tag from before the migration.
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
grep -Eq '^[[:space:]]*image:[[:space:]]*[^[:space:]]+/openbank-admin-ui:sandbox-[0-9a-f]{8,40}(-run[1-9][0-9]*)?@sha256:[0-9a-f]{64}$' "$tmp/admin-ui.yaml"

mkdir "$output"
cp -R "$repo_root/openbank-infra/gitops/components/." "$output"
rm -r "$output/admin-ui"
mkdir "$output/admin-ui"
mv "$tmp/admin-ui.yaml" "$output/admin-ui/admin-ui.yaml"
