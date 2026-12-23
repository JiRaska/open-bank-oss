#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

# Hosted pull-request builds pull approved Testcontainers images by digest from a
# public mirror, then tag the canonical names the tests use. Docker Hub is only the
# same-digest fallback. The inventory is .github/testcontainers-public-images.tsv.
: "${SERVICE:?SERVICE is required}"

root="$(pwd)"
inventory="$root/.github/testcontainers-public-images.tsv"
if [[ ! -f "$inventory" ]]; then
  printf 'Missing Testcontainers image inventory: %s\n' "$inventory" >&2
  exit 1
fi

# Empty auth entries select the file store and suppress Docker's discovery of
# a platform credential helper. Ignore any environment-provided auth config.
config_dir="$(mktemp -d)"
trap 'rm -rf -- "$config_dir"' EXIT
printf '%s\n' '{"auths":{"https://index.docker.io/v1/":{},"public.ecr.aws":{},"mirror.gcr.io":{},"ghcr.io":{},"quay.io":{}}}' \
  > "$config_dir/config.json"
unset DOCKER_AUTH_CONFIG

architecture="$(docker version --format '{{.Server.Arch}}')"
case "$architecture" in
  amd64|arm64) platform="linux/$architecture" ;;
  *) printf 'Unsupported Docker daemon architecture: %s\n' "$architecture" >&2; exit 1 ;;
esac

scan_roots=()
if [[ -d "$root/$SERVICE/src/test" ]]; then
  scan_roots+=("$root/$SERVICE/src/test")
fi
if [[ -d "$root/openbank-libs-testing/src/main/kotlin" ]]; then
  scan_roots+=("$root/openbank-libs-testing/src/main/kotlin")
fi

mentions() {
  local needle="$1"
  local dir
  for dir in "${scan_roots[@]}"; do
    if grep -R -F -q --include='*.kt' -- "$needle" "$dir"; then
      return 0
    fi
  done
  return 1
}

prewarm() {
  local mirror="$1" upstream="$2" canonical="$3" aliases="$4" digest="sha256:$5"
  local source="$mirror@$digest"
  # </dev/null keeps docker from consuming the inventory loop's stdin.
  if ! docker --config "$config_dir" pull --platform "$platform" "$source" </dev/null; then
    # Public caches can evict images. The upstream fallback must match the same digest.
    source="$upstream@$digest"
    docker --config "$config_dir" pull --platform "$platform" "$source" </dev/null
  fi
  local actual
  actual="$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$source" </dev/null)"
  if [[ "$actual" != "$platform" ]]; then
    printf 'Pinned image %s resolved to %s, expected %s\n' "$source" "$actual" "$platform" >&2
    return 1
  fi
  # Docker refuses a tag whose name is a digest reference (`name:tag@sha256:...`).
  # Once the canonical tag exists, that digest form resolves to the same image.
  docker tag "$source" "$canonical" </dev/null
  local alias
  IFS=',' read -r -a alias_list <<< "$aliases"
  for alias in "${alias_list[@]}"; do
    [[ -n "$alias" ]] && docker tag "$source" "$alias" </dev/null
  done
}

service_mentions() {
  local needle="$1"
  if [[ -d "$root/$SERVICE/src/test" ]] && grep -R -F -q --include='*.kt' -- "$needle" "$root/$SERVICE/src/test"; then
    return 0
  fi
  return 1
}

needed=0
while IFS=$'\t' read -r canonical aliases mirror upstream digest; do
  [[ -z "${canonical}" || "$canonical" == \#* || "$canonical" == canonical ]] && continue
  if [[ "$canonical" == "testcontainers/ryuk:0.14.0" ]]; then
    case "$SERVICE" in
      openbank-libs-runtime|openbank-libs-testing|openbank-analytics-sink) ;;
      *) continue ;;
    esac
  else
    referenced=0
    if mentions "$canonical"; then
      referenced=1
    else
      IFS=',' read -r -a alias_list <<< "$aliases"
      for alias in "${alias_list[@]}"; do
        if [[ -n "$alias" ]] && mentions "$alias"; then
          referenced=1
          break
        fi
      done
    fi
    if [[ "$referenced" -eq 0 && "$canonical" == quay.io/keycloak/keycloak:* ]]; then
      if service_mentions "upstreamImage()" || service_mentions "keycloak-dockerfile"; then
        referenced=1
      fi
    fi
    if [[ "$referenced" -eq 0 && "$canonical" == openpolicyagent/opa:* ]]; then
      if service_mentions "OpaTestResource" || service_mentions "opaImage()" || service_mentions "imageFromDeployment()"; then
        referenced=1
      fi
    fi
    [[ "$referenced" -eq 1 ]] || continue
  fi
  needed=$((needed + 1))
  prewarm "$mirror" "$upstream" "$canonical" "$aliases" "$digest"
done < "$inventory"

printf 'Pre-warmed %s pinned public Testcontainers image(s) for %s\n' "$needed" "$SERVICE"
