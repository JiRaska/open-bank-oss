

`OutboxTableShape.sentAtColumn` (výchozí `sent_at`) pojmenovává sloupec s časem doručení u tabulky starší než jednotný tvar; `incentive_outbox` v incentive používá `published_at` (#11902).

### Booking execution regimes

`BookingOperatingMode` in libs-domain owns the closed execution-regime vocabulary
`DOMESTIC`, `FOS` and `BRANCH`. Transaction projections, journal attribution and
offline reporting use that same type. It describes how a versioned booking context
executes; company eligibility, countries, branch identifiers and approvals remain
versioned product configuration, rather than being encoded in the enum.

### Shared ISIN validation

`com.openbank.libs.domain.portfolio.Isin` in libs-domain is the fleet's ISO 6166 ISIN validator (#16773):
format plus the Luhn check digit, and the two-letter prefix checked against the ISO 3166-1 alpha-2
country codes (all 249) and the ISIN-specific prefixes `XS`, `EU`, `XA`–`XD`, `XF`, `QS`, `QT` — the same
set the identifier-differential oracle uses. Treasury's `Isin` delegates to it, and the fix removed the
`known_defect` marker on `XX0378331005` (spec vector, differential `KNOWN_DEFECTS`, and the treasury
`isin-regex` ratchet baseline entry).

## Nedoručené řádky outboxu, pozdní potvrzení a mazání DEAD

Pro repository postavená na `AbstractPanacheOutboxRepository`:

- `openbank_outbox_backlog` počítá každý řádek, který není `SENT` ani `DEAD`: `PENDING`, `FAILED`
  a `DISPATCHING`. `openbank_outbox_oldest_age_seconds` je stáří nejstaršího takového řádku od
  `created_at`. Počítá se i řádek převzatý dispatcherem a řádek čekající na další pokus, takže
  nedostupný broker je vidět jako rostoucí počet. Repository, které přepisuje `countProcessable`
  vlastním dotazem, hlásí to, co počítá jeho dotaz.
- `markFailed` vrací uložený stav, nebo `null`, když nic neuložil, protože řádek už je `SENT` nebo
  `DEAD`, případně neexistuje. Dispatcher pro `null` nehlásí selhání. Pozdní úspěch se stále zapíše
  jako `SENT`, a to jednou, protože broker událost má.
- `OutboxSentRetentionJob` řádky `DEAD` ve výchozím stavu ponechává. `openbank.outbox.retention.dead-enabled=true`
  smaže řádky starší než `openbank.outbox.retention.dead-days` (30) a počet zapíše do logu na úrovni WARN.
  Řádek `DEAD` je událost, která nebyla nikdy doručena, proto volbu zapněte jen tam, kde je její ztráta
  přijatelná. Repository, jehož řádky `DEAD` musí zůstat, nastaví `deadRetentionExempt = true` a mazání
  ho přeskočí; dělá to pension-fund.
