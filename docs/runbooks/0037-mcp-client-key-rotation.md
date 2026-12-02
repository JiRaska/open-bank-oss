# Runbook 0037 — Rotate a Tier H MCP client's signing key

Status: Ready (the procedure is verified against the pinned Keycloak by
`test_tier_h_key_rotation_keeps_grants`; the live-realm step is owner-gated)
Owner: Security + MCP channel owner
Related: ADR-0385 D1 and its 2026-12-02 amendment (#16666), runbook 0009 (realm import),
`openbank-mcp-service/src/main/resources/mcp-client-allowlist.yaml`.

## Why this procedure exists

A Tier H client authenticates with `private_key_jwt` against a key set pinned **by content**:
- the key set is committed under `openbank-mcp-service/src/main/resources/mcp-clients/`;
- its sha256 is declared in the allowlist;
- the realm holds it inline (`use.jwks.string`).

Keycloak never fetches the client's keys, so a platform publishing a new key changes nothing
until we commit it. Refresh tokens are bound to the client, not to the key that signed the
assertion that obtained them. A two-key swap therefore rotates the key without invalidating any
customer's grant. The e2e test proves this on the pinned image: the old grant refreshes under the
new key, the removed key is refused with `invalid_client`, and the grant survives the removal.

## Procedure

1. **Obtain the new public key.** Use the platform's published key set or its support channel.
   Never take a key from an unauthenticated message. Record the `kid` and where it came from.
2. **Add the key (PR 1).** Edit `mcp-clients/<client>.jwks.json` so it holds BOTH the old and
   the new key, then update `jwks_sha256` in the allowlist (`shasum -a 256 <file>`). Regenerate the
   realm clients with `python3 .github/scripts/gen-mcp-realm-clients.py`. The enforced
   `mcp-client-realm-parity` gate fails until file, hash and realm agree. Four-eyes review: the
   reviewer re-derives the hash and checks that the new key is the one recorded in step 1.
3. **Deploy to the realm.**
   - **Import artifact:** `--import-realm` only runs on a cold start. Reconcile the import Secret
     from the committed template as in runbook 0009, so that a restart does not roll the change
     back.
   - **Live realm:** an owner applies the same `jwks.string` to the client, either in the admin
     console (Clients → `<client>` → Keys → JWKS) or with
     `PUT /admin/realms/openbank-customers/clients/{id}`, from a break-glass admin session.
     Confirm it took effect by reading the client back.
4. **The platform switches** to signing assertions with the new key. Watch the client's refresh
   errors in the realm's stored events (admin console → Events, or
   `GET /admin/realms/openbank-customers/events?client=<client>&type=REFRESH_TOKEN_ERROR`). The
   error rate should stay flat.
5. **Remove the old key (PR 2)** once the platform confirms the switch and no assertion has used
   the old `kid` for 24 h: refresh events carry `client_jwt_kid` (measured on 26.8.2-3). Repeat steps 2
   and 3 with the new key alone.
6. **Who accepts the re-pin:** the MCP channel owner and one security reviewer, as two approvals
   on each PR. The re-pin is a change of a credential's trust anchor, not a configuration tweak.

## Rollback

During the overlap window the old key is still pinned, so rollback is simply not doing step 5.
After step 5, re-add the old key with the same procedure. No customer grant needs to be reissued
in either direction.
