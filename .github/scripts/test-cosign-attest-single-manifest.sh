#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Self-test for assert_single_image_manifest in openbank-infra/scripts/lib/cosign-attest.sh
# (#11573). The registry read is stubbed by redefining read_image_manifest, so this runs offline.
# Known-positives (must REFUSE): OCI index, docker manifest list, index without mediaType,
# unreadable manifest, non-JSON. Known-negatives (must ACCEPT): OCI image manifest, docker v2
# manifest, OCI manifest without mediaType. Then end-to-end: cosign_sign_and_attest handed an
# index must return 1 WITHOUT ever invoking cosign (the signature is the permanent part).
set -uo pipefail

# shellcheck source=openbank-infra/scripts/lib/cosign-attest.sh
. openbank-infra/scripts/lib/cosign-attest.sh

STUB=""
read_image_manifest() {
  [ "$STUB" = "__unreadable__" ] && return 1
  printf '%s' "$STUB"
}

fail=0
check() { # <name> <want: accept|refuse> <manifest>
  local name="$1" want="$2" got
  STUB="$3"
  if assert_single_image_manifest "registry.example/img:tag" 2>/dev/null; then got=accept; else got=refuse; fi
  if [ "$got" = "$want" ]; then
    echo "ok   ${name}: ${got}"
  else
    echo "FAIL ${name}: want ${want}, got ${got}"
    fail=1
  fi
}

check "oci index" refuse \
  '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[]}'
check "docker manifest list" refuse \
  '{"schemaVersion":2,"mediaType":"application/vnd.docker.distribution.manifest.list.v2+json","manifests":[]}'
check "index without mediaType" refuse '{"schemaVersion":2,"manifests":[{"digest":"sha256:0"}]}'
check "unreadable manifest" refuse "__unreadable__"
check "not json" refuse "<html>denied</html>"
check "oci image manifest" accept \
  '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{},"layers":[]}'
check "docker v2 manifest" accept \
  '{"schemaVersion":2,"mediaType":"application/vnd.docker.distribution.manifest.v2+json","config":{},"layers":[]}'
check "oci manifest without mediaType" accept '{"schemaVersion":2,"config":{},"layers":[]}'

# End-to-end: the refusal happens BEFORE cosign runs.
calls="$(mktemp)"
fake="$(mktemp)"
printf '#!/bin/sh\necho "$@" >> %s\n' "$calls" > "$fake"
chmod +x "$fake"
resolve_cosign_v2() { printf '%s\n' "$fake"; }
STUB='{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[]}'
if cosign_sign_and_attest "registry.example/img:tag" linux/arm64 >/dev/null 2>&1; then
  echo "FAIL cosign_sign_and_attest accepted an index"; fail=1
elif [ -s "$calls" ]; then
  echo "FAIL cosign was invoked on an index: $(cat "$calls")"; fail=1
else
  echo "ok   cosign_sign_and_attest refuses an index before signing"
fi
if cosign_attest_sbom "registry.example/img:tag" linux/arm64 "$fake" >/dev/null 2>&1 \
   || [ -s "$calls" ]; then
  echo "FAIL cosign_attest_sbom did not refuse an index before attesting"; fail=1
else
  echo "ok   cosign_attest_sbom refuses an index before attesting"
fi
rm -f "$calls" "$fake"

# Custom scan receipts must match both the newly signed predicate and its exact digest. A
# previously valid attestation is not a success for this run's different scan receipt.
receipt_dir="$(mktemp -d)"
receipt="$receipt_dir/receipt.json"
receipt_bin="$receipt_dir/cosign"
export SCAN_STUB_CALLS="$receipt_dir/calls" SCAN_STUB_ENVELOPE="$receipt_dir/envelope.json"
export COSIGN_VERIFY_RETRY_SECONDS=0
subject="$(printf 'a%.0s' {1..64})"
receipt_type="https://open-bank.tech/attestations/vulnerability-scan/v1"
jq -n --arg digest "sha256:${subject}" --arg type "$receipt_type" \
  '{schemaVersion:1,predicateType:$type,imageDigest:$digest,gate:{status:"passed",severity:"CRITICAL",ignoreUnfixed:true},
    reportSha256:("b"*64),sourceSha:("c"*40),runId:1,runNumber:2,attempt:1}' > "$receipt"
