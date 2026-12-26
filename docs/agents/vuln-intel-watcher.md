---
id: vuln-intel-watcher
plane: control
adr: ADR-0408
---

# vuln-intel-watcher

## Mission

Once a day, read the public record of every critical CVE in what the cluster actually runs, and
for each one without a note draft one triage note. The note is stored in the
agent's own database and shown in admin-ui to staff holding `vulns:detail`. That `draft.ticket`
write is its only write: it publishes nothing, opens no PR, writes no VEX statement and bumps
nothing.

## Why this agent exists

The VEX triage queue (ADR-0030) learns about a CVE when the next CI scan of the affected component
runs, and third-party infrastructure images are never scanned by CI at all. trivy-operator
(ADR-0408 D1) reports what running pods contain; this agent closes the gap between "a critical
CVE runs" and "a human is looking at it" for the CVEs that actually run.

## How it decides

Relevance is a deterministic rule in the runtime, not a model judgement: the CVE is CRITICAL in a
running image (the findings file of ADR-0408 D3) and a public record read through the fetch broker
(ADR-0387) names it. There is no age limit, and the scanner's package match is not repeated
(amendment 2026-12-25). A CVE whose record could not be read stays open and the run says so. The model
only drafts the triage note from the advisory, so injected advisory text cannot suppress or cause
a finding.

A missing, damaged, empty or stale findings file makes a run **blind**: it records no finding and no
liveness. It is never reported as "nothing affects us": the API and admin-ui show how the last run
ended next to the notes.

## Why not GitHub

This repository is public. Which CVE runs in which image is restricted runtime evidence, and
`vex-triage.py` gives runtime-only findings opaque titles for the same reason (ADR-0408). A comment
naming the CVE, the image or the namespace would undo that, so the agent has no GitHub token, no
internet egress and no code path to the tracker.

## Human oversight

- `any_vex_verdict`: whether the platform is affected is a VEX verdict recorded by a human in the
  component's OpenVEX overlay.
- `any_dependency_bump`: `vex-hotfix.py` remains the only automated bump path.
- `every: proposal`: every entry is a proposal. Before each write the runtime asks its OPA sidecar
  for `draft.ticket` and writes nothing on a deny.

## Limits

`runs_per_day: 2` (the daily cron plus one operator retry), `tokens_per_run: 40000`, at most 25
CVEs looked up (one every 2.5 s, because the broker refuses a faster rate) and 5 notes per run,
kill switch (off by default).

## Public web

Two hosts, both JSON by path with no query string: `api.osv.dev` (`GET /v1/vulns/<id>`) and, only
when OSV has no record, `cveawg.mitre.org` (`GET /api/cve/<id>`, the CVE Program). CISA KEV is not read here:
its feed exceeds the broker's content cap and KEV escalation already runs in `vex-triage.py`.

## Off by default

The kill switch defaults to off (`OPENBANK_VULN_INTEL_WATCHER_ENABLED`, default `false`). Before
enabling:

1. Seed the Keycloak client secret and the LiteLLM key.
2. Land the `vulnintel-db` backup and confirm a recovery point: the notes, the denials and the
   examination rows are the only record of what the agent decided, non-actions included.
3. Confirm that ConfigMap `vuln-findings` in the agent's namespace holds a fresh file.

No gate proves step 2: `check-cnpg-backup-declared.py` requires that a backup is declared, and the
alert `PostgresNoRecoveryPoint` fires when none completes. Read
`status.firstRecoverabilityPoint` and list the stored objects.
