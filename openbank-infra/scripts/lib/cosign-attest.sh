# shellcheck shell=bash
# ---------------------------------------------------------------------------------------
# Shared cosign SBOM-attestation helper (ADR-0029 / ADR-0030 D4).
#
# Source this from any script that pushes an openbank-* image to ECR:
#
#     . "$(dirname "$0")/lib/cosign-attest.sh"
#     cosign_sign_and_attest "$IMAGE" "$PLATFORM"
#
# Why this exists: the attest logic was copy-pasted into some producers and simply
# absent from others, so several fleet images were pushed SIGNED but UNATTESTED.
# kyverno's verify-openbank-image-sbom-attestation ClusterPolicy is Enforce — an
# unattested image is admitted never, so the gap only surfaces when a pod happens to
# reschedule, long after the push that caused it.
#
# Three invariants this helper exists to hold:
#
#   1. --platform is ALWAYS passed to `trivy image`. trivy defaults to linux/amd64 for
#      REMOTE (registry) scans regardless of host arch. Fleet images are built
#      linux/arm64 (Graviton nodes), so an unqualified `trivy image` fails with
#      "no child with platform linux/amd64 in index" — and every caller that only
#      checked the exit code turned that into a skipped attestation.
#   2. A failed attestation is FATAL (return 1). The image is verified with
#      `cosign verify-attestation` after the fact, so "attest exited 0" is not taken
#      on trust. A silently-unattested image is an image that cannot be deployed.
#   3. The SBOM is proven substantive BEFORE it is attested, and the post-attest verify
#      is bound to the envelope THIS run pushed. `cosign attest` APPENDS an envelope to
#      the image's `.att` tag rather than replacing, and `cosign verify-attestation`
#      passes when ANY envelope verifies — so an unqualified verify can be reporting on
#      a previous build's good SBOM while the envelope just pushed is empty. cosign v2
#      offers no "verify the newest envelope" flag (--policy is any-match too), so the
#      binding compares the complete intended predicate, including its fresh serial number.
#
# cosign v2 is pinned ON PURPOSE: kyverno 3.2.6 discovers signatures/attestations only
# via the legacy `sha256-<digest>.sig` / `.att` tag scheme. cosign v3 writes OCI 1.1
# referrers kyverno cannot find, so a v3-signed image fails an Enforce policy. Revisit
# once kyverno can verify referrers (ADR-0029, issue #770).
# ---------------------------------------------------------------------------------------

COSIGN_KEY="${COSIGN_KEY:-awskms:///alias/openbank-cosign-signing}"
COSIGN_VERSION="${COSIGN_VERSION:-v2.4.3}"

# Echo a cosign v2.x binary path: reuse one on PATH if it is v2, else fetch the pinned
# release to a cache path. Returns non-zero (and echoes nothing) if no v2 binary can be
# obtained.
resolve_cosign_v2() {
  if command -v cosign >/dev/null 2>&1 \
     && cosign version 2>/dev/null | grep -Eq 'GitVersion:[[:space:]]*v2\.'; then
    command -v cosign
    return 0
  fi
  local os arch bin
  os="$(uname -s | tr '[:upper:]' '[:lower:]')"
  case "$(uname -m)" in
    aarch64 | arm64) arch=arm64 ;;
    x86_64 | amd64) arch=amd64 ;;
    *) return 1 ;;
  esac
  bin="${TMPDIR:-/tmp}/cosign-${COSIGN_VERSION}-${os}-${arch}"
  if [ ! -x "$bin" ]; then
    curl -fsSL -o "$bin" \
      "https://github.com/sigstore/cosign/releases/download/${COSIGN_VERSION}/cosign-${os}-${arch}" \
      2>/dev/null && chmod +x "$bin" || return 1
  fi
  printf '%s\n' "$bin"
}

