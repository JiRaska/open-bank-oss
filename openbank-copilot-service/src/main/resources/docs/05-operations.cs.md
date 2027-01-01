# Provoz

## Sestavení a spuštění

```bash
./gradlew :openbank-copilot-service:build
```

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

HTTP port **8131**. Služba je vypnutá feature flagem `copilot-assistant` / `copilot.enabled`.

## Logování proposal tokenů

Id proposal tokenu (`ProposalToken.id`, `{tokenId}` v
`POST /api/v1/copilot/actions/{tokenId}/confirm`) je jednorázové oprávnění, proto se nikdy nezapisuje
do logu v čitelné podobě. Úložiště tokenů (in-memory i Redis), endpoint pro potvrzení i jeho větev
zamítnutí politikou logují místo něj stabilní, nevratný odkaz:

```
token_ref=ptk_<prvních 12 hex znaků SHA-256(id tokenu)>
```

Stejný token dává vždy stejný `token_ref`, takže řádky úložiště, potvrzení a zamítnutí jednoho návrhu
lze stále spárovat. Pro dohledání řádků ke známému id tokenu spočtěte odkaz přes
`ProposalToken.logRef(id)` a hledejte ten. `ProposalTokenLogRefTest` shodí build, pokud produkční
formát logu znovu zavede surové pole `token=` / `tokenId=`.

Pozn.: v `src/main` dnes nic proposal token nevydává (#5900), takže se tyto řádky objevují jen v
testech, dokud nebude cesta potvrzení zapojena.

Provozní diagnostické logy návrhů a rozhodnutí politik obsahují výsledek a hashovanou referenci tokenu, nikdy identitu zákazníka, názvy nástrojů, důvody rozhodnutí ani deserializovaný obsah. Atribuované auditní události zůstávají samostatným záznamem: zachovávají identitu aktéra, zdroj i pole auditního payloadu potřebná k vysvětlení rozhodnutí. Zprávy výjimek a stack trace se v těchto diagnostických cestách nezapisují, protože mohou obsahovat data požadavku. Pro diagnostiku zůstávají HTTP status, TTL tokenu a vygenerované identifikátory akcí.

## Sdílené výchozí konfigurace

Soubor `application.yaml` této služby nedeklaruje bezpečnostní hlavičky HTTP odpovědí (`quarkus.http.header.*`) ani management rozhraní (`quarkus.management.*`: zapnuto, port 8085, host 0.0.0.0, kořenová cesta `/q`). Hodnoty pocházejí z výchozí konfigurace flotily v `openbank-libs-runtime/src/main/resources/application.yaml`, která je na classpath každé služby s nižší prioritou než vlastní soubor služby. Hodnoty jsou shodné s tím, co služba dříve deklarovala sama. Pro změnu jen v této službě nastavte hodnotu v jejím `application.yaml`; soubor služby má přednost.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

`CopilotErrorBodySpecConformanceIT` ověřuje, že chybové odpovědi 501, 403, 404 a 422 odpovídají schématu chybového těla v `openapi.yaml` (#14525). Autentizované případy používají `@TestSecurity`, proto modul nese `quarkus-test-security` jen jako testovací závislost; dodávaná služba se nemění.

## Označení odpovědi jako vygenerované AI (EU AI Act čl. 50 odst. 1)

Každá `ChatReply` z nestreamovaného `POST /api/v1/copilot/chat` (odpovědi, odmítnutí i záložní chybové odpovědi) nese
`aiGenerated: true` a krátký český text `disclosure` (API kontrakt 1.6.0, aditivní). Klient musí označení
zákazníkovi zobrazit. Zatím nehotovo: pravidlo v systémovém promptu, že se asistent na dotaz přizná k AI
(vyžaduje novou verzi promptu a živé přenahrání evalů), a zobrazení označení v mobilní aplikaci.

Stream (`POST /api/v1/copilot/chat/stream`): stejné označení se posílá jako hlavičky odpovědi při každém
výsledku, `X-AI-Generated: true` a `X-AI-Disclosure` (stejný český text, UTF-8 percent-kódovaný), ještě před
první událostí (API kontrakt 1.7.0, aditivní). Použity jsou hlavičky, protože stávající klienti streamu
zobrazují každý řádek `data:` jako text odpovědi, takže vložený prvek by viděl zákazník, kdežto nečtená
hlavička se ignoruje. Zatím nehotovo: lokalizace textu a čtení hlaviček v mobilní aplikaci.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.

## Validace vstupů návrhů (#16748)

`propose_payment` ověřuje IBAN příjemce přes `Iban.isValid` z libs-domain a měnu přes `CurrencyCode.isCanonical`. Chybějící měna znamená CZK; uvedená, ale neznámá nebo stažená měna je chyba a nikdy se nenahradí CZK. `propose_fx_conversion` používá stejnou kontrolu měny.

## Příchozí OIDC bez client-id

Příchozí blok `quarkus.oidc` neuvádí `client-id`. Client-id způsobí, že Quarkus introspekuje jako tento klient každý token, který nelze ověřit proti JWKS, a bez `credentials.secret` odpoví Keycloak `401 invalid_client`. Služba ověřuje podepsané JWT lokálně, identita klienta není potřeba (odchozí `oidc-client` je oddělený a beze změny). Kontrola: CI gate `oidc-inbound-introspection-secret`.

## Kontrakt čtení zůstatků

Nástroje pro zůstatky čtou `GET /customer/v1/balances/{accountId}`, který vrací `{"balances": [...]}`. Tvar hlídá
`pacts/openbank-copilot-service-openbank-customer-edge.json`. Tělo bez `balances` je chyba; zákazníkovi se nikdy
neohlásí jako účet bez zůstatků.
