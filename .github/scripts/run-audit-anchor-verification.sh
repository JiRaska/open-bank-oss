#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Run one global, multi-generation verification and preserve a fail-closed verdict.
set -uo pipefail

VERIFIER="${VERIFIER:-.github/scripts/verify-audit-anchors.py}"
: > "${OUT_DIR}/verify.log"
set +e
"$PY" "$VERIFIER" \
  --anchors "${OUT_DIR}/anchors-attestation.json" \
  --public-key-manifest "${OUT_DIR}/public-key-manifest.json" \
  --dual-required-key-ids "${OUT_DIR}/dual-required-key-ids.json" \
  --ml-dsa-trusted-key-ids "${OUT_DIR}/ml-dsa-trusted-key-ids.json" \
  >> "${OUT_DIR}/verify.log" 2>&1
observed=$?
set -e

case "$observed" in
  0) code=0; verdict=VERIFIED ;;
  2) code=2; verdict=TAMPERED ;;
  3) code=3; verdict=UNVERIFIABLE ;;
  4) code=4; verdict=INPUT_ERROR ;;
  *)
    code=4
    verdict=INPUT_ERROR
    echo "unexpected verifier exit ${observed}; mapped fail-closed to INPUT_ERROR (4)" \
      >> "${OUT_DIR}/verify.log"
    ;;
esac

generations="$(jq length "${OUT_DIR}/public-key-manifest.json")"
jq -n --arg verdict "$verdict" --argjson code "$code" --argjson observed "$observed" \
  --argjson generations "$generations" --arg url "$AUDIT_SERVICE_BASE_URL" \
  --arg fetched_at "$(date -u +%FT%TZ)" \
  '{verdict: $verdict, verifier_exit: $code, observed_verifier_exit: $observed,
    generations_verified: $generations,
    export_url: ($url + "/api/v1/audit/anchors?limit=200"), fetched_at: $fetched_at,
    claim: "every included KMS anchor recomputes, verifies under its independently fetched AWS KMS key (both the classical and the ML-DSA-87 half of a dual anchor), dual-required generations and every anchor after the first dual one carry a valid ML-DSA half, and the global sequence is sound across rotations",
    not_claimed: ["anchors missing for a period are not detectable (runbook 0014 §6.1)",
                  "signedAt is the producer claim, not externally timestamped (§6.2)",
                  "the log itself was not checked against the attested heads (no --entries, §6.3)",
                  "pre-cutover HMAC anchors are excluded; unsigned anchors are never VERIFIED"]}' \
  > "${OUT_DIR}/verdict.json"

cat "${OUT_DIR}/verify.log"
{
  echo "## Audit anchor live attestation"
  echo
  echo "**Verdict: ${verdict}** (verifier exit ${code}; observed ${observed}; ${generations} KMS generation(s) checked)"
  echo
  echo '```'
  tail -60 "${OUT_DIR}/verify.log"
  echo '```'
} >> "$GITHUB_STEP_SUMMARY"
echo "verdict=${verdict}" >> "$GITHUB_OUTPUT"
exit "$code"
