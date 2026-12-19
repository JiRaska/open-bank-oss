# openbank-vuln-intel-watcher

The runtime of the `vuln-intel-watcher` agent (ADR-0408 D4). Once a day it matches newly published
public advisories against what the cluster actually runs and drafts ONE triage entry per relevant
CVE. It may only create or comment GitHub issues (`draft.ticket`): no PR, no VEX file, no bump.

## One run

1. Read the running inventory from Prometheus: trivy-operator's `trivy_vulnerability_id` series
   (ADR-0408 D1). Prometheus unreachable, or zero series in total, makes the run **blind**: no
   lookups, no findings, `livenessEarned: false`, counted `outcome="blind"`. A blind run is never
   reported as "nothing affects us".
2. Every CRITICAL CVE in the inventory that no earlier run already handled is a candidate. Up to
   `max-lookups-per-run` of them get their OSV record (`https://api.osv.dev/v1/vulns/<id>`) read
   through the fetch broker's `web.fetch` (the only path to the web; JSON is returned as untrusted
   text inside the broker envelope).
3. Relevance is deterministic (`RelevanceRule`): CRITICAL in a running image, the OSV record names
   the CVE, it was published inside `lookback` (30 days), and its `affected[].package.name` equals a
   running package (or the record lists no package, in which case the match is on the id alone and
   the issue says so).
4. The model drafts a triage note (`{summary, mitigation}`) from the record. It decides nothing:
   it is not asked whether to file, so advisory text cannot suppress or trigger a filing.
5. Before each write, the OPA sidecar decides `draft.ticket` (tier `write_proposal`); a deny or an
   unreachable sidecar writes nothing. Then: an issue already carrying this CVE's hidden marker →
   duplicate; an open `VEX triage: <CVE>` issue (owned by `vex-triage.py`) → one comment on it;
   otherwise, only with `create-issues: true`, one new issue `Vuln intel: <CVE> in <package>`.

## Phasing

`create-issues` defaults to `false`: ADR-0408 S4 starts with comments only, and switches on issue
creation after 30 days of measured precision. With it off, a relevant CVE without a triage issue
is recorded as `DEFERRED` and retried on the next run, never dropped.

## What it deliberately does not do

- KEV: CISA's KEV feed exceeds the broker's per-call content cap, and KEV escalation already runs
  hourly in `vex-triage.py` (ADR-0408 S3).
- Reachability through Gateway routes and NetworkPolicies, and the money-path flag: not computed
  yet; the issue lists namespace and image so a human can judge.

## Configuration

| Key | Meaning |
|---|---|
| `openbank.vuln-intel-watcher.enabled` | kill switch |
| `openbank.vuln-intel-watcher.check-cron` | schedule (charter: daily 06:00 UTC) |
| `openbank.vuln-intel-watcher.create-issues` | allow NEW issues, not only comments |
| `openbank.vuln-intel-watcher.inventory.prometheus-url` | Prometheus holding the trivy-operator metrics |
| `openbank.vuln-intel-watcher.broker.mcp-url` | fetch broker MCP endpoint |
