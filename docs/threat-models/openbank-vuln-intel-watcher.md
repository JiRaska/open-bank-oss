# Threat Model — vuln intel watcher (`openbank-vuln-intel-watcher`)

**Component:** the daily control-plane agent that reads the public record of each critical
CVE in the running-image vulnerability inventory and stores one triage note per CVE.
**Manifests:** `openbank-infra/gitops/components/vuln-intel-watcher/`
(`vuln-intel-watcher.yaml`, `externalsecrets.yaml`, `postgres.yaml`, `network-policies.yaml`,
`networkpolicy-vuln-intel-watcher-egress.yaml`, `vuln-intel-watcher-opa-bundle.yaml`)
**ADRs:** ADR-0408 (D4, the charter), ADR-0387 (public-web reads through the broker), ADR-0030
(VEX lifecycle), ADR-0031 (agent charters), ADR-0148 (prompts and evals), ADR-0237 (liveness)
**Review cadence:** on any change to the charter in `agents.yaml`, the prompt, the relevance rule,
the notes API, or the pod's network or secret wiring.

Not a money-path service. It is modelled because it turns public web content (advisory text) and
an in-cluster inventory into text a reviewer acts on, and because it holds a list of what is
vulnerable where.

---

## 1. Scope

**In scope.** The watcher Deployment, its OPA sidecar, its database, its two credentials
(Keycloak client secret, LiteLLM virtual key), the inventory read and the path
advisory → rule → model note → reviewer.

**Out of scope.** The fetch broker (own threat model), trivy-operator and the findings
collector (ADR-0408 D1, D3), the LiteLLM gateway, and the VEX verdict (a human's; charter `requires_human`).

## 2. Data flow

```
 vuln-findings CronJob ──(TB-0: patch one ConfigMap)──▶ findings file ──(read-only mount)──▶ watcher
 watcher
    │──(TB-1: client_credentials, Keycloak :8080)──▶ token (sub agent:…, aud openbank-fetch-broker)
    │──(TB-2: web.fetch, broker :8172)──▶ broker ──▶ api.osv.dev/v1/vulns/<id>
    │                                             └▶ cveawg.mitre.org/api/cve/<id> (OSV 404 only)
    │──(TB-3: chat, LiteLLM :4000)──▶ model          (advisory only inside the data section)
    │──(localhost :8181)──▶ OPA sidecar: draft.ticket?
    └──▶ own Postgres: one note per CVE ◀──(TB-4: GET, staff token)── admin-ui server
```

- **TB-0** — the collector's ServiceAccount may patch this one ConfigMap by name; the watcher has no
  Kubernetes token. Package and image names become note text and the CVE id one URL path segment;
  the id must match a plain advisory-id pattern before it is used in a URL.
- **TB-2** — the only public-web hosts are `api.osv.dev` and `cveawg.mitre.org`; GET, no query string
  (broker). The second is asked only when the first answers 404, and only for a plain CVE id.
- **TB-3** — the model writes a note only; relevance is decided before the call by a
  deterministic rule, so the model's answer cannot cause or prevent a finding.
- **TB-4** — `GET /findings` needs ROLE_ADMIN or ROLE_OPERATOR and a token issued for this service
  (audience check). The pod has no internet egress at all.

## 3. Assets

| Asset | Where | Why it matters |
|---|---|---|
| Keycloak client secret | `vuln-intel-watcher-oidc` Secret | lets a holder read `api.osv.dev` and `cveawg.mitre.org` through the broker |
| LiteLLM virtual key | `vuln-intel-watcher-model` Secret | model spend (budgeted per key) |
| Triage notes and examination history | `vulnintel-db` | which CVE runs in which image (reconnaissance material), and the ONLY copy of denied / examined rows (audit evidence of non-actions). Backup is required before the agent is enabled (see `postgres.yaml`) |

## 4. STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| **Spoofing** | Another workload uses the watcher's identity at the broker | Secret mounted in this pod only; broker binds caller to `sub` and audience | A pod compromise yields reads of two public hosts |
| **Tampering** | Advisory text instructs the model ("not affected", "open a PR") | Relevance decided by `RelevanceRule` before the model runs; note is a closed `{summary, mitigation}` object; no tool surface | A biased note; it is labelled model-written and a human reviews it |
| **Tampering** | A crafted package or image name steers a fetch or forges page content | Vuln id allow-pattern before use in a URL; admin-ui renders every field as text, never as markup or a link | — |
| **Tampering** | Advisory text reaches the match basis | The basis is fixed text plus our own source label; nothing from the record is echoed | — |
| **Tampering** | A substituted, withdrawn or rejected record | The record must name the CVE (id or alias) and be current (not withdrawn at OSV, PUBLISHED at the CVE Program); otherwise the CVE is unverified, never "not affected" | — |
| **Tampering** | A stopped collector leaves an old file that reads as current | The file carries its observation time; older than 3 h, or from the future, makes the run blind | — |
| **Repudiation** | An entry cannot be traced to its evidence | Each finding row stores model id, prompt hash, tool calls, policy decision, vuln id, advisory URL, sha256 and images; each run stores how it ended | — |
| **Information disclosure** | Inventory data leaks to a public site | No GitHub or other internet egress; requests to the web go through the broker and carry only a CVE id in the path | Which CVE ids we look up is observable by OSV and, for those OSV does not know, by the CVE Program (MITRE) |
| **Information disclosure** | The hosted model learns what runs where | The prompt carries the CVE, package and fixed version; namespace and image are withheld | The model provider learns that a package with that CVE runs here |
| **Information disclosure** | Staff without the detail permission read what is vulnerable where | Role and audience check on `GET /findings`; the admin-ui route checks `vulns:detail` as well | — |
| **Denial of service** | A lookup cap starves new CVEs (the same first N re-read forever) | Every examined CVE is recorded with its outcome; lookups go least-recently-examined first, so a capped run rotates | — |
| **Denial of service** | A fault floods the notes | At most 5 notes per run, one note per CVE, runs_per_day counted in the database | — |
| **Denial of service** | A blind run reported as clean hides exposure | Missing/stale/empty inventory ⇒ `blindReason`, no findings, no liveness (`BlindRunEarnsNoLivenessIT`) | Alerting on the stale gauge is the operator's control |
| **Elevation of privilege** | The agent writes VEX, bumps a dependency or opens a PR | Charter grants read + `draft.ticket` only; OPA sidecar decides before every write and fails closed; the pod holds no GitHub credential | — |
| **Elevation of privilege** | Container escape | `runAsNonRoot`, `drop: [ALL]`, read-only root, seccomp `RuntimeDefault`, no service-account token | — |

## 5. Verification

- `VulnIntelRunServiceTest`: blind inventory, dedup across runs, a policy deny stays invisible, a missing
  note cannot suppress a finding, the vuln-id pattern guard.
- `FindingsFileInventoryAdapterTest`: a missing, damaged, unknown or stale file is blind, never empty.
- `BlindRunEarnsNoLivenessIT` and `VulnIntelEndToEndIT` (real HTTP, real Postgres).
- `opa eval` against the served bundle: `read.public_web` allowed on both hosts and denied
  off-list; `draft.ticket` allowed; write and execute denied.
