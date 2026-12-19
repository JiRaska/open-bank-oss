<!--
SPDX-License-Identifier: Apache-2.0
Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
-->

# Runbook 0014 — Independently verifying the audit anchors (ADR-0031 D5)

**Audience:** an external auditor, a regulator, or an incident responder who must decide whether
OpenBank's audit log was tampered with — **without taking OpenBank's word for it**.

**Issue:** #5838. **Tool:** `.github/scripts/verify-audit-anchors.py`.

---

## 1. Why `GET /api/v1/audit/anchors/verify` is not the answer

audit-service already exposes an endpoint that walks the hash chain, re-checks every anchor
signature and returns `INTACT`/`BROKEN`. It is a genuinely useful operational control and it is
**not independent verification**, for one structural reason:

> The component rendering the verdict is the component whose tampering the anchor exists to detect.

Anyone able to rewrite `audit_entries` is equally able to serve a hand-written `INTACT`, and the
endpoint reads the same database and uses the same signer bean. Its green is evidence about a
*healthy* system, and says nothing under the threat model that motivated anchoring in the first
place. The same applies to `GET /api/v1/audit/integrity`: an attacker who rewrites every row
recomputes a self-consistent chain, which is precisely the gap anchors were added to close.

So the verification has to be done **outside**, on public material, by code that is not ours.

## 2. What the anchor actually is

- A row in `audit_anchor` (migration `V6`), captured hourly by `AuditAnchorService.captureScheduled`.
- It attests a **checkpoint over the chain head**: `lastEntryId`, `lastRecordHash`,
  `chainedCount`, `chainStatus`, `signedAt`.
- `anchorDigest` = SHA-256 over those five fields pipe-joined (`AuditAnchor.digest`).
- `signature` = that digest signed by an **asymmetric AWS KMS `ECC_NIST_P256` key**
  (`SigningAlgorithmSpec.ECDSA_SHA_256`, `MessageType.RAW`), under the audit-service Pod Identity,
  which holds only `Sign` / `Verify` / `GetPublicKey`. The private key never enters the workload.
- Deployment (`openbank-infra/gitops/components/audit/audit-service.yaml`) sets
  `AUDIT_ANCHOR_SIGNER=kms` and `AUDIT_ANCHOR_SIGNING_REQUIRED=true` — so a signer failure
  **aborts capture** rather than storing an unsigned row that would later read as a checkpoint.
- ADR-0403 D5 (`AUDIT_ANCHOR_FORMAT=dual`): `mlDsaSignature` = base64 ML-DSA-87 signature over the
  **same digest bytes** (KMS `ML_DSA_87`, `ML_DSA_SHAKE_256`, `MessageType.RAW` — pure FIPS 204,
  empty context, 4627 bytes), and `mlDsaKeyId` = the immutable KMS id of that key. The digest is
  unchanged, so classical-only anchors verify exactly as before. The verifier checks both halves;
  under a classical key listed in `--dual-required-key-ids`, and on every anchor after the first
  dual one, a missing or invalid ML-DSA half is `TAMPERED` (downgrade); with
  `--ml-dsa-trusted-key-ids`, an `mlDsaKeyId` outside that pin is `TAMPERED` too. It needs the ML-DSA public
  key in the `--public-key-manifest` and `cryptography` with ML-DSA (the hash-pinned
  `.github/workflows/requirements/audit-anchor-verifier.txt`; its wheel bundles a recent OpenSSL).

## 3. What you need — and where each piece comes from

| Input | Source | Do you have to trust OpenBank for it? |
|---|---|---|
| Anchor export | `GET /api/v1/audit/anchors?limit=200` (`ROLE_AUDITOR`) | It is the *evidence under test*; forgery is what the tool detects |
| Public key (PEM) | **AWS KMS `GetPublicKey` on the key id recorded in the anchor** — or `GET /api/v1/audit/anchors/verification-key?keyId=…` | **No.** Fetch it from KMS yourself; that is the point |
| Entry export (optional) | `audit_entries` rows for the attested range | It is the *log under test* |

Fetch the key independently whenever you can:

```
aws kms get-public-key --key-id <keyId recorded on the anchor> \
  --query PublicKey --output text | base64 -d > kms-pub.der
openssl pkey -pubin -inform DER -in kms-pub.der -out kms-pub.pem
```

