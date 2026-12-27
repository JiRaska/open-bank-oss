# openbank-pension-service — Dokumentace

> **Co to je:** účastnická strana penzijní platformy: životní cyklus `PensionContract`, volba strategie, plán příspěvků, obmyšlení a vyhodnocení časově platných jurisdikčních balíčků ([ADR 0334](../../../../docs/adr/0334-pension-fund-platform.md)). **Co to NENÍ (řez S1):** evidence podílových jednotek ani platební engine. Zatím nevybírá příspěvky ani nic nevyplácí.

Dokumentaci služba publikuje na management endpointu `/q/openbank/docs` (Docs-as-Service, [ADR 0019](../../../../docs/adr/0019-docs-as-service.md)).

## TL;DR

- **Technologie:** Kotlin / Quarkus 3.x / Hibernate Reactive Panache / PostgreSQL (`pension-db`, CNPG)
- **Porty:** 8171 (aplikace), 8090 (management)
- **Události:** zatím žádné.
- **Autorizace:** `ROLE_API`, `ROLE_OPERATOR` nebo `ROLE_ADMIN`. Volající bez role zaměstnance musí poslat `X-Customer-Party-Id` a vidí jen smlouvy tohoto účastníka; cizí smlouva vrací 404. Zaměstnanci pouze čtou.
- **Idempotence:** hlavička `Idempotency-Key` je povinná u každého POST.
- **Jurisdikční balíčky:** `jurisdiction-packs/*.json`, načítané a validované při startu. Smlouva si fixuje verzi balíčku platnou ke dni vzniku. Balíčky CZ/DPS a CZ/DIP jsou referenční data čekající na právní revizi.

## API

