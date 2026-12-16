# ICT incident classification (DORA)

The pure domain classifier implements the materiality criteria and major-incident rule in
[Commission Delegated Regulation (EU) 2024/1772](https://eur-lex.europa.eu/eli/reg_del/2024/1772/oj/eng),
Articles 1–9. Regulation (EU) 2025/301 concerns report content and timelines; it is not the source
of these classification thresholds. Reporting stages and the alert bridge remain later slices of
#15752.

## Inputs and fail-closed assessment

`IncidentImpactAssessment` groups the regulatory inputs. Every measurement is nullable: `null`
means **UNKNOWN**, not zero. A complete zero assessment can produce `P4_LOW / OTHER / major=false`;
an incomplete assessment instead returns `IncidentClassificationStatus.UNKNOWN` with null category
and operational severity. Three-valued logic still preserves a major result that is already proven
from known inputs. Negative values and impossible affected/total client or counterpart counts are
rejected with `IllegalArgumentException`.

`criticalServicesAffected` supplies the Article 6(a)/(b) input. Successful malicious unauthorised
access independently satisfies Article 6(c), so it does not require a separate affirmative value in
`criticalServicesAffected`. Neither input is a count of T0 services or a seventh materiality threshold.
Estimates required by Articles 1, 3 and 7 must be supplied as explicit numeric values by the caller;
the classifier does not invent them.

## Article 9 materiality criteria

| Criterion | Material when |
|---|---|
| Clients, financial counterparts and transactions | Affected clients are **> 10 %** of clients using the service or **> 100 000**; affected financial counterparts are **> 30 %**; affected transaction count or amount is **> 10 %** of the respective daily average; or an Article 1(3) relevant client/counterpart is affected. |
| Reputational impact | At least one Article 2 condition: media coverage, repetitive complaints, inability/likely inability to meet regulatory requirements, or material loss/likely loss of clients or counterparts. |
| Duration and service downtime | Incident duration is **> 24 h**, or downtime of an ICT service supporting critical/important functions is **> 2 h**. Exactly 24 h or 2 h does not meet the threshold. |
| Geographical spread | The incident has an impact in **at least 2 Member States**. |
| Data losses | An Article 5 availability, authenticity, integrity or confidentiality impact has/will have an adverse business-objective or regulatory effect; or successful malicious unauthorised access which may result in data losses occurs (Article 9(5)(b)). |
| Economic impact | Article 7 costs and losses, without recoveries, are **> EUR 100 000**. Exactly EUR 100 000 does not meet the threshold. |

The strict and inclusive numeric boundaries are also listed as reference data in
`IncidentClassificationCriteria.numericThresholds` and exercised at limit−1, limit and limit+1.

## Major incident under Article 8

An incident is major only when Article 6 critical services are affected **and** either:

1. the special malicious-access threshold in Article 9(5)(b) is met; or
2. at least two other Article 9 materiality thresholds are met. Article 9(5)(b) alone is not counted
   as one of those two; Article 9(5)(a) adverse data impact is counted.

This regulatory boolean is independent of operational severity. For example, critical-service
downtime of 121 minutes plus EUR 100 001 loss is major even at operational P2, while more than
100 000 affected clients without critical services can raise operational severity without being
major. Article 8(2) recurring-incident aggregation is not implemented in this single-incident slice.

## Operational severity and data categories

Operational P1–P4 is an internal triage policy based only on the number of the six materiality
thresholds met: 0 → P4, 1 → P3, 2–3 → P2, 4–6 → P1. It has no regulatory meaning and never feeds
`majorIncident`.

Availability, authenticity, integrity and confidentiality impacts remain distinct. Only a
confidentiality impact selects `DATA_BREACH`; availability selects `AVAILABILITY`, integrity selects
`INTEGRITY`, and authenticity selects `AUTHENTICITY`. `personalDataBreach` is a separate explicit
GDPR/ePrivacy assessment. Neither a record count nor `DATA_BREACH` automatically starts a personal
data breach reporting branch.

## REST and event contract

`OPERATIONAL_OUTAGE` is included in both v2 request and response `IncidentCategory` enums in
`openapi.yaml` (API contract version 2.0.0) and in the outbox payload. The parallel v1 surface remains
available; because its response enum is closed, it maps the new value to `OTHER`. The event remains
schema version 1 because this is an additive enum value with no shape change. The audit consumer stores
the generic event payload and the context consumer reads selected JSON fields without deserializing
`category` into a closed enum, so neither existing consumer rejects the added value. Contract tests
cover the v1/v2 OpenAPI enums, real HTTP routing and v1 compatibility, and the serialized outbox category.
