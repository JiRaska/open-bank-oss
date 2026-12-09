# MCP to Delegation Client mTLS Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Switch only mcp-service's Delegation REST client to authenticated HTTPS while leaving Delegation's transport guard in `report` mode for its 24-hour observation gate.

**Architecture:** Reuse the already deployed `mcp-delegation-client-tls` Secret and `mcp-delegation-tls` ConfigMap. Project both forms of Quarkus configuration into `/app/config`, select the named `delegation-mtls` TLS bucket, and change only the mcp-to-delegation URL and ASVS baseline entry. Enforcement remains a separate later PR.

**Tech Stack:** Kubernetes GitOps YAML, Quarkus named TLS configuration, Python manifest assertions, existing repository governance gates, GitHub CLI.

## Global Constraints

- Do not set `OPENBANK_DELEGATION_MCP_TRANSPORT_MODE=enforce`.
- Do not add a plaintext fallback or make the client certificate Secret optional.
- Retire only the mcp-service to delegation-service ASVS V9.1 baseline entry.
- Do not claim runtime rollout or successful traffic from static validation.
- Preserve bearer authentication, application authorization, other callers, APIs, events, and schemas.
- Sign commits with `git commit -s -S`; link PR with `Refs #18409`, not `Closes`, because observation and enforcement remain open.

---

### Task 1: MCP client switch and focused regression proof

**Files:**
- Modify: `openbank-infra/gitops/components/mcp/mcp-service.yaml`
- Modify: `.github/asvs-l3-baseline.txt`

**Interfaces:**
- Consumes: Secret `mcp-delegation-client-tls`, ConfigMap `mcp-delegation-tls`, key `application.yaml`, TLS bucket `delegation-mtls`.
- Produces: REST client URL `https://delegation-service.delegation.svc:8443` and env `MCP_DELEGATION_TLS_CONFIGURATION=delegation-mtls`.

- [ ] **Step 1: Remove the stale baseline entry first and prove the existing gate goes red**

Remove these three lines from `.github/asvs-l3-baseline.txt`:

```text
# plaintext mcp->delegation hop (ADR-0383 D3 grant lookup, #16800); delegation-service has no mTLS
# listener yet; retires with fleet mTLS (baseline Layer 1).
V9.1 openbank-infra/gitops/components/mcp/mcp-service.yaml:136: plaintext http:// env value http://delegation-service.delegation.svc:8126
```

Run:

```bash
python3 .github/scripts/check-asvs-l3.py --enforce --baseline .github/asvs-l3-baseline.txt > /tmp/mcp-asvs-red.log 2>&1; rc=$?; cat /tmp/mcp-asvs-red.log; test "$rc" -ne 0
```

Expected: non-zero gate result naming the still-present plaintext mcp-to-delegation URL. This proves the test discriminates the intended defect.

- [ ] **Step 2: Switch the client environment**

Replace the Delegation env entry with:

```yaml
            # Customer-channel grant lookup and proposals (ADR-0383 D3), authenticated by the
            # dedicated client certificate below; Delegation remains in report mode during observation.
            - name: QUARKUS_REST_CLIENT_DELEGATION_SERVICE_URL
              value: https://delegation-service.delegation.svc:8443
            - name: MCP_DELEGATION_TLS_CONFIGURATION
              value: delegation-mtls
```

- [ ] **Step 3: Mount the certificate and project the TLS bucket**

Add to the application container's `volumeMounts`:

```yaml
            - name: delegation-client-tls
              mountPath: /mnt/delegation-client-tls
              readOnly: true
```

Change `mcp-default-config` from a single ConfigMap to a projected volume and add the required Secret:

```yaml
        - name: mcp-default-config
          projected:
            sources:
              - configMap:
                  name: mcp-bound-read-tls
                  items:
                    - key: runtime.properties
                    path: application.properties
              - configMap:
                  name: mcp-delegation-tls
                  items:
                    - key: application.yaml
                      path: application.yaml
        - name: delegation-client-tls
          secret:
            secretName: mcp-delegation-client-tls
            optional: false
```

Correct the indentation of `path: application.properties` to align with `key` when editing; the resulting YAML must match this valid shape:

```yaml
                  items:
                    - key: runtime.properties
                      path: application.properties
```

- [ ] **Step 4: Prove the gate and manifest contract pass**

Run:

```bash
python3 .github/scripts/check-asvs-l3.py --enforce --baseline .github/asvs-l3-baseline.txt
bash .github/scripts/check-duplicate-yaml-keys.sh
python3 - <<'PY'
import yaml
from pathlib import Path
p = Path('openbank-infra/gitops/components/mcp/mcp-service.yaml')
docs = list(yaml.safe_load_all(p.read_text()))
d = next(x for x in docs if x and x.get('kind') == 'Deployment')
c = d['spec']['template']['spec']['containers'][0]
env = {x['name']: x.get('value') for x in c['env']}
assert env['QUARKUS_REST_CLIENT_DELEGATION_SERVICE_URL'] == 'https://delegation-service.delegation.svc:8443'
assert env['MCP_DELEGATION_TLS_CONFIGURATION'] == 'delegation-mtls'
assert env.get('OPENBANK_DELEGATION_MCP_TRANSPORT_MODE') != 'enforce'
mounts = {x['name']: x for x in c['volumeMounts']}
assert mounts['delegation-client-tls']['mountPath'] == '/mnt/delegation-client-tls'
assert mounts['delegation-client-tls']['readOnly'] is True
volumes = {x['name']: x for x in d['spec']['template']['spec']['volumes']}
assert volumes['delegation-client-tls']['secret'] == {'secretName': 'mcp-delegation-client-tls', 'optional': False}
sources = volumes['mcp-default-config']['projected']['sources']
assert sources[0]['configMap']['items'] == [{'key': 'runtime.properties', 'path': 'application.properties'}]
assert sources[1]['configMap']['items'] == [{'key': 'application.yaml', 'path': 'application.yaml'}]
print('MCP Delegation mTLS manifest contract: PASS')
PY
```

