# Klasifikace ICT incidentů (DORA)

První řez #15752: `IctIncident` dříve nesl pouze operátorem zadanou závažnost P1–P4 a výhradně
bezpečnostní kategorie. Tato stránka dokumentuje deterministickou klasifikaci DORA, která k němu
nyní v doméně sedí (`com.openbank.securityscanner.domain.IncidentClassification`): šest kritérií
materiálnosti jako referenční data, uspořádanou tabulku pravidel pro kategorii a mapování
závažnosti. ADR, tři fáze hlášení s deadlinovými alerty (4 h / 72 h / 1 měsíc) a alert bridge jsou
další řezy stejného issue.

## Klasifikační kritéria

Nařízení (EU) 2022/2554 čl. 17(4) s RTS (EU) 2025/301 klasifikuje ICT incidenty podle šesti
kritérií materiálnosti. Každé je naměřená hodnota na vstupu klasifikátoru
`IncidentImpactAssessment`; chybějící dimenze defaultují na nulu.

| Kritérium | Měřeno jako |
|---|---|
| `CLIENTS_AFFECTED` | počet zasažených klientů |
| `DURATION_MINUTES` | minuty narušení služby |
| `GEOGRAPHIC_SPREAD_PERCENT` | podíl zasaženého provozního footprintu (v procentech) |
| `DATA_LOSS_RECORDS` | ztracené nebo poškozené záznamy |
| `CRITICAL_SERVICES_AFFECTED` | počet narušených služeb T0 / money-path |
| `ECONOMIC_IMPACT_EUR` | přímá náklad v EUR |

## Úrovně a prahy

Každé kritérium mapuje svou hodnotu na stupňovanou úroveň přes tabulku prahů
`IncidentClassificationCriteria` — kritérium dosáhne úrovně, když je jeho hodnota na minimu této
úrovně nebo nad ním:

| Úroveň | Význam |
|---|---|
| `NONE` | pod prvním prahem |
| `LIMITED` | nejmenší reportovatelný dopad |
| `SIGNIFICANT` | materiální, stále interní |
| `EXTENSIVE` | pásmo major incidentu |
| `SEVERE` | nejhorší třída |

**Hodnoty prahů jsou indikativní placeholdery** zvolené pro referenční implementaci; reálná
čísla bude vlastnit následující ADR. Mění se tabulka, nikdy klasifikátor — klasifikátor je čistá
funkce nad daty.

## Pravidla pro kategorii

Kategorie vychází z `IncidentCategoryRules`, vyhodnocovaných v pořadí; **první shoda vyhrává**, což
zajišťuje determinističnost přiřazení:

| Pořadí | Podmínka | Kategorie |
|---|---|---|
| 1 | `dataLossRecords > 0` | `DATA_BREACH` (budoucí větev personal-data breach s vlastními 72 hodinami) |
| 2 | `criticalServicesAffected > 0` | `AVAILABILITY` |
| 3 | nejvyšší úroveň kritéria ≥ `EXTENSIVE` | `OPERATIONAL_OUTAGE` (nová — provozní výpadky dříve kategorii neměly) |
| 4 | fallback | `OTHER` |

## Mapování závažnosti

Závažnost určuje nejvyšší úroveň dosažená napříč všemi šesti kritérii:

| Nejvyšší úroveň | Závažnost | Major incident |
|---|---|---|
| `SEVERE` | `P1_CRITICAL` | ano |
| `EXTENSIVE` | `P2_HIGH` | ano |
| `SIGNIFICANT` | `P3_MEDIUM` | ne |
| `LIMITED` / `NONE` | `P4_LOW` | ne |

`majorIncident` (P1/P2) odpovídá zacházení admin-ui s P1/P2 jako s „major" a je příznakem, od
kterého se odvodí deadliny fází hlášení v pozdějším řezu.
