- **2026-12-18: a downstream 404 is a refusal, not an outage (#19315).** The authority and ownership
  lookups caught `NotFoundException`, which the REST client never throws, so an unknown principal or
  resource became `UNVERIFIABLE`. They now test the status: 404 maps to `DENIED` / `NOT_OWNED`; every
  other status, a timeout and a connection failure stay `UNVERIFIABLE`.
  - *Elevation:* none. Both verdicts refuse; no path to `OWNED` or to an authority is added.
  - *Information disclosure:* reduced. An unknown id answered 503 while an existing foreign one was
    refused, so the two could be told apart; both now get the same refusal.
  - *Availability:* `null` inside `rules` or `memberPartyIds` is a 400, previously a 500.