# assert_cyclonedx_sbom <sbom-file>
#
# Fail unless the file is a substantive CycloneDX document. trivy can exit 0 having
# written a truncated or component-less BOM (a partial scan, a disk-full write, a broken
# image index); attesting one produces provenance that is technically present and
# substantively worthless — exactly the "silently-bad provenance step" this helper exists
# to stop. Echoes the BOM serialNumber on success; it is unique per trivy run, which is
# what lets the post-attest verify below bind to THIS run's envelope.
assert_cyclonedx_sbom() {
  local sbom="$1" format components serial

  if ! jq -e . "$sbom" >/dev/null 2>&1; then
    echo "ERROR: ${sbom} is not valid JSON — trivy produced a truncated SBOM." >&2
    return 1
  fi
  format="$(jq -r '.bomFormat // empty' "$sbom")"
  if [ "$format" != "CycloneDX" ]; then
    echo "ERROR: ${sbom} has bomFormat='${format}', expected 'CycloneDX'." >&2
    return 1
  fi
  # Type-check before counting: jq's `length` is defined on every type, so a scalar
  # `.components` ("scan_failed", 5) would report a non-zero "count" and sail through.
  components="$(jq -r 'if (.components | type) == "array" then (.components | length) else 0 end' "$sbom")"
  if [ "$components" -lt 1 ]; then
    echo "ERROR: ${sbom} has no components array, or it is empty — refusing to attest" >&2
    echo "       an SBOM that inventories nothing." >&2
    return 1
  fi
  serial="$(jq -r '.serialNumber // empty' "$sbom")"
  if [ -z "$serial" ]; then
    echo "ERROR: ${sbom} carries no serialNumber — the attestation could not be bound" >&2
    echo "       to this run, so it would not be provable. Refusing to attest." >&2
    return 1
  fi

  echo "    SBOM sane: ${components} components, serialNumber=${serial}" >&2
  printf '%s\n' "$serial"
}

# read_image_manifest <image-ref>
#
# Print the raw manifest the registry serves for <image-ref> (tag or digest) WITHOUT resolving a
# platform — i.e. exactly the document Kyverno's loader fetches. `docker buildx imagetools` is
# present on every producer (they all push with buildx); crane is the fallback. Returns non-zero
# if neither can read it. Kept as its own function so the self-test can stub the registry.
read_image_manifest() {
  local image="$1"
  if docker buildx version >/dev/null 2>&1; then
    docker buildx imagetools inspect --raw "$image" && return 0
  fi
  if command -v crane >/dev/null 2>&1; then
    crane manifest "$image" && return 0
  fi
  return 1
}

