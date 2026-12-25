# openbank-vuln-intel-watcher

The runtime of the `vuln-intel-watcher` agent (ADR-0408 D4). Once a day it reads the public
record of every critical CVE the cluster actually runs and drafts ONE triage note per CVE. The note stays in this service's database and is read by staff through admin-ui. The agent
writes nothing anywhere else: no GitHub issue, no PR, no VEX file, no bump.

## One run

1. Read the running inventory: the findings file the `vuln-findings` CronJob publishes every 15
   minutes (ADR-0408 D3), the same observation the admin-ui count comes from. A missing, damaged,
   empty or stale file (older than 3 h) makes the run **blind**: no lookups, no findings,
   `livenessEarned: false`, counted `outcome="blind"`. A blind run is never reported as "nothing
   affects us".
2. Every CRITICAL CVE in the inventory (or one without a severity and a CVSS score of at least 9)
   that has no note yet is a candidate. Up to `max-lookups-per-run` of them get their public
   record read through the fetch broker's `web.fetch` (the only path to the web; JSON is returned as
   untrusted text inside the broker envelope): from OSV (`https://api.osv.dev/v1/vulns/<id>`), or,
   only when OSV answers 404, from the CVE Program (`https://cveawg.mitre.org/api/cve/<id>`). An OSV
   refusal or outage does not lead to the second source.
3. Relevance is deterministic (`RelevanceRule`): CRITICAL in a running image, and the record names
   the CVE. There is no age limit, and the package is not compared again: the scanner has already
   matched it, and records spell package names differently or omit them. A record that is missing,
   withdrawn, rejected or about another CVE leaves the CVE unverified and the run `PARTIAL` or `DEGRADED`.
4. The model drafts a triage note (`{summary, mitigation}`) from the record. It decides nothing:
   it is not asked whether to record, so advisory text cannot suppress or trigger a finding.
5. Before each write, the OPA sidecar decides `draft.ticket` (tier `write_proposal`); a deny or an
   unreachable sidecar stores only the denial. Without a model answer the finding is stored without
   a note (`RECORDED_WITHOUT_NOTE`) and the next run tries the note again.

## Reading the result

`GET /api/v1/vuln-intel-watcher/findings` returns the newest record per CVE, whether the agent is
enabled, and how the last run ended. An empty list means "nothing to report" only with a recent
`SUCCEEDED` run. `PARTIAL` means that some critical CVEs were not looked up; `reason` counts them.

## What it deliberately does not do

- GitHub: the tracker is public, and which CVE runs in which image is restricted evidence.
- KEV: CISA's KEV feed exceeds the broker's per-call content cap, and KEV escalation already runs
  hourly in `vex-triage.py` (ADR-0408 S3).
- Reachability and the money-path flag: admin-ui already shows the zone next to each finding.

## Configuration

| Key | Meaning |
|---|---|
| `openbank.vuln-intel-watcher.enabled` | kill switch |
| `openbank.vuln-intel-watcher.check-cron` | schedule (charter: daily 06:00 UTC) |
| `openbank.vuln-intel-watcher.inventory.findings-file` | the mounted findings file |
| `openbank.vuln-intel-watcher.inventory.max-age` | a file older than this makes the run blind |
| `openbank.vuln-intel-watcher.max-lookups-per-run` | CVEs looked up per run; the rest waits for the next run |
| `openbank.vuln-intel-watcher.fetch-interval` | pause between two CVEs; keep it above the fetch broker's `per-host-min-interval` (2 s), which refuses an earlier request |
| `openbank.vuln-intel-watcher.broker.mcp-url` | fetch broker MCP endpoint |
