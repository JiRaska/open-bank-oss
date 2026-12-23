#!/usr/bin/env bash
# Build the owned Java 25 golden runtime and its debug sibling (ADR-0410).
#
# Dockerfile.deploy FROMs openbank-golden-runtime:local. The deploy builder uses the
# docker-container driver, which cannot FROM a daemon-local tag, so this script also
# exports OCI layouts that producers pass as named build contexts.
#
# Usage:
#   build-golden-runtime.sh [--platform linux/arm64[,linux/amd64]] [--oci-dir DIR] [--load|--no-load]
#   build-golden-runtime.sh --historical-rebuild --no-load --oci-dir NEW_DIR [--platform PLATFORM]
# Historical exports are local-only, use separate layout names, and never load deploy tags.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
CONTEXT="${ROOT}/openbank-infra/docker/golden-runtime"
DOCKERFILE="${CONTEXT}/Dockerfile"
RUNTIME_REF="openbank-golden-runtime:local"
DEBUG_REF="openbank-golden-runtime:local-debug"

host_arch="$(uname -m)"
case "$host_arch" in
  arm64|aarch64) default_platform="linux/arm64" ;;
  x86_64|amd64) default_platform="linux/amd64" ;;
  *) echo "unsupported host arch ${host_arch}" >&2; exit 1 ;;
esac

PLATFORM="${PLATFORM:-$default_platform}"
OCI_DIR=""
LOAD=1
HISTORICAL=0

while [ "$#" -gt 0 ]; do
  case "$1" in
    --platform) PLATFORM="$2"; shift 2 ;;
    --oci-dir) OCI_DIR="$2"; shift 2 ;;
    --load) LOAD=1; shift ;;
    --no-load) LOAD=0; shift ;;
    --historical-rebuild) HISTORICAL=1; shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

if [ ! -f "$DOCKERFILE" ]; then
  echo "missing golden runtime Dockerfile: $DOCKERFILE" >&2
  exit 1
fi

# Every ordinary caller (including local build-and-push) must prove the archived
# security metadata is fresh before any Docker build or normal OCI export.
# Historical reconstruction deliberately cannot load deploy tags, use normal
# layout names, overwrite an existing output, or run in a CI environment.
if [ "$HISTORICAL" -eq 1 ]; then
  if [ -n "${CI:-}${GITHUB_ACTIONS:-}" ] || [ "$LOAD" -ne 0 ] || [ -z "$OCI_DIR" ] \
     || [ -e "$OCI_DIR" ] || [ -L "$OCI_DIR" ]; then
    echo 'Historical rebuild requires a local non-CI invocation, --no-load and a new --oci-dir.' >&2
    exit 2
  fi
  python3 "$CONTEXT/check-debian-snapshot-freshness.py" --allow-expired
else
  python3 "$CONTEXT/check-debian-snapshot-freshness.py"
fi

build_target() {
  local target="$1"
  local tag="$2"
  local output_args=()
  if [ "$LOAD" -eq 1 ]; then
    # Multi-platform images cannot be loaded into the daemon. Callers that need
    # both architectures export OCI layouts and load one platform at a time.
    if [[ "$PLATFORM" == *,* ]]; then
      echo "refusing --load for multi-platform build ${PLATFORM}" >&2
      exit 2
    fi
    output_args=(--load)
  else
    output_args=(--output type=cacheonly)
  fi
  docker buildx build \
    --platform "$PLATFORM" \
    --provenance=false \
    --sbom=false \
    --target "$target" \
    -t "$tag" \
    "${output_args[@]}" \
    -f "$DOCKERFILE" \
    "$CONTEXT"
}

export_oci() {
  local target="$1"
  local dest="$2"
  local tar="${dest}.tar"
  rm -rf "$dest" "$tar"
  mkdir -p "$dest"
  docker buildx build \
    --platform "$PLATFORM" \
    --provenance=false \
    --sbom=false \
    --target "$target" \
    --output "type=oci,dest=${tar}" \
    -f "$DOCKERFILE" \
    "$CONTEXT"
  tar -xf "$tar" -C "$dest"
  rm -f "$tar"
}

if [ "$HISTORICAL" -eq 1 ]; then
  mkdir "$OCI_DIR"
  export_oci runtime "$OCI_DIR/historical-runtime"
  export_oci debug "$OCI_DIR/historical-debug"
  echo "Historical OCI layouts under ${OCI_DIR}; no local deploy tags or normal build contexts were produced."
  exit 0
fi

echo "building golden runtime for ${PLATFORM}"
build_target runtime "$RUNTIME_REF"
build_target debug "$DEBUG_REF"

if [ -n "$OCI_DIR" ]; then
  mkdir -p "$OCI_DIR"
  export_oci runtime "${OCI_DIR}/runtime"
  export_oci debug "${OCI_DIR}/debug"
  echo "exported OCI contexts under ${OCI_DIR}"
fi

if [ "$LOAD" -eq 1 ]; then
  docker run --rm --platform "${PLATFORM%%,*}" "$RUNTIME_REF" java -Xshare:on -version
  docker run --rm --platform "${PLATFORM%%,*}" "$RUNTIME_REF" java -XX:+UseZGC -Xshare:on -version
  props="$(docker run --rm --platform "${PLATFORM%%,*}" "$RUNTIME_REF" java -XX:+UseZGC -XshowSettings:properties -version 2>&1)"
  grep -q 'native.encoding = UTF-8' <<< "$props"
  grep -q 'sun.jnu.encoding = UTF-8' <<< "$props"
  if docker run --rm --platform "${PLATFORM%%,*}" --entrypoint /bin/sh "$RUNTIME_REF" -c 'echo shell' >/dev/null 2>&1; then
    echo "deploy runtime still has a shell" >&2
    exit 1
  fi
fi

echo "golden runtime ready: ${RUNTIME_REF} (debug ${DEBUG_REF})"
