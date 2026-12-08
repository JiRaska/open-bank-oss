- **2026-12-02 (#16665)** — Customers-realm authorization server: no DCR, no self-registration, RFC 8707 resource mandatory.
  - *Elevation of privilege (client admission).* The customers realm declared no client-registration
    policies, so a cold import installed Keycloak's defaults, which admit AUTHENTICATED dynamic client
    registration (an initial access token or a `manage-clients` bearer). ADR-0385 makes the allowlist
    the only admission path. `gen-mcp-realm-clients.py` now owns the whole policy list: `max-clients`
    0 plus an empty `trusted-hosts` for both the anonymous and the authenticated endpoint.
    `mcp-client-realm-parity` fails if either subtype is not refused, and the Keycloak IT asserts both
    requests are refused and that the realm's client set is unchanged.
  - *Spoofing / account creation.* `prompt=create` answered 500 because the registration form flow
    listed `webauthn-register-passwordless`, a required action rather than a FormAction. "Unreachable"
    held only because Keycloak crashed. Self-registration is now off, because customers are provisioned
    by onboarding (ADR-0069, `user.id == partyId`). The invalid step is gone, and passkey enrolment
    remains the realm's default required action. The MCP client guard refuses `prompt=create` with
    `invalid_request` at PAR and at the authorization request, whatever the realm flag says.
  - *Tampering (audience).* The guard accepted a PAR with NO `resource`. An absent resource is now
    `invalid_target` like a foreign one (ADR-0385 D7.4). Tokens keep their fixed audience
    (`openbank-mcp-service`), and mcp-service still enforces `aud`. The bank-hosted adapter always
    sends its bound resource. A third-party MCP client that omits `resource` is refused at PAR and
    gets an OAuth error, not a token.
