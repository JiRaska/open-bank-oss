---
date: 2026-12-02
decision-status: proposed
delivery-status: partial
followup: "none — full step-up activation and D4 end-to-end audit evidence remain"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [authn, authz, security, admin-ui]
summary: "Declared high-impact staff actions require a fresh phishing-resistant authentication: the token must carry acr=passkey-stepup with auth_time inside a short window, enforced by OPA at the service, not by the UI."
---

# ADR-0399 — Staff step-up authentication for high-impact actions

**Delivery audit (2026-12-08).** High-impact actions can challenge staff through a real passkey flow. Full activation and the accepted audit-evidence loop are not yet demonstrated.

## Context

ADR-0155 decided four-eyes for money-path actions and ADR-0223 put authorization enforcement in the
OPA sidecar. Neither decides how strongly a member of staff must have authenticated, or how
recently, before a specific action. ADR-0066 and ADR-0385 decide that question for customers only.
This ADR is needed because ADR-0380 D6 requires activating a market to use "strong-authentication
controls", and admin-ui today has no step-up at all: one login session carries every role for its
whole lifetime, so a stolen or unattended session can approve, activate or revoke anything that
session's roles allow.

The realm template already declares the `acr` client scope with `oidc-acr-mapper`
(`openbank-infra/gitops/components/keycloak/realm-template.json`), so tokens can carry an
authentication-context class; nothing requests or checks it.

## Decision

### D1. A declared list of step-up actions

`rules.yaml` gains `step_up.actions`, a list of OPA action names that require step-up. The first
entries are the activation-class actions: market grant activation and suspension (ADR-0380 D6,
ADR-0394), licensed-entity provisioning (ADR-0394 D3), `catalog.publish-ir` (ADR-0352 §7), and
programme kill-switch reversal. Adding an action is a reviewed change to that list; the list and
the four-eyes list are independent, and an action may be on both.

### D2. What step-up means

A request for a step-up action is allowed only when the caller's access token carries
`acr = passkey-stepup` and `auth_time` no older than `step_up.max_age_seconds` (initially 300).
`passkey-stepup` is a Keycloak level of authentication reached only by a WebAuthn
(phishing-resistant) assertion in the current authentication, not by a password or a remembered
session. Service accounts can never satisfy it, so a step-up action has no M2M caller by
construction.

### D3. Enforced at the service by OPA, not by the UI

The shared REST policy denies a step-up action unless D2 holds, with a distinct reason
(`step_up_required`) so the UI can react. Admin-ui, on that reason, starts an OIDC re-authentication
with `acr_values=passkey-stepup` and `max_age`, then retries once. The UI hiding a button is never
the control; a direct API call with an ordinary session token is refused.

### D4. Audit

Every allowed step-up action records `acr`, `auth_time` and the session id in the audit event
(ADR-0226 correlation), so a reviewer can tell a fresh passkey assertion from an old session.

### D5. Not in this ADR

Binding the assertion to the exact action payload (WebAuthn challenge = digest of the approval item,
"what you see is what you sign") is stronger and is the intended next step for activation. It
needs a custom authenticator or an in-app WebAuthn ceremony and is left to a follow-up decision.

## Alternatives considered

- **Four-eyes only, no step-up.** Already in place for many actions. Rejected for activation-class
  actions: two stolen or unattended sessions still pass, and ADR-0380 D6 asks for strong
  authentication explicitly.
- **Action-bound WebAuthn signing for every listed action now.** Strongest binding. Deferred (D5):
  it needs a custom Keycloak authenticator or a parallel credential store, which is a larger
  security surface to build and assure first.
- **Short session lifetime for all staff.** Simple. Rejected: it degrades every routine read for
  everyone and still does not prove a phishing-resistant factor at the moment of the action.

## Consequences

**Positive:** activation-class actions cannot be performed with a stale or password-only session;
the rule is enforced where every channel (UI, API, MCP) converges.

**Negative:** a realm change (level-of-authentication flow with a WebAuthn step) that must be
verified against a local Keycloak before merge, per the repo's realm-template rule; staff must
enrol a passkey before they can perform step-up actions.

**Neutral:** four-eyes rules are unchanged.

**Enforcement.** A new checker asserts that every action in `step_up.actions` is matched by the
step-up rule in the shared rego and that no M2M grant (`shared_m2m_matrix_write_grants`) names a
step-up action. Lands advisory, then enforced. An OPA test denies each listed action for a token
without `acr`, with a stale `auth_time`, and for a service-account principal.

## Delivery check

- `grep -n "^step_up:" openbank-libs/governance/rules.yaml` prints the block.
- `opa eval` against a built bundle: a listed action with `acr` absent resolves `allow=false`
  with reason `step_up_required`; with fresh `passkey-stepup` and the role, `allow=true`.
- Admin-ui contains an `acr_values` re-authentication path.
- At decision time all three were absent; the executable checks below measure the current delivered and missing slices.

```bash
test -f openbank-admin-ui/src/components/auth/StepUpPrompt.tsx && echo StepUpPrompt.tsx  # passkey challenge UI
git grep -n -E 'StepUpAudited|step_up_(completed|succeeded)' -- openbank-audit-service/src/main openbank-admin-ui/src  # required D4 step-up audit evidence
```

## Compliance impact

- PCI DSS: not applicable directly; no cardholder-data path changes.
- DORA: strengthens ICT access control for privileged operations (Art. 9 protection measures).
- GDPR: audit stores authentication metadata only; no new personal data categories.
- PSD2: not applicable — customer SCA is unchanged; this concerns staff.
- CNB: supports the expectation of strong authentication for privileged banking operations; legal
  confirms the applicable wording.

## References

- ADR-0066, ADR-0155, ADR-0223, ADR-0226, ADR-0352, ADR-0380, ADR-0385, ADR-0394
- `openbank-infra/gitops/components/keycloak/realm-template.json` (`acr` scope)
- #17931, #16327
