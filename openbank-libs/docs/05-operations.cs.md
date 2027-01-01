# 05 — Provoz

## Moduly a build

Kořenový modul `openbank-libs` je kompatibilitní zastřešení: znovu exportuje `openbank-libs-domain` a `openbank-libs-runtime`. Nové služby závisí na modulu, který potřebují. Doménový modul obsahuje primitivy bez frameworku; runtime modul adaptéry Quarkus a `/q/openbank/docs`.

```bash
./gradlew :openbank-libs-domain:build :openbank-libs-runtime:build :openbank-libs:build
./gradlew :openbank-libs-domain:test :openbank-libs-runtime:test
```

Pro integraci služeb používejte kořenový Gradle build. Zdrojem verzí Kotlinu a Quarkusu je `openbank-libs/gradle/libs.versions.toml`; verzi Gradlu určuje wrapper. Aktuální hodnoty čtěte z těchto souborů, nikoli z opsané tabulky.

## Dokumentace služeb

Každá běžící služba s `openbank.quarkus-service` dostane při `processResources` generovaný `00-build.md` ze svého `version.txt` a z verzovaného `openapi.yaml`. Stránka je součástí JARu služby. Ručně psané kapitoly patří do `<service>/src/main/resources/docs/` a balí se s ní. Služba publikuje index a Markdown na `/q/openbank/docs`; index obsahuje release verzi, čas buildu a Git commit.

Gradle úloha `verifyServiceDocs` kontroluje zabalené údaje a v CI běží přes `check`. PR kontrola vyžaduje změnu ručně psané dokumentace při změně produkčních vstupů služby. Generovaná stránka dokládá původ a dostupnost; ručně psané kapitoly vysvětlují chování a musí se revidovat s kódem.

`openbank-libs` nemá vlastní běžící endpoint. Jeho složka `docs/` se kopíruje do image Admin UI. Tato stránka je proto snímkem buildu Admin UI, zatímco stránky služeb pocházejí z jejich běžících image.

## Vydávání a diagnostika

Služby používají vlastní `version.txt` a konfiguraci release-please. Verzi release služby neodvozujte z verze sdíleného modulu. Na nasazené službě čtěte `/api/v1/info`, `/q/openbank/docs` a `/q/openbank/docs/_meta`: ukazují běžící verzi, zdrojový commit a otisk dokumentů. Nedostupný dokument v Admin UI může znamenat nenasazenou službu nebo nedostupný endpoint; nedokazuje absenci dokumentace ve zdrojovém stromu.

## Zahřátí při startu a readiness (#11890)

Každá služba postavená na `openbank-libs-runtime` před hlášením připravenosti zahřeje JVM. Po `StartupEvent` spustí `StartupWarmup` na vlastním vlákně: průchody Jacksonem, `select 1` na reaktivním poolu (pokud existuje) a volání sebe sama na `/api/v1/info` a na `openbank.warmup.protected-path` bez tokenu (v produkci 401, které i tak projde bezpečnostními filtry). `WarmupReadinessCheck` hlásí DOWN, dokud zahřátí neskončí, a nejpozději po `openbank.warmup.max-duration` (výchozí 20s) hlásí UP vždy. Argo Rollouts tak pošle provoz jen na zahřátý pod a žádný pod nezůstane mimo rotaci navždy.

Proč: v sandboxu byl každý pomalý požadavek za 48 h první požadavek po startu podu (1–2 s proti 17–60 ms). Naměřený medián prvního požadavku se zahřátím 967 ms, bez něj 2622 ms.

Zahřátí reaktivního poolu vyhledává `Pool.query` a `Query.execute` podle konstantních jmen veřejného API. To umožňuje analýzu reflexe v native image a zachovává volitelný SQL klient u služeb bez reaktivního poolu.

Konfigurace: `openbank.warmup.enabled` (výchozí true, v `%test` vypnuto), `openbank.warmup.max-duration`, `openbank.warmup.json-iterations`, `openbank.warmup.http-iterations`, `openbank.warmup.protected-path`. Každý krok loguje `warm-up step <name>: <ms>`; selhání kroku se zaloguje a ostatní kroky pokračují.

## Bezpečné XML a TLS odchozích požadavků

Pro nedůvěryhodné XML používejte `SecureXml` z `openbank-libs-domain`; vydávané DOM, SAX, StAX, schema a transformer factory zakazují externí entity a externí DTD. DOM a SAX odmítnou celý DOCTYPE. Produkční parsování nesmí vytvářet vlastní JAXP factory. `SecureXmlTest` a `XxeRejectionTest` ověřují odmítnutí externích entit a DTD.

`SafeHttpClient` z `openbank-libs-runtime` při HTTPS ověřuje certifikační řetězec pomocí JVM a kontroluje hostname. Testovací kořeny stále procházejí platformním PKIX trust managerem; volající nemůže předat vlastní trust manager ani TLS kontext.

Klienti interních služeb s injektovaným JDK `HttpClient` (LLM gateway, obsahový guard, embeddingy, flagd a OPA sidecar) používají `BoundedBodyHandlers.ofString()` místo neomezeného `BodyHandlers.ofString()`. Výchozí limit činí 4 MiB; při jeho překročení handler ukončí odběr odpovědi a volání selže s `IOException`. Externí odchozí provoz patří přes `SafeHttpClient`, který omezuje tělo odpovědi a kontroluje cílové hosty.

