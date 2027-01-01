# 05 — Provoz

## Kontejnerový image

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Varování při vyhodnocení poplatků

Varování o nedostupných podmínkách revize, selhání úložiště pinů, vyhledání v katalogu a
vynechaných složkách poplatků mají pevný text. Neobsahují účet, produkt, cyklus, revizi,
podrobnosti výjimky ani počty složek. Zaznamenané důvody přeskočení určuje omezený štítek
`reason` čítače `openbank.billing.assessment.skipped`; čítač nepokrývá všechna vynechaná vyhodnocení.
`openbank.billing.assessment.dropped_components` počítá vyhodnocení s jednou či více
vynechanými složkami, nikoli samotné složky. Tyto souhrnné čítače neurčují konkrétní vyhodnocení;
dotčené záznamy vyšetřujte přes oprávněný přístup k obchodním datům, nikoli provozní logy.

## Které cenové složky se účtují (#13230)

Revize, jejíž cenové složky nesou `role` z katalogu, se účtuje podle role. Účtuje se jen `FEE`; `LIMIT`,
`THRESHOLD` ani `RATE` nikdy. Obsahuje-li revize také dokument v1, účtuje se `FEE` jen tehdy, když jeho kód
odvozuje dokument v1, a ponechá si id tohoto poplatku v1. Idempotenční klíč (cyklus, účet, id poplatku,
měna) proto zůstane stejný i při přepnutí účtu na jinou revizi uprostřed cyklu a nic se nezaúčtuje dvakrát.
`FEE` s jakýmkoli jiným kódem se vynechá a započítá jako
`openbank.billing.fee.component.dropped{reason=NOT_IN_LEGACY_DOCUMENT}`. Revize bez rolí se účtuje
starým párováním proti vloženým poplatkům v1, přesně jako dřív.

Vynechaný poplatek `NOT_IN_LEGACY_DOCUMENT` se nikdy nezaúčtuje, takže jde o ušlý výnos při každém
vyhodnocení pod danou revizí. Hlásí ho alert `BillingFeeComponentNotBilledNotInLegacyDocument`
(warning). Nápravou je nová revize katalogu: buď poplatek doplňte do produktu v1, aby se jeho kód
odvodil, nebo publikujte revizi bez vloženého dokumentu v1. Potom dotčené účty znovu napinujte.
Postup popisuje `docs/runbooks/0031-billing-fee-not-in-legacy-document.md`.

## Přechod na prefix metrik billingu

Sedm čítačů billingu nyní používá prefix Micrometer `openbank.billing.*`. Jejich koncovky jsou
`assessment.no_fee_identity`, `assessment.dropped_components`, `assessment.skipped{reason}`,
`revision_pin.fallback_to_current`, `accounting_class.derived{source}`,
`fee.component.dropped{reason}` a `fee.post.legacy_payload`. Prometheus převádí tečky na
podtržítka (a přidává příponu čítače); před nasazením nového billing image aktualizujte externí
dashboardy, recording rules a alerty. V tomto repozitáři není evidován žádný čtenář sedmi
starých řad. Změna názvu či reset čítače nedokazuje, že příslušný stav billingu přestal nastávat.
Čítač dropped-components roste jednou za dotčené vyhodnocení, nikoli za každou složku zvlášť.

Vrácení billing image obnoví staré názvy řad. Po dobu přechodu ponechte v externích dotazech
oba selektory; starý odstraňte až po ověření nové řady na běžící instanci. Tato změna metrik
nezapíná účtování a nemění rozhodování o poplatcích.

## Nasazení účetních tříd v ledgeru (ADR-0341 D3)

Billing umí účtovat podle účetní třídy (GL účet určí ledger) nebo s explicitními GL účty.
Volí to `openbank.billing.ledger.post-by-class` (env `OPENBANK_BILLING_LEDGER_POST_BY_CLASS`); výchozí hodnota je `false` a posílá explicitní payload, kterému rozumí
každý ledger.

