<!-- SPDX-License-Identifier: Apache-2.0 -->
# Threat model — openbank-audit-service

Status: implementation review required. Scope: the authenticated REST read/verify surface and its
authorization wiring. This model does not certify production deployment or regulatory compliance.
`openbank-audit-service` is not listed in `rules.yaml: money_path_services`; this document is kept
voluntarily because the service holds the fleet's evidentiary record.

## Assets and trust boundaries

The protected assets are the persisted audit entries, their hash-chain links and the integrity
verdicts the service reports. Callers reach the REST surface through OIDC authentication and the
`@Authorize` interceptor; each authorization decision crosses the boundary to the per-pod OPA
sidecar.

## Change log

### 2026-12-15 — weekly live attestation of KMS-signed anchors (#18968, ADR-0031 D5)

The scheduled/manual GitHub Actions workflow adds three outbound trust boundaries from the
in-cluster ARC runner, without giving that runner the audit-service signing identity:

1. the runner mints a `client_credentials` bearer from the sandbox Keycloak issuer over public
   HTTPS as the dedicated confidential client `github-audit-anchor-attestation`;
2. it reads `GET /api/v1/audit/anchors?limit=200` over the private-CA mTLS listener on 8443,
   using a CI-only client certificate and that bearer; NetworkPolicy admits `arc-runners` on
   8443 only, and OPA binds this exact client id to `audit.anchors.export`, not to integrity,
   trail, verification-key or online-verify operations;
3. it obtains GitHub-OIDC-assumed AWS credentials and calls KMS `GetPublicKey` only for pinned key
   ARNs, never for an identifier read from the export. This role is separate from the audit-service Pod Identity and is intended
   to have only `kms:GetPublicKey` on the enumerated classical and ML-DSA key ARNs. The service Pod Identity
   remains the signing identity (`Sign`/`Verify`/`GetPublicKey` on the classical key and the
   separately constrained ML-DSA key); the private signing keys never enter either workload.

The public-key material is fetched from KMS, never from audit-service's verification-key endpoint.
Client credentials, the mTLS private key, bearer tokens and AWS session credentials are confined to
their consuming shell steps and are not artifact contents. The artifact is the
`audit-anchor-attestation` GitHub Actions artifact, retained for 30 days: the raw anchor
export, KMS public-key PEMs and their manifest, the three key-pin inputs, verifier log and
`verdict.json`. This is a retained evidence bundle, **not** an append-only/WORM attestation store;
its repository access control, retention and deletion semantics are GitHub's. A green artifact
also does not replace the separate hourly anchor-capture liveness check.

- **Spoofing / elevation of privilege:** export requires both the private-CA client certificate and
  the dedicated OIDC bearer; a certificate alone is not an application principal. The CI AWS role
  cannot sign, verify, schedule deletion or chain to the service role. Its externally provisioned
  trust policy must pin `aud`, repository, workflow path/ref and branch/ref, excluding
  `pull_request` and wildcard refs. These are required deployment controls, not facts established
  by the workflow definition. No live AWS, Keycloak or certificate provisioning has been performed
  by this change.