The anchors record the **immutable KMS key id returned by `Sign`**, not the alias, so the check
stays correct across key rotation: each anchor names the exact key generation that signed it.

## 4. Run it

```
python3 .github/scripts/verify-audit-anchors.py \
    --anchors anchors.json \
    --public-key kms-pub.pem \
    --public-key-id <the keyId recorded on the anchors> \
    --order id-desc \
    --entries entries.json       # optional but see §6
```

`--order id-desc` (the default) is the order the API returns; pass `id-asc` for an export sorted
oldest first. Every `keyId` other than the HMAC literal must be the immutable KMS key ARN.

Requires only Python 3 and the `cryptography` package. It imports **no OpenBank code** — the two
canonical forms are re-implemented from their specification, so a producer that silently changes
one is rejected here instead of being mirrored. Both sides are pinned to the same literal test
vectors by `OfflineVerifierConformanceTest` (Kotlin) and the verifier's `--self-test` (Python);
change either form and exactly one side goes red.

### Outcomes are four, not two

| Exit | Verdict | Meaning |
|---|---|---|
| `0` | `VERIFIED` | Every anchor recomputed to its stored digest and verified under the public key |
| `2` | `TAMPERED` | Something was rejected; the message names what and where |
| `3` | `UNVERIFIABLE` | Nothing to verify, or no usable key for that generation — **never** report this as a pass |
| `4` | `INPUT_ERROR` | Bad arguments or a malformed export |

