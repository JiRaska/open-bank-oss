#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
#
# Build + push an OpenBank Quarkus service image — the generic counterpart to
# build-push-admin-ui.sh.
#
# WHY NOT `docker build -f openbank-<svc>/Dockerfile`: that Dockerfile runs a full
# Gradle build *inside* the image. It (a) re-downloads the Gradle distribution and
# every dependency on each build (a single slow/timed-out fetch fails the whole image
# — observed: `gradle.wrapper.Install.forceFetch: Read timed out`), and (b) is ~5x
# slower than reusing the host's warm Gradle cache. This script builds the fast-jar on
# the HOST and bakes the resulting `quarkus-app/` layout into a tiny JRE runtime image
# — byte-for-byte the same artifact the Dockerfile's runtime stage produces, just
# reliable and fast. CI (warm network + remote cache) can still use the in-image
# Dockerfile; this is the path for a developer/operator deploy from a laptop.
#
# Usage:
#   openbank-infra/scripts/build-push-service.sh <service> [--bump]
#     <service>  short name (`account`, `ledger`) OR full module dir
#                (`openbank-account-service`); resolved against the filesystem.
#     --bump     also rewrite the service's image tag in openbank-infra/gitops/
#                (commit + push the gitops repo/branch ArgoCD watches to deploy).
set -euo pipefail

SVC_ARG="${1:?usage: build-push-service.sh <service> [--bump]}"; shift || true
BUMP=0; [ "${1:-}" = "--bump" ] && BUMP=1

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"; cd "$REPO_ROOT"
ECR_REGISTRY="${ECR_REGISTRY:-265175468565.dkr.ecr.eu-north-1.amazonaws.com}"
AWS_REGION="${AWS_REGION:-eu-north-1}"
export AWS_PROFILE="${AWS_PROFILE:-openbank}"
PLATFORM="${PLATFORM:-linux/arm64}"

# Resolve the Gradle module directory from the (possibly short) service name.
DIR=""
for cand in "openbank-${SVC_ARG}-service" "openbank-${SVC_ARG}" "${SVC_ARG}"; do
  if [ -f "${cand}/build.gradle.kts" ]; then DIR="$cand"; break; fi
done
[ -n "$DIR" ] || { echo "ERROR: no Gradle module found for '${SVC_ARG}' (tried openbank-${SVC_ARG}-service, openbank-${SVC_ARG})" >&2; exit 2; }

MODULE=":${DIR}"
ECR_REPO="$DIR"
GIT_SHA="$(git rev-parse --short HEAD)"
# Mark the tag -dirty if the service or the shared lib has uncommitted changes, so a
# laptop build never masquerades as a clean commit.
if ! git diff --quiet HEAD -- "$DIR" openbank-libs 2>/dev/null; then GIT_SHA="${GIT_SHA}-dirty"; fi
TAG="sandbox-${GIT_SHA}"
IMAGE="${ECR_REGISTRY}/${ECR_REPO}:${TAG}"

echo "==> service : ${DIR}"
echo "    image   : ${IMAGE}"
echo "    platform: ${PLATFORM}"

# 1. Build the fast-jar on the host (warm Gradle cache, real network).
echo "==> gradle ${MODULE}:quarkusBuild (fast-jar)"
./gradlew "${MODULE}:verifyPackagedLibrarySbom" -Dquarkus.package.jar.type=fast-jar --console=plain -q
QA="${DIR}/build/quarkus-app"
[ -f "${QA}/quarkus-run.jar" ] || { echo "ERROR: fast-jar not produced at ${QA}/quarkus-run.jar" >&2; exit 1; }
# CycloneDX SBOM (schema 1.5, runtimeClasspath) — baked into the image and served
# live by libs SbomResource at /q/openbank/sbom. The explicit task above verifies
# original library bytes; it does not establish augmented-runtime or live identity.
BOM="${DIR}/build/reports/bom.json"
[ -f "$BOM" ] || { echo "ERROR: verified SBOM missing at ${BOM}" >&2; exit 1; }

# 2. Bake quarkus-app/ into a runtime image. EXPOSE is cosmetic (k8s uses the
#    Deployment containerPort); it comes from quarkus.http.port via service-port.py.
PORT="$(python3 "${REPO_ROOT}/.github/scripts/service-port.py" "${DIR}")"
CTX="$(mktemp -d)"; trap 'rm -rf "$CTX"' EXIT
cp -r "${QA}" "${CTX}/quarkus-app"
# Gradle produces quarkus-app files with 600 permissions (owner-only). The container
# runs as a non-root 'openbank' user who can't read them → ClassNotFoundException.
chmod -R a+r "${CTX}/quarkus-app"
# The runtime recipe is NOT written here. This script used to keep its own copy of it, and that
# copy had drifted into a THIRD definition of how an OpenBank image is made — unpinned (no digest)
# where the CI producers pinned one, and still on the musl base after #3354 moved the fleet to
# glibc, so a laptop deploy of fraud-service would have re-shipped the exact defect CI had just
# fixed. Copy the one file both CI producers copy, and append the same two variable parts they do.
cp "${REPO_ROOT}/.github/workflows/Dockerfile.deploy" "${CTX}/Dockerfile"
if [ -f "$BOM" ]; then
  mkdir -p "${CTX}/sbom"; cp "$BOM" "${CTX}/sbom/bom.json"; chmod a+r "${CTX}/sbom/bom.json"
  echo "COPY sbom/bom.json /app/sbom/bom.json" >> "${CTX}/Dockerfile"
  echo "ENV OPENBANK_SBOM_PATH=/app/sbom/bom.json" >> "${CTX}/Dockerfile"
