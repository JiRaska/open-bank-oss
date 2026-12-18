#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

# Empty auth entries select the file store and suppress Docker's discovery of
# a platform credential helper. Ignore any environment-provided auth config.
config_dir="$(mktemp -d)"
trap 'rm -rf -- "$config_dir"' EXIT
printf '%s\n' '{"auths":{"https://index.docker.io/v1/":{},"public.ecr.aws":{},"mirror.gcr.io":{}}}' \
  > "$config_dir/config.json"
unset DOCKER_AUTH_CONFIG

architecture="$(docker version --format '{{.Server.Arch}}')"
case "$architecture" in
  amd64|arm64) platform="linux/$architecture" ;;
  *) printf 'Unsupported Docker daemon architecture: %s\n' "$architecture" >&2; exit 1 ;;
esac

prewarm() {
  local mirror="$1" upstream="$2" tag="$3" digest="sha256:$4"
  local source="$mirror@$digest"
  if ! docker --config "$config_dir" pull --platform "$platform" "$source"; then
    # Public caches can evict images. The upstream fallback must match the same digest.
    source="$upstream@$digest"
    docker --config "$config_dir" pull --platform "$platform" "$source"
  fi
  local actual
  actual="$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$source")"
  if [[ "$actual" != "$platform" ]]; then
    printf 'Pinned image %s resolved to %s, expected %s\n' "$source" "$actual" "$platform" >&2
    return 1
  fi
  # The test resources use these canonical tags and Testcontainers reuses local images.
  docker tag "$source" "$upstream:$tag"
}

prewarm public.ecr.aws/docker/library/postgres docker.io/library/postgres 18.6-alpine \
  9ba53c7d41ea093baf5c1ba635ba5434c4f979880527d49bb7d9237d3193085b
prewarm public.ecr.aws/valkey/valkey docker.io/valkey/valkey 7.2-alpine \
  0fb712c464b1bc0182228ea27a0b17e72c6ee858ddf2bdfbc198a603f4782698
prewarm mirror.gcr.io/redpandadata/redpanda docker.io/redpandadata/redpanda v24.1.2 \
  da0e105339d4f0ae6b493f1e027843ea6dea199183a444235555efc2b816f941
# The Quarkus service convention disables Ryuk, but modules outside it (libs-runtime,
# libs-testing, analytics-sink) keep it on and would otherwise pull it by tag.
prewarm mirror.gcr.io/testcontainers/ryuk docker.io/testcontainers/ryuk 0.14.0 \
  7c1a8a9a47c780ed0f983770a662f80deb115d95cce3e2daa3d12115b8cd28f0

if [[ "$SERVICE" == 'openbank-customer-edge' ]]; then
  prewarm public.ecr.aws/valkey/valkey docker.io/valkey/valkey 9.1.3-alpine \
    bf09d58e96d6b4524a15396b65b242bbe18beebbcc15a04d8ee75ddac62fae0b
fi