- **Tampering / downgrade:** the independent verifier recomputes every anchor digest, rejects an
  invalid classical signature or a captured non-INTACT chain, and never treats an empty, unsigned
  or unsupported-key anchor as verified. ADR-0403 D5 dual anchors (#18533) verify both halves
  offline: the classical one as before, and the ML-DSA-87 one (pure FIPS 204, empty context, over
  the same digest bytes) under the public key fetched from KMS for `mlDsaKeyId`, with the parameter
  set pinned by key type and a distinct key id required. A classical generation in the
  independently reviewed dual-required set, or any anchor after the first dual one (by position or
  higher `chainedCount`, using export order rather than `signedAt`), with the ML-DSA half missing or invalid is TAMPERED
  (downgrade), mirroring the producer. ML-DSA trust is pinned independently
  (`AUDIT_ANCHOR_ATTESTATION_ML_DSA_KEY_IDS`): only pinned keys are fetched and an `mlDsaKeyId`
  outside the pin is TAMPERED, so the export never chooses its own trust anchor. `keyId` is not
  covered by the signed digest, so the classical keys are pinned the same way
  (`AUDIT_ANCHOR_ATTESTATION_CLASSICAL_KEY_IDS`): any other value, including an alias or bare id that
  AWS would resolve to the same key, is TAMPERED before anything reaches the AWS CLI. While the
  dual-required set is non-empty the newest anchor must be under one of its keys, so a window with
  no dual anchor cannot pass. All pins accept
  immutable key ARNs only — aliases (`alias/...` or `...:alias/...` ARNs) are refused because a
  retarget would silently change what the control trusts or requires. The CI role's
  `GetPublicKey` must stay resource-scoped to the audit anchor keys (runbook 0014 §8.1). HMAC rows
  are excluded only before the first KMS anchor and only while the dual-required set is empty,
  because a third party cannot verify a shared secret; otherwise they are TAMPERED. **Residual:** export order is the
  database row order and is not signed; while the dual-required set is empty, every row except the
  newest can be relabelled HMAC and leave the claim (`hmac_anchors_excluded` reports the count) and
  a dual anchor protects only the rows after it; and whoever can forge the legacy classical key can insert an
  anchor before the first dual one. The workflow does not pass `--entries`, so it does not prove that the
  entry log still matches the attested heads.
- **Replay / omission:** one global verification spans all key generations and rejects decreasing
  `chainedCount` or different digests at the same `signedAt`. It cannot prove external signing time,
  detect every omitted hour, or prevent an operator from presenting an older retained bundle as
  history. The immutable run id/URL, fetch time and current export provide operational context, not
  a cryptographic freshness or completeness proof.
- **Key/certificate rotation and revocation:** each anchor names its immutable KMS key generation;
  all named public keys are fetched and checked in one sequence so rotation cannot reset ordering.
  An unavailable, disabled or deleted KMS generation fails closed rather than silently dropping its
  anchors. Before the CI certificate expires, operators must issue a new key pair, replace all mTLS
  secrets, repeat the exact-commit live proof, revoke the old certificate and prove that it is
  refused. The runbook requires initial and post-rotation evidence; neither has been collected yet.
  The workflow's one-hour certificate-expiry check is only a last-resort guard, not a rotation or
  revocation mechanism.
- **Denial of service / denial of wallet:** the job is weekly plus operator dispatch only, has a
  15-minute job timeout, bounded HTTP/KMS work from a 200-anchor export, bounded curl retries and
  per-request deadlines, and one concurrency group per ref with cancellation of superseded runs.
  The CI role has no paid signing/decryption operation; `GetPublicKey` is its only intended KMS
  permission. Manual dispatch and external API/request charges are not eliminated, and this change
  does not configure cloud budgets or quotas.
- **Fail closed:** missing variables/secrets, non-HTTPS endpoints, an expired/unparseable
  certificate, token/export/TLS/authorization failure, malformed JSON, failed KMS retrieval, an
  empty or non-verifiable export and every unexpected verifier exit produce a red, non-VERIFIED run.
  The wrapper preserves `TAMPERED`, `UNVERIFIABLE` and `INPUT_ERROR` as distinct outcomes. A failed
  scheduled run opens or refreshes one issue; only an explicit scheduled `VERIFIED` output closes
  it. Manual-dispatch failures remain red but deliberately do not open issues.

**Status:** offline verifier and workflow/deployment regression tests are implementation evidence
only. Live OIDC/IAM policy provisioning, Keycloak client and certificate issuance, deployed policy
and NetworkPolicy checks, the initial exact-commit run and post-rotation/revocation proof remain
external prerequisites. Until those steps and their retained evidence exist, this control is **not
live-verified** and no production deployment or regulatory assurance is claimed.

### 2026-12-11 — dual-signed audit anchors, ECDSA + ML-DSA-87 (ADR-0403 D5, #18533)

Audit chain anchors can carry an ML-DSA-87 signature next to the existing `ECDSA_SHA_256` one,
behind `openbank.audit.anchor.format` (default `classical`, so nothing changes until an operator
flips it). Both halves sign the identical bytes (the UTF-8 anchor digest); the digest is NOT
redefined, so every existing anchor verifies byte-for-byte as before. V18 adds two nullable
columns, paired by a CHECK constraint; the V6 no-update/no-delete rules already freeze them.
- *Spoofing (wrong or swapped key):* the ML-DSA half is verified locally under its trusted public
  key before the anchor is stored; a signature that does not verify, or a key outside the pinned
  trusted set, aborts the capture (or, when signing is optional, stores an UNSIGNED anchor, never
  a classical-only one). Boot refuses an ML-DSA key that is not an enabled `ML_DSA_87` sign/verify
  key listing `ML_DSA_SHAKE_256`, or that resolves (by KMS ARN) to the classical key.
- *Tampering by stripping or downgrade:* the cutover is decided by the KEY, never by `signedAt`
  (which sits in the signed digest and is backdatable by whoever breaks ECDSA). A classical key
  listed in `dual-required-key-ids` must carry a valid ML-DSA half on every anchor; absence is
  BROKEN (`mlDsaMissing`). Dual anchors must be signed under a FRESH classical key (boot compares
  it to `legacy-kms-key-id` by resolved ARN), and boot refuses `format=classical` with a key that
  is marked dual-required, so flipping back cannot create classical-only anchors under it.
  Independently of configuration, the cutover is also derived from the DATA: once the log holds a
  dual anchor, every anchor after it (later in the table, or attesting a higher `chainedCount`)
  must carry a valid ML-DSA half, so an operator rollback (classical key back to the legacy one, or
  the marker list cleared) or a classical anchor forged over a rewritten, longer chain verifies
  BROKEN rather than INTACT. Dual mode also requires `signing-required=true`, so a failed ML-DSA
  half fails the capture instead of storing an unsigned anchor. The verifier trusts only ML-DSA key
  ids from configuration, never the one claimed by the row; boot refuses a marker list with no
  trusted ML-DSA key, refuses (in production) a table holding dual anchors with no trusted ML-DSA
  key, and warns when such a table is being extended classical-only.
- *Residual risk:* classical-only anchors captured BEFORE the first dual anchor stay ECDSA-only. Once
  ECDSA P-256 is broken they are forgeable, bounded by the data-derived cutover to checkpoints at
  positions before the first dual anchor (ADR-0403 D5 accepts this; no re-signing of history).
- *Residual risk (DB-write attacker):* the data-derived cutover lives in `audit_anchor` itself. An
  attacker who can bypass the V6 no-delete rule and delete every dual row removes it, and the
  `dual-required-key-ids` marker list is then the only evidence of the cutover that survives row
  deletion, which is why it must stay set permanently. With the marker list cleared AND the dual
  rows deleted, the downgrade is complete: classical-only anchors (forgeable once ECDSA breaks)
  would verify INTACT. There is no mitigation in the repository today: anchors are not published to
  an external append-only or WORM store (ADR-0133 chose tamper-evidence without one), so detecting
  this relies on database access control and the configuration history of the marker list.
- *Elevation through IAM:* the workload may sign with the ML-DSA key only under
  `kms:SigningAlgorithm = ML_DSA_SHAKE_256` and `kms:MessageType = RAW`, so `EXTERNAL_MU` is
  refused by policy as well as by code; it gets no `kms:Verify` on that key. `kms:DescribeKey` is
  added for the boot checks; the classical default resolves no key and needs no new permission.
- *Repudiation / availability:* a failing ML-DSA half under `signing-required=true` fails the
  capture and the ADR-0237 liveness alarm fires as for any capture failure. Rollback is flipping
  back to `classical` with a classical key that is NOT marked dual-required.

### 2026-10-03 — east-west mTLS listener (8443) for the evidence-bundle caller (#11900)

audit-service gains a private-CA mTLS listener on 8443 (`audit-service-internal-tls`, `openbank-ca`;
`quarkus.http.ssl.client-auth=required` baked under `%prod`), same shape as consent-service's.
lending-service's evidence-bundle read uses it with its `lending-internal-tls` client certificate,
because that request carries a person's bearer token and must not cross the cluster in plaintext
(ASVS V9.1, which flagged the first draft's `http://…:8113`). **STRIDE-I/S:** the token is no longer
readable on the wire, and a caller without a CA-issued client certificate cannot reach 8443 at all.
HTTP/8113 stays for existing callers (admin-ui, security-scanner) and the probes
(`insecure-requests: enabled`); their migration is not part of this change.

### 2026-10-03 — evidence bundle route, and a fourth reader role (#11900)

New `GET /api/v1/audit/evidence/{aggregateId}` (ADR-0214 D3): every entry about one aggregate,
oldest first, with each entry's hash recomputed at read time (`VERIFIED` / `MISMATCH` /
`LEGACY_UNVERIFIABLE` / `UNCHAINED`). Read-only; no new write path.

**New reader (STRIDE-I).** `ROLE_CREDIT_RISK` may call this one route, and only this one
(`/entries`, `/integrity` and the anchors stay AUDITOR/ADMIN/COMPLIANCE — asserted by
`AuditEvidenceBundleIT` and the rego tests). Credit-risk staff already read the same loan evidence
from lending-service; lending now sources it here instead of from its own outbox, so the audience is
unchanged and the source becomes the tamper-evident chain.

**New caller, same principal (STRIDE-S/E).** lending-service calls this route, forwarding the
signed-in person's own bearer token — it never uses its service account here. The action is
`audit.evidence.reconstruct`, deliberately not `*.read`: measured with `opa eval` against this
bundle, base `rest.rego`'s `operator-read-any` / `compliance-read-any` grant every `*.read` action to
HUMAN-classified service accounts, so the same route under a read-verb action name was allowed
for `service-account-openbank-services`. With `reconstruct`, the evidence rule — which
excludes `service-account-*` — is the only grant; the must-deny controls (lending SA with
COMPLIANCE + CREDIT_RISK, shared SA with OPERATOR, human OPERATOR) all evaluate to deny.
**Pre-existing, not changed here:** `audit.read` is a `*.read` action, so the same base rules allow it
for a service account at the OPA layer; only `@RolesAllowed` (AUDITOR/ADMIN/COMPLIANCE, which the
realm service accounts do not hold) stops one. The rule comment claiming its service-account
exclusion keeps M2M out is therefore not what enforces it.

**Tampering (STRIDE-T/R).** An edited row is reported as `MISMATCH` and the bundle as `tampered`.
Per-entry recomputation cannot detect a deleted or re-ordered row; the response points at
`/api/v1/audit/integrity` for that, and says so in its contract.

### 2026-10-03 — policy decision point wiring

The service now opts in to the shared libs-runtime `OpaPolicyDecisionPointProducer`
(`openbank.authz.opa-pdp-producer.enabled: true`), which registers `OpaSidecarPolicyDecisionPoint`
as the CDI policy decision point. `opa.url`, `opa.path` and `opa.timeout-ms` select the sidecar
and bound each request. Before this, no `PolicyDecisionPoint` bean existed in the service: a
running OPA sidecar alone did not authorize anything — enforced `@Authorize` requests took the
interceptor's `pdp_unconfigured` branch and advisory mode never consulted the policy.

- **Elevation of privilege:** with the producer present, an OPA deny is enforced even for a caller
  whose role would otherwise look eligible. `AuditAuthzWiringIT` drives real HTTP through CDI and
  the interceptor against a local policy fixture and asserts both an allow (200) and a deny (403).
- **Denial of service:** a missing or unreachable sidecar remains fail-closed when enforcement is
  enabled; the timeout bounds how long a request waits on it.

Residual: the deployed enforcement setting and the role/action policy are unchanged by this
wiring and are not attested by the test, which uses a fixture rather than the generated bundle.

### 2026-10-03 — ingestion durability and serialized chain appends

Scope widens to Kafka audit ingestion, PostgreSQL append and failure visibility. Producers cross a
Kafka authorization boundary; the consumer crosses a separate PostgreSQL boundary. Dead-letter
delivery retains failed input for recovery. Neither receipt by Kafka nor an intact chain
establishes that every expected producer event exists.

- **Loss after a store failure (Repudiation/Tampering):** acknowledge only after persistence.
  Parsing or persistence failure invokes NACK, and a failed NACK propagates. Configured DLQ
  serialization preserves the original String payload instead of JSON-encoding it again.
  `AuditDlqIT` exercises malformed input, a rejected database insert, continued consumption and
  producer-ID replay with a real broker.
- **Duplicate evidence after a lost reply:** a producer event ID identifies the entry. Without one,
  the original Kafka topic/partition/offset supplies a deterministic fallback. Body-only replay
  cannot recreate that fallback identity. Existing rows are not backfilled. A reused context
  commitment ID carrying different evidence is still rejected, now inside the locked append.
- **Forked chain across replicas (Tampering):** a transaction-scoped PostgreSQL advisory lock
  covers the duplicate check, current head and append, replacing the in-process mutex that was
  only correct for a single replica. `AuditConcurrentAppendIT` forces two independent writers to
  overlap; hash and timestamp canonicalization remain covered by the existing round-trip tests.
  Each append allocates its row ID from `audit_entries_seq` while holding the lock; per-process
  cached ID blocks are not used, so gaps between IDs are expected and are not missing-event
  evidence.
- **Silent failure despite a healthy chain:** `AuditIngestionFailed` observes recent failed
  ingestion, including the first observed positive counter after startup. Its resolution is not
  replay proof.
- **Information disclosure in error handling:** ingestion failures log the exception, not the
  source payload.

Residual: producer authenticity and Kafka ACLs remain deployment controls. Local tests do not prove
production retention, replication, authorization or completeness of all producers. All writers
must adopt the append lock before relying on concurrent safety; rollback to
acknowledgement-on-failure is unsafe. See `docs/runbooks/audit-ingestion-recovery.md`.

### 2026-10-03 — online checkpoint verification consistency

- **Tampering / Repudiation:** online anchor verification now compares the recomputed checkpoint
  digest with the stored digest and requires the captured chain status to be INTACT before
  counting a checkpoint as verified. Digest mismatch and a non-intact captured chain are reported
  separately from signature failure (`anchorDigestMismatch`, `capturedChainNotIntact`): a
  correctly signed broken checkpoint is evidence of the producer's observation, not of signature
  forgery. This aligns operational results with the independent verifier's rejection of such
  checkpoints. `AuditAnchorCheckpointConsistencyTest` covers both cases with a valid signature.

Residual: unsigned coherent checkpoints and unavailable historical keys remain UNVERIFIED. These
checks do not establish external custody, completeness of an export or retention guarantees;
independent verification remains necessary.

### 2026-10-03 — trail reads refuse service accounts at the policy decision

- **Information disclosure / Elevation of privilege:** the trail reads (`/entries/{aggregateId}`,
  `/entries/by-actor/{actorId}`) were authorized as `audit.read`. Ending in `.read`, that action was
  granted by base `rest.rego`'s `operator-read-any` / `compliance-read-any` to any HUMAN-classified
  principal holding ROLE_OPERATOR / ROLE_COMPLIANCE — and Keycloak client_credentials tokens are
  classified HUMAN. Measured with `opa eval` against the audit OPA bundle:
  `service-account-openbank-services` (ROLE_API, ROLE_OPERATOR) was allowed with reason
  `operator-read-any`. The audit extension rule's `service-account-` exclusion was therefore not
  load-bearing; only `@RolesAllowed` stopped a machine caller. The action is now
  `audit.trail.inspect`, outside base's `{list, read}` verbs, and the role-action matrix no longer
  lists the old name. Against the regenerated bundle, service accounts with ROLE_OPERATOR,
  ROLE_COMPLIANCE or ROLE_AUDITOR are denied; human AUDITOR, COMPLIANCE and ADMIN are allowed.
  `rest_test.rego` and `AuditResourceSecurityTest` pin the deny and the verb.

Residual: `@RolesAllowed` and the OPA rule both depend on realm role assignment; a realm that grants
a staff client's tokens a non-`service-account-` id with an oversight role is outside this control.
`AUTHZ_ENFORCE` for audit-service decides whether the OPA deny is enforced or advisory.

### Bearer identity on the evidence listener (#11962, #12511)

The production `/api/*` permission explicitly selects the bearer authentication mechanism.
A trusted client certificate establishes transport trust only; it cannot authenticate an API
caller without a bearer token. Resource role checks and OPA authorization remain in force.
`AuditListenerAuthParityIT` reads the production HTTP-auth configuration and checks both
listeners with real certificates and signed bearer tokens. Its policy mode is advisory to
isolate listener identity; `AuditAuthzWiringIT` separately exercises enforced OPA decisions.

### Customer's own log

`GET /api/v1/audit/customer/{partyId}` returns categories from an allowlist of event types
(`CustomerAccessLogView`). The filter runs in the query, before the page is cut. The actor and the recording system are the same in
every row. Residual: the times of the customer's own actions are shown.
