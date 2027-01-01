#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

# Hosted pull-request builds pull approved Testcontainers images by digest from a
# public mirror, then tag the canonical names the tests use. Docker Hub is only the
# same-digest fallback. The inventory is .github/testcontainers-public-images.tsv.
#
# Bash `read` treats tab as IFS whitespace, so an empty aliases column is dropped and
# every later field shifts. The OpenBao row has no alias; that shift made the digest
# empty and docker answered `invalid reference format`. Split on the tab character
# instead, and keep empty fields.

parse_inventory_row() {
  local line="$1"
  local rest="$line"
  local field
  local -a fields=()
  local remaining=4
  while (( remaining > 0 )); do
    remaining=$((remaining - 1))
    if [[ "$rest" != *$'\t'* ]]; then
      return 1
    fi
    field="${rest%%$'\t'*}"
    fields+=("$field")
    rest="${rest#*$'\t'}"
  done
  if [[ "$rest" == *$'\t'* ]]; then
    return 1
  fi
  fields+=("$rest")
  canonical="${fields[0]}"
  aliases="${fields[1]}"
  mirror="${fields[2]}"
  upstream="${fields[3]}"
  digest="${fields[4]}"
}

inventory_self_test() {
  local root line digest_seen=""
  root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
  local inventory="$root/.github/testcontainers-public-images.tsv"
  local canonical aliases mirror upstream digest
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ -z "$line" || "$line" == \#* || "$line" == canonical$'\t'* ]] && continue
    if ! parse_inventory_row "$line"; then
      printf 'inventory row must have 5 columns: %s\n' "$line" >&2
      return 1
    fi
    if [[ ! "$digest" =~ ^[0-9a-f]{64}$ ]]; then
      printf 'inventory digest is not sha256 hex: %s\n' "$canonical" >&2
      return 1
    fi
    if [[ "$digest" != "${line##*$'\t'}" ]]; then
      printf 'inventory columns shifted: %s\n' "$canonical" >&2
      return 1
    fi
    if [[ "$canonical" == "quay.io/openbao/openbao:2.7.3" ]]; then
      if [[ -n "$aliases" || "$mirror" != "mirror.gcr.io/openbao/openbao" ]]; then
        printf 'empty aliases column shifted the OpenBao inventory row\n' >&2
        return 1
      fi
      digest_seen="$digest"
    fi
  done < "$inventory"
  if [[ -z "$digest_seen" ]]; then
    printf 'OpenBao inventory row is missing\n' >&2
    return 1
  fi
  if parse_inventory_row $'example/image:1\talias\tmirror\tupstream'; then
    printf 'short inventory row was accepted\n' >&2
    return 1
  fi
  if parse_inventory_row $'example/digestless:1\talias\tmirror\tupstream\t'; then
    if [[ "$digest" =~ ^[0-9a-f]{64}$ ]]; then
      printf 'digest-less inventory row was accepted\n' >&2
      return 1
    fi
  fi
  # An empty aliases column must stay empty under `set -u`.
  aliases=""
  local alias_count=0
  local alias rest="$aliases"
  while [[ -n "$rest" ]]; do
    alias="${rest%%,*}"
    rest="${rest#"$alias"}"
    rest="${rest#,}"
    [[ -n "$alias" ]] && alias_count=$((alias_count + 1))
  done
  if [[ "$alias_count" -ne 0 ]]; then
    printf 'empty aliases column produced an alias\n' >&2
    return 1
  fi
  printf 'prewarm inventory self-test passed\n'
}

if [[ "${1:-}" == "--self-test" ]]; then
  inventory_self_test
  exit $?
fi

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
  local alias rest="$aliases"
  while [[ -n "$rest" ]]; do
    alias="${rest%%,*}"
    rest="${rest#"$alias"}"
    rest="${rest#,}"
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
while IFS= read -r line || [[ -n "$line" ]]; do
  [[ -z "$line" || "$line" == \#* || "$line" == canonical$'\t'* ]] && continue
  if ! parse_inventory_row "$line"; then
    printf 'inventory row must have 5 columns: %s\n' "$line" >&2
    exit 1
  fi
  if [[ ! "$digest" =~ ^[0-9a-f]{64}$ ]]; then
    printf 'inventory digest is not sha256 hex: %s\n' "$canonical" >&2
    exit 1
  fi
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
      local_aliases="$aliases"
      while [[ -n "$local_aliases" ]]; do
        alias="${local_aliases%%,*}"
        local_aliases="${local_aliases#"$alias"}"
        local_aliases="${local_aliases#,}"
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