Pořadí nasazení, vždy:

1. Nasaďte ledger s migrací `V32__accounting_class_gl_map.sql` a ověřte, že odpovídá na
   `GET /api/v1/accounting-classes` (200).
2. Teprve potom nastavte `OPENBANK_BILLING_LEDGER_POST_BY_CLASS=true` pro Billing a službu restartujte. Příznak se čte při startu.

Nasazení Billing před ledgerem je bezpečné, dokud je příznak `false`.

S `false` obsahují řádky poplatku v **CZK** účty, na které billing vždy účtoval (2100 / 4003). Poplatek
v jiné měně uvádí třídu a roli vždy, bez ohledu na přepínač: oba pevné účty jsou v CZK a ledger je pro
jinou měnu odmítá (#13226). S `true` uvádí třídu a roli každý poplatek a rozhoduje mapa ledgeru. Výnos
z poplatku se účtuje v původní měně poplatku na 4003 (CZK), 4004 (EUR), 4005 (USD) a 4006 (GBP). Tyto
účty zakládá ledger `V34`, proto ho nasaďte před tímto vydáním Billingu. Poplatek v jakékoli jiné měně se
do outboxu nezapíše a započítá se jako
`openbank_billing_assessment_skipped_total{reason="FEE_INCOME_CURRENCY_UNMAPPED"}`. Postup pro změření
a přehrání nedoručených poplatků v jiné měně než CZK popisuje
`docs/runbooks/0030-billing-non-czk-fee-backlog.md`.

**Rollback.** S příznakem `true` řádky účet neobsahují, takže starší ledger (pod `V32`) odmítne každý
řádek. Samotnou konfigurací se vrátit nelze: nejdřív nastavte `OPENBANK_BILLING_LEDGER_POST_BY_CLASS=false` a znovu nasaďte Billing,
teprve potom vraťte ledger. Pokud se ledger vrátí jako první, každé zaúčtování selže, dokud se Billing
znovu nenasadí.

## Shadow comparator produktového IR (ADR-0352 fáze 3)

`openbank.billing.product-ir.decision-mode` určuje, která cesta poplatek rozhoduje. `shadow` (výchozí): rozhoduje původní waiver engine a shadow jen měří. `ir`, přepnutí podle ADR-0352 §9: jedinou rozhodovací cestou je IR připnuté revize účtu s ověřeným podpisem (`IrFeeDecider`). Kde rozhodnout nedokáže, nikdy se nevyúčtuje původní cestou a odmítnutí se dělí podle toho, zda ho další běh může změnit. Ve výchozím stavu se odmítá: každá příčina, kterou oprava nebo obnova může změnit (nedostupný verifier nebo katalog, chyba při načtení, neúspěšné nebo vypnuté ověření, chyba vyhodnocení) a jakékoli odmítnutí u ručního `POST /fees/post` (bez kadence IR neví, který plán se spustil; endpoint odpoví 422) vyměření SELŽE a neuloží se, započte se jako `openbank_billing_assessment_ir_refused_total{reason}`, cyklus účet vykáže jako selhaný a další běh ho rozhodne znovu. Jen příčina daná připnutým stavem účtu (nenamapovaný poplatek, připnutá revize bez IR, vstup, který připnuté vyměření nedodá, nula u nezrušitelného poplatku) je uložený skip započtený jako `openbank_billing_assessment_skipped_total{reason="PRODUCT_IR_<důvod>"}`, takže nedrží uzávěrku dne; důvod říká, co opravit. Uložený skip je pro svůj cyklus konečný (opakovaný běh ho přehraje), takže poplatek zadržený kvůli mezitím opravené chybě se doúčtuje ruční, zkontrolovanou opravou, ne opakováním cyklu. V režimu `ir` proto ruční endpoint poplatek produktu s poplatky naúčtovat nemůže: účtujte plánovaným cyklem. V režimu `ir` první vyměření revize, kterou služba ještě nemá lokálně, ji načte z product-catalog a ověří, takže výpadek katalogu nebo OpenBao tato vyměření odmítá, dokud výpadek neskončí. `ir` s ověřováním `disabled` odmítne nastartovat. Neúspěšné čtení zůstatku (balance-service nedostupná nebo chybující) je výpadek, ne chybějící údaj: odmítne se jako `PRODUCT_IR_BALANCE_UNAVAILABLE` a zopakuje; jen vlastní 404 balance-service s kódem `BALANCE_ROW_ABSENT` (účet bez jediného zaúčtování) je uložený skip `PRODUCT_IR_INPUT_UNKNOWN`, protože opakovaný běh tento údaj nevytvoří a opakování by drželo uzávěrku dne neomezeně; holá nebo směrovací 404 se považuje za výpadek. Billing nemá čtecí port pro měsíční obrat, souhrnný zůstatek kapes, segment ani historii událostí a zůstatků (`noEvents`, `countEvents`, `sumEvents`, `balanceMin`) a plánovaný běh nemá zaúčtování (`postingComparison`), takže revize, jejíž plánované podmínky, waivery poplatků nebo bonus úroku čtou kterýkoli z nich, se předem odmítne jako uložený skip `PRODUCT_IR_FACT_UNSUPPORTED` pro každý její účet a samostatně se počítá jako `openbank_billing_assessment_ir_fact_unsupported_total`; každý nárůst spustí varování `BillingProductIrFactUnsupported` (čítač roste jen v režimu `ir`, nikdy v `shadow`). Dopad: každý účet takového produktu má poplatek zadržený pro cyklus až do ruční opravy, proto operátor před zapnutím `ir` musí ověřit, že žádná připnutá revize tyto údaje nečte; takové produkty nesmí v režimu `ir` běžet, dokud čtecí port neexistuje. `PRODUCT_IR_NO_IR` je konečný skip jen u účtu připnutého k revizi, jejíž čtení podmínek ukázalo, že IR nemá, a čtení IR téhož id revize z katalogu to potvrdí. Účet, jehož zmrazený pin nese verzi IR a hash, nikdy `NO_IR` není: odpověď „bez IR“ je pro něj `PRODUCT_IR_VERIFICATION_FAILED` a opakuje se, stejně jako jakýkoli nesoulad obou čtení. Vyměření rozhodnutá IR počítá `openbank_billing_assessment_ir_decided_total{product}`. V režimu `ir` shadow dál řadí rozhodnutí waiver enginu, takže divergence se měří, dokud se původní cesta nesmaže. `ProductShadowScheduler` běží každých `openbank.billing.product-shadow.every` (výchozí 5 minut, ve výchozím stavu zapnutý) a znovu rozhoduje uložená vyměření produktovým IR připnuté revize účtu. IR a jeho podpis čte z product-catalog jednou na revizi a drží si lokální neměnnou kopii; v režimu `shadow` účtovací cesta katalog kvůli tomu nikdy nevolá.

Ověření podpisu řídí `openbank.billing.product-shadow.verification.mode`: `disabled` (výchozí; nic se neporovná a každý vstup s IR se započte jako `verification_disabled`), `openbao` (Transit `verify` na klíči `product-ir-publish`; role billingu smí mít jen `verify`) nebo `hmac` (jen dev a test; produkční start s ním odmítne nastartovat). V režimu `openbao` se klient přihlašuje kubernetes-auth rolí `billing-ir-verify` (ServiceAccount `billing/billing-service`) a volá transit endpoint OpenBao přes TLS, přičemž důvěřuje jen privátní CA v připojeném `ca.crt` (`openbank.billing.product-shadow.verification.openbao.ca-file`). Zřízení: runbook 0027, *Product IR signing*.

Každý IR `Post` se před porovnáním kontroluje na zachování peněz; nevyvážený, nebo vyhodnocení, které interpret odmítne, se počítá jako `ir_evaluation_failed` a nikdy se neporovná. Metriky: `openbank_product_shadow_inputs_total`, `openbank_product_shadow_compared_total{product,rule_id}`, `openbank_product_shadow_diverged_total{product,rule_id}` a `openbank_product_shadow_not_comparable_total{reason}`, všechny s `consumer="billing"`. Alerty: `ProductShadowStalled` (vstupy ve frontě, žádný zpracovaný za 6 hodin), `ProductShadowComparedNothing` (revize s IR, žádné porovnání za 24 hodin) a `ProductShadowDiverged`. Pokud jsou všechny vstupy `no_ir`, žádný alert nevznikne: takové produkty ještě nejsou převedené. V shadow billingu se však účet připnutý k nepřevedené revizi zaznamená jako `input_unknown`, ne `no_ir`: nezmrazí se pro něj žádná identita IR a údaj „připnuto bez IR“, díky kterému rozhodovací cesta odpoví `NO_IR`, se do shadow řádku neukládá. `input_unknown` v shadow billingu proto čtěte i jako možné „nepřevedeno“; na rozdíl od `no_ir` není vyloučen z `ProductShadowComparedNothing`. Na IR smí billing přejít až po nulové divergenci za celou kadenci každého pravidla poplatku (ADR-0352 §9), nastavením `decision-mode: ir` v gitops daného prostředí; výchozí hodnota zůstává `shadow`.

Chybějící zůstatek se při vyhodnocení plánovaného triggeru závislého na zůstatku nikdy nenahrazuje naměřenou nulou. Takový poplatek zaznamená `input_unknown` v čítači neporovnatelných vstupů a stav fronty `INPUT_UNKNOWN`, bez zvýšení čítačů porovnání či odchylek. Poplatky, jejichž trigger zůstatek nepotřebuje, zůstávají porovnatelné.

Zúčtovací cyklus spouští jen plány poplatků. Pokud má kadence tagy, které účtují poplatek, vybírá se jen z nich, takže měsíční připsání úroku vedle měsíčního poplatku nedělá plán nejednoznačným. Dva poplatkové tagy se stejnou kadencí zůstávají `input_unknown`. Poplatek se spodní hranicí bez zachyceného zůstatku je také `input_unknown`.

### Co shadow opakuje

Verdiktem o IR je jen vyhodnocení, které interpret odmítne (`ProductEvaluationException`); to uzavře vstup jako `IR_EVALUATION_FAILED` hned při prvním pokusu. Výpadek verdiktem není: neúspěšné přihlášení k OpenBao je `VERIFIER_UNAVAILABLE` a každé jiné neočekávané selhání (například chyba databáze) se do řádku zapíše jako `TRANSIENT_FAILURE`; obojí se opakuje. Vstup má 12 pokusů s odstupem, který roste po 10 minutách, dohromady asi 11 hodin, a potom skončí pod svým důvodem s příponou `_EXHAUSTED`. Nárok, jehož worker skončil nebo nedokázal řádek zapsat, vyprší po 15 minutách a počítá se jako pokus; řádek, který jen opakovaně přišel o workera, skončí jako `CLAIM_EXHAUSTED`. Worker svůj nárok před každým vstupem obnoví a zapisuje jen tehdy, když ho stále drží, takže opožděný worker nezmění řádek, který jiný převzal nebo dokončil.

Přechodné selhání není důvodem `not_comparable`. Sledujte `openbank_product_shadow_completed_total{outcome}` a výsledky s příponou `_EXHAUSTED`: o tyto důkazy připravil službu výpadek delší než okno opakování. `openbank_product_shadow_persist_failed_total` počítá řádky fronty, které nešlo zapsat, a `openbank_product_shadow_lost_lease_total` nároky, které převzal jiný worker, vše s `consumer="billing"`. Metriky porovnání se započtou až po zápisu řádku. `ProductShadowEvidenceLost` se spustí, když vstup skončí s příponou `_EXHAUSTED` nebo jako `FACTS_EXPIRED` (jeho údaje dosáhly stáří `fact-retention` dřív, než se porovnal; takový řádek znovu otevřít nelze), `ProductShadowOutcomeNotWritten`, když řádek nešlo zapsat nebo worker přišel o nárok a proces po 15 minutách stále běží. `ProductShadowStalled` může znamenat i to, že každý pokus končí jako `TRANSIENT_FAILURE`, nejen že scheduler neběží.

Nárok platí pro celou dávku, a když vyprší, započte se pokus každému řádku, který v ní zůstal, i těm, ke kterým se worker vůbec nedostal. Asi 12 vypršených nároků za sebou, tedy zhruba 3 hodiny opakovaných pádů workera, proto může uzavřít jako `CLAIM_EXHAUSTED` i řádky, které se nikdy nezpracovaly. Do stejných 12 pokusů se počítají i ty, které už spotřebovalo opakování. Takový výsledek nic neříká o IR ani o daném řádku; nejdřív hledejte příčinu pádů.

Řádky s výsledkem končícím na `_EXHAUSTED` lze znovu porovnat jen do doby, než jejich zmrazené údaje vymaže `openbank.billing.product-shadow.fact-retention` (výchozí `P30D`, počítáno od zařazení řádku). Že údaje ještě existují, ukazuje `evaluated_at IS NOT NULL`. Bez nich znovu otevřený řádek skončí jen jako `INPUT_UNKNOWN` a tento důkaz je ztracený. Endpoint pro to není. Jde o zkontrolovanou změnu v databázi, provedenou po odstranění příčiny pádů a v době, kdy frontu žádný worker nezpracovává: nastavte `status = 'PENDING'`, `attempts = 0`, `next_attempt_at = now()` a vymažte `claimed_at`, `completed_at` a `outcome`, jen u řádků, jejichž výsledek končí na `_EXHAUSTED`.

### Signál před přepnutím ve shadow: nepodporovaná fakta

V `decision-mode: shadow` se pinnutá revize, jejíž pravidla billingu čtou fakt, pro který billing nemá
čtecí port (měsíční obrat, zůstatek kapes, segment, historie událostí či zůstatků, zaúčtování),
nepřirovnává a počítá se jako
`openbank_product_shadow_not_comparable_total{consumer="billing",reason="ir_fact_unsupported"}`. Jde o
totéž odmítnutí, které předem provede `decision-mode: ir`; nenulová hodnota tedy znamená, že by přepnutí
taková vyúčtování odmítlo. Série se registruje s hodnotou 0 při startu: chybějící série znamená, že
shadow služba neběží, 0 znamená, že ji žádná revize nespustila.

## Účast na uzávěrce dne (ADR-0342, #13167)

Billing hlásí každý dokončený účetní den (pražský čas) do ledger-service jako účastník `billing`
(`BillingCloseParticipationScheduler`, každou hodinu v :50; zpětné okno 3 dny) pod vlastní identitou
(`m2m`, Keycloak `openbank-billing`); ledger to autorizuje jako `ledger.close.participate` jen pro `billing`.

- Cyklus není splatný nebo je sweep vypnutý: SKIPPED s důvodem.
- Splatný cyklus bez záznamu běhu, nebo poplatek cyklu stále PENDING: zatím nic, ledger den drží.
- Cyklus proběhl a všechny poplatky jsou zaúčtované: RAN.
- Selhané účty, přerušený sweep nebo poplatek ve stavu FAILED: REFUSED s pevnou kategorií.

**Zmeškaný cyklus.** `BillingCycleScheduler.catchUp` (každých 15 min, poprvé 2 min po startu) spustí
sweep pro den splatnosti, pokud cron v tomto měsíci už proběhl a žádný běh cyklu není zaznamenán;
idempotentně podle cycle id a nikdy souběžně s běžícím sweepem.

**Poplatek odmítnutý do uzavřeného dne.** `409 ACCOUNTING_DAY_CLOSED` označí poplatek FAILED a zvýší
`openbank_billing_fee_post_closed_day_refusals_total`; spustí se alert `BillingFeeRefusedIntoClosedDay`.
Náprava: runbook `0033-billing-fee-refused-into-closed-day.md` (přefakturace pod novým klíčem se
čtyřma očima, záznam v `billing_fee_rebill`).

## Čtení produktového katalogu vlastní identitou služby

Čtení publikované revize (`ProductCatalogRestClient`, `GET /api/v2/legacy-products/{productId}/published-revision`) se odesílá s pojmenovaným OIDC klientem `m2m`, který se autentizuje jako `openbank-billing` (ROLE_API a
scope `catalog:read`), ne jako sdílený klient `openbank-services`. product-catalog uděluje
`catalog.read` této identitě jménem (`service-named-catalog-read`); sdílenému klientovi se samotnou
ROLE_API ho záměrně odmítá. Pokud klient v Keycloaku nemá scope `catalog:read`, čtení bude po
zapnutí vynucování autorizace v product-catalog odmítnuto. Výběr klienta hlídá
`M2mOidcClientIdentityWiringTest`.

## Zdrojové důkazy denní uzávěrky

Uložený běh vlastní své datum i po vypnutí dnešního scheduleru. Čekající či neúspěšné poplatky
zadržují dokončení v měsíci svého cyklu; vypnutí průchodu neruší finanční práci. Den bez cyklu
může být SKIPPED jen bez nehotových poplatků a se známým vlastníkem cyklu, případně bez finanční
práce. Zaúčtované poplatky bez dokončeného zdrojového cyklu zůstávají REFUSED. Potvrzení se čte
z trvalého stavu vyměřených poplatků, proto běžný úklid SENT outboxu důkaz nemaže. Obnovovací okno
zahrnuje předchozí kalendářní měsíc a identita stejných podkladů se opakováním nemění. Hold zůstává
do posouzení celého živého měsíce a provozní ceny širšího čtení.


Pozorované povinnosti úloh se ukládají odděleně od dokladů skutečných běhů. Vypnutí nebo přesun scheduleru po odmítnutí chybějící práce povinnost neodstraní, ani po restartu. Vyřeší ji skutečně dokončený běh nebo doložená výjimka v ledgeru. Pozorování nevyrábí dokončené běhy ani zpětně neodvozuje nikdy nepozorované plány. Rollback zachová tabulku povinností i běhů.

### Směrování poplatků do ledgeru

Nové požadavky na zaúčtování poplatku používají vyhrazené rozhraní pouze při zapnutém
`OPENBANK_BILLING_RECORD_ONLY_ENABLED`. Přepínač zapněte až ve chvíli, kdy tuto trasu
podporují všechny instance dispatcheru. Trasa se uloží při vložení požadavku do outboxu.
Stávající požadavky zachovávají původní trasu i při opakování po ztrátě odpovědi. Potvrzení
z vyhrazené trasy a příkaz record-only se ukládají v jedné transakci. Storno využívá původní
trasu a ID účetního zápisu i po vypnutí nových požadavků na zaúčtování přes vyhrazené rozhraní.
Dispatcher při každém HTTP volání ledgeru i rozhraní record-only obnoví příznak syntetického
provozu z uložené položky outboxu. Běžné položky příznak předchozí položky nepřebírají.
Storno přes vyhrazené rozhraní převezme příznak z potvrzeného zaúčtování i po odstranění původní
položky z outboxu.

Před povolením nových typovaných příkazů nasaďte vyhrazenou cestu Ledgeru a ověřte dostupnost pro ověřenou identitu služby Billing. Nasazení Billingu deklaruje mTLS rozhraní Transaction Service, klientský certifikát privátní CA, obnovovanou konfiguraci důvěry i vygenerovanou síťovou cestu. Po vydání certifikátu aktivujte v nasazení Billingu `QUARKUS_PROFILE=prod,billing-record-only-transport` se stále vypnutým příznakem funkce. Ověřte, že `transaction.record` povoluje zamýšlenou ověřenou identitu Billingu. Před změnou `OPENBANK_BILLING_RECORD_ONLY_ENABLED` ověřte v sandboxu zaúčtování, storno a opakování požadavků. Nasazení kódu a migrací ponechává příznak vypnutý.

## Nezávislá kontrola čekající žádosti

**Rozsah kontroly.** `billing.post`, `billing.reverse`.

Porovnejte druh poplatku, dotčený zápis a výši částky. Hlasování samo poplatek nezaúčtuje ani nestornuje.

Na adrese `/api/v1/fees/approvals/{id}/review` použijte UUID žádosti z této služby.
Schvalovatel potřebuje jednu z rolí `ROLE_OPERATOR`, `ROLE_ADMIN`, interaktivní přihlášení
zaměstnance, silné ověření a ověřenou totožnost. Od zadavatele se musí
lišit účet i fyzická osoba. Služba pro GET ověřuje `billing.approval.read`
a pro PATCH `billing.approval.decide`. Samotná role k vyřízení nestačí.

1. Pomocí GET načtěte jednu žádost ve stavu `PENDING`. Zkontrolujte cíl
   a celé zadání v `approval.summary`. Při chybějících, zkrácených nebo
   skrytých údajích kontrolu zastavte.
2. V administraci připraví hlas nástroj `admin.approvals.billingDisposition`. Relace musí
   zahrnovat roli operátora nebo správce, `agent:view`, `agent:execute`,
   `operator-approvals:decide` i příslušnou roli služby. Schvalovatel v konzoli po dodatečném ověření
   zkontroluje podklady, znovu zadá UUID žádosti a jednou potvrdí svou volbu
   (ADR-0224 D7).
3. PATCH předá výslovný hlas `approve` a přesné hodnoty `requestFingerprint`,
   `action` a `createdAt` z GET. Služba znovu ověří obě identity a uloží
   jedno konečné rozhodnutí. Po `APPROVED` může pouze původní zadavatel
   zopakovat totožný příkaz s `X-Approval-Id` při zachování pravidel pro
   podpis, případné silné ověření klienta a idempotenci. Stav `REJECTED` tento návrh uzavírá.

Při 401/403 ověřte přihlášení, oprávnění a nezávislost schvalovatele.
Při 404/409 znovu načtěte frontu služby. Po vypršení časového limitu nejdřív
ověřte výsledek podle záznamu žádosti a identifikátoru volání. Podklady
ani otisk požadavku neukládejte do logů.

**Provozní ověření.** Při `AUTHZ_FOUR_EYES_NATIVE=true` (výchozí nastavení knihovny)
vyžadují uvedené příkazy obsluhy kladné rozhodnutí autorizační politiky, silné přihlášení
a dvě různé fyzické osoby. Odpověď `202` obsahuje `status: PENDING_APPROVAL` a `approvalId`.
Po nezávislém schválení zopakuje původní zadavatel nezměněný požadavek s hlavičkou
`X-Approval-Id: <approvalId>`. Používá-li příkaz klíč idempotence, zachovejte stejný klíč.
Před dalším pokusem ověřte konečný stav. Přepínač `AUTHZ_FOUR_EYES_ENFORCE` řídí ostatní
akce. Po nasazení ověřte úložiště, frontu, zamítnutí vlastního hlasu, nezávislý hlas
a ochranu před dvojím provedením.