# assert_single_image_manifest <image-ref>
#
# Refuse to sign or attest an image whose pushed manifest is an INDEX (OCI image index or docker
# manifest list), #11573. Kyverno's CEL ImageValidatingPolicy loader resolves an index with no
# platform option, i.e. to the go-containerregistry default child linux/amd64; our images are
# arm64-only, so the policy ERRORS, and under Deny+Fail that denies every Pod using the image
# (admin-ui, #11437). buildx produces an index whenever the docker-container driver attaches its
# own provenance/SBOM attestation, so whether a given `buildx build --push` does depends on the
# builder driver — only reading the pushed manifest decides it.
#
# Accepted: application/vnd.oci.image.manifest.v1+json and
# application/vnd.docker.distribution.manifest.v2+json (both in the running fleet). mediaType is
# OPTIONAL in an OCI manifest, so a document without one is classified by shape: `.manifests`
# means index, `.config` + `.layers` means image manifest. Anything else, or an unreadable
# manifest, is refused: `cosign sign` must read the same manifest a moment later, so an
# unreadable one cannot be signed anyway, and failing here says why.
assert_single_image_manifest() {
  local image="$1" raw media
  if [ -z "$image" ]; then
    echo "ERROR: assert_single_image_manifest requires <image>." >&2
    return 1
  fi
  if ! raw="$(read_image_manifest "$image" 2>/dev/null)" || [ -z "$raw" ]; then
    echo "ERROR: could not read the pushed manifest of ${image} (docker buildx imagetools /" >&2
    echo "       crane) — cannot prove it is a single image manifest. Refusing to sign." >&2
    return 1
  fi
  if ! media="$(printf '%s' "$raw" | jq -r '
        if (.mediaType // "") != "" then .mediaType
        elif (.manifests | type) == "array" then "index(no mediaType)"
        elif (.config | type) == "object" and (.layers | type) == "array"
          then "application/vnd.oci.image.manifest.v1+json"
        else "unrecognised(no mediaType)" end' 2>/dev/null)"; then
    echo "ERROR: the manifest of ${image} is not valid JSON. Refusing to sign." >&2
    return 1
  fi
  case "$media" in
    application/vnd.oci.image.manifest.v1+json | \
    application/vnd.docker.distribution.manifest.v2+json)
      echo "    single image manifest (${media})" >&2
      return 0 ;;
  esac
  echo "ERROR: ${image} was pushed as '${media}', not a single image manifest (#11573)." >&2
  echo "       Kyverno's SBOM ImageValidatingPolicy resolves an index as linux/amd64 and, under" >&2
  echo "       Deny, blocks every Pod using an arm64-only image. Rebuild with ONE --platform and" >&2
  echo "       'docker buildx build --provenance=false --sbom=false'. Refusing to sign." >&2
  return 1
}

# cosign_attest_sbom <image-ref> <platform> [cosign-bin]
#
# Generate a CycloneDX SBOM for the image with trivy, check it is substantive, bind it to
# the image digest with `cosign attest`, then PROVE that this run's envelope landed with
# `cosign verify-attestation`. Returns 0 only if that envelope is verifiable afterwards;
# returns 1 on any failure.
# Export the selected platform by digest without starting the image.
supplement_image_inventory() {
  local helper_dir="${BASH_SOURCE[0]%/*}"
  (
    set -o pipefail
    local image="$1" platform="$2" sbom="$3" container="" merged
    local retain_after_pull=false previous=""
    local retained_file="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/cosign-inventory-retained-image"
    [[ "$image" =~ @sha256:[0-9a-f]{64}$ ]] || return 1
    merged="$(mktemp "${sbom}.merged.XXXXXX")" || return 1

    cleanup_inventory_export() {
      local result="$?"
      if [ -n "$container" ]; then
        docker rm -v "$container" >/dev/null || result=1
      fi
      rm -f "$merged" || result=1
      exit "$result"
    }
    trap cleanup_inventory_export EXIT

    # Hosted fleet builds export many images in sequence. Reclaim only a digest this
    # extraction brought into the ephemeral runner, keeping any previously cached image.
    # Reclaim it one image LATE: fleet images share their base layers, and removing each one
    # before the next pull makes docker download that base again for every service. Measured
    # on a 77-image run: 16.1 GB pulled where 6.2 GB was distinct, all billed as registry
    # internet egress. Leaving one image behind bounds the disk and keeps the base.
    if [ "${COSIGN_REMOVE_PULLED_INVENTORY_IMAGE:-false}" = true ] &&
       ! docker image inspect "$image" >/dev/null 2>&1; then
      retain_after_pull=true
    fi
    docker pull --platform "$platform" "$image" >/dev/null || return 1
    if [ "$retain_after_pull" = true ]; then
      [ ! -f "$retained_file" ] || previous="$(cat "$retained_file")"
      printf '%s\n' "$image" > "$retained_file" || return 1
      if [[ "$previous" =~ @sha256:[0-9a-f]{64}$ ]] && [ "$previous" != "$image" ] &&
         docker image inspect "$previous" >/dev/null 2>&1; then
        # Only disk is at stake, and the image at fault is not the one being attested.
        docker image rm "$previous" >/dev/null ||
          echo "WARNING: could not reclaim ${previous}; continuing." >&2
      fi
    fi
    container="$(docker create --platform "$platform" "$image")" || return 1
    docker export "$container" | python3 "$helper_dir/merge-image-inventory.py" "$sbom" > "$merged" || return 1
    mv "$merged" "$sbom"
  )
}

