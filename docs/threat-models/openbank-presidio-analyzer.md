# Threat Model — Presidio analyzer (`openbank-presidio-analyzer`)

**Component:** in-cluster PII detector used by the LiteLLM guardrail; our own digest-pinned,
scanned and signed rebuild of Presidio analyzer 2.2.362 (`openbank-infra/docker/presidio-analyzer`).
**Manifests:** `openbank-infra/gitops/components/presidio-analyzer/deployment.yaml`,
`openbank-infra/gitops/components/ai-platform/presidio.yaml`,
`network-policies.yaml`, `presidio-internal-tls`
**ADRs:** ADR-0031 (AI guardrails), ADR-0175 (prompt handling), ADR-0030 (threat-model discipline), ADR-0358 (protected sandbox image pins)
**Review cadence:** on any change to the TLS listener, the ingress allow-list, the recognizer
set, or a Presidio upgrade.

Not a money-path service. It is modelled because prompts that may contain personal data are sent
here before they leave the cluster.

---

## 1. Scope

**In scope.** The analyzer Deployment, its HTTPS listener on 3000, the internal certificate, and
the text of prompts submitted for analysis.

**Out of scope.** The anonymizer, LiteLLM provider egress, and model-provider handling of prompts.

## 2. Data flow

```
 litellm / admin-ui / ai-platform pods ──(TB-1: NetworkPolicy, HTTPS/3000)──▶ presidio-analyzer
```

- **TB-1** — `presidio-analyzer-ingress-allow-list` admits the `ai-platform` namespace and
  `admin-ui` on port 3000. The process serves TLS from `presidio-internal-tls`.
- Three replicas. No public Ingress.

## 3. Assets

| Asset | Where | Why it matters |
|---|---|---|
| Prompt text in flight | analyzer memory | may contain personal or payment data |
| TLS private key | `presidio-internal-tls` | a stolen key lets a caller impersonate the analyzer |
| Detection results | response to LiteLLM | a false negative lets raw PII reach a model provider |

## 4. STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| **Spoofing** | A pod pretends to be the analyzer and receives prompts | Callers use the in-cluster Service and verify TLS against `openbank-ca` | A compromised `ai-platform` pod can still call the real analyzer |
| **Tampering** | A modified image returns empty detections | Image built in CI, digest-pinned, scanned, cosign-signed | Recognizer quality is upstream Presidio behaviour |
| **Repudiation** | A prompt is analyzed with no record | Detection is a synchronous hop in the LiteLLM guardrail path; this pod is not the audit store | Analyzer itself keeps no durable request log |
| **Information disclosure** | Prompt text leaves the allow-listed callers | NetworkPolicy allow-list; TLS on 3000; no public route | Memory of a compromised analyzer replica holds recent prompts |
| **Denial of service** | Analyzer unavailable, guardrail cannot classify | Three replicas and a PodDisruptionBudget | If every replica is down, the guardrail path fails closed or open according to LiteLLM config, which is outside this component |
| **Elevation of privilege** | Escape from a pod that sees raw prompts | Non-root process, dropped capabilities, internal TLS material mounted read-only | — |

## 5. Verification

- Image: `platform-images.yml` rebuild, scan, sign and attest on changes under `openbank-infra/docker/presidio-analyzer`.
- Delivery: the dedicated Application starts dormant during ownership transfer; the shared
  Certificate, Services, disruption budgets and ingress policies stay with the reviewed
  LiteLLM Application. Automatic image promotion requires the separate verified activation.
- Runtime: HTTPS on 3000 with `presidio-internal-tls`.
- Network: the generated ingress allow-list is the reachability surface.
