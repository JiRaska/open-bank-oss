# OPA / authorization: full write-ups

The root `CLAUDE.md` carries the short rule for each entry; this file carries the evidence, verbatim.
References such as "the next bullet" mean the root `CLAUDE.md`.

## AZ-01

- **`@DefaultBean` on a security producer (e.g. a `PolicyDecisionPoint`) turns a build-time
  ambiguity into silent fail-open displacement.** `@DefaultBean` exists specifically to let a
  second, more specific producer for the same type quietly WIN over it with no error — the opposite
  of what a security-critical bean needs. A second `PolicyDecisionPoint` producer surviving in a
  service's own `src/main` should fail `quarkusBuild` as an ambiguous CDI dependency, forcing a
  human to resolve which decision point is authoritative, not have one silently displace the other.
  Use plain `@Produces` behind an opt-in `@IfBuildProperty` instead (#10952).

## AZ-02

- **`input.principal.type == "SERVICE"` can never fire — don't write it.** `AuthorizeInterceptor`
  only ever emits `ANONYMOUS`/`AI_AGENT`/`HUMAN`; M2M callers authenticate with a Keycloak
  client_credentials JWT, which the interceptor classifies as `HUMAN`, and no realm client is ever
  granted `ROLE_SERVICE`. A rego rule gated on a `SERVICE` principal type is structurally
  unreachable dead code that silently denies its intended M2M caller once `AUTHZ_ENFORCE` flips to
  `true` (found live in the shared `rest.rego` `edge-service-notification` rule, ADR-0034 Phase 5,
  issue #266). Identify a specific M2M caller by `input.principal.id` (Keycloak's
  `service-account-<clientId>` convention) instead — gating on `HUMAN` + `ROLE_OPERATOR` alone is
  NOT equivalent, since real staff also carry `ROLE_OPERATOR` and would over-grant. Enforced by
  `.github/scripts/check-no-service-principal-type.sh` (`rules.yaml: authz_policy`).

## AZ-03

- **A line added to `rules.yaml: authz.role_action_matrix` is a grant to a MACHINE, and no policy
  can veto it.** `rest.rego`'s `matrix-allows` turns every entry into a permit for any HUMAN holding
  that role, and the Keycloak service-accounts the platform authenticates as are classified HUMAN
  and hold `ROLE_OPERATOR` in at least one realm. `shared_m2m_write_prohibition` cannot help: it is
  keyed by REASON NAME, and listing `matrix-allows` there would veto every legitimate matrix call;
  a per-service `*_rest_ext.rego` cannot help either, because `matrix-allows` lives in base
  `rest.rego` and consults no per-service exclusion. So the only gate is at build time — a write
  action must be declared in `rules.yaml: shared_m2m_matrix_write_grants.declared`
  (`check-matrix-write-grants.py`, enforced). Two things this cost: the "graduated ⇒ denied" column
  of the audits was untrue until 2026-08-07, because `data.rules.shared_m2m_write_prohibition` was
  nested under `change_requirements:`, so `gen-rules-opa-data.py` could not select it and the veto
  never fired (it is now a top-level key, emitted into `rules-opa-data.yaml` and every bundle that
  embeds it — the lesson is to check the derived subset, not `rules.yaml`); and `ledger.approve`, documented as
  "NEVER reachable by any SERVICE principal", resolved `allow=true` for both service-accounts on the
  live bundle. **Measure a policy claim with `opa eval` against the bundle ConfigMap** — materialise
  it to the sidecar's own directory layout (`rules-data.yaml` → `rules/data.yaml`) and probe
  `data.openbank.rest.allow` per (principal, action), with a must-DENY and a must-ALLOW control in
  every run. Reading the rego cannot tell you which of several reasons actually fires (#3765/#3734).

## AZ-05

- **A backup that has never been configured reports the same "success" as one that works — CNPG's
  archiver is a NO-OP with a success exit code when no `barmanObjectStore` exists, and both
  `ContinuousArchiving=True ContinuousArchivingSuccess` and `pg_stat_archiver` agree with it.**
  Measured on engagement-db 2026-08-19, before its backup landed: `archived_count=12`,
  `failed_count=0`, last success two days earlier — and **zero objects in the bucket**, because
  there was no bucket to write to. Every WAL sat `.done` in `archive_status/`. Nothing in
  Kubernetes, in Postgres or in the alert set could distinguish "archived to S3" from "archived
  to nowhere"; the only probe that separates them is `aws s3 ls <destinationPath>`. Same family as
  the push adapter whose `PushResult.skipped()` carried `success = true` — a silent no-op sharing
  a flag with real success — and the reason `cnpg-backup-declared-gate` exists at all: the enforced
  sibling only inspects clusters that ALREADY declare a destination, so a database that never asked
  is invisible to it. **Verify a backup by listing the objects, never by reading a condition.**

## AZ-07

- **EKS Pod Identity credentials are injected at ADMISSION, so adding an association does nothing
  for a pod that is already running — and CNPG's 30-minute grace period makes the fix cost minutes,
  not seconds.** engagement-db-1 had been up 7 days when its association was created; WAL archiving
  kept failing `barman-cloud-wal-archive: Unable to locate credentials, exit status 4` until the pod
  was deleted and re-admitted (failures stopped at 17:14:30, first success from the new pod at
  17:14:45). `terminationGracePeriodSeconds` is 1800 and the smart shutdown waits, so budget ~4
  minutes of downtime for that single-instance restart, not 30 seconds. Distinct from #1759, where
  the association existed and the agent merely missed injecting during a node roll.