cosign_attest_sbom() {
  local image="$1" platform="$2" bin="${3:-}"
  local sbom serial envelopes subject_digest=""

  if [ -z "$image" ] || [ -z "$platform" ]; then
    echo "ERROR: cosign_attest_sbom requires <image> <platform>." >&2
    return 1
  fi

  if [ -z "$bin" ]; then
    bin="$(resolve_cosign_v2 || true)"
  fi
  if [ -z "$bin" ]; then
    echo "ERROR: cosign v2 unavailable — cannot attest ${image}." >&2
    return 1
  fi
  if ! command -v trivy >/dev/null 2>&1; then
    echo "ERROR: trivy unavailable — cannot generate the SBOM for ${image}." >&2
    return 1
  fi
  if ! command -v jq >/dev/null 2>&1; then
    echo "ERROR: jq unavailable — cannot check the SBOM or bind the attestation to it." >&2
    return 1
  fi

  # Never attest an index (#11573) — auto-deploy reaches this function without
  # cosign_sign_and_attest, so the guard lives on both entry points.
  assert_single_image_manifest "$image" || return 1

  sbom="${TMPDIR:-/tmp}/$(echo "$image" | tr '/:@' '___').cdx.json"

  # --platform is REQUIRED here — see the header note. Do not "simplify" it away.
  echo "==> trivy image --platform ${platform} (cyclonedx) ${image}"
  if ! trivy image --platform "$platform" --format cyclonedx --output "$sbom" "$image"; then
    echo "ERROR: trivy SBOM generation failed for ${image} (platform=${platform})." >&2
    return 1
  fi

  # Check the SBOM BEFORE attesting: a junk predicate that reaches `cosign attest` is
  # permanent — the envelope cannot be un-pushed, only outlived by the next real build.
  if [ "${COSIGN_EMBEDDED_INVENTORY:-false}" = true ]; then
    if ! supplement_image_inventory "$image" "$platform" "$sbom"; then
      echo "ERROR: Could not verify packaged libraries for the image inventory." >&2
      return 1
    fi
  fi
  serial="$(assert_cyclonedx_sbom "$sbom")" || return 1

  echo "==> cosign attest (cyclonedx) ${image}"
  if ! COSIGN_YES=true "$bin" attest --key "$COSIGN_KEY" --type cyclonedx \
       --predicate "$sbom" "$image"; then
    echo "ERROR: cosign attest failed for ${image}." >&2
    return 1
  fi

  # Never trust `attest` exit 0 alone: verify the attestation is actually discoverable
  # the same way kyverno will discover it at admission.
  echo "==> cosign verify-attestation ${image}"
  if ! envelopes="$(COSIGN_YES=true "$bin" verify-attestation --key "$COSIGN_KEY" \
       --type cyclonedx "$image" 2>/dev/null)"; then
    echo "ERROR: cosign verify-attestation failed for ${image} — the attestation did not land." >&2
    return 1
  fi

  # Verify the entire intended predicate, including its fresh serial number.
  if [[ "$image" =~ @sha256:([0-9a-f]{64})$ ]]; then
    subject_digest="${BASH_REMATCH[1]}"
  fi
  if ! printf '%s\n' "$envelopes" | jq -e -s --slurpfile intended "$sbom" --arg digest "$subject_digest" '
       any(.[] | if type == "array" then .[] else . end;
           (try (.payload | @base64d | fromjson | (.predicate == $intended[0] and
             ($digest == "" or any(.subject[]?; .digest.sha256 == $digest)))) catch false))
       ' >/dev/null 2>&1; then
    echo "ERROR: cosign verified no envelope matching this run's complete SBOM." >&2
    return 1
  fi

  echo "    attested + verified SBOM (key=${COSIGN_KEY}, serialNumber=${serial})"
  return 0
}