`UNVERIFIABLE` is deliberately its own exit code. An absent anchor set, an unsigned anchor, and an
HMAC-keyed anchor all land here, because a shared secret cannot by construction be verified by a
third party. This repo has already paid once for letting a skipped path share a result with a
successful one (`PushResult.skipped()`, #4348) — do not re-collapse them in a wrapper script.

## 5. What a rejection looks like

The tool names the finding rather than returning a bare status. Its `--self-test` constructs each
of these and asserts the rejection, so these paths are exercised on every CI run:

| Tampering | Rejection |
|---|---|
| Entry field edited in place | `ENTRY ALTERED at position N` |
| Entry deleted | `CHAIN LINK BROKEN at position N` |
| Two entries re-ordered | `CHAIN LINK BROKEN at position N` |
| Range truncated below an anchor | `ATTESTED HEAD IS MISSING FROM THE LOG` / `CHAIN LENGTH GAP` |
| Anchor row itself edited | `ANCHOR DIGEST MISMATCH` |
| Signature forged under another key | `INVALID SIGNATURE` |
| Log re-anchored over a shortened range | `ANCHOR SEQUENCE WENT BACKWARDS` |

Note why the DB rules do not make these impossible: `no_update_audit` / `no_delete_audit` are
`DO INSTEAD NOTHING` rules, so an `UPDATE` affects zero rows **and reports success**. They stop
casual mutation; they are not a control, because anything with rights to drop the rule leaves no
error behind. The chain plus the anchor are what make such a change *detectable*.

## 5a. Two findings you WILL hit on a real export, and what each means

Verified against the live audit database on 2026-08-21 (1212 anchors, read-only):

**Most anchors here are still HMAC-signed, and they are `UNVERIFIABLE`, not verified.** The KMS
cutover is recent; anchors captured before it carry `keyId=local-hmac-sha256`. A shared secret
cannot produce a signature a public key can check, so the tool declines to rule on them. It is
important that it declines rather than rejects: feeding an HMAC tag to an ECDSA verify fails, and
an earlier cut of this tool consequently reported *the entire pre-cutover history as forged*. A
false accusation of tampering is the most expensive wrong answer available here, so the key id is
inspected before any verification is attempted, and a mismatched key **generation** is treated the
same way. Practical consequence for a reader: **the independently verifiable window starts at the
KMS cutover**, and anything earlier rests on the operator's custody of the HMAC secret.

**Some anchors attest `chainStatus=BROKEN`.** This is not a forged anchor — the digest recomputes
and (for KMS anchors) the signature verifies. It is the producer faithfully recording that its own
`verifyChain()` walk was not intact *at capture time*. On this platform that population is bounded
(2026-07-09 to 2026-08-05) and corresponds to the pre-#3586 legacy hash segment: rows hashed in a
canonical form whose digits `timestamptz` truncated, which can never be recomputed (#3505). Those
rows are unverifiable rather than tampered with, and the walk was later corrected to count them
separately — which is why the `BROKEN` anchors stop. Do not read a `BROKEN` anchor as proof of
tampering, and do not read it as noise either: check whether the affected range is the known legacy
segment (`hash_version IS NULL` on `audit_entries`) before concluding either way.

The online anchor verifier reports these checkpoints as `BROKEN` with
`firstBroken.capturedChainNotIntact=true`; a valid signature remains
`signatureInvalid=false`. A changed stored digest is separately reported as
`anchorDigestMismatch=true`. These reasons distinguish checkpoint integrity from signature
validity. A coherent unsigned checkpoint or unavailable historical key remains `UNVERIFIED`.
Neither endpoint proves independent archival custody.

## 6. What this does NOT establish — state this in any report

Three gaps are real, and a partial control described as full independence is worse than none:

1. **Absence of an anchor cannot be rejected.** The tool verifies the anchors it is given. A
   producer that never captured one for a period, or dropped a range before exporting, presents
   nothing to reject. Cross-check the anchor cadence against `openbank_workflow_last_success_age_seconds`
   for `audit-anchor-capture` and against the expected hourly interval — a missing hour is a
   finding, and only the *reader* can raise it.
2. **`signedAt` is the producer's own claim.** There is no external time source in the loop, so an
   anchor cannot prove *when* it was signed, only *what* it attests. A backdated history signed
   with a live key still verifies. Closing this needs an RFC 3161 timestamping authority or a
   public transparency log — **neither exists in this platform today**.
3. **Without `--entries`, only the anchors are checked.** A valid signature proves the checkpoint
   is authentic; it does not prove the *log* still matches it. The tool says so explicitly in its
   output rather than letting a signature-only run read as a full verification.

Consequently ADR-0031 **D5 remains 🟡 Partial**. The asymmetric signer and this verifier are the
part that is real; independent *proof of completeness and of time* is not, and the public control
score must not advance on the strength of this runbook.

## 7. Falsifying the tool itself

```
python3 .github/scripts/verify-audit-anchors.py --self-test
```

Twenty-three offline cases cover four acceptances, fifteen rejections and four distinct
`UNVERIFIABLE` outcomes. The same enforced gate runs thirty-nine live-path tests (`min_subjects: 62`).
Fourteen of them cover the attestation path and its time arithmetic; those that judge a window run the
workflow's own export, fetch and verify steps with only `curl` and `aws` mocked. They cover `keyId`
rewritten to an alias ARN, alias, bare id or `file://`, and HMAC relabelling.

## 8. CI attestation — the verifier against a LIVE export

`.github/workflows/audit-anchor-attestation.yml` (weekly, Wednesday 07:23 UTC, plus
`workflow_dispatch`) closes the loop this runbook leaves open for humans: it exports the anchors
from the live sandbox audit-service over mTLS, obtains each named public key with **AWS KMS
`GetPublicKey` through a separate read-only GitHub OIDC role**, runs one global multi-generation
verification, and uploads the raw export, KMS PEMs, manifest, verifier output and `verdict.json`
as the `audit-anchor-attestation` artifact (30-day retention). The service under test never
supplies its own trust anchor.

Provisioning is deliberately external and the workflow fails closed until all of it exists.
**A green unit/gate run is not live verification.** Until the procedure below has produced the
listed evidence, the attestation status is **not live-verified**, regardless of review approval or
offline test results.

### 8.1 Provision and record the AWS KMS OIDC trust

1. Enumerate every KMS key ARN that may occur in the exported window — classical generations
   **and** the ML-DSA-87 key named by `mlDsaKeyId` on dual anchors. Create a dedicated
   GitHub OIDC provider/role for this repository (do not reuse the audit-service Pod Identity). The
   role trust policy must require `aud=sts.amazonaws.com`, the exact repository, the exact workflow
   path/ref, and the intended branch/ref; it must not admit `pull_request`, a wildcard repository,
   or a wildcard ref. A suitable condition shape is:

   ```json
   {
     "StringEquals": {
       "token.actions.githubusercontent.com:aud": "sts.amazonaws.com",
       "token.actions.githubusercontent.com:repository": "OWNER/REPO",
       "token.actions.githubusercontent.com:workflow_ref": "OWNER/REPO/.github/workflows/audit-anchor-attestation.yml@refs/heads/main",
       "token.actions.githubusercontent.com:ref": "refs/heads/main"
     }
   }
   ```

2. Attach an inline policy containing only `kms:GetPublicKey`, with `Resource` set to the exact key
   ARNs (not `*`). Grant no `Sign`, `Verify`, `ScheduleKeyDeletion`, or audit-service role chaining.
   Set `vars.AUDIT_ANCHOR_ATTESTATION_KMS_ROLE_ARN` and
   `vars.AUDIT_ANCHOR_ATTESTATION_AWS_REGION`. Set
   `vars.AUDIT_ANCHOR_ATTESTATION_DUAL_REQUIRED_KEY_IDS` to an independently reviewed JSON copy of
   `AUDIT_ANCHOR_DUAL_REQUIRED_KEY_IDS`, `vars.AUDIT_ANCHOR_ATTESTATION_ML_DSA_KEY_IDS` to the
   ML-DSA-87 key(s) to trust, and `vars.AUDIT_ANCHOR_ATTESTATION_CLASSICAL_KEY_IDS` to every
   classical key the window may contain (never empty; it must include every dual-required key).
   All three hold **immutable key ARNs only** (`arn:aws:kms:<region>:<account>:key/<id>`): an alias
   can be retargeted. The account id stays in repository configuration, never in a tracked file.
   Only pinned keys are fetched, and an anchor naming any other key is `TAMPERED`. A legitimate key
   rotation therefore has to be pinned here **before** audit-service starts signing with it.

   Order around the ADR-0403 D5 cutover:

   | Step | Classical pin | ML-DSA pin | Dual-required |
   |---|---|---|---|
   | Before the flip | legacy + fresh | ML-DSA key | `[]` |
   | Flip audit-service to `AUDIT_ANCHOR_FORMAT=dual` | unchanged | unchanged | `[]` |
   | As soon as the first dual anchor is captured | unchanged | unchanged | fresh key |

   Setting the dual-required list **turns enforcement on**: the newest anchor must then be under one
   of those keys, so setting it before the first dual anchor reads `TAMPERED`, and so does a later
   rollback to the legacy key. Until it is set, a dual anchor still in the window protects
   only the rows after it, not the earlier ones. `verdict.json` reports the pin counts, `hmac_anchors_excluded` and `dual_enforcement`;
   the cutover is complete only when that is `true` on a `VERIFIED` run.
3. Preserve redacted evidence: role name/ARN, the complete trust and permission policy JSON, key
   ARNs, and the OIDC provider configuration. After the live run, record its assumed-role ARN and
   CloudTrail `GetPublicKey` events, each matched to the run's GitHub OIDC subject. Never record a
   GitHub OIDC token or AWS session credential in the evidence bundle.

### 8.2 Provision and record Keycloak and mTLS identities

1. In the sandbox `openbank` realm create the confidential client
   **`github-audit-anchor-attestation`**, enable `client_credentials`, disable public/implicit flows,
   and assign its service account only `ROLE_AUDITOR`. The OPA extension grants this exact
   `client_id` only **`audit.anchors.export`**; it does not grant `audit.verify`, integrity,
   verification-key, anchors/verify, or trail inspection. Store its ID/secret as
   `AUDIT_ANCHOR_ATTESTATION_CLIENT_{ID,SECRET}`. Record the client UUID, enabled flows and service
   account role mapping, not the client secret.
2. Issue a short-lived CI-only client certificate from the existing internal CA. Restrict its SAN
   to this CI identity, require client-auth EKU and a validity shorter than the rotation interval,
   and store `AUDIT_ANCHOR_ATTESTATION_MTLS_{CERT,KEY,CA}` as repository secrets. Record issuer,
   serial number, SAN, fingerprint and `notBefore`/`notAfter`, never the private key. Set
   `vars.AUDIT_SERVICE_BASE_URL=https://audit-service.audit.svc:8443` and
   `vars.AUDIT_ANCHOR_ATTESTATION_ISSUER=https://kc.open-bank.tech/realms/openbank` (or the actual
   HTTPS sandbox issuer). Confirm the audit listener trusts only the intended private CA and
   requires TLS 1.3 client authentication. The generated NetworkPolicy must admit `arc-runners` to
   audit **8443 only**.

### 8.3 Deploy and prove authorization/network enforcement

1. Merge and deploy the audit-service image containing the `audit.anchors.export` annotation and
   the regenerated OPA bundle/NetworkPolicy. Record the deployed image digest and Git commit. Read
   the live audit ConfigMap and confirm its embedded policy/checksum matches the approved commit;
   ArgoCD `Synced` alone is not enough. Confirm the audit pod restarted after the bundle roll and
   authorization enforcement is enabled.
2. Read the live NetworkPolicy and prove the ARC rule contains only TCP 8443. From an ARC runner,
   prove a TLS connection to 8443 succeeds with the CI identity and fails without a client
   certificate; prove 8113 is not admitted by that rule.
3. With the CI bearer and mTLS identity, require HTTP 200 from `GET /api/v1/audit/anchors?limit=200`.
   Require 403 from `/api/v1/audit/integrity`, `/api/v1/audit/anchors/verification-key?keyId=<id>`,
   `/api/v1/audit/anchors/verify`, and an audit trail endpoint. Repeat export with another M2M
   client carrying `ROLE_AUDITOR` and with the CI client after temporarily removing its role in a
   controlled test: both must be 403. Restore the role before continuing. Require a human auditor
   export to remain 200. Preserve request IDs, status codes and OPA decision IDs/reasons, not
   bearer tokens.

### 8.4 Dispatch the exact commit and retain evidence

After the default branch contains the workflow and all deployed components report the approved
commit, dispatch that exact commit (never merely whichever commit a moving branch names):

```bash
APPROVED_SHA=<full-40-hex-default-branch-commit>
gh api repos/OWNER/REPO/actions/workflows/audit-anchor-attestation.yml/dispatches \
  --method POST -f ref="$APPROVED_SHA"
```

Wait for the run, then verify `headSha == APPROVED_SHA`, `event == workflow_dispatch`, every
required step succeeded, and `verdict.json` says `VERIFIED`. Record the run URL and immutable run
ID and download `audit-anchor-attestation`. The retained bundle must include the raw export,
independently fetched KMS PEMs and manifest, verifier output, and `verdict.json`; it must not
include client credentials, private mTLS keys, bearer tokens or AWS session credentials. A failed,
missing, empty, unsigned or dual-required export is **not** live verification.

### 8.5 Rotate the certificate and repeat the live proof

Before certificate expiry, issue a new key pair and certificate (do not reuse the private key),
update all three mTLS repository secrets, and dispatch the same approved workflow commit again.
Retain the second successful run URL/artifact and the old/new public certificate metadata. Verify
the new fingerprint in the successful connection, revoke the old certificate, and then prove the
old certificate is denied at 8443. Schedule the next rotation before `notAfter`; a successful
scheduled run after rotation is required to show that the weekly control will not silently expire.
The external hold is cleared only when both the initial and post-rotation evidence are available.

What a green weekly run proves: every included KMS anchor recomputes to its stored digest,
verifies under its independently fetched AWS KMS key, and the global sequence is sound across
rotations; dual anchors verify on both halves, and a missing or invalid ML-DSA half where one is
required is `TAMPERED`. Unsigned anchors make the run non-VERIFIED. HMAC anchors
(`keyId=local-hmac-sha256`) before the first KMS anchor are excluded while the dual-required
list is `[]`; one anywhere else, carrying ML-DSA fields, or present once the list is set, is `TAMPERED`. The prefix is excluded from the claim — a shared secret is not third-party
verifiable, and including them would make every run `UNVERIFIABLE` (see §5a). The independently
attested window therefore starts at the KMS cutover.

What even a green run does **not** prove — unchanged from §6, and restated in the artifact's
`verdict.json` so a reader of the bundle alone cannot over-claim:

1. An anchor **missing** for a period is still not detectable — cross-check the
   `audit-anchor-capture` cadence separately (§6.1).
2. `signedAt` is the producer's own claim; nothing external timestamps it (§6.2).
3. Capture order is the order of the export (row id, newest first), the same order the producer
   uses. It is not signed. While the dual-required list is `[]`, **every row except the newest** can be
   stripped, relabelled HMAC and so leave the claim: check `hmac_anchors_excluded` in
   `verdict.json`. Once the list is set, any HMAC row is `TAMPERED`. Whoever can forge the legacy
   classical key can still insert an anchor before the first dual one.
4. The entry **log** is not cross-checked against the attested heads — the workflow does not
   pass `--entries`, so signature authenticity is proven, not log-custody (§6.3).

A non-VERIFIED scheduled run opens or refreshes one tracking issue and a clean run closes it;
`workflow_dispatch` failures simply fail red.
