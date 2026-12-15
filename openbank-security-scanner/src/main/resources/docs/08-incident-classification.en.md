# ICT incident classification (DORA)

First slice of #15752: `IctIncident` used to carry only an operator-typed P1–P4 severity and
security-only categories. This page documents the deterministic DORA classification that now sits
next to it in the domain (`com.openbank.securityscanner.domain.IncidentClassification`): the six
materiality criteria as reference data, an ordered category-rule table, and the severity mapping.
The ADR, the three report stages with deadline alerts (4 h / 72 h / 1 month), and the alert bridge
are later slices of the same issue.

## Classification criteria

Reg. (EU) 2022/2554 Art. 17(4) with RTS (EU) 2025/301 classifies ICT incidents by six materiality
criteria. Each is a measured value on the classifier input `IncidentImpactAssessment`; absent
dimensions default to zero.

| Criterion | Measured as |
|---|---|
| `CLIENTS_AFFECTED` | count of clients affected |
| `DURATION_MINUTES` | minutes of service impairment |
| `GEOGRAPHIC_SPREAD_PERCENT` | share of the operating footprint (percent) affected |
| `DATA_LOSS_RECORDS` | lost or corrupted records |
| `CRITICAL_SERVICES_AFFECTED` | count of T0 / money-path services impaired |
| `ECONOMIC_IMPACT_EUR` | direct cost in EUR |

## Levels and thresholds

Every criterion maps its value to a graduated level via the `IncidentClassificationCriteria`
threshold table — a criterion reaches a level when its value is at or above that level's minimum:

| Level | Meaning |
|---|---|
| `NONE` | below the first threshold |
| `LIMITED` | smallest reportable impact |
| `SIGNIFICANT` | material, still internal |
| `EXTENSIVE` | major-incident territory |
| `SEVERE` | worst class |

**The threshold values are indicative placeholders** chosen for the reference implementation; the
ADR that follows owns the real numbers. Change the table, never the classifier — the classifier is
a pure function over the data.

## Category rules

The category comes from `IncidentCategoryRules`, evaluated in order; the **first match wins**,
which is what makes the assignment deterministic:

| Order | Condition | Category |
|---|---|---|
| 1 | `dataLossRecords > 0` | `DATA_BREACH` (also the future personal-data-breach branch with its own 72 h clock) |
| 2 | `criticalServicesAffected > 0` | `AVAILABILITY` |
| 3 | highest criterion level ≥ `EXTENSIVE` | `OPERATIONAL_OUTAGE` (new — operational outages previously had no category) |
| 4 | fallback | `OTHER` |

## Severity mapping

Severity is driven by the highest level reached across all six criteria:

| Highest level | Severity | Major incident |
|---|---|---|
| `SEVERE` | `P1_CRITICAL` | yes |
| `EXTENSIVE` | `P2_HIGH` | yes |
| `SIGNIFICANT` | `P3_MEDIUM` | no |
| `LIMITED` / `NONE` | `P4_LOW` | no |

`majorIncident` (P1/P2) mirrors the admin-ui treatment of P1/P2 as "major" and is the flag the
later report-stage deadlines will key off.
