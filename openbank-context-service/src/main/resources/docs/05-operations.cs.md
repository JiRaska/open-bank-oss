# Provoz

## Kontejnerový image

Kontejnerový image skládá `.github/workflows/Dockerfile.deploy`, které startuje `FROM openbank-golden-runtime:local`: Temurin 25 jlink s CDS na `gcr.io/distroless/cc-debian13`, uid 100 / gid 101, bez shellu, bez apt, `JAVA_HOME=/opt/java/openjdk`. HealthProbe je v `/opt/openbank/health`. Tento dokument popisuje recept v tomto worktree; nenasvědčuje nasazení této báze v clusteru (ADR-0410).

## Relaye commitmentů

`ContextAuditCommitmentRelay` a `ContextDisclosureCommitmentRelay` publikují auditní a disclosure
commitmenty z transakčních outboxů do Kafky. Každý se spouští každých 5 sekund a po startu má
zpoždění 10 sekund. Bez zpoždění první tik vytvoří relay dřív, než SmallRye Reactive Messaging
připojí odchozí kanál, a plánovač při každém startu podu zaloguje jednou za relay
`SRMSG00019: Unable to connect an emitter with the channel ...`.

Řádek, který se nepodaří odeslat, se označí jako `FAILED`, započítá se do
`openbank_context_audit_outbox_publish_failures_total` (nebo disclosure obdoby) a po 30 sekundách se
zkusí znovu se stejným ID. Řádek, který zůstane 2 minuty ve stavu `DISPATCHING`, se převezme znovu.
`openbank_context_audit_outbox_pending` ukazuje řádky, které ještě nejsou `SENT`.

## Timeout příkazů v databázi

Aplikační role má v kontextové databázi výchozí `statement_timeout` 750 ms, nastavený Flyway
migrací `V14__application_role_statement_timeout.sql`. Request cesty ho v rámci transakce upravují
přes `set_config('statement_timeout', ...)` podle `openbank.context.query-timeout-ms`.

Timeout záměrně **není** parametr celého PostgreSQL clusteru. Ten by platil i pro superuživatele
`postgres`, kterého CloudNativePG používá pro zálohy. Na primáru `pg_backup_stop()` čeká na archivaci
WAL, takže ho timeout přerušil (`canceling statement due to statement timeout`, SQLSTATE 57014)
a každá base záloha z primáru selhala.

Rollback: `ALTER ROLE <aplikační role> IN DATABASE <db> RESET statement_timeout;`

## Produkční mTLS volání AML služby

Produkční REST klient AML používá pojmenovanou konfiguraci TLS `aml-authority` a listener AML služby na portu 8443, který vyžaduje klientský certifikát. Nasazení dodává klientský certifikát a svazek důvěryhodné privátní CA; vyžaduje se TLS 1.3. Pokud volání AML po nasazení selhává, zkontrolujte společně klientský certifikát a CA, produkční URL REST klienta a síťovou politiku k listeneru. Lokální vývoj a testy nadále používají HTTP fixture; úspěšný lokální HTTP test sám neprokazuje navázání TLS v nasazení.


## Souběžné projekce uzlů

Identitu uzlu určuje přirozený klíč `(bank_scope, projection_generation, node_key)`.
Konzumenti projekcí pro každý pokus o vložení vytvářejí nové interní ID řádku přes `Ids.newId()`.
Různé kanály tak mohou současně promítnout stejný uzel, aniž by kolidovaly na deterministickém
primárním klíči před zpracováním konfliktu přirozeného klíče.

Upsert zachovává ID existujícího řádku. Podmínky vlastnictví zdroje a jeho verze nadále určují,
který důkaz smí nahradit zástupný uzel nebo aktualizovat jeho obsah; opakované zpracování
nevytváří další uzel. Stabilní ID hran a událostí se nemění. ID řádku slouží pouze pro interní
uložení a není veřejným klíčem uzlu grafu.

## Sdílené závislosti sestavení

Soubor `build.gradle.kts` této služby neuvádí závislosti, které sdílí každá Quarkus služba: Quarkus BOM, quarkus-kotlin, RESTEasy Reactive s Jacksonem, SmallRye Health a OpenAPI, OIDC, registr Micrometer Prometheus a config-yaml a testovací knihovny quarkus-junit5, AssertJ a REST Assured. Deklaruje je konvenční plugin `openbank.quarkus-service` v `build-logic`. Výsledná classpath je beze změny. `build.gradle.kts` uvádí jen to, co služba přidává navíc.

## Pozdržené tuzemské platby (ADR-0374)

Projekce tuzemských plateb přijímá stav `HELD`: platbu, kterou přijetí platby zastavilo dřív, než bylo cokoli odesláno. Promítá se jako fáze platby stejně jako `RECEIVED` a `VALIDATED`, nikdy jako důkaz z platební cesty. Slovník stavů této projekce je uzavřený a událost mimo něj se odmítne a skončí v dead-letter frontě, takže nový stav platební cesty sem musí být doplněn dřív, než jej cesta začne posílat. Žádost o případ `PAYMENT_HELD` na stejném topicu není událostí životního cyklu a ignoruje se.

## Obnova klientského certifikátu (odchozí mTLS)

Každá pojmenovaná konfigurace `quarkus.tls.<name>`, kterou se služba prokazuje vůči
naslouchání 8443 jiné služby, nastavuje `reload-period: 1h`. cert-manager klientský certifikát
obnoví před expirací; bez této volby by proces dál předkládal ten starý, dokud by ho protistrana
neodmítla, zatímco všechny signály expirace měřily obnovený Secret a hlásily zelenou. Po obnově
se nový certifikát použije do hodiny, bez restartu. Gate `tls-certificate-reload` hlídá, aby
žádná taková konfigurace nevypadla.
