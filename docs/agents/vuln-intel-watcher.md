---
id: vuln-intel-watcher
plane: control
adr: ADR-0408
---

# vuln-intel-watcher

## Mission

Once a day, match newly published public vulnerability advisories against what the cluster
actually runs, and for each relevant critical CVE draft one triage entry: a comment on the open
`VEX triage: <CVE>` issue, or (once creation is switched on) one new issue. That `draft.ticket`
write is its only write: it opens no PR, writes no VEX statement and bumps nothing.

## Why this agent exists

The VEX triage queue (ADR-0030) learns about a CVE when the next CI scan of the affected component
runs, and third-party infrastructure images are never scanned by CI at all. trivy-operator
(ADR-0408 D1) reports what running pods contain; this agent closes the gap between "an advisory
was published" and "a human is looking at it" for the CVEs that actually run.

## How it decides

Relevance is a deterministic rule in the runtime, not a model judgement: the CVE is CRITICAL in a
running image (trivy-operator `trivy_vulnerability_id`), its OSV record (read through the fetch
broker, ADR-0387) names it, it was published in the last 30 days, and the record's package name
matches the running package (or the record lists no package, which the entry states). The model
only drafts the triage note from the advisory, so injected advisory text cannot suppress or cause
a filing.

An unreachable or empty inventory makes a run **blind**: it files nothing and records no liveness.
It is never reported as "nothing affects us".

## Human oversight

- `any_vex_verdict`: whether the platform is affected is a VEX verdict recorded by a human in the
  component's OpenVEX overlay.
- `any_dependency_bump`: `vex-hotfix.py` remains the only automated bump path.
- `every: proposal`: every entry is a proposal. Before each write the runtime asks its OPA sidecar
  for `draft.ticket` and writes nothing on a deny.
- Phasing (ADR-0408): comments only first; new issues after 30 days of measured precision
  (`create-issues`, default `false`).

## Limits

`runs_per_day: 2` (the daily cron plus one operator retry), `tokens_per_run: 40000`, at most 25
OSV lookups and 5 writes per run, kill switch (off by default).

## Public web

One host: `api.osv.dev` (`GET /v1/vulns/<id>`, JSON, no query string). CISA KEV is not read here:
its feed exceeds the broker's content cap and KEV escalation already runs in `vex-triage.py`.

GitHub is reached directly, for issues only. The egress policy allows GitHub's `api` CIDRs on 443,
and because a NetworkPolicy is IP-level those ranges also reach `github.com`, raw and the objects
hosts; the pod has no path that fetches an advisory-chosen URL except through the broker, and its
token is scoped to issues on this repository (threat model TB-4).

## Off by default

The kill switch defaults to off (`OPENBANK_VULN_INTEL_WATCHER_ENABLED`, default `false`), and no
Argo Application points at the component yet. Before enabling: seed the Keycloak client and the
GitHub token, confirm the `vuln-intel` label exists, and land the `vulnintel-db` backup — its deferred, not-filed and examination rows are
the only record of what the agent decided not to file.

## Before enabling: the `vuln-intel` label

Dedup lists only issues carrying the agent's own `vuln-intel` label, so the label must exist
before the first write. It is declared in `.github/labels.yml` and created by the Label-sync
workflow (`.github/workflows/labels.yml`), which runs on the push to `main` that merges a
`labels.yml` change (or by `workflow_dispatch`). Check with `gh label list --search vuln-intel`
before turning the kill switch on. If an issue create or comment is refused (a 422, for example),
the adapter returns a writer failure, the finding is recorded `NOT_FILED_WRITER_UNAVAILABLE` and
retried, and a run that delivered nothing is degraded. It is never a silent drop.

Enforcement: `check-cnpg-backup-declared.py` fails if this Deployment's
`OPENBANK_VULN_INTEL_WATCHER_ENABLED` is anything but `"false"` while `vulnintel-db` is still
backup-exempt.
