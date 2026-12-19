# Threat Model — vuln intel watcher (`openbank-vuln-intel-watcher`)

**Component:** the daily control-plane agent that matches newly published OSV advisories against
the running-image vulnerability inventory and comments on (or files) one triage issue per
relevant CVE.
**Manifests:** `openbank-infra/gitops/components/vuln-intel-watcher/`
(`vuln-intel-watcher.yaml`, `externalsecrets.yaml`, `postgres.yaml`, `network-policies.yaml`,
`networkpolicy-vuln-intel-watcher-egress.yaml`, `vuln-intel-watcher-opa-bundle.yaml`)
**ADRs:** ADR-0408 (D4, the charter), ADR-0387 (public-web reads through the broker), ADR-0030
(VEX lifecycle), ADR-0031 (agent charters), ADR-0148 (prompts and evals), ADR-0237 (liveness)
**Review cadence:** on any change to the charter in `agents.yaml`, the prompt, the relevance rule,
the issue writer, or the pod's network or secret wiring.

Not a money-path service. It is modelled because it turns public web content (advisory text) and
an in-cluster inventory into a write (a GitHub issue or comment).

---

## 1. Scope

**In scope.** The watcher Deployment, its OPA sidecar, its database, its three credentials
(Keycloak client secret, LiteLLM virtual key, GitHub token), the inventory read and the path
advisory → rule → model note → issue.

**Out of scope.** The fetch broker (own threat model), trivy-operator and Prometheus (ADR-0408 S1),
the LiteLLM gateway, GitHub itself, and the VEX verdict (a human's; charter `requires_human`).

## 2. Data flow

```
 watcher ──(TB-0: PromQL GET, Prometheus :9090)──▶ trivy_vulnerability_id series
    │──(TB-1: client_credentials, Keycloak :8080)──▶ token (sub agent:…, aud openbank-fetch-broker)
    │──(TB-2: web.fetch, broker :8172)──▶ broker ──▶ api.osv.dev/v1/vulns/<id>
    │──(TB-3: chat, LiteLLM :4000)──▶ model          (advisory only inside the data section)
    │──(localhost :8181)──▶ OPA sidecar: draft.ticket?
    └──(TB-4: HTTPS api.github.com)──▶ one comment or issue per CVE
```

- **TB-0** — two read-only instant queries. Label values become issue text and one URL path
  segment; the vuln id must match a plain advisory-id pattern before it is used in a URL.
- **TB-2** — the only public-web host is `api.osv.dev`; GET, no query string (broker).
- **TB-3** — the model writes a note only; relevance is decided before the call by a
  deterministic rule, so the model's answer cannot cause or prevent a filing.
- **TB-4** — not open yet. The agent ships disabled and its egress policy has no internet rule, so
  the pod cannot reach GitHub at all. Enabling it adds GitHub's published `api` CIDRs on TCP 443
  as a second, declared egress policy, together with its Argo CD Application (the gate requires
  both).
  **Residual once it is open:** a NetworkPolicy is IP-level and cannot restrict to the hostname
  `api.github.com`. Those ranges are shared with `github.com`, `raw.githubusercontent.com` and
  the objects/codeload hosts, so the pod will be able to reach them. What bounds that: the pod has no code
  path that fetches an advisory-chosen URL except through the broker (TB-2) — the only direct
  HTTP client it builds targets the fixed GitHub REST base for issue reads and writes — and the
  GitHub token is scoped to issues on this one repository, so reaching another GitHub host buys
  no write and no secret. It will be the same exception as regulatory-obligations-watcher
  (`check-public-web-fetch.py` `DECLARED_EXTERNAL_EGRESS`).

## 3. Assets

| Asset | Where | Why it matters |
|---|---|---|
| GitHub token (issues:write, this repo) | `vuln-intel-watcher-github` Secret | issue spam or misleading triage entries under the agent's name |
| Keycloak client secret | `vuln-intel-watcher-oidc` Secret | lets a holder read `api.osv.dev` through the broker |
| LiteLLM virtual key | `vuln-intel-watcher-model` Secret | model spend (budgeted per key) |
| Finding and examination history | `vulnintel-db` | the dedup memory and the lookup-rotation record; also the ONLY copy of deferred / not-filed / examined rows (audit evidence of non-actions). Backup is required before the agent is enabled (see `postgres.yaml`) |

## 4. STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| **Spoofing** | Another workload uses the watcher's identity at the broker | Secret mounted in this pod only; broker binds caller to `sub` and audience | A pod compromise yields reads of one public host |
| **Tampering** | Advisory text instructs the model ("not affected", "open a PR") | Relevance decided by `RelevanceRule` before the model runs; note is a closed `{summary, mitigation}` object; no tool surface | A biased note; it is labelled model-written and a human reviews it |
| **Tampering** | A crafted metric label steers the OSV fetch or forges issue text | Vuln id allow-pattern before use in a URL; `@`, `#`, `<!--`, `|` defused in every rendered field, `matchedOn` included | Label text still appears (defused) in the issue table |
| **Tampering** | An advisory forges another CVE's dedup marker (e.g. in `affected[].package.ecosystem`) to suppress that CVE | OSV ecosystem echoed only from a known allowlist (else `other`); `matchedOn` rendered through `inert()` | — |
| **Tampering** | A substituted OSV record for another CVE | The record must name the CVE as id or alias | — |
| **Repudiation** | An entry cannot be traced to its evidence | Each finding row stores model id, prompt hash, tool calls, policy decision, vuln id, advisory URL, sha256 and images; the issue carries the same | — |
| **Information disclosure** | Inventory data leaks to a public site | Requests to the web carry only a CVE id in the path; GET only (broker) | Which CVE ids we look up is observable by OSV |
| **Denial of service** | A lookup cap starves new CVEs (the same first N re-read forever) | Every examined CVE is recorded with its outcome; lookups go least-recently-examined first, so a capped run rotates | — |
| **Denial of service** | Dedup list exceeds its page cap and reads as unreadable | Dedup lists only issues carrying the agent's own `vuln-intel` label; a writer failure on every relevant finding makes the run degraded, never a liveness success | — |
| **Denial of service** | A fault floods the tracker | At most 5 writes per run; one entry per CVE (Postgres + hidden marker); comments-only by default; runs_per_day in the database | — |
| **Denial of service** | A blind run reported as clean hides exposure | Unreachable/empty inventory ⇒ `blindReason`, no findings, no liveness (`BlindRunEarnsNoLivenessIT`) | Alerting on the stale gauge is the operator's control |
| **Elevation of privilege** | The agent writes VEX, bumps a dependency or opens a PR | Charter grants read + `draft.ticket` only; OPA sidecar decides before every write and fails closed; GitHub token scoped to issues | — |
| **Elevation of privilege** | Container escape | `runAsNonRoot`, `drop: [ALL]`, read-only root, seccomp `RuntimeDefault`, no service-account token | — |

## 5. Verification

- `VulnIntelRunServiceTest`: blind on unreachable and on empty inventory, dedup across runs, policy
  deny writes nothing, a missing note cannot suppress a filing, the vuln-id pattern guard.
- `IssueWriterTest`: comment on an open `VEX triage` issue, marker dedup, comments-only phase, defused text.
- `BlindRunEarnsNoLivenessIT` and `VulnIntelEndToEndIT` (real HTTP, real Postgres).
- `opa eval` against the served bundle: `read.public_web` allowed on `api.osv.dev` and denied
  off-list; `draft.ticket` allowed; write and execute denied.