Expected: all commands exit 0 and the assertion prints `PASS`.

- [ ] **Step 5: Commit and push the implementation**

```bash
git add openbank-infra/gitops/components/mcp/mcp-service.yaml .github/asvs-l3-baseline.txt docs/superpowers/plans/2026-12-09-mcp-delegation-client-mtls.md
git commit -s -S -m "security(mcp): switch Delegation client to mTLS"
git push -u origin security/mcp-delegation-client-mtls
```

Expected: one signed implementation commit and a remote branch ready for PR.

### Task 2: Documentation, full validation, PR, and CI evidence

**Files:**
- Modify: `docs/runbooks/mcp-transport-mtls-cutover.md`
- Modify: `docs/threat-models/openbank-mcp-service.d/2026-12-02-delegation-mtls-client.md`
- Modify: `docs/threat-models/openbank-delegation-service.d/2026-12-02-mcp-transport-mtls.md`
- Create: `tmp/mcp-client-mtls-pr-body.md` (untracked PR body)

**Interfaces:**
- Consumes: Task 1's client switch and the live prerequisite evidence gathered from `openbank-sandbox`.
- Produces: reviewable PR with static checks and runtime prerequisites reported separately; issue #18409 remains open for observation and enforcement.

- [ ] **Step 1: Record the phase boundary without claiming deployment**

Update the existing runbook and threat-model deltas to state that the client-switch change now carries the HTTPS URL, `delegation-mtls`, certificate mount, and projected YAML configuration. Keep the wording phase-neutral (`the client-switch phase ...`), not a claim that a cluster has rolled it. Preserve the requirements for 24 hours of successful guarded-route traffic and zero `would_refuse` before enforcement.

- [ ] **Step 2: Run focused governance validation**

Run:

```bash
python3 .github/scripts/check-asvs-l3.py --enforce --baseline .github/asvs-l3-baseline.txt
python3 .github/scripts/check-tls-certificate-reload.py
python3 .github/scripts/check-mtls-keeps-http-port.py --enforce
python3 .github/scripts/check-mtls-bearer-only.py --enforce
bash .github/scripts/check-duplicate-yaml-keys.sh
python3 openbank-infra/scripts/gen-network-policies.py
git add -A --intent-to-add openbank-infra/gitops/components/
git diff --exit-code openbank-infra/gitops/components/
python3 openbank-infra/scripts/check-threat-model-diff.py --base origin/main --enforce
git diff --check origin/main...HEAD
```

Expected: every applicable command exits 0 with no generated NetworkPolicy drift. If a script name differs on current main, use the actual gate command discovered from `.github/gates/gates.yaml`; record the exact executed command.

- [ ] **Step 3: Verify the live prerequisites read-only**

Use `kubectl` against `openbank-sandbox` and record:

```text
Certificate Ready=True; Secret contains tls.crt/tls.key; ConfigMap contains application.yaml.
Delegation has a ready 8443 endpoint and OPENBANK_DELEGATION_MCP_TRANSPORT_MODE=report.
delegation-mcp-read-https-ingress admits platform/mcp-service to TCP 8443.
Keycloak's MCP authority certificate verifies against delegation-internal-tls/ca.crt.
```

Do not print private keys, passwords, tokens, or certificate payloads. Delete temporary live Secret JSON files after extracting these non-sensitive facts.

- [ ] **Step 4: Review and commit documentation**

```bash
git diff --check
git diff origin/main...HEAD -- openbank-infra/gitops/components/mcp/mcp-service.yaml .github/asvs-l3-baseline.txt docs/runbooks/mcp-transport-mtls-cutover.md docs/threat-models/openbank-mcp-service.d/2026-12-02-delegation-mtls-client.md docs/threat-models/openbank-delegation-service.d/2026-12-02-mcp-transport-mtls.md
git add docs/runbooks/mcp-transport-mtls-cutover.md docs/threat-models/openbank-mcp-service.d/2026-12-02-delegation-mtls-client.md docs/threat-models/openbank-delegation-service.d/2026-12-02-mcp-transport-mtls.md
git commit -s -S -m "docs(delegation): record MCP client switch phase"
git push
```

Expected: only phase documentation changes; no enforcement claim or unrelated edits.

- [ ] **Step 5: Open the PR with the complete template**

Write the body to `tmp/mcp-client-mtls-pr-body.md` and create with:

```bash
gh pr create --repo JiRaska/open-bank-oss --base main --head security/mcp-delegation-client-mtls \
  --title "security(mcp): switch Delegation client to mTLS" \
  --body-file tmp/mcp-client-mtls-pr-body.md
```

The body must include `Refs #18409`, summary, exact static checks, live prerequisite evidence, security checklist, DORA and PSD2/SCA impact, rolling deployment, and rollback while guard remains in `report`. Mark runtime post-rollout traffic and the 24-hour observation gate as not yet performed.

- [ ] **Step 6: Inspect CI and deliver the remaining gate honestly**

Run:

```bash
gh pr checks --repo JiRaska/open-bank-oss <PR_NUMBER> --watch
gh pr view --repo JiRaska/open-bank-oss <PR_NUMBER> --json url,state,mergeStateStatus,statusCheckRollup
```

Expected: all required checks green before enabling squash auto-merge. If money-path or security review rules require human approval, do not bypass them. Do not create the enforcement PR until issue #18409's full 24-hour observation gate has passed.
