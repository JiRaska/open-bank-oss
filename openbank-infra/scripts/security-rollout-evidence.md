# Security rollout evidence

The read-only `security-rollout-evidence.py` tool verifies a reviewed security promotion
against current Deployment, ReplicaSet, Pod and Trivy VulnerabilityReport objects. It
requires Kubernetes read permission for those four resources in each explicitly selected namespace. It produces a private
JSON evidence file and exits nonzero when any selected target cannot be verified.

Supply a private JSON scope containing the exact promotion time, CVEs, and the full set
of affected deployment/container/digest tuples. The following example is synthetic.

```json
{
  "promotedAt": "2026-01-01T10:00:00Z",
  "cves": ["CVE-2026-1234"],
  "targets": [{"namespace": "demo", "deployment": "example", "container": "app", "digest": "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}],
  "milestones": {
    "aware": {"at": "2026-01-01T09:00:00Z", "source": "advisory ingestion record"},
    "artifactReady": {"at": "2026-01-01T09:30:00Z", "source": "signed build completion record"}
  }
}
```

Run from the repository root, using private output paths outside the checkout.

```bash
python3 openbank-infra/scripts/security-rollout-evidence.py --scope /tmp/private-scope.json --out /tmp/private-evidence.json
python3 openbank-infra/scripts/security-remediation-metrics.py /tmp/private-evidence.json
```

Optional milestone names are `published`, `aware`, `assessed`, `mitigated`, `fixAvailable`,
and `artifactReady`. Each has a UTC timestamp and a source identifying the corresponding
evidence. The verifier derives `running` and `verified` from runtime. The summary emits
sample counts, missing counts, median, P95 and maximum for 30- and 90-day windows. It
counts the latest observation per unique promotion and scope. It does not publish targets or CVE IDs.

Scope is an operator assertion about which deployments are affected. Verification requires
all selected replicas to be ready and executing the exact target digest, with a matching fresh
ReplicaSet/container Trivy report that excludes every specified CVE. A fresh report after the
container start establishes the specified repair proof at observation time. Fleet-wide closure
requires the separate inventory/coverage and VEX lifecycle in ADR-0408. Keep raw scopes and
observations out of tracked files and public issues. The aggregate statistics describe observed
promotions, including explicitly missing timestamps, and cannot establish coverage of unrecorded
promotions. This initial tool is an on-demand evidence path; automated milestone ingestion and
retention are still tracked in #19611.

An authorized operator can publish the derived aggregate to the existing admin UI posture
ConfigMap using the explicit `--publish` flag. The command merges only the single
`remediation-metrics.json` key and verifies its read-back. Without that flag the tool
performs no cluster write. Example with an operator's private evidence directory:

```bash
python3 openbank-infra/scripts/security-remediation-metrics.py --publish /tmp/private-evidence.json
```
