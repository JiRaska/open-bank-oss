

`OutboxTableShape.sentAtColumn` (výchozí `sent_at`) pojmenovává sloupec s časem doručení u tabulky starší než jednotný tvar; `incentive_outbox` v incentive používá `published_at` (#11902).

`TopicProducers` přiřazuje `openbank.transactions.dispute-refund.outcome` službě `transaction-service`.
Topik sděluje dispute-service, jak skončilo vrácení neautorizované platby; řádek eviduje producenta
a knihovna událost sama nepublikuje ani neodebírá.

## Vlastnictví nároku na outbox řádek

Služba může zapnout ověřování vlastnictví nároku pomocí `AbstractClaimFencedOutboxRepository`
a `PanacheClaimFencedOutboxEntityV2`. Vedle sloupců pro opakování ve V2 přidá volitelný
sloupec `claim_token UUID`. Dotaz při nárokování přiřadí UUID a potvrzení změní řádek jen
při shodě ID události i tokenu. Dispatcher do metrik započítá pouze potvrzení uložená
v databázi. Příjemci dál odstraňují duplicity podle ID události, protože zpožděný odesílatel
může publikovat i po převzetí řádku jiným dispatcherem.

Před rozšířením tabulky nasaďte kompatibilní verzi a před zapnutím nového repository
zastavte dispatchery, které potvrzují bez tokenu.

## Sdílená validace ISIN

`com.openbank.libs.domain.portfolio.Isin` je validátor ISIN podle ISO 6166 pro celou platformu (#16773).
Kromě formátu (`[A-Z]{2}[A-Z0-9]{9}[0-9]`) a Luhnovy kontrolní číslice nad rozvinutím písmen
na čísla kontroluje dvoupísmenný prefix proti kódům zemí ISO 3166-1 alpha-2 (všech 249) a
ISIN-specifickým prefixům `XS`, `EU`, `XA`–`XD`, `XF`, `QS`, `QT` — stejná množina, jakou
používá oracle identifier-differential, takže se diferenciální test nemůže o prefixu rozcházet.
Treasury objekt `com.openbank.treasury.domain.model.Isin` na něj deleguje, takže snímky
portfolia i referenční záznam `SecurityPayload` přijímají přesně hodnoty, které posuzují
commitnuté spec vektory. Oprava zároveň odstranila značku `known_defect` u `XX0378331005`
z `identifier-spec-vectors/isin.json` a záznam `isin-prefix-not-iso3166` z `KNOWN_DEFECTS`
diferenciálního testu: judge selže, dokud opravená chyba drží značku, a s migrovaným
regexem zmizel i baseline záznam ratchetu `isin-regex` pro treasury `Portfolio.kt`.