# cosign_attest_slsa_provenance <image-ref> [cosign-bin]
#
# Attest SLSA build provenance (predicateType https://slsa.dev/provenance/v0.2) for the image:
# which repo, commit, workflow and run built it — the claim the signature and SBOM attestation do
# NOT carry (they prove "ours" and "known contents", not "built by OUR CI from THIS commit",
# ADR-0030 D4, #8590 #14). The predicate is built by build-slsa-provenance.py from the GITHUB_*
# env, attested with the same KMS key, and then PROVEN to have landed with verify-attestation
# bound to this run's buildInvocationId (the .att tag is append-only — an unqualified verify can
# be reporting on an older envelope, see cosign_attest_sbom).
#
# GitHub-Actions-only: outside CI (a break-glass manual push) there is no trustworthy invocation
# record, so the function SKIPS with a notice and returns 0. In CI a failure is FATAL (return 1).
cosign_attest_slsa_provenance() {
  local image="$1" bin="${2:-}"
  local predicate invocation_id envelopes

  if [ "${GITHUB_ACTIONS:-}" != "true" ]; then
    echo "    skipping SLSA provenance attestation for ${image} — not in GitHub Actions;"
    echo "    a manual push has no CI invocation to attest (signature + SBOM still gate it)."
    return 0
  fi

  if [ -z "$image" ]; then
    echo "ERROR: cosign_attest_slsa_provenance requires <image>." >&2
    return 1
  fi
  if [ -z "$bin" ]; then
    bin="$(resolve_cosign_v2 || true)"
  fi
  if [ -z "$bin" ]; then
    echo "ERROR: cosign v2 unavailable — cannot attest SLSA provenance for ${image}." >&2
    return 1
  fi

  local builder
  builder="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/build-slsa-provenance.py"
  predicate="${TMPDIR:-/tmp}/$(echo "$image" | tr '/:@' '___').slsa.json"

  echo "==> build SLSA provenance predicate ${image}"
  if ! python3 "$builder" --output "$predicate"; then
    echo "ERROR: SLSA predicate build failed for ${image}." >&2
    return 1
  fi
  invocation_id="$(jq -r '.metadata.buildInvocationId' "$predicate")"

  echo "==> cosign attest (slsaprovenance) ${image}"
  local attest_out
  attest_out="$(mktemp "${TMPDIR:-/tmp}/cosign-slsa-attest.XXXXXX")"
  if ! COSIGN_YES=true "$bin" attest --key "$COSIGN_KEY" --type slsaprovenance \
       --predicate "$predicate" "$image" >"$attest_out" 2>&1; then
    # Immutable-tag ECR repositories (ecr_immutable_repositories) reject the push of the
    # sha256-<digest>.att tag once the cyclonedx attestation has created it: cosign's legacy
    # attestation model APPENDS to that one tag, so the second (SLSA) attestation dies with
    # `TAG_INVALID ... tag is immutable` (#8981). That is a registry constraint, not a missing
    # attestation capability. No admission policy currently checks SLSA (removed, #9805 item
    # 4), so an image without the SLSA envelope still deploys (signature + SBOM policies are
    # Enforce and stay fatal above). NOTE: while the Audit SLSA policy existed this premise was
    # FALSE — Kyverno v1.12.5 let an Audit failure deny ~75 % of Pod creates. Re-examine this
    # tolerance before that policy returns. Tolerate exactly this signature; every other
    # failure is fatal.
    if grep -q 'TAG_INVALID' "$attest_out" && grep -qi 'immutable' "$attest_out"; then
      echo "WARNING: SLSA attestation for ${image} rejected by the immutable-tag repository" >&2
      echo "         (TAG_INVALID: the .att tag already exists from the SBOM attestation and" >&2
      echo "         cosign legacy attest must append to it). Tolerated: the kyverno SLSA" >&2
      echo "         provenance policy is Audit-only, so deploy is not gated on this envelope;" >&2
      echo "         signature + SBOM attestations landed and remain enforced. Tracked as #8981." >&2
      rm -f "$attest_out"
      return 0
    fi
    echo "ERROR: cosign attest (slsaprovenance) failed for ${image}." >&2
    cat "$attest_out" >&2
    rm -f "$attest_out"
    return 1
  fi
  rm -f "$attest_out"

  echo "==> cosign verify-attestation (slsaprovenance) ${image}"
  # Bounded re-read: the envelope was just appended to the .att tag, and one auto-deploy run
  # (#13587) failed this verify ~2 s after a successful attest while its sibling services
  # passed. A retry only re-reads; the run-binding check below still decides. stderr is kept
  # so the next failure names its cause instead of reading as "did not land".
  local verify_err attempt
  verify_err="$(mktemp "${TMPDIR:-/tmp}/cosign-slsa-verify.XXXXXX")"
  for attempt in 1 2 3; do
    if envelopes="$(COSIGN_YES=true "$bin" verify-attestation --key "$COSIGN_KEY" \
         --type slsaprovenance "$image" 2>"$verify_err")"; then
      break
    fi
    if [ "$attempt" -eq 3 ]; then
      echo "ERROR: cosign verify-attestation (slsaprovenance) failed for ${image} — the attestation did not land." >&2
      sed 's/^/       /' "$verify_err" >&2
      rm -f "$verify_err"
      return 1
    fi
    sleep "${COSIGN_VERIFY_RETRY_SECONDS:-5}"
  done
  rm -f "$verify_err"

  # Bind the verify to THIS run: require our buildInvocationId among the verified envelopes
  # (same append-only .att trap as the SBOM binding above — any-match is not proof).
  # CASING TRAP (measured against cosign v2.4.3, run 33984244416 + local repro): cosign does
  # NOT embed the predicate verbatim — it parses it into its Go struct and re-marshals, and
  # the struct's json tag is `buildInvocationID` (capital D), not the SLSA v0.2 spec spelling
  # `buildInvocationId`. The envelope therefore carries `buildInvocationID` and a binding on
  # the spec spelling matches nothing. Accept both spellings.
  if ! printf '%s\n' "$envelopes" | jq -e -s --arg id "$invocation_id" \
       '[ .[] | try (.payload | @base64d | fromjson
          | .predicate.metadata | (.buildInvocationId // .buildInvocationID)) catch empty ]
        | index($id) != null' >/dev/null 2>&1; then
    echo "ERROR: cosign verify-attestation for ${image} verified no envelope carrying this" >&2
    echo "       run's provenance (buildInvocationId=${invocation_id})." >&2
    return 1
  fi

  echo "    attested + verified SLSA provenance (key=${COSIGN_KEY}, run=${invocation_id})"
  return 0
}

# cosign_attest_platform_scan <digest-ref> <receipt-json> [cosign-bin]
#
# Sign the compact vulnerability-gate receipt with the existing image-signing key. The
# receipt deliberately carries a full report hash and counts, not private registry URLs or
# raw vulnerability inventory that could reach a public transparency log. The image remains
# untagged until the exact newly signed predicate is independently discoverable by verification.
cosign_attest_platform_scan() {
  local image="$1" receipt="$2" bin="${3:-}"
  local type="https://open-bank.tech/attestations/vulnerability-scan/v1"
  local digest envelopes attempt verify_err

  if [[ ! "$image" =~ @sha256:([0-9a-f]{64})$ ]]; then
    echo "ERROR: platform scan attestation requires an exact image digest." >&2
    return 1
  fi
  digest="${BASH_REMATCH[1]}"
  if ! jq -e --arg digest "sha256:${digest}" --arg type "$type" '
       .schemaVersion == 1 and .predicateType == $type and .imageDigest == $digest and
       .gate.status == "passed" and .gate.severity == "CRITICAL" and .gate.ignoreUnfixed == true and
       (.reportSha256 | type == "string" and test("^[0-9a-f]{64}$")) and
       (.sourceSha | type == "string" and test("^[0-9a-f]{40}$")) and
       (.runId | type == "number" and . > 0) and (.runNumber | type == "number" and . > 0) and
       (.attempt | type == "number" and . > 0)' "$receipt" >/dev/null; then
    echo "ERROR: invalid or mismatched platform vulnerability scan receipt." >&2
    return 1
  fi
  if [ -z "$bin" ]; then
    bin="$(resolve_cosign_v2 || true)"
  fi
  if [ -z "$bin" ]; then
    echo "ERROR: cosign v2 unavailable — cannot attest platform scan receipt." >&2
    return 1
  fi
  assert_single_image_manifest "$image" || return 1

  if ! COSIGN_YES=true "$bin" attest --key "$COSIGN_KEY" --type "$type" \
       --predicate "$receipt" "$image"; then
    echo "ERROR: cosign platform scan attestation failed." >&2
    return 1
  fi

  verify_err="$(mktemp "${TMPDIR:-/tmp}/cosign-platform-scan-verify.XXXXXX")"
  for attempt in 1 2 3; do
    if envelopes="$(COSIGN_YES=true "$bin" verify-attestation --key "$COSIGN_KEY" \
         --type "$type" "$image" 2>"$verify_err")" &&
       printf '%s\n' "$envelopes" | jq -e -s --slurpfile intended "$receipt" --arg digest "$digest" --arg type "$type" '
          any(.[] | if type == "array" then .[] else . end;
            (try (.payload | @base64d | fromjson | (.predicate == $intended[0] and
              .predicateType == $type and any(.subject[]?; .digest.sha256 == $digest))) catch false))
       ' >/dev/null 2>&1; then
      rm -f "$verify_err"
      echo "    attested + verified exact platform vulnerability scan receipt"
      return 0
    fi
    if [ "$attempt" -lt 3 ]; then
      sleep "${COSIGN_VERIFY_RETRY_SECONDS:-5}"
    fi
  done
  echo "ERROR: cosign verified no envelope matching this run's exact platform scan receipt and subject." >&2
  sed 's/^/       /' "$verify_err" >&2
  rm -f "$verify_err"
  return 1
}

# cosign_sign_and_attest <image-ref> <platform>
#
# The full provenance pass a producer needs: sign the image, then attest its SBOM.
# HARD FAILS (return 1) if either step does not land — kyverno's signature policy AND
# its SBOM-attestation policy are both Enforce, so an image missing either is
# undeployable and must fail the build that produced it, loudly, at push time.
cosign_sign_and_attest() {
  local image="$1" platform="$2"
  local bin

  bin="$(resolve_cosign_v2 || true)"
  if [ -z "$bin" ]; then
    echo "ERROR: cosign v2 unavailable — ${image} would be pushed UNSIGNED + UNATTESTED" >&2
    echo "       and rejected at admission. Install cosign v2.x or set COSIGN_VERSION." >&2
    return 1
  fi

  # Before the signature: a signed index is permanent in the .sig tag (#11573).
  assert_single_image_manifest "$image" || return 1

  echo "==> cosign sign ${image} (tag-based, $("$bin" version 2>/dev/null | awk '/GitVersion/{print $2}'))"
  if ! COSIGN_YES=true "$bin" sign --key "$COSIGN_KEY" "$image"; then
    echo "ERROR: cosign sign failed for ${image}." >&2
    return 1
  fi
  echo "    signed (key=${COSIGN_KEY})"

  cosign_attest_sbom "$image" "$platform" "$bin" || return 1
  cosign_attest_slsa_provenance "$image" "$bin" || return 1
  return 0
}