### Životní cyklus HTTP odpovědi

Interní HTTP adaptéry a transport OpenBao omezují příjem celého těla odpovědi nakonfigurovaným časovým limitem požadavku. Platí kratší limit požadavku nebo transportu; velikostní limity odpovědi se nemění. Vypršení limitu nebo přerušení vlákna vyžádá zrušení původního JDK přenosu.

Suspendující adaptéry OPA a LLM propagují do blokujícího přenosu také zrušení korutiny volajícího. Zrušení pokračuje k volajícímu a nepřevádí se na výpadek politiky ani náhradní hodnotu. Používá se existující coroutine IO dispatcher, bez samostatného executorového či časovačového poolu. Běžné transportní chyby zachovávají dosavadní chybovou politiku jednotlivých adaptérů.

## Účast na závěrce dne (ADR-0342)

`com.openbank.libs.close` (v `openbank-libs-runtime`) je strana účastníka kontraktu závěrky dne s ledgerem: `CloseParticipationAssembler` skládá uložené běhy úloh služby do jednoho hlášení za účetní den a `CloseParticipationReporter` ho doručuje, aniž by kdy shodil volající úlohu. Běh, který byl odmítnut nebo částečně selhal, se složí na `REFUSED`, což ledger bere jako NEÚPLNÉ. V režimu enforce den zůstává v `CUTOFF` do úspěšného hlášení nebo dohledatelné zdůvodněné výjimky; shadow mezeru eviduje bez zadržení uzávěrky. Výjimka měsíční připravenost nepotvrdí. Obchodní data musí pocházet z `AccountingClock`, nikdy z UTC beanu `Clock`.

`exercisedJobs` označuje úspěšné uložené úlohy se skutečně zpracovanými položkami; prázdný průchod měsíční cyklus nedokládá. `sourceRunId` hashuje stabilní zdrojová potvrzení, takže opakované doručení neposouvá ledgeru čas poslední práce. `incomplete` odvolá dřívější kladné hlášení, když chybí splatná práce, i bez nového účetního zápisu. `reportingFrom` zahrnuje předchozí kalendářní měsíc a zachovává delší okno obnovy. Historická potvrzení kvůli důkazu nevytvářejte.

Původní pětiparametrový konstruktor a `copy`, včetně Kotlin default bridge, zůstávají dostupné již zkompilovaným klientům. Staré `copy` zachovává i nový zdrojový důkaz. ABI generujte úlohou `updateKotlinAbi` a kontrolujte samostatným během `checkKotlinAbi`. Shadow a deployment holds trvají do celého reprezentativního živého měsíce a schválení rollout; samotné doručení SDK enforcement neschvaluje.

Zahřátí typů endpointů rozbalí každý typ na vnořené typy (obsah kontejnerů, klíče map a generické vazby, rekurzivně), než sestaví serializéry. DTO dosažitelné jen přes typovou proměnnou, např. `Page<List<Dto>>`, je tak zahřáté před připraveností, ne až při prvním požadavku (#12042). Neprůhledné listy jako `String` a primitivní typy se přeskakují.

Raw-socket transport `SafeHttpClient` uplatňuje limit celého volání také při odesílání těla požadavku. Jeden sdílený daemon uzavírá expirované sockety; dokončená i chybová volání své čekající úlohy ihned odstraňují. Při vynuceném ukončení je vypnuto čekání `SO_LINGER`, aby neblokovalo časové limity ostatních volání. Běžné dokončení nastavení socketu nemění.

## Schvalování příkazů obsluhy (#20857, ADR-0223 D4)

Sedmnáct akcí ve výčtu `NativeFourEyes.actions` ve třinácti službách vyžaduje kladné
rozhodnutí autorizační politiky i během poradního režimu. Při výchozím nastavení
`AUTHZ_FOUR_EYES_NATIVE=true` potřebují zadavatel i nezávislý schvalovatel ověřenou
identitu fyzické osoby a silné přihlášení. Samostatný přepínač
`AUTHZ_FOUR_EYES_ENFORCE` řídí ostatní povinnosti autorizační politiky.
Automatizace vyžaduje shodu konkrétního ověřeného klienta, akce a pravidla.
Návrh a rozhodnutí o zmrazení účtu mají vlastní nezávislou kontrolu.

Před aktualizací knihovny ověřte dostupnost úložiště schválení a rozhraní pro
kontrolu v dané službě. Při výpadku politiky nebo úložiště se příkaz neprovede.
Služba vrací HTTP 202, `PENDING_APPROVAL` a `approvalId`. Po schválení stejné volání
zopakuje původní zadavatel se stejnou identitou a hlavičkou `X-Approval-Id`.
Zamítnutí, zastaralé podklady ani již využité schválení příkaz neodemknou.
Podklady a hlavičky neukládejte do logů. Knihovna určená výhradně testům
vypíná tento režim pro simulace bez tokenu. Při testování schválení v Quarkusu
ho výslovně zapněte a připravte ověřené identity obou osob i úložiště.