cat > "$receipt_bin" <<'STUBEOF'
#!/usr/bin/env bash
printf '%s\n' "$1" >> "$SCAN_STUB_CALLS"
case "$1" in
  attest) [ "${SCAN_STUB_FAIL_ATTEST:-0}" = 0 ] ;;
  verify-attestation) cat "$SCAN_STUB_ENVELOPE" ;;
  *) exit 1 ;;
esac
STUBEOF
chmod +x "$receipt_bin"
STUB='{"schemaVersion":2,"config":{},"layers":[]}'
scan_envelope() {
  local raw_subject="$1" raw_type="$2" run="$3"
  jq -n --slurpfile predicate "$receipt" --arg digest "$raw_subject" --arg type "$raw_type" --argjson run "$run" \
    '{payload:({predicate:($predicate[0] | .runId=$run),predicateType:$type,subject:[{digest:{sha256:$digest}}]}|tojson|@base64)}' \
    > "$SCAN_STUB_ENVELOPE"
}
scan_envelope "$subject" "$receipt_type" 1
if cosign_attest_platform_scan "registry.example/img@sha256:${subject}" "$receipt" "$receipt_bin"; then
  echo "ok   scan receipt attests and verifies the exact current predicate"
else
  echo "FAIL exact scan receipt rejected"; fail=1
fi
for mismatch in old-predicate wrong-subject wrong-type; do
  case "$mismatch" in
    old-predicate) scan_envelope "$subject" "$receipt_type" 99 ;;
    wrong-subject) scan_envelope "$(printf 'd%.0s' {1..64})" "$receipt_type" 1 ;;
    wrong-type) scan_envelope "$subject" 'https://example.invalid/other' 1 ;;
  esac
  if cosign_attest_platform_scan "registry.example/img@sha256:${subject}" "$receipt" "$receipt_bin" >/dev/null 2>&1; then
    echo "FAIL scan attestation accepted $mismatch"; fail=1
  else
    echo "ok   scan attestation refused $mismatch"
  fi
done
: > "$SCAN_STUB_CALLS"
export SCAN_STUB_FAIL_ATTEST=1
if cosign_attest_platform_scan "registry.example/img@sha256:${subject}" "$receipt" "$receipt_bin" >/dev/null 2>&1 \
   || grep -q '^verify-attestation$' "$SCAN_STUB_CALLS"; then
  echo "FAIL failed scan signing was treated as successful"; fail=1
else
  echo "ok   failed scan signing stops before verification"
fi
unset SCAN_STUB_FAIL_ATTEST
: > "$SCAN_STUB_CALLS"
if cosign_attest_platform_scan "registry.example/img:latest" "$receipt" "$receipt_bin" >/dev/null 2>&1 \
   || [ -s "$SCAN_STUB_CALLS" ]; then
  echo "FAIL tag-only scan receipt reached cosign"; fail=1
else
  echo "ok   tag-only scan receipt refused before signing"
fi
STUB='{"schemaVersion":2,"manifests":[]}'
if cosign_attest_platform_scan "registry.example/img@sha256:${subject}" "$receipt" "$receipt_bin" >/dev/null 2>&1 \
   || [ -s "$SCAN_STUB_CALLS" ]; then
  echo "FAIL index scan receipt reached cosign"; fail=1
else
  echo "ok   index scan receipt refused before signing"
fi
rm -f "$receipt" "$receipt_bin" "$SCAN_STUB_CALLS" "$SCAN_STUB_ENVELOPE"
rmdir "$receipt_dir"

if [ "$fail" -ne 0 ]; then echo "self-test: FAIL"; exit 1; fi
echo "self-test: PASS"
