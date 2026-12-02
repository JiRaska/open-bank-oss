
## Restriction fence (the legal-orders ADR (#17943) D2)
- `RestrictionPostingFence` runs inside `save`/`saveReversal`. A new journal write path that skips
  those two methods skips the fence too, so route it through them.
- A permit's intent is built from scale-free amounts (`stripTrailingZeros`): the command and the
  domain entry carry different BigDecimal scales, so `toPlainString()` alone never matches.
- Never write `ledger_restriction*` from a test or migration to "enrol" an account; the endpoint is
  the enrolment path and the IT drives it.
