- **2026-12-03 — ADR-0400 D4–D6: default mandate at connect, per-account scope shortening.**
  `openbank.delegation.mcp-mandate.required` is now `true` in production. *Elevation (a new
  connection proposes without any customer limit):* activation creates a conservative default
  mandate (5 000 CZK per payment, 20 000 CZK per 7 days, KNOWN payees only, expiry = grant end) for
  every propose-capable grant in the same transaction as the grants, under the connect SCA, and
  publishes one `CONNECT_DEFAULT` event per mandate. A replayed activation inserts nothing.
  Grants created before the switch carry no mandate and are refused (`MANDATE_REQUIRED`). The
  default values are policy constants, not part of the signed connect context: changing them is a
  reviewed config change. **Known limitation:** the customer's connect SCA does not dynamically link
  the default mandate's values (they are not in the connect context hash), so the SCA proves consent
  to the connection, not to these exact limits; binding them needs an app change; residual risk accepted by owner 2026-12-03. *Tampering:* shortening a grant's `valid_to` is edge-only, may only move
  earlier and stay in the future; the V54 trigger clamps the mandate and both changes publish
  events in the same transaction.
