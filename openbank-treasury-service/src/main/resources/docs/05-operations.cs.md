# 05 — Provoz

## Kontejnerový image

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Příjem XML camt.053

Treasury zpracovává nedůvěryhodné soubory camt.053 pomocí `SecureXml`. Jeho DOM builder odmítne deklaraci DOCTYPE a externí entity ještě před vytvořením dokumentu. Odmítnutý či chybný soubor opravte u zdroje; nevypínejte ochranu parseru kvůli jeho přijetí. Služba neprovádí síťové načítání entit uvedených v souboru.

## První kontrola zastaveného obchodu

Před opakováním akce přečtěte obchod a jeho poslední přechod přes autentizované treasury API. Čekající schválení stále vyžaduje jiného lidského schvalovatele; zamítnutý produktový mandát nelze odstranit seniorní výjimkou pro limit protistrany. U zaúčtovaného obchodu bez očekávaného finančního efektu porovnejte přechod v treasury, doručení outboxu a výsledek idempotentního žurnálu ledgeru. Slepé opakování stejného přechodu může skrýt chybu na hranici účtování nebo doručení události.

Při párování výpisů sledujte výsledek reconciliace a otevřené rozdíly. Úspěšný import XML sám nedokazuje vypořádání obchodu. Hodinový průchod rozdílů znovu odsouhlasí každý výpis z posledních 31 dnů a k tomu až 50 starších výpisů, které ještě mají otevřený rozdíl; ty prochází postupně dokola, takže dojde na každý. Pozdní zaúčtování v hlavní knize tak rozdíl uzavře bez ohledu na stáří výpisu. Rozdíl uzavře jen odpovídající odsouhlasení; cesta k odpisu neexistuje. Repoziční runbook `docs/runbooks/svc-treasury.md` popisuje zdraví služby a obnovu; konfigurace nasazení zůstává v GitOps.

## Nasazení účetních tříd v ledgeru (ADR-0341 D3)

Treasury umí účtovat podle účetní třídy (GL účet určí ledger) nebo s explicitními GL účty.
Volí to `openbank.treasury.ledger.post-by-class` (env `OPENBANK_TREASURY_LEDGER_POST_BY_CLASS`); výchozí hodnota je `false` a posílá explicitní payload, kterému rozumí
každý ledger.

Pořadí nasazení, vždy:

1. Nasaďte ledger s migrací `V32__accounting_class_gl_map.sql` a ověřte, že odpovídá na
   `GET /api/v1/accounting-classes` (200).
2. Teprve potom nastavte `OPENBANK_TREASURY_LEDGER_POST_BY_CLASS=true` pro Treasury a službu restartujte. Příznak se čte při startu.

Nasazení Treasury před ledgerem je bezpečné, dokud je příznak `false`.

Odsouhlasení nostra se řídí stejným příznakem: s `false` se nostro účty berou z vestavěné náhradní osnovy,
takže 404 starého ledgeru na mapě tříd nezastaví nahrávání ani odsouhlasení; s `true` se mapa ledgeru čte
jednou na každý upload či běh odsouhlasení. Storno vyrovnává po jednotlivých GL účtech přesně to, co
na ně žurnály obchodu zaúčtovaly (`deal_journals.resolved_accounts`), ať mapa dnes říká cokoli: časové
rozlišení, které po přesměrování mapy dopadlo na dva účty, se odúčtuje dvěma řádky.

**Storno odmítnuto s 409 `REVERSAL_ACCOUNTS_UNKNOWN`.** Některý stornovaný žurnál nemá zapsané účty
(zaúčtován před `V15`, nebo odpověď ledgeru nešlo spárovat s řádky) nebo zápis jeho řádkům neodpovídá.
Treasury třídu podle dnešní mapy znovu nevyhodnocuje, nic nezaúčtuje a obchod zůstává `SETTLED`. Postup:

1. Z chybové zprávy vezměte id žurnálu a v ledgeru přečtěte jeho řádky (záznam ledgeru, kam který
   řádek dopadl, v pořadí `sequence`). Žurnály z doby před ADR-0341 mají pevné účty
   `a0000000-0000-0000-0000-00000000<kód>`; ověřte, nepředpokládejte.
2. V rámci změnového záznamu s druhým schvalovatelem zapište do `deal_journals.resolved_accounts`
   pro daný řádek jeden řádek `třída|role|měna|glAccountId` na každou nohu, v pořadí z účtovací tabulky.
