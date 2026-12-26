---
date: 2026-12-22
decision-status: accepted
delivery-status: partial
followup: "#20146 — no bank host blocks yet; each is promoted after at least 7 days of clean detection"
authors: [Jiri Raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [networking, security, gitops, finops]
summary: "Coraza with the OWASP rule set runs detection-only on every HTTPS edge listener unless exempted in writing; blocking is switched on per host after clean detection data. It runs in the existing proxies, so it adds no pod or load balancer."
---

# ADR-0412 — Detect with the WAF on every edge host, block per host

## Context

ADR-0324 moved every public host to one Envoy Gateway and gave one of them, the developer portal, a
blocking Coraza filter. The other fifteen had no WAF, and nothing reported that. ADR-0357 and ADR-0361
rejected a blocking WAF on every host and left detection-only Coraza open. The security baseline
(`docs/strategy/04-security-baseline.md`) requires a WAF on all ingress.

The module is already loaded in the edge proxies, so coverage needs configuration and not capacity. It
does need care: one proxy serves every host, and rule evaluation runs on its worker threads.

## Decision

We will attach one detection-only Coraza policy to every HTTPS listener of the edge Gateway.

- **Exemptions are written down.** A listener is targeted, or it is listed with a reason. The gate
  `edge-waf-coverage` compares both lists with the Gateway.
- **Inspection is bounded.** The baseline reads the URL and headers, not bodies or cookies, and skips
  oversized input after recording it. Every inspected route with a backend has a per-client rate
  limit, which runs before the WAF; the same gate requires it.
- **Request values stay out of Loki.** The access log carries rule IDs, and log collection drops the
  module's lines with matched text. Those lines remain in the proxy's container log on the node until
  it rotates, readable by whoever may read pod logs in that namespace.
- **Blocking is a decision per host.** It needs at least 7 days of normal use without a false positive,
  and a route-scoped policy (`docs/runbooks/edge-waf.md`).
- **Policies are tested in the real proxy.** Kubernetes accepts rules that do not compile, so CI loads
  the manifests into the pinned Envoy and module images.

FinOps: no new pod, load balancer, scrape or resource request. The added metric series are one per
route and matched rule. The added log volume is one field per access-log line.

## Alternatives considered

- **Block on every host now.** Rejected: the rule set refuses methods the APIs use and matches some
  normal traffic, and nobody has measured which on these hosts.
- **A managed WAF in front of the load balancer.** Rejected: it does not attach to a network load
  balancer, a second hop would break the client address that rate limits depend on, and it has a
  running cost.
- **A separate Gateway for risky hosts.** Rejected: a second load balancer has a running cost, and the
  input caps address the shared-proxy concern.
- **Validate requests against OpenAPI at the edge.** Rejected: the services already do this, and a
  second copy of each contract would drift.

## Consequences

**Positive**
- Attacks on any covered host are visible, with the rule and the route.
- A new public host cannot be added without a decision about the WAF.

**Negative**
- Detection stops nothing. Until a host is promoted, its protection is what its service does itself.
- Attacks in request bodies are not seen on detection-only hosts.
- Detection can be evaded: input over the caps is recorded as such and not inspected further.
- Rate limits count per client address and proxy replica, so many addresses together can still cost
  CPU. `EdgeProxyCpuSaturated` reports it.
- Envoy Gateway applies no rate limit to paths the proxy answers itself (decoys, refused paths), and
  the WAF still inspects them. The gate lists those rules.
- The module holds a request's headers until its first body byte. A client that waits for a response
  before it sends any body, such as a bidirectional stream, would stall. No current route does this.
- A fault in the module now affects more hosts, because they share the proxy.

**Neutral**
- The developer portal keeps its blocking policy, which replaces the baseline on its route.

## Compliance impact

- PCI DSS: not applicable — no cardholder data path is changed, and no claim of WAF compliance is made
- DORA:    supports the detection of anomalous activity on public endpoints; no article is claimed
- GDPR:    supports data minimisation: matched request text is not sent to log storage; no article is claimed
- PSD2:    not applicable — authentication and API contracts are unchanged
- CNB:     not applicable — no reporting or outsourcing arrangement changes

## References

- ADR-0324, ADR-0357, ADR-0361
- `docs/runbooks/edge-waf.md`
