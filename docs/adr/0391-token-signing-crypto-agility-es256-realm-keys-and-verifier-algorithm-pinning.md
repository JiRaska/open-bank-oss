---
date: 2026-11-30
decision-status: proposed
delivery-status: partial
followup: "#17863 — customer-realm RSA key retired live via remove-customer-rsa; OpenBao realm-import blob reconcile (runbook 0009)"
authors: [jiri.raska]
supersedes: []
superseded-by: []
delivery-repos: []
tags: [authn, crypto-keys, security]
summary: "Both Keycloak realms sign tokens with ES256, and every resource server pins the algorithm it accepts. Changing the realm default alone protects nothing while an RSA key stays in the JWKS."
---

# ADR-0391 — Token signing crypto-agility: ES256 realm keys and verifier algorithm pinning

## Context

Neither realm template declared a key provider, so Keycloak signed every access and ID token with
its generated RSA-2048 key. On 2026-11-30 the live JWKS of both `openbank` and
`openbank-customers` held exactly one signing key, RS256. Most of the platform had already moved
off RSA: cert-manager issues ECDSA, DPoP accepts ES256/EdDSA, cosign signs with a KMS
`ECC_NIST_P256` key, and the ingress prefers a hybrid ML-KEM key exchange. The token layer was
the main RSA dependency the platform itself controls.

The trigger was an unconfirmed public claim of a classical break of RSA-2048. Whether or not it
holds up, the platform had no tested way to change token algorithms, and that is the gap this
ADR closes.

Two facts shape the decision:

1. **A resource server accepts any algorithm for which the JWKS has a key.** Quarkus OIDC
   selects the verification key by `kid` and does not restrict the algorithm unless
   `quarkus.oidc.token.signature-algorithm` is set. So switching the realm default to ES256 while
   the RSA key is still published lets a party that can forge RS256 keep forging. Changing the
   default is necessary, but it protects nothing on its own.
2. **Declaring any key provider in a realm import suppresses Keycloak's defaults.** I measured
   this on Keycloak 26.4: a template with only `ecdsa-generated` imported one ES256 key and no
   RSA, HMAC or AES key. That would break HS512 refresh tokens.

## Decision

We will:

1. Declare in both realm templates an `ecdsa-generated` P-256 provider (priority 200) and
   `defaultSignatureAlgorithm: ES256`, and list the four Keycloak default providers explicitly.
2. Pin RS256 per client only where a relying party is known to require it: the two
   bank-hosted MCP clients, until `HostedBankCustody` holds EC pins (it now accepts both).
3. Pin each resource server's accepted algorithm with
   `quarkus.oidc.token.signature-algorithm=ES256` (environment
   `QUARKUS_OIDC_TOKEN_SIGNATURE_ALGORITHM`, plus each named tenant), rolled out only after the
   live realms issue ES256. This is the step that actually removes RS256 forgery from the
   resource-server path.
4. Disable the RSA signing key once no client pins RS256. Disabled means it is no longer
   published, so every verifier stops accepting it.

The live realms change through the owner `kcadm` procedure in
`openbank-infra/gitops/components/keycloak/README.md`, because realm import runs on cold start
only.

## Alternatives considered

- **Change only the realm default.** This is the cheapest option. It was rejected because of
  fact 1: verifiers would still accept RS256 against the published RSA key.
- **Remove the RSA key immediately.** This removes the risk in one step. It was rejected
  because it breaks every relying party that pins RS256 or validates ID tokens with an RS256
  default (third-party OIDC clients such as OpenBao, GoAlert, GlitchTip and Apicurio had not been
  verified at the time of writing), including the break-glass SSO path.
- **Post-quantum signatures (ML-DSA) now.** Neither Keycloak nor the relying parties support
  them, so this is not available today. Crypto-agility (fact 2 and decision 3) is what makes
  that later move a configuration change.

## Consequences

**Positive**
- Tokens for our own clients are signed with ES256, and resource servers stop accepting RS256
  once decision 3 lands.
- A tested and documented procedure exists for changing the token algorithm, with a rollback
  (`defaultSignatureAlgorithm=RS256`).

**Negative**
- Rollback is ordered too: unpin the verifiers before putting a realm back on RS256, or every
  service rejects every new token. The cutover script's `rollback` refuses while any workload pins.
- The rollout needs an ordered live sequence: add the key, switch the default, then pin the
  verifiers. Pinning a verifier before the realm switches would reject every token.
- Third-party relying parties stay on RS256 ID tokens until each one is verified with ES256.

**Neutral**
- Refresh tokens stay HS512. They are verified only by Keycloak.

## Compliance impact

- PCI DSS: not applicable. This changes token signature algorithms, not cardholder data handling.
- DORA: not applicable as a citation. In plain words, it is ICT risk management for a
  cryptographic dependency.
- GDPR: not applicable. No personal data processing changes.
- PSD2: not applicable. TPP QSeal verification is unchanged and stays RSA, as dictated by the
  QTSP certificates.
- CNB: not applicable. No reporting change.

## References

- `openbank-infra/gitops/components/keycloak/README.md`, section "Token signing algorithm".
- `openbank-mcp-service` `HostedBankJwtVerifier`: per-pin algorithm binding.
- `docs/strategy/08-risk-register.md` R-005 (crypto-agility).