3. Storno zopakujte (neúspěšný pokus neuložil klíč příkazu, stejný `Idempotency-Key` tedy projde).

**Rollback.** S příznakem `true` řádky účet neobsahují, takže starší ledger (pod `V32`) odmítne každý
řádek. Samotnou konfigurací se vrátit nelze: nejdřív nastavte `OPENBANK_TREASURY_LEDGER_POST_BY_CLASS=false` a znovu nasaďte Treasury,
teprve potom vraťte ledger. Pokud se ledger vrátí jako první, každé zaúčtování selže, dokud se Treasury
znovu nenasadí.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Odmítnutí fixingu po změně stavu obchodu

Před provedením fixingu repository znovu načte stav obchodu a verzi splátkového kalendáře pod
zámkem řádku obchodu (`FOR UPDATE`). Stavy `CANCELLED`, `REVERSED` a `DRAFT` vyvolají typovanou
výjimku `DealNotLiveForFixingException` ještě před změnou peněžního toku nebo zápisem události
`treasury.cashflow.fixed.v1` do outboxu. Odmítnutí zvýší čítač
`openbank.treasury.fixings{outcome="deal_not_live"}`; `FixingService` obchod přeskočí, aniž by započetl
selhání indexu. Stav `MATURED` zůstává způsobilý podle stávajícího filtru stavů a tvar REST odpovědi
se nemění.

`FixingApiIT` pokrývá zrušení potvrzené po načtení splatných toků a před zamčeným zápisem:
odpověď uvádí nulový počet fixovaných toků i selhání, projektované toky zůstanou nezměněné,
událost fixingu nevznikne a čítač odmítnutí se zvýší o jedna.

## Účast na uzávěrce dne (ADR-0342, #13167)

Treasury je účastníkem uzávěrky dne v ledgeru pod jménem `treasury`.
`TreasuryCloseParticipationScheduler` běží každou hodinu ve 40. minutě, Europe/Prague
(`openbank.treasury.close.report-cron`). Při každém běhu znovu nabídne posledních
`openbank.treasury.close.lookback-days` (3) dokončených účetních dnů přes
`PUT /api/v1/ledger/accounting-days/{date}/participants/treasury`. Hlásí na vlastní m2m identitě treasury
(`service-account-openbank-treasury`), kterou ledger pustí pod `ledger.close.participate` jen pro tohoto
účastníka.

- **Doklad.** Každý průchod hodinového časového rozlišení (`InterestAccrualScheduler`) pracuje k jednomu
  pražskému účetnímu dni. Než cokoli udělá, označí se v `treasury_close_job_run` (V26) jako
  rozběhnutý. Po skončení zapíše počet posouzených obchodů. Odmítnutí zapíše, když se obchod nepodařilo
  rozlišit, když ledger odpověděl `409 ACCOUNTING_DAY_CLOSED`, když vyčerpal rozpočet a obchody zbyly,
  nebo když průchod selhal. Odmítnutí uzavřeným dnem má vlastní kategorii. Pokud nejde zapsat značka
  rozběhnutí, průchod se nespustí.
- **Datování žurnálů.** Ledger přijímá účtování jen do otevřeného dne. Každý žurnál treasury se
  proto účtuje s `entryDate` = dnešní otevřený pražský den a nese svůj ekonomický den jako `valueDate`
  (den rozlišení, datum valuty vypořádání). Stejně se rozhodl lending. Dohánění za dřívější den tak už
  nemůže narazit na `409 ACCOUNTING_DAY_CLOSED` jen proto, že ten den přešel do CUTOFF. Každý žurnál
  se zapisuje do `deal_journals` se svým dnem valuty (V26 `value_date`).
- **Jak se den nahlásí.** Pozdržení kvůli outboxu a kontrola DEAD běží vždy, ať je splatné cokoli.
  - Je-li rozlišení vypnuté, den je REFUSED při událostech DEAD, RAN má-li žurnály, a SKIPPED jen
    tehdy, když nemá ani jedno.
  - Je-li rozlišení zapnuté a pro den žádný průchod nedoběhl, nehlásí se nic a ledger den drží
    v CUTOFF.
  - Jinak rozhoduje poslední průchod: RAN, nebo REFUSED se spočtenými důvody.
  - Počet žurnálů je počet řádků `deal_journals` s daným dnem VALUTY: rozlišení, vypořádání,
    splatnosti a storna.
