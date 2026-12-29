# 02 — Architektura

## Současná hranice modulů

```mermaid
flowchart LR
  Service[Quarkus služba] --> Runtime[openbank-libs-runtime]
  Runtime --> Domain[openbank-libs-domain]
  Legacy[openbank-libs kompatibilitní zastřešení] --> Runtime
  Legacy --> Domain
  Runtime --> DocsResource[DocsResource /q/openbank/docs]
  DocsResource --> DocsCatalog[DocsCatalog a ClasspathMarkdownLoader]
  DocsCatalog --> ServiceDocs[docs/*.md v JARu služby]
```

`openbank-libs-domain` obsahuje sdílené doménové primitivy a porty. Jeho build definuje hranici bez frameworku; modul nesmí importovat Quarkus ani CDI. `openbank-libs-runtime` obsahuje frameworkové adaptéry, HTTP resource a CDI zapojení. Konzumentům exportuje doménové typy. Kořenový `openbank-libs` zůstává kompatibilitním zastřešením starších závislostí; zdrojové kódy knihovny již nevlastní.

Doménový runtime ponechává pouze Jackson anotace existujících identifikátorů; JSON engine a Kotlin reflection vlastní explicitně `openbank-libs-runtime`. Tvar identifikátorů na drátě se nemění. Testy používající serializaci nebo reflection deklarují tyto závislosti ve vlastním testovacím scope. Samostatný konzument domény, který tyto nástroje používá, je musí deklarovat sám; konzumenti runtime a kompatibilitního zastřešení je nadále získávají z runtime. Úloha `:openbank-libs-domain:verifyDomainRuntimeDependencies`, zapojená do `check`, ověřuje skutečně vyřešené tranzitivní artefakty a odmítá návrat enginu či reflection do doménového runtime.

Služba vlastní dokumenty v `src/main/resources/docs/`. Společná Gradle konvence při `processResources` vytvoří `00-build.md` a zabalí jej vedle ručně psaných Markdown souborů. `ClasspathMarkdownLoader` čte tyto zdroje z classpath, `DocsCatalog` vybírá jazykové varianty a počítá otisky, `DocsResource` publikuje index, metadata a dokumenty z běžícího buildu. Admin UI čte běžící endpoint přes Kubernetes discovery. Zobrazená dokumentace služby tak odpovídá nasazenému image.

Samotný `openbank-libs` nemá běžící endpoint. Jeho kořenová složka `docs/` je snímkem zabaleným do image Admin UI. Pro aktuální chování za běhu čtěte zdrojové moduly a `/q/openbank/docs` příslušné služby.

## Build a kompatibilita

Kořenový build používá Gradle subprojekty. Služby zpravidla deklarují `implementation(project(":openbank-libs-runtime"))`, starší konzumenti mohou používat zastřešující modul. Autoritativní verze závislostí jsou v `openbank-libs/gradle/libs.versions.toml`; Gradle konvence v `build-logic/src/main/kotlin/`. Release verze každé služby je v jejím `version.txt`.

## Čtyři oči: shrnutí schvalované operace

`AuthorizeInterceptor` (`openbank-libs-runtime`, ADR-0155) pozdrží operaci, kterou OPA označí `four_eyes_required`, vrátí 202 s `approvalId` a schválení naváže na otisk přesného požadavku (endpoint + argumenty, #11675). Ke schválení ukládá i čitelné `summary` pro schvalovatele.

- **Výchozí chování:** služba bez vlastního rendereru dostane obecné shrnutí — akci, endpoint, resource a argumenty s redigovanými poli podobnými přihlašovacím údajům (`password`, `token`, `pin` …), s odstraněnými řídicími znaky. Nikdy se nezkracuje: požadavek, jehož shrnutí přesáhne limit úložiště (8192 znaků v Redis, 1024 v úložištích nad Postgres), se odmítne (422).
- **`ApprovalSummaryRenderer` (volitelné):** služba může dodat CDI bean s `suspend fun render(action, resourceId, arguments): String?`. Interceptor mu předá tytéž obchodní argumenty, které pokrývá otisk požadavku, a jeho výstup (zploštěný a se stejným limitem) nahradí obecné shrnutí. Volá se při každém navázání požadavku (i při opakování s `X-Approval-Id`), uloží se ale jen při vytvoření schválení — schvalovatel tedy čte shrnutí toho, co bylo navázáno, nikdy znovu odvozené. `null` ponechá obecné shrnutí pro akce, které renderer nepokrývá.
- **Selhání:** výjimka z rendereru volání odmítne (503, `PolicyDecisionException`) — schválení se nevydá s chybějícím shrnutím ani s obecným výpisem argumentů, který renderer nahrazuje.
- **Shrnutí je informativní:** o shodě opakovaného požadavku rozhoduje pouze otisk, nikdy text shrnutí.
- **Osobní údaje:** shrnutí vidí operátoři, takže v něm smí být jen to, co schvalovatel potřebuje k rozpoznání cíle. Účty a IBAN maskujte (např. poslední 4 znaky), klíče nikdy nevypisujte (stačí krátký otisk SHA-256), žádná tajemství, hodnoty od volajícího ověřte podle očekávaného tvaru, jinak je nevypisujte. Příklad: `ScaApprovalSummaryRenderer` v sca-service.

## Service-account and interactive caller identity

`ServiceAccountIdentity` in libs-runtime checks a machine token's verified JWT subject, `azp` client id and matching Keycloak `preferred_username`. Service guards compare only the resulting client-bound service-account identity with their endpoint-specific allowlist. Staff-role shortcuts use `isHumanStaff`, which requires a verified user JWT from one of the realm's interactive-only clients and excludes service-account usernames. Neither role nor principal name alone establishes the caller.

## Český domácí účet na IBAN

`CzechDomesticIban.fromAccountNumber(accountNumber, bankCode)` v `openbank-libs-domain` (balíček `account`) převádí české číslo účtu (`[předčíslí-]základ`) a čtyřmístný kód banky na IBAN podle ISO 13616 (`CZkk` + kód banky + předčíslí doplněné nulami na 6 číslic + základ doplněný na 10 číslic, kontrolní číslice mod 97). Mezery se ignorují. Nečíselný vstup, předčíslí delší než 6 nebo základ delší než 10 číslic, prázdná část kolem pomlčky nebo více pomlček vrací `null`, nikdy výjimku. Funkce ověřuje jen tvar a kontrolní číslice, ne existenci účtu ani kód banky v číselníku ČNB. Používá ji customer-edge pro domácí platby.
