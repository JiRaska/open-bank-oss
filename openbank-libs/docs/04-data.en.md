

`OutboxTableShape.sentAtColumn` (default `sent_at`) names the delivery-time column for a table that predates the fleet shape; incentive's `incentive_outbox` uses `published_at` (#11902).

`TopicProducers` attributes `openbank.transactions.dispute-refund.outcome` to `transaction-service`. The
topic tells dispute-service how the refund of an unauthorised payment ended; the row records the
producer and the library neither publishes nor consumes the event.

`TopicProducers` attributes the restricted `openbank.party.audit` topic to
party-service when a consumed audit event lacks its own source attribution.

`TopicProducers` also attributes `openbank.delegation.audit-chain`, delegation-service's
hash-linked audit envelopes (ADR-0401 D5), to delegation-service. Each envelope also names its
producer itself, so the row only gives the money-path subscription gate a producer for the topic.

## Outbox claim ownership

A service can opt into claim fencing with `AbstractClaimFencedOutboxRepository` and
`PanacheClaimFencedOutboxEntityV2`. The service adds a nullable `claim_token UUID` column
alongside the V2 retry columns. The claim assigns a UUID, and the event ID and token must both
match before an acknowledgement changes the row. The dispatcher counts only committed
acknowledgements. Consumers still deduplicate by event ID because a delayed sender can publish
after another worker has reclaimed its row.

Deploy a schema-compatible relay before adding the column and quiesce any relay that uses
untyped acknowledgements before activating the fenced repository.

## Shared ISIN validation

`com.openbank.libs.domain.portfolio.Isin` is the fleet's ISO 6166 ISIN validator (#16773).
Beyond the wire format (`[A-Z]{2}[A-Z0-9]{9}[0-9]`) and the Luhn check digit over the
letters-as-numbers expansion, it checks the two-letter prefix against the ISO 3166-1 alpha-2
country codes (all 249) plus the ISIN-specific prefixes `XS`, `EU`, `XA`–`XD`, `XF`, `QS`,
`QT` — the same set the identifier-differential oracle uses, so the stdnum differential
cannot disagree on a prefix. Treasury's `com.openbank.treasury.domain.model.Isin` delegates
to it, so portfolio snapshots and the `SecurityPayload` reference record accept exactly the
values the committed spec vectors judge. The fix removed the `known_defect` marker on
`XX0378331005` from `identifier-spec-vectors/isin.json` and the
`isin-prefix-not-iso3166` entry from the differential's `KNOWN_DEFECTS`: the judge fails a
run while a fixed defect keeps its marker, and the `isin-regex` ratchet baseline entry for
treasury `Portfolio.kt` went with the migrated regex.

## Outbox backlog, late acknowledgements and DEAD retention

For repositories built on `AbstractPanacheOutboxRepository`:

- `openbank_outbox_backlog` counts every row that is neither `SENT` nor `DEAD`: `PENDING`, `FAILED`
  and `DISPATCHING`. `openbank_outbox_oldest_age_seconds` is the age of the oldest such row since
  `created_at`. A claimed row and a row waiting on its backoff both count, so an unavailable broker
  shows as a growing backlog. A repository that overrides `countProcessable` with its own query
  reports what that query counts.
- `markFailed` returns the status it stored, or `null` when it stored nothing because the row is
  already `SENT` or `DEAD`, or gone. The dispatcher reports no failure for `null`. A late success is
  still recorded as `SENT`, once, because the broker has the event.
- `OutboxSentRetentionJob` keeps `DEAD` rows by default. `openbank.outbox.retention.dead-enabled=true`
  deletes those older than `openbank.outbox.retention.dead-days` (30) and logs the count at WARN.
  A `DEAD` row is an event that was never delivered, so enable this only where losing it is acceptable.
  A repository whose `DEAD` rows must survive sets `deadRetentionExempt = true` and is then skipped;
  pension-fund does.
