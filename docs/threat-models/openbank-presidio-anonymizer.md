# Threat Model — Presidio anonymizer (`openbank-presidio-anonymizer`)

**Component:** in-cluster PII anonymizer used after the analyzer; our own digest-pinned, scanned
and signed rebuild of Presidio anonymizer 2.2.362 (`openbank-infra/docker/presidio-anonymizer`).
**Manifests:** `openbank-infra/gitops/components/presidio-anonymizer/deployment.yaml`,
`openbank-infra/gitops/components/ai-platform/presidio.yaml`,
`network-policies.yaml`, `presidio-internal-tls`
**ADRs:** ADR-0031 (AI guardrails), ADR-0175 (prompt handling), ADR-0030 (threat-model discipline), ADR-0358 (protected sandbox image pins)
**Review cadence:** on any change to the TLS listener, the ingress allow-list, anonymizer
operators, or a Presidio upgrade.

Not a money-path service. It is modelled because it receives prompt text and the analyzer hits,
and returns the masked text that LiteLLM may send onward.

---

## 1. Scope

**In scope.** The anonymizer Deployment, its HTTPS listener on 3000, the internal certificate,
and prompt text plus analyzer findings submitted for masking.

**Out of scope.** Detection quality in the analyzer, LiteLLM provider egress, and provider-side
handling of the masked prompt.

## 2. Data flow

```
 litellm / admin-ui / ai-platform pods ──(TB-1: NetworkPolicy, HTTPS/3000)──▶ presidio-anonymizer
```

- **TB-1** — `presidio-anonymizer-ingress-allow-list` admits the `ai-platform` namespace and
  `admin-ui` on port 3000. The process serves TLS from `presidio-internal-tls`.
- Two replicas. No public Ingress.

## 3. Assets

| Asset | Where | Why it matters |
|---|---|---|
| Prompt text and analyzer hits | anonymizer memory | raw personal data before masking |
| Masked prompt | response to LiteLLM | what may leave toward a model provider |
| TLS private key | `presidio-internal-tls` | impersonation of the anonymizer |

## 4. STRIDE

| Category | Threat | Mitigation | Residual |
|---|---|---|---|
| **Spoofing** | A pod pretends to be the anonymizer and returns unmasked text | Callers use the in-cluster Service and verify TLS against `openbank-ca` | A compromised caller can skip the anonymizer unless LiteLLM enforces the guardrail |
| **Tampering** | A modified image returns the original prompt | Image built in CI, digest-pinned, scanned, cosign-signed | Operator configuration of the anonymizer is application config, not this image pin |
| **Repudiation** | Masking is denied after a leak | The hop is synchronous inside the guardrail path; this pod is not the audit store | No durable anonymizer request log |
| **Information disclosure** | Raw prompt text is readable off-path | NetworkPolicy allow-list; TLS on 3000; no public route | A compromised replica holds recent raw prompts in memory |
| **Denial of service** | Anonymizer unavailable | Two replicas and a PodDisruptionBudget | Both replicas down stops masking |
| **Elevation of privilege** | Escape from a pod that sees raw prompts | Non-root process, dropped capabilities, TLS material mounted read-only | — |

## 5. Verification

- Image: `platform-images.yml` rebuild, scan, sign and attest on changes under `openbank-infra/docker/presidio-anonymizer`.
- Delivery: the dedicated Application starts dormant during ownership transfer; the shared
  Certificate, Services, disruption budgets and ingress policies stay with the reviewed
  LiteLLM Application. Automatic image promotion requires the separate verified activation.
- Runtime: HTTPS on 3000 with `presidio-internal-tls`.
- Network: the generated ingress allow-list is the reachability surface.
