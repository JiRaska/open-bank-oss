# Ověření firmy pro dotaz z faktoringu

Před zobrazením limitů na kartě firmy volá faktoring `GET /api/v1/kyb/factoring-identities/{partyId}`.
Použijte UUID firmy z adresáře. Osobní účet zástupce, název na faktuře ani původní identifikátor
zaniklé firmy po sloučení vazbu neprokazují.

## Kdo smí číst a co se ověřuje

Číst smí jen ověřený služební účet faktoringu s rolí `ROLE_API` a povolenou akcí
`kyb.factoring-identity.read` v OPA. Přihlášení pracovníka banky zůstává u faktoringu.
Delegace nadále ověřuje oprávnění k zastupování po své vlastní cestě.

KYB vyžaduje právě jeden případ pro daný subjekt a právě jeden přiřazený případ pro danou
registraci. Případ musí být aktivní, verze monitorování synchronizovaná, aktivace bez překážek
a ukončení vztahu nedokončené. Ověřený výpis aktivní firmy musí odpovídat platnému českému IČO.
Demonstrační zdroj ze sandboxu nestačí,
pokud nejsou zapnuté oba přepínače `OPENBANK_KYB_DEMO_ENTITY_ENABLED` a
`OPENBANK_KYB_DEMO_ENTITY_FACTORING_EVIDENCE`. Zapnout je smí jen sandbox a ostatní kontroly platí i pro
demonstrační firmu. KYB poté v adresáři ověří stejný aktivní subjekt
se schváleným KYC, odpovídajícím typem a přesnou českou registrací. Sloučený subjekt nevyhoví.
Po odpovědi adresáře KYB znovu načte případ. Pokud se mezitím změnil doklad nebo výpis,
první výsledek zahodí.

## Vyhodnocení výsledku

| Odpověď | Postup obsluhy |
| --- | --- |
| 200 | Odpověď obsahuje pouze `partyId`, `evidenceId`, `debtorIco`, `verifiedAt` a `version`. Čas označuje poslední změnu dané verze případu. Zachovejte úvodní nuly v IČO. Při dalším dotazu ověřte stav znovu. |
| 401 nebo 403 | Prověřte služební token, vazbu na klienta, roli API a pravidla OPA. Ponechte omezení identity v platnosti. |
| 404 | Platný jednoznačný doklad chybí. V oprávněném přehledu případu zkontrolujte sloučení, duplicitní registraci, nesynchronizované monitorování a odvolané doklady. |
| 503 | Ověření se nepodařilo dokončit. Prověřte dostupnost adresáře a po obnově zopakujte čtení. Expozici ponechte skrytou. |

Koncový bod posílá `no-store`. Do hlášení incidentu nepište tokeny, IČO ani obsah případu.
Doklad neposkytuje pravomoc rozhodovat o úvěru. Vazbu dodavatele na smluvní rámec vede
faktoring. Viz [postup pro obsluhu faktoringu](../../../../../openbank-factoring-service/src/main/resources/docs/01-overview.cs.md).