- **Pozdní žurnály.** Žurnál s valutou do již skončeného dne se počítá pod tento den a zvýší
  `openbank.treasury.close.late_journals`. Další běh den nahlásí znovu s novým počtem a ledger hlášení
  za uzavřený den uloží jako pozdní.
- **Pozdržení.** Den drží kterékoli z těchto:
  - průchod, který ještě běží;
  - událost `treasury.deal.settled|matured|reversed.v1` přiřazená přes stejný obchod a druh životního
    přechodu ke dni valuty žurnálu, dokud je v `treasury_outbox` ve stavu PENDING, DISPATCHING nebo
    FAILED (událost DEAD udělá z dne REFUSED). Událost bez odpovídajícího datovaného žurnálu drží den vytvoření;
  - potvrzený žurnál životního přechodu bez odpovídajícího potvrzeného přechodu obchodu. Pozdější stav
    obchodu nezneplatňuje jeho dřívější potvrzený přechod;
  - vypořádání nebo splatnost s valutou ten den, zapsané až po startu posledního dokončeného průchodu
    rozlišení. Počítá se i průchod zapsaný pod pozdější den, protože po půlnoci rozliší i tento den.
- **Práh zastarání.** Je odvozený, nikdy se nenastavuje samostatně. Průchod kontroluje
  `openbank.treasury.accrual.pass-budget` (20 minut) před každým obchodem i před každým dnem rozlišení.
  Rozpočet tak nemůže překročit o víc než jedno účtování, a `TreasuryCloseJobs.staleAfter` je proto
  rozpočet plus 30 minut. Starší značka znamená, že průchod zemřel, a den se nahlásí jako REFUSED
  (`pass started and never completed`).
- **Hojení.** Úplný průchod (žádný obchod neselhal ani nezbyl) rozlišil i všechny dřívější dny.
  Každý den v okně zpětného pohledu, který je REFUSED nebo nezapsaný, proto znovu zapíše jako RAN,
  ledaže jeho vlastní průchod ještě běží.
- **Zapsáno před potvrzením.** Vypořádání, splatnost a storno zapíšou žurnál ve vlastní transakci,
  jakmile ho ledger přijme, ještě před potvrzením změny stavu obchodu. Když se toto potvrzení vrátí
  zpět, žurnál se přesto započítá, ale den čeká na potvrzení odpovídajícího přechodu. Opakování účtuje pod stejným idempotentním klíčem, dostane zpět
  původní žurnál a najde ho zapsaný.
