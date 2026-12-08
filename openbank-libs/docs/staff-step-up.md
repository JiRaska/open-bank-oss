# Staff step-up authentication (ADR-0399, shadow mode)

High-impact staff actions require a fresh, phishing-resistant authentication.
The list lives in `openbank-libs/governance/rules.yaml: step_up`:

- `actions`: the `@Authorize` action names that require step-up
  (`catalog.publish-ir` today).
- `acr`: the authentication-context class the token must carry
  (`passkey-stepup`).
- `max_age_seconds`: how old the token's `auth_time` may be (300).
- `enforce`: `false` today (shadow mode).

## Token attributes

For every action the shared `@Authorize` interceptor adds two attributes to the
OPA input, read from the verified JWT:

- `token_acr`: the token's `acr` claim.
- `token_auth_time`: the token's `auth_time` claim, in epoch seconds.

A claim that is absent or unreadable is left out. The policy treats that as a
step-up miss, so it fails closed.

## Policy decision

For a listed action, `rest.rego` collects violations: `acr_mismatch`,
`auth_time_stale`, and `machine_principal`. A service account can never satisfy
step-up.

- **Shadow mode (`enforce: false`).** Nothing is denied. The allow result
  carries `attributes.step_up_shadow_violation`, so the OPA decision log and
  `AuthzDecision.attributes` show which requests would have been refused.
- **Enforced (`enforce: true`).** The policy returns `allow: false` with reason
  `step_up_required`, but only when step-up is the only thing blocking. The
  deny attributes carry `step_up_acr` and `step_up_max_age`, taken from the
  rules data.

## HTTP response

`step_up_required` is the only policy-deny reason a caller is told. The client
has to act on it: re-authenticate with a passkey and retry. Every other deny
stays an anonymous `403 FORBIDDEN`.

```
HTTP/1.1 403 Forbidden
WWW-Authenticate: Bearer error="insufficient_user_authentication", acr_values="passkey-stepup", max_age=300

{"code": "STEP_UP_REQUIRED", "message": "Step-up authentication required", ...}
```

The header follows RFC 9470. Its values come from the deny decision, so they
cannot drift from `rules.yaml`. A value that is not a plain token or a
non-negative integer is left out of the header rather than echoed.

While `enforce` is `false`, the policy never returns this deny, so the response
cannot occur.

## Keycloak

The `openbank-admin-ui` client uses the `admin-ui-step-up` browser flow.
Level 1 is the ordinary staff login. Level 3 (`passkey-stepup`) is reachable
only through a passwordless WebAuthn assertion, with a maximum age of 0, so
every step-up needs a fresh assertion. Staff must enrol a passkey before they
can step up.

`.github/scripts/check-step-up-actions.py` (advisory gate `step-up-actions`)
checks three things: every listed action is covered by the rego rule, every
listed action names a served `@Authorize` action, and no listed action is
declared as an M2M write grant.
