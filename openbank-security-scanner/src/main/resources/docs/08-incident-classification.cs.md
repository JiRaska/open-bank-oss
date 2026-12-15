# Klasifikace ICT incidentů (DORA)

Čistý doménový klasifikátor implementuje kritéria materiálnosti a pravidlo major incidentu podle
[nařízení Komise v přenesené působnosti (EU) 2024/1772](https://eur-lex.europa.eu/eli/reg_del/2024/1772/oj/eng),
čl. 1–9. Nařízení (EU) 2025/301 upravuje obsah a lhůty hlášení; není zdrojem těchto klasifikačních
prahů. Fáze hlášení a alert bridge zůstávají dalšími řezy #15752.

## Vstupy a fail-closed posouzení

`IncidentImpactAssessment` sdružuje regulatorní vstupy. Každé měření je nullable: `null` znamená
**UNKNOWN**, nikoli nulu. Kompletní nulové posouzení může vrátit `P4_LOW / OTHER / major=false`;
neúplné posouzení vrací `IncidentClassificationStatus.UNKNOWN` s null kategorií a provozní
závažností. Trojhodnotová logika přesto zachová major výsledek, který už je prokázán známými vstupy.
Záporné hodnoty a nemožné poměry počtu postižených a celkových klientů či protistran odmítne
`IllegalArgumentException`.

`criticalServicesAffected` předává vstup podle čl. 6 písm. a) a b). Úspěšný zákeřný neoprávněný
přístup samostatně naplňuje čl. 6 písm. c), proto nevyžaduje další kladnou hodnotu
`criticalServicesAffected`. Ani jeden vstup není počet služeb T0 ani sedmý práh materiálnosti.
Odhady vyžadované čl. 1, 3 a 7 musí volající předat jako explicitní číselné hodnoty; klasifikátor
je sám nevymýšlí.

## Kritéria materiálnosti čl. 9

| Kritérium | Materiální, když |
|---|---|
| Klienti, finanční protistrany a transakce | Postižení klienti jsou **> 10 %** klientů používajících službu nebo **> 100 000**; postižené finanční protistrany **> 30 %**; počet či hodnota postižených transakcí **> 10 %** příslušného denního průměru; nebo je postižena relevantní protistrana/klient podle čl. 1 odst. 3. |
| Reputační dopad | Alespoň jedna podmínka čl. 2: medializace, opakované stížnosti, nemožnost/pravděpodobná nemožnost splnit regulatorní požadavky nebo materiální ztráta/pravděpodobná ztráta klientů či protistran. |
| Doba trvání a výpadek služby | Incident trvá **> 24 h**, nebo výpadek ICT služby podporující kritickou/důležitou funkci trvá **> 2 h**. Přesně 24 h nebo 2 h práh nesplňuje. |
| Geografický rozsah | Incident má dopad **alespoň ve 2 členských státech**. |
| Ztráty dat | Dopad na dostupnost, autenticitu, integritu či důvěrnost podle čl. 5 má/bude mít nepříznivý vliv na obchodní cíle nebo regulatorní povinnosti; nebo dojde k úspěšnému zákeřnému neoprávněnému přístupu, který může vést ke ztrátám dat (čl. 9 odst. 5 písm. b). |
| Ekonomický dopad | Náklady a ztráty podle čl. 7 bez započtení finančních náhrad jsou **> 100 000 EUR**. Přesně 100 000 EUR práh nesplňuje. |

Striktní a inkluzivní číselné hranice jsou také referenční data v
`IncidentClassificationCriteria.numericThresholds` a testy je ověřují na limit−1, limit a limit+1.

## Major incident podle čl. 8

Incident je major pouze tehdy, když jsou postiženy kritické služby podle čl. 6 **a** zároveň:

1. je splněn zvláštní práh zákeřného přístupu podle čl. 9 odst. 5 písm. b); nebo
2. jsou splněny alespoň dva další prahy materiálnosti čl. 9. Samotný čl. 9 odst. 5 písm. b) se do
   těchto dvou nepočítá; nepříznivý dopad na data podle čl. 9 odst. 5 písm. a) se počítá.

Tento regulatorní boolean je nezávislý na provozní závažnosti. Například výpadek kritické služby
121 minut spolu se ztrátou 100 001 EUR je major i při provozním P2, zatímco více než 100 000
postižených klientů bez kritické služby může zvýšit provozní závažnost, aniž by šlo o major.
Agregace opakovaných incidentů podle čl. 8 odst. 2 není v tomto řezu jednotlivého incidentu implementována.

## Provozní závažnost a kategorie dat

Provozní P1–P4 je interní triage politika založená pouze na počtu splněných šesti prahů
materiálnosti: 0 → P4, 1 → P3, 2–3 → P2, 4–6 → P1. Nemá regulatorní význam a nikdy nevstupuje do
`majorIncident`.

Dopady na dostupnost, autenticitu, integritu a důvěrnost zůstávají oddělené. Pouze dopad na
důvěrnost vybere `DATA_BREACH`; dostupnost vybere `AVAILABILITY`, integrita `INTEGRITY` a autenticita
`AUTHENTICITY`. `personalDataBreach` je samostatné explicitní posouzení podle GDPR/ePrivacy. Ani
počet záznamů, ani `DATA_BREACH` automaticky nespouští větev hlášení osobního úniku.

## REST a event kontrakt

`OPERATIONAL_OUTAGE` je v request a response enumech `IncidentCategory` v2 povrchu v `openapi.yaml`
(verze API kontraktu 2.0.0) i v outbox payloadu. Paralelní v1 povrch zůstává zachovaný; protože jeho
response enum je uzavřený, mapuje novou hodnotu na `OTHER`. Událost zůstává ve schema verzi 1,
protože jde o aditivní hodnotu enumu beze změny tvaru. Audit konzument ukládá obecný event payload
a context konzument čte vybraná JSON pole bez deserializace `category` do uzavřeného enumu, takže
ani jeden stávající konzument novou hodnotu neodmítne. Kontraktní testy pokrývají v1/v2 OpenAPI
enumy, reálné HTTP routování a kompatibilní v1 odpověď i serializovanou kategorii v outboxu.
