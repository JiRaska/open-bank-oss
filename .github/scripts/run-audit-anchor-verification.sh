#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Run one global, multi-generation verification and preserve a fail-closed verdict.
set -uo pipefail

VERIFIER="${VERIFIER:-.github/scripts/verify-audit-anchors.py}"
: > "${OUT_DIR}/verify.log"
set +e
"$PY" "$VERIFIER" \
  --anchors "${OUT_DIR}/anchors-export.json" \
  --public-key-manifest "${OUT_DIR}/public-key-manifest.json" \
  --dual-required-key-ids "${OUT_DIR}/dual-required-key-ids.json" \
  --ml-dsa-trusted-key-ids "${OUT_DIR}/ml-dsa-trusted-key-ids.json" \
  --classical-trusted-key-ids "${OUT_DIR}/classical-trusted-key-ids.json" \
  --order id-desc --exclude-hmac-prefix \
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

classical_pins="$(jq length "${OUT_DIR}/classical-trusted-key-ids.json")"
ml_dsa_pins="$(jq length "${OUT_DIR}/ml-dsa-trusted-key-ids.json")"
dual_required="$(jq length "${OUT_DIR}/dual-required-key-ids.json")"
if [ "$dual_required" -gt 0 ]; then enforced=true; else enforced=false; fi
pin_line="classical keys pinned: ${classical_pins}; ML-DSA keys pinned: ${ml_dsa_pins}; dual-required keys: ${dual_required}; dual enforcement on: ${enforced}"
# null, not 0, when the verifier died before counting.
excluded_hmac="$(sed -n 's/^anchors examined: .*HMAC prefix excluded: \([0-9][0-9]*\)$/\1/p' "${OUT_DIR}/verify.log" | tail -1)"
excluded_hmac="${excluded_hmac:-null}"
generations="$(jq length "${OUT_DIR}/public-key-manifest.json")"
jq -n --arg verdict "$verdict" --argjson code "$code" --argjson observed "$observed" \
  --argjson generations "$generations" --argjson classical_pins "$classical_pins" \
  --argjson ml_dsa_pins "$ml_dsa_pins" --argjson dual_required "$dual_required" \
  --argjson enforced "$enforced" --argjson excluded_hmac "$excluded_hmac" --arg url "$AUDIT_SERVICE_BASE_URL" \
  --arg fetched_at "$(date -u +%FT%TZ)" \
  '{verdict: $verdict, verifier_exit: $code, observed_verifier_exit: $observed,
    generations_verified: $generations, classical_keys_pinned: $classical_pins,
    ml_dsa_keys_pinned: $ml_dsa_pins, dual_required_keys: $dual_required,
    dual_enforcement: $enforced, hmac_anchors_excluded: $excluded_hmac,
    export_url: ($url + "/api/v1/audit/anchors?limit=200"), fetched_at: $fetched_at,
    claim: "every included KMS anchor recomputes, verifies under its pinned, independently fetched AWS KMS key (both the classical and the ML-DSA-87 half of a dual anchor), dual-required generations and every anchor after the first dual one carry a valid ML-DSA half, and the global sequence is sound across rotations",
    not_claimed: ["anchors missing for a period are not detectable (runbook 0014 §6.1)",
                  "signedAt is the producer claim, not externally timestamped (§6.2)",
                  "the log itself was not checked against the attested heads (no --entries, §6.3)",
                  "while dual_enforcement is false, HMAC anchors before the first KMS anchor are excluded (hmac_anchors_excluded), so every row except the newest could be relabelled out of the claim","capture order is the export order, which is not signed","unsigned anchors are never VERIFIED"]}' \
  > "${OUT_DIR}/verdict.json"

cat "${OUT_DIR}/verify.log"
{
  echo "## Audit anchor live attestation"
  echo
  echo "**Verdict: ${verdict}** (verifier exit ${code}; observed ${observed}; ${generations} KMS generation(s) checked)"
  echo
  echo "${pin_line}"
  echo
  echo '```'
  tail -60 "${OUT_DIR}/verify.log"
  echo '```'
} >> "$GITHUB_STEP_SUMMARY"
echo "verdict=${verdict}" >> "$GITHUB_OUTPUT"
exit "$code"