- **Záměry zaúčtování (#13883).** Před voláním ledgeru zapíšou vypořádání, splatnost a storno u LEGACY produktů řádek
  `deal_posting_intent` (V31) s idempotentním klíčem žurnálu. Uložení obchodu ho dokončí v transakci
  změny stavu. Otevřený záměr znamená, že ledger může držet žurnál, který treasury nepromítlo, a proto
  pozdrží svůj den hodnoty. `PostingIntentReconcileScheduler` (každých 5 minut) si zabere záměry starší
  než `openbank.treasury.posting-intent.grace` (`FOR UPDATE SKIP LOCKED` a zápůjčka, takže dva pody
  nikdy neobnoví tentýž) a znovu spustí příkaz pod stejným klíčem; ledger odpoví původním žurnálem.
  Jménem uloženého aktéra obnoví záměr jen mladší než `max-resume-age` (4 h, podle stáří, ne podle
  kalendáře: den hodnoty si záměr nese sám). Starší eskaluje: zůstane otevřený, drží svůj den a už
  se znovu nezabírá, takže eskalované záměry nemohou vyhladovět ty obnovitelné. Dokud má obchod
  otevřený záměr, nebo operátorem uzavřený záměr storna či splatnosti (jeho žurnál může být v ledgeru,
  ač obchod vypadá jako SETTLED), akruál přeskočí JEN tento obchod a ověřuje to před každým dnem:
  ostatní obchody se rozliší a průchod doběhne, ale denní report odložený obchod počítá jako
  nerozlišený (REFUSED) až do zopakování příkazu. Storno, které najde žurnál zapsaný až po přečtení
  žurnálů obchodu, neúčtuje (409; zopakujte ho). Každý den akruálu zapíše před voláním ledgeru záměr
  ACCRUE (dokončený se zápisem žurnálu) a databáze připustí na obchod jen jeden otevřený záměr životního
  cyklu (vypořádání, storno, splatnost nebo den akruálu; operátorem uzavřené vypořádání, storno či
  splatnost drží místo až do zopakování): druhý v pořadí dostane 409, akruál se odloží. Storno
  nevypořádaného obchodu si místo zabere, dokud rozhoduje. Záměry dne akruálu se obnovují bez ohledu
  na stáří. `mature` a `reverse` také odmítnou (409), dokud má obchod jiný otevřený
  nebo operátorem uzavřený záměr, takže po neúspěšném stornu nemůže následovat splatnost. Kódované `409 ACCOUNTING_DAY_CLOSED` ledgeru uzavře záměr jako
  REFUSED (žurnál neexistuje), je-li záměr čerstvý nebo starší než grace; každé jiné selhání ho nechá
  otevřený. Pod odmítne nastartovat, pokud grace není aspoň čtyřnásobkem jednoho volání ledgeru
  (connect + read timeout, bez opakování).
- **Maticové produkty nemají záměr zaúčtování.** FX_SWAP, FRA, IRS, REPO a REVERSE_REPO účtují přes matici účtovacích pravidel pod deterministickými klíči žurnálu na událost nebo tok, takže opakování vrátí původní žurnál. Pád po přijetí žurnálu ledgerem a před jeho zápisem v treasury záměr ani blokace uzávěrky dne nepokrývají; navazující práce čeká.
- **Uvízlý záměr.** `TreasuryPostingIntentStuck` se spustí, když je nejstarší otevřený záměr starší
  než 20 minut (gauge `openbank.treasury.posting_intents.open` a `.oldest_age_seconds`, -1 když je
  nelze přečíst; ověřeno promtoolem). Přečtěte `last_error` na řádku. Buď příkaz obchodu zopakujte přes
  API, které účtuje pod stejným klíčem a záměr dokončí, nebo ho uzavřete:
  `POST /api/v1/treasury/deals/{id}/posting-intent/close` s
  `{"event": "SETTLED|MATURED|REVERSED", "reason": "..."}`. Vyžaduje akci OPA
  `treasury.posting-intent.close` (schvalovatelé, nikdy agent), osobu a čtyři oči: ne aktéra záměru ani
  schvalovatele obchodu. Záměr mladší než grace nebo zabraný reconcilerem vrátí 409
  `POSTING_IN_FLIGHT` (zkuste později); 404 znamená, že otevřený není. Uzavření nastaví
  CLOSED_BY_OPERATOR (kdo a proč zůstává na řádku) a uvolní pozdržení dne. Žurnál přesto může
  existovat, takže pozdější zopakování záměr znovu otevře s PRVNÍM dnem hodnoty; stane se rozhodnutím
  toho, kdo ho zopakoval (jeho aktér a čas), takže grace i čtyři oči platí znovu. Každý přechod se
  připíše do `deal_posting_intent_history`, jejíž triggery odmítají UPDATE, DELETE i TRUNCATE ze
  služby (ne od vlastníka tabulky, který trigger může vypnout). Žurnál, který dorazí po uzavření, se
  tam zapíše jako `JOURNAL_APPLIED_AFTER_CLOSE` s předchozím stavem, započítá do
  `openbank.treasury.posting_intents.applied_after_close`, spustí alert
  (`TreasuryPostingIntentJournalAfterClose`: znovu nahlaste ten den hodnoty) a nikdy se nepřepíše přes uzavření.
- **Provoz.** V režimu `shadow` ledger pozdržení jen počítá. V režimu `enforce` operátor den REFUSED
  posoudí a na stránce konce dne v ledgeru mu udělí výjimku (waiver).

## Odsouhlasení nostra podle data valuty (#13886)

Výpis korespondenta je datován dnem, kdy pohyb zaúčtoval. Jeho zůstatky OPBD a CLBD jsou
zaúčtované zůstatky: OPBD plus pohyby zaúčtované v období se rovná CLBD. Treasury tento den
zapisuje jako **datum valuty** řádku ledgeru. Pozdní vypořádání zapíše do otevřeného dne ledgeru
(datum zápisu), ale valutuje ho jeho ekonomickým dnem. Řádky se proto párují podle data valuty
a stejně se porovnávají i oba zůstatky.

- **Čtené okno.** Pro období výpisu `(openingDate, statementDate]` se čtou řádky ledgeru zapsané
  ve třech rozsazích:
  - 7 dní zápisu do `openingDate` včetně;
  - samotné období;
  - 7 dní zápisu po `statementDate`.

  Řádky s valutou uvnitř období patří k období, ať byly zapsány kterýkoli den.
- **Posun zůstatku.** Ledger vrací zůstatky podle data zápisu. Každý zůstatek (k `openingDate`
  i k `statementDate`) se z už načtených řádků převede na zůstatek podle valuty. Přičtou se řádky
  zapsané po dni zůstatku s valutou k tomuto dni nebo dříve. Odečtou se řádky zapsané k tomuto dni
  nebo dříve s valutou později. Počítají se jen řádky v měně výpisu. Nic se neúčtuje a ledger se
  nevolá navíc.
- **Co se neposune.** Tyto řádky se dál ukážou jako rozdíl zůstatku, nikdy jako falešná shoda:
  - řádek zapsaný o víc než 7 dní později než jeho valuta;
  - řádek zapsaný víc než 7 dní před `openingDate` s valutou po něm;
  - pohyb, který korespondent zaúčtoval jiný den, než je valuta zapsaná bankou. Takový řádek
    zůstane i nespárovaný.

## Uzavření nostro rozdílu, který se nikdy nespáruje (ADR-0369, #14770)

Rozdíl na straně výpisu (STATEMENT) se posuzuje jen proti vlastnímu výpisu a výpis se nemění, takže
ho rekonciliace uzavřít nemůže. Po prošetření se uzavírá ručně na čtyři oči:

1. `POST /api/v1/treasury/nostro/{account}/breaks/{breakId}/resolution` s `{"reason": "..."}`
   (10–500 znaků) a hlavičkou `Idempotency-Key`, role `ROLE_TREASURY_APPROVER`. Rozdíl zůstává
   otevřený a do schválení se dál počítá do `openbank_treasury_nostro_breaks_aged`.
2. `POST .../resolution/approve` s `{"proposedAt": "..."}` (návrh, který jste četli) a
   `Idempotency-Key`, JINÁ osoba s rolí `ROLE_TREASURY_SENIOR_APPROVER`. Navrhovatel nebo jedna
   osoba s oběma rolemi dostane 422 `FOUR_EYES_VIOLATION`. Návrh změněný od přečtení vrátí 409.
   `POST .../resolution/reject` s důvodem návrh naopak zruší.

Agenti a service accounty jsou odmítnuti v každém kroku. Každý krok se zapisuje do
`nostro_break_resolution_history`. Nic se neúčtuje. Ručně uzavřený rozdíl zůstane uzavřený, i když
ho sweep znovu uvidí (sweep každou hodinu čte i staré výpisy); rozdíl uzavřený spárováním se dál
znovu otevírá. Výsledek ukáže `GET .../breaks?includeResolved=true`.

## Zdrojové důkazy denní uzávěrky

Dokončení porovnává uložené akruály, trvalé účetní zápisy obchodů a potvrzené přechody jejich stavu.
Čekající či DEAD události, otevřené účetní záměry, neaplikovaná potvrzení a nedokončené průchody
hlásí REFUSED i po dřívějším RAN nebo vypnutí scheduleru. SKIPPED připouští jen den bez požadované
či historicky doložené práce a bez nehotového účtování; hotové zápisy jsou viditelné i při vypnutém
akruálu. Kontrola zahrnuje předchozí kalendářní měsíc, stejný podklad zachovává identitu a nová
práce zneplatní zmrazený důkaz. Hold zůstává do posouzení celého živého měsíce a provozní ceny čtení.


Pozorované povinnosti úloh se ukládají odděleně od dokladů skutečných běhů. Vypnutí nebo přesun scheduleru po odmítnutí chybějící práce povinnost neodstraní, ani po restartu. Vyřeší ji skutečně dokončený běh nebo doložená výjimka v ledgeru. Pozorování nevyrábí dokončené běhy ani zpětně neodvozuje nikdy nepozorované plány. Rollback zachová tabulku povinností i běhů.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Rozhodnutí pracovníka přes MCP (#20857)

Použijte roli schvalovatele Treasury a ID předloženého obchodu. Ověřte revizi, zadavatele, předkladatele i výjimky. Schválení může obchod okamžitě zaúčtovat. Zamítnutí vrátí obchod do návrhu. Při změně revize načtěte nové podklady. Po výpadku ověřte historii a účetní zápisy.