| Metoda a cesta | Co dělá |
|---|---|
| `GET /api/v2/pension/contracts/{id}` | Načte smlouvu včetně historie strategií |
| `GET /api/v2/pension/transfers` | Vlastní převody účastníka, příchozí i odchozí (výchozí: jen probíhající) |
| `POST /api/v2/pension/transfers/{id}/withdrawal` | Odvolá odchozí převod (nebo souhlas s ním) před oceněním — podepsáno SCA |
| `PUT /api/v2/pension/contracts/{id}/strategy` | Zvolí nebo změní strategii (historie se zachová) |
| `POST /api/v2/pension/contracts/{id}/suspend` / `resume` | Přeruší / obnoví placení příspěvků |
| `POST /api/v2/pension/contracts/{id}/incentive-evaluation` | Pobídky fixovaného balíčku pro jeden příspěvek |
| `GET /api/v2/pension/contracts` | Vlastní smlouvy účastníka (personál: podle stavu, volitelně full-text `q`) |
| `POST /api/v2/pension/simulations` | Ilustrativní projekce podle strategie (není poradenství) |
| `PUT /api/v2/pension/contracts/{contractId}/exit/payouts/{payoutId}/account` | Změna účtu pro výplatu se SCA, odkladem 3 dny a oznámením |
| `GET /api/v2/pension/operator/payouts`, `GET /api/v2/pension/death-claims` | Fronty pro personál |
| `GET /api/v2/pension/reporting/participant-aggregates` | Agregace za období pro výkazy ČNB: jen počty a součty, čte personál (#12425) |

Aktivace probíhá jen onboardingovým workflow (podepsaná žádost, lhůta na odstoupení, první
příspěvek nebo převod); ukončení je tok kotace a podpisu v `/exit`. Každý POST vyžaduje
`Idempotency-Key` a opakování dostane první odpověď.

## Heartbeat výplatního sweepu

Recovery sweep výplat při startu registruje workflow `pension-payout-schedule-sweep`. Očekávaný interval přebírá z `openbank.pension.payout-sweep.every` (výchozí `1h`), stejného nastavení jako scheduler. Dokončený sweep zaznamená heartbeat i bez opožděných splátek. Chyba čtení repository nebo restartu workflow úspěch nezaznamená.

`openbank_workflow_success_recorded` rozlišuje registrované workflow bez dokončeného běhu od úspěchu. `openbank_workflow_last_success_age_seconds` se inicializuje při registraci, takže samotná nízká hodnota po startu nedokazuje provedení sweepu. Stávající gauge opožděných splátek měří práci; heartbeat měří provedení.

Interval `off` nebo `disabled` vypíná plánování a nepublikuje heartbeat workflow.

## Hledání smluv pro personál

Personál (`ROLE_OPERATOR`/`ROLE_ADMIN`) může na `GET /api/v2/pension/contracts` předat
free-text parametr `q`. Case-insensitive hledá fragment id smlouvy nebo participant party id,
product line, datum narození účastníka — v ISO tvaru (`1985-05-05`) i holých číslicích
(`850505`) — a referenci / variabilní symbol přes `pension_contract_references`. Odpověď nese
`participantBirthDate`, aby se daly rozlišit shodná jména. Účastník bez personální role `q`
použít nemůže; parametr se ignoruje a vrátí se jen vlastní smlouvy dané strany.

`GET /api/v2/state-contributions/deadlines` vrací pohled lhůt pro podání vratky státního
příspěvku k referenčnímu datu. Resource volá metodu služby bez argumentů; dřívější řešení
"today" uvnitř služby (výchozí argument četl na CDI client proxině) padlo na NPE, proto metoda
řeší hodiny na reálném beane a jen scheduler předává explicitní datum.

### Vratky ve více měnách

Měsíční hlášení o vratkách státního příspěvku (ZDPS §18(4), `POST .../state-contribution/return-reports`)
se podává **zvlášť pro každou měnu**. Všechny vratky ve stavu DUE se seskupí podle měny ISO 4217
a každá skupina odchází jako samostatné hlášení a soubor (`VR-<měsíc>-<měna>-<id>.txt`). Částky
různých měn se nikdy nesčítají ani nepřepočítávají: hlavička hlášení nese jeho měnu
(`H;cz-mf-state-contribution-v1;RETURNS;<IČO>;<YYYY-MM>;<měna>;<počet>;<součet>`) a sčítá jen jeho
vlastní řádky typem `Money` z libs, který součet napříč měnami odmítne. Vratka v EUR proto nikdy
neblokuje hlášení v CZK. Odpověď je vrací v poli `reports` (`report` je první z nich, kvůli starším
klientům); každé nese `currency` a `total`, uložené v `pension_return_reports`
(`V16__return_report_currency`). Vratka s měnou, která není platný kód ISO 4217, je odmítnuta už
při vzniku. Metrika `openbank_pension_state_contribution_return_amount_total` má label měny; hodnota
mimo ISO 4217 se zapíše jako `currency="INVALID"`, takže množina labelů zůstává omezená.

## Původ alokace příspěvku

Před prvním pokynem do pension-fund-service za připsaný příspěvek služba uloží do plánu fondových
pokynů celé rozhodnutí o alokaci (`V17__fund_contribution_allocation_snapshot`): identitu příspěvku
(id, id platby, zdroj, zaměstnavatel, datum valuty, čas přijetí), poskytovatele, verzi
jurisdikčního balíčku, datum rozhodnutí (datum valuty, u platby starší než smlouva datum účinnosti
první volby), strategii zvolenou k tomuto datu s jejím id
v registru, verzí a cílovými vahami a jeden klíč pokynu na každou část. Opakování přehraje uložený
plán a strategii znovu nečte, takže strategie platná mezi pokusy ani změna NAV části nezmění. U plánu
s původem `KNOWN` je stejný klíč platby s jiným příspěvkem odmítnut. Plány uložené před touto změnou
mají původ `UNKNOWN`, porovnávají se jen klíčem platby a požadavkem a přehrávají se s původními klíči
pokynů; nic se zpětně nedopočítává. Cílové váhy a verze jsou
hodnoty registru při prvním zadání, nikoli historické.

## Vykazování účastníků pro výkazy ČNB

`GET /api/v2/pension/reporting/participant-aggregates` vrací agregace za jedno období pro výkazy
ČNB (#12425, ADR-0336 D4). Vrací pouze počty a součty — žádný atribut smlouvy, strany ani
účastníka. Počítá smlouvy v platnosti ke konci období podle produktové řady, věkového pásma a
stavu a součtuje příspěvky (podle zdroje včetně státních příspěvků) a výplaty. Jde o personální
reportovací čtení; nemění smlouvy a není to účastnický self-service endpoint.

Součty výplat se měří dle persistovaného času přechodu do SETTLED: vypořádací záznam uchovává
čas události `settledAt` přijatý z domestic-payment (migrace `V15__payout_settlement_time`).
Během postupného nasazení zůstávají starší události SETTLED bez `settledAt` v DLQ konzumenta
a nejsou tiše předatovány.

## Postupné nasazení interního TLS

GitOps přidává TLS 1.3 na portu 8443 vedle stávajícího HTTP listeneru. Cert-manager
vystavuje serverový certifikát interní CA; PEM certifikát a klíč se načítají
z připojeného adresáře a obnovují každou hodinu.

Nejprve nasaďte Certificate a serverový listener. Před přepnutím klienta ověřte
Certificate Ready, DNS SAN služby, důvěryhodný TLS handshake a síťové politiky pro
port 8443. HTTP zachovejte během souběhu verzí; jeho odstranění vyžaduje samostatnou
inventuru klientů a nasazení. Při chybě nového listeneru ponechte původní klientskou
URL a vraťte přidanou serverovou konfiguraci. Produkční listener 8443 vyžaduje
důvěryhodný klientský certifikát; API navíc nezávisle ověřuje bearer token.
Tax-reporting používá vlastní klientský certifikát a trust store interní CA.
`ListenerAuthParityIT` lokálně ověřuje certifikát i bearer autentizaci na obou
listenerech; neprokazuje připravenost certifikátů ani kompatibilitu klientů v clusteru.

`ServerTlsIT` ověřuje načtení PEM, vyjednání TLS 1.3, odmítnutí nedůvěryhodného
certifikátu a zachování HTTP s dočasnými testovacími klíči. Deklarace ani tento
test nedokazují připravenost certifikátu v clusteru.

## Opakovatelné syntetické demo

Z kořene repozitáře spusťte `python3 openbank-pension-service/demo/pension_demo.py run`.
Návod `openbank-pension-service/demo/README.md` popisuje průběh prezentace, reset a důkazy.
Spouštěč vytvoří oddělené dočasné testovací kontexty penzijní služby Alpha/Beta, následně
samostatně ověří fondovou službu a uloží HTML/JSON report do `build/pension-demo/`.
Selhání, přeskočené testy ani staré výsledky nemohou vytvořit úspěšný report.

Volba Gradlu `-PpensionDemoCompany=alpha|beta` vybírá pouze testovací data; běžné testy a běhové
výchozí hodnoty se nemění. Demo nepotřebuje skutečnou identitu společnosti ani produkční
schválení vlastnictví dat. Používá syntetická data a simulované externí služby. Neprokazuje
izolaci současně běžících nasazení se skutečnými OIDC/OPA tokeny, skutečné vypořádání plateb
ani kompletně propojený produkční tok peněz. Tyto schopnosti zůstávají v #12472 a #12479.

## Contract testing (consumer pacts)

Consumer pact test `PensionFundPactConsumerTest` se kompiluje v izolovaném source setu
`consumerPactTest`, který záměrně kompiluje pouze `**/*PactConsumerTest.kt` plus helpery,
které jednotlivé služby explicitně zahrnou (izolace v CI, viz konvence
`openbank.quarkus-service`). Jeho in-memory backend fondových pokynů
(`InMemoryFundOrderPlans`) proto musí zůstat uvedený v include `consumerPactTest` v
`build.gradle.kts`; bez něj `compileConsumerPactTestKotlin` selže s unresolved reference.

## Provozní metriky

Management endpoint metrik publikuje čítače přechodů a výsledků penzijních operací včetně
spotřeby SCA, financování, státních příspěvků a změny výplatního účtu. Čítače popisují
pozorované výsledky aplikace; nedokládají vypořádání na externí platební infrastruktuře.
Stavové metriky ukazují stavy smluv a agregátů, velikosti front a stáří nejstarší položky.
Úloha `pension-state-gauges` je ve výchozím nastavení obnovuje každých 60 sekund
(`openbank.pension.state-gauges.every`). Nový pod nevystaví stavové série před prvním
úspěšným snapshotem. Při chybě obnovy zůstávají předchozí hodnoty; před jejich použitím
ověřte liveness úlohy. Štítky používají omezené kategorie, nikdy identifikátory stran či smluv.

## Formát komunikace s partnerem pro renty

Požadavky referenčnímu partnerovi vynechávají nepřítomné volitelné vlastnosti
a položky map s hodnotou null; neposílají místo nich JSON null. Odpověď partnera může přidat
pole bez porušení zpracování; desetinné částky a data zachovávají protokolový
kontrakt. Kontraktové testy ověřují odchozí požadavky a načítají dokumentované
příklady nabídek.

## Aktivity workflow a volání jiných služeb

Aktivity výplat a ukončení, onboardingu a převodů běží na vláknech Temporalu a s databází pracují na Vert.x kontextu. Po volání, které skončí na jiném vlákně, například po HTTP odpovědi partnera pro renty, se aktivita před pokračováním vrátí na tento kontext, takže odpověď zapíše tentýž pokus (#18759). Nákup renty, který zůstane ve stavu `SELECTED`, přestože partner žádost přijal, nebo odchozí převod bez reference odkupu, přestože fond pokyn přijal, je proto závada, ne očekávané čekání.

Odchozí převod uloží na převod `paymentIntentAt` dřív, než zaplatí přijímajícímu poskytovateli (#19361). Platba je klíčovaná id převodu, takže opakování zaplatí jednou. Chyba po tomto nároku, včetně neúspěšného zápisu `SETTLED`, je `TransferPaymentUnresolvedException` a workflow vypořádání zopakuje. Stub protistrany vyhodí `IntegrationUnavailableException` dřív, než z tohoto procesu odejde jakýkoli požadavek. Toto odmítnutí `paymentIntentAt` smaže jen tehdy, když nárok vytvořil tento pokus o vypořádání, a kompenzace pak může odkup vrátit. Pokud už nárok byl uložený, stejné odmítnutí ho ponechá. Jiná chyba platby nárok ponechá. Kompenzace uloží na stejný verzovaný řádek `compensationIntentAt` dřív, než odkup vrátí, a vrátí ho jen tehdy, když `paymentIntentAt` chybí a stav ještě jde kompenzovat. Vypořádání platí jen převod ve stavu `VALUATED`, který kompenzace nerezervovala. Kompenzace, která řádek přečetla před nárokem, prohraje kontrolu verze a odkup nevrátí. Pozdní vypořádání po kompenzaci nezaplatí. Převod, který se k nároku nedostal, se kompenzuje dál. Řádky zapsané před těmito poli je čtou jako chybějící.

Žádost partnerovi nese klíč `pension-annuity-<payoutId>-apply`, stejný při každém pokusu. Služba spoléhá na to, že partner pro opakovaný klíč vrátí existující žádost, jak vyžaduje referenční protokol. Je-li platba pojistného zrušena dřív, než je znám její výsledek, žádost zůstává platná a další pokus zopakuje platbu s původním klíčem. Žádost u partnera ruší jen odmítnutí, které prokazatelně předcházelo jakékoli platbě.

### Pojistné na rentu: co znamená uložený stav

O tom, zda se pojistné zaplatí, nebo odmítne, rozhoduje jeho platební instrukce (klíč `pension-annuity-<payoutId>-premium`, #19354). Pokus, který instrukci nenajde, ověří, že partner je stále aktivní za nabídnutých podmínek a že platební služba může takový příkaz vůbec přijmout (měna a účet), a výsledek zapíše: `PENDING` (zaplatit), nebo `REFUSED` (nikdy neplatit). Klíč je jedinečný, takže ze dvou souběžných pokusů zapíše jen jeden; druhý si tento řádek přečte a řídí se jím.

| Instrukce | Kdo ji zapisuje | Význam | Další pokus |
|---|---|---|---|
| žádná | | Žádný pokus zatím nerozhodl. Dokud některé nastavení výplatního účtu chybí, nebo `account-id` není UUID, končí tady každý pokus | Rozhodne, jak je popsáno výše |
| `REFUSED` s `refusal_reason` | Pokus, který odmítá, před voláním partnera | Konečný stav. Pojistné se pod tímto klíčem nikdy neodešle | Dokončí zrušení u partnera a vrátí peníze podle balíčku pravidel |
| `PENDING` bez reference platby | Pokus, který bude platit, před voláním platební služby | Některý pokus mohl zaplatit | Zopakuje platbu se stejným klíčem, i když byl partner mezitím vypnut nebo změněn. domestic-payment vrátí platbu, kterou už má; pokud žádnou nemá, provede ji nyní, a to za schválených podmínek uložených se žádostí. Pokud se od prvního volání změnil nastavený výplatní účet, domestic-payment opakovaný klíč odmítne jako konflikt (409) a nákup čeká na operátora |
| `SENT` | Pokus, který zaplatil, ze stavu `PENDING` | Pojistné bylo předáno platební službě | Použije referenci; žádná platba se neposílá |
| `SETTLED`, `REJECTED` | Události o vypořádání z domestic-payment, podle reference platby | Výsledek platby | Použije referenci; žádná platba se neposílá |

`PENDING` se nikdy nemění na `REFUSED` ani naopak: pokus, který přečetl `PENDING`, může právě volat platební službu.

Chyba po platbě, například neúspěšný zápis reference, se hlásí jako `AnnuityPaymentUnresolvedException`. Když partner při rušení žádosti po odmítnutí odpoví chybou, hlásí se `AnnuityStepPendingException`; není-li dostupný, projeví se přímo vstupně-výstupní výjimka. HTTP 5xx od partnera je `PartnerUnavailableException`. Chybějící nastavení výplatního účtu (`openbank.pension.payments.payout.*`) se hlásí jako `PaymentRailNotConfiguredException` a chyba v logu uvede názvy nastavení bez jejich hodnot; nic se tím neodmítá ani neruší. Workflow všechny tyto případy opakuje. `AnnuityPaymentUnresolvedException` platí i pro vrácení peněz za rentu klientovi a při synchronizaci spuštěné operátorem vrací 409.

Workflow udělá nejvýše 10 pokusů a pak skončí chybou. Operátor znovu spustí nákup, který zůstal ve stavu `SELECTED` nebo `APPLIED`, voláním `POST /api/v2/pension/operator/annuity-purchases/{purchaseId}/sync` (#19368). Sync nákup umístí jen tehdy, když je výplata ve stavu `IN_PAYMENT`, se stejnými klíči, takže nemůže zaplatit dvakrát. Payout workflow znovu spustí jen když je výplata `CONFIRMED` nebo `IN_PAYMENT`: výplata ve stavu `QUOTED` ještě nebyla potvrzena a její spuštění by nejdřív odvedlo srážku. Nákup, který zůstane ve stavu `APPLIED` déle než 2 hodiny, vyvolá `PensionAnnuityPurchaseAppliedStuck`. Do té doby může operátor:

- žádná instrukce: opravit to, co uvádí log, například nastavení výplatního účtu, a nechat potvrzení zopakovat.
- `REFUSED`: odstranit příčinu, například obnovit spojení s partnerem, a nechat potvrzení zopakovat. Zbytek se dokončí automaticky.
- `PENDING`: nejdřív dohledat klíč instrukce v domestic-payment a peníze nevracet ručně, protože pojistné mohlo být zaplaceno. Po chybě 409 obnovit nastavení výplatního účtu použité při prvním volání a pak nechat potvrzení zopakovat.

Před nasazením této verze a znovu po jeho dokončení vypište nákupy, které dřívější verze zrušila nebo mohla zrušit, přestože k nim zapsala instrukci. Dotaz pouze čte:

```sql
SELECT p.aggregate_id, p.status, p.body::jsonb ->> 'compensation' AS compensation,
       i.status AS instruction, i.payment_ref, p.updated_at
  FROM pension_annuity_purchases p
  JOIN pension_payment_instructions i
    ON i.idempotency_key = 'pension-annuity-' || p.aggregate_id || '-premium'
 WHERE (p.status = 'FAILED' AND p.body::jsonb ->> 'failureReason' LIKE 'premium not sent%'
        AND i.status IN ('PENDING', 'SENT', 'SETTLED'))
    OR (p.status = 'APPLIED' AND i.status = 'PENDING')
 ORDER BY p.updated_at;
```

`SENT` nebo `SETTLED` znamená, že pojistné odešlo. U `PENDING` dohledejte klíč v domestic-payment: dřívější verze tento stav nechávala i po skutečném odmítnutí. Řádky, kde je `compensation` `NONE` a pojistné odešlo, vyřešte dřív, než se potvrzení zopakuje, protože každá verze peníze za nákup ve stavu `FAILED` vrátí. Má-li `compensation` jinou hodnotu, peníze už byly také vráceny. U řádku `APPLIED` se navíc zeptejte partnera, zda žádost stále platí: dřívější verze ji u něj mohla zrušit, aniž to uložila, a další pokus by za ni zaplatil.

Během nasazování a po návratu ke starší verzi platí, že starší verze stále považuje chybu po platbě za odmítnutí. Navíc kontroluje partnera dřív, než přečte jakoukoli instrukci: je-li partner vypnut poté, co nový pod zaplatil, může starý pod žádost zrušit a peníze vrátit. Během nasazování proto žádného partnera nevypínejte, nebo nejdřív starší pody úplně zastavte. Uloženým `REFUSED` se ale řídí: tento stav neumí přečíst a bere to jako odmítnutí platební službou, takže neplatí. Při návratu ke starší verzi ponechte schéma V18.

## Zapojení při buildu

- **Bod rozhodování politik OPA.** `openbank.authz.opa-pdp-producer.enabled: true` zapne v libs-runtime `OpaPolicyDecisionPointProducer`, který dodá klienta OPA sidecaru podle `opa.url`, `opa.path` a `opa.timeout-ms` (výchozí 500 ms). Čte se při buildu.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Zasílání zpráv při lokálním vývoji

Profil `%dev` nemá žádné přepsání konektorů. `smallrye-in-memory` je závislost jen pro testy, proto v dev zůstávají kanály na konektoru `smallrye-kafka` a broker spouští Quarkus Kafka Dev Services. Konektor v paměti používá jen profil `%test` (#13175).

## Mutation testování

Build používá pitest na doménový balíček této money-path služby. Spouští se pouze týdenním nebo
ručním workflow `pitest.yml` jako advisory skóre (ADR-0063); není součástí `check` ani PR gate.
Běhové chování, API ani výsledná runtime classpath se nemění.

Glob `*` v PIT neprochází hranice package. `targetTests` proto explicitně uvádí doménové,
aplikační a feature-oriented unit suity včetně onboardingu, údržby, státních příspěvků, financování,
ocenění a reportingu. Tyto testy popisují doménové chování i tam, kde package odpovídá funkci spíše
než mutované třídě. Quarkus, Pact, migrační a infrastrukturní suity zůstávají mimo PIT a nadále
běží v běžném test gate. Lokální měření spustí `./gradlew :openbank-pension-service:pitest`;
report zapíše do `openbank-pension-service/build/reports/pitest/`.

## Podklady pro výmaz údajů osoby

Testy s PostgreSQL používají zprávy v paměti. Produkční služba neodebírá žádosti o výmaz a nepublikuje výsledky.
Dotazy pouze počítají přímé vazby na osobu, smlouvy účastníka a jejich záznamy, přiřazené platby, registrace
a příspěvky zaměstnavatele. Řádek spojený přes obě role se započítá jednou. Samotná vazba na zaměstnavatele
nezahrnuje zaměstnancovu smlouvu. Pro všechny skupiny se čeká na rozhodnutí (#15755). Před aktivací je podle
ADR-0334 nutné určit pravidla produktu, typ záznamu, dobu uchování a počátek jejího běhu.

Nulový počet se týká jen uvedených vazeb. Samostatné posouzení vyžadují obmyšlené a oprávněné osoby v cizích
smlouvách, nepřiřazené platby, dávková podání, uložené odpovědi API a osobní údaje uvnitř datových zpráv.