fi
echo "EXPOSE ${PORT}" >> "${CTX}/Dockerfile"

# Build the owned golden runtime before the native-lib check and the image build.
# The docker-container builder cannot FROM a daemon-local tag, so the service build
# consumes the OCI layout as a named context.
GOLDEN_OCI="${CTX}/golden-oci"
bash "${REPO_ROOT}/.github/scripts/build-golden-runtime.sh" \
  --platform "$PLATFORM" --oci-dir "$GOLDEN_OCI"

# Resolve every bundled linux .so with the ELF loader inside the golden runtime —
# a musl/glibc mismatch is invisible to the build, to the health probes and to
# every test that runs on a glibc host (#3354).
python3 "${REPO_ROOT}/.github/scripts/verify-image-native-libs.py" \
  "${CTX}/quarkus-app/lib" --arch "${PLATFORM#linux/}"

echo "==> ECR login + buildx push"
aws ecr get-login-password --region "$AWS_REGION" | docker login --username AWS --password-stdin "$ECR_REGISTRY" >/dev/null
# A new service's ECR repository is declared nowhere, so its first push fails with
# `name unknown` after the whole build has already run (#3423). Shared with auto-deploy.yml's
# inline push path — the one where it was measured — so both producers behave identically.
AWS_REGION="$AWS_REGION" bash "${REPO_ROOT}/.github/scripts/ensure-ecr-repository.sh" "$ECR_REPO"
# --provenance=false --sbom=false: push ONE image manifest, never an OCI index (#11573).
# A docker-container builder otherwise attaches a provenance attestation and pushes an index,
# which the Kyverno SBOM policy resolves as linux/amd64 and denies. cosign-attest.sh refuses it.
docker buildx build --platform "$PLATFORM" --provenance=false --sbom=false \
  --build-context "openbank-golden-runtime:local=oci-layout://${GOLDEN_OCI}/runtime" \
  --metadata-file "${CTX}/push-metadata.json" -t "$IMAGE" --push "$CTX"
digest="$(jq -er '."containerimage.digest" | select(test("^sha256:[0-9a-f]{64}$"))' "${CTX}/push-metadata.json")"
image_subject="${ECR_REGISTRY}/${ECR_REPO}@${digest}"
echo "==> pushed ${IMAGE}"

# 2b. Sign the image AND attest its SBOM (ADR-0029/0030 supply-chain), via the shared helper
# so every producer does provenance identically. Trust root = AWS KMS key
# alias/openbank-cosign-signing; kyverno verifies against the matching public key.
#
# HARD FAILS on any provenance failure. Both kyverno policies (signature + SBOM attestation)
# are Enforce, so an image missing either is undeployable — its pods run until the next
# reschedule, then are denied admission forever. Failing the push that produced it is the
# only way an operator finds out at a time when it is still cheap to fix.
. "${REPO_ROOT}/openbank-infra/scripts/lib/cosign-attest.sh"

COSIGN_EMBEDDED_INVENTORY=true cosign_sign_and_attest "$image_subject" "$PLATFORM" || {
  echo "ERROR: ${IMAGE} pushed but NOT fully attested — it is NOT deployable." >&2
  echo "       Fix the provenance failure above and re-run; do not bump gitops to this tag." >&2
  exit 1
}

# 3. Optionally bump the gitops image tag.
if [ "$BUMP" -eq 1 ]; then
  MANIFEST="$(grep -rl "${ECR_REPO}:sandbox-" openbank-infra/gitops/components 2>/dev/null | head -1 || true)"
  if [ -n "$MANIFEST" ]; then
    sed -i.bak "s#${ECR_REPO}:sandbox-[A-Za-z0-9._-]*#${ECR_REPO}:${TAG}#g" "$MANIFEST" && rm -f "${MANIFEST}.bak"
    echo "==> bumped ${MANIFEST#${REPO_ROOT}/} -> ${TAG}"
    echo "    commit + push the gitops branch ArgoCD watches to roll the deployment."
  else
    echo "WARN: no gitops manifest references ${ECR_REPO}:sandbox-* — bump skipped" >&2
  fi
fi

echo "==> done."
