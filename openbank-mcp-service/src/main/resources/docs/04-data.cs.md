# Data

## Úložiště dat

- **Engine:** PostgreSQL (reaktivní `pg-client` za běhu, JDBC pro Flyway).
- **Databáze:** `openbank_mcp`.
- **Generování:** `quarkus.hibernate-orm.schema-management.strategy: none` — schéma vlastní Flyway, nikdy ne Hibernate DDL. `flyway.migrate-at-start: true`, takže nasazený pod při startu aplikuje čekající migrace.
- **Klasifikace:** `confidential` (`governance.yaml`). **Retence auditní stopy relací zaměstnanců:** 13 měsíců.

## Relace `agent_session`

ADR-0224 D2: relace zaměstnance jednajícího jménem (on-behalf-of), vydaná po step-up autentizaci, která omezuje role operátora stropem a váže je na účel a expiraci. Odvolání musí být okamžité, proto resolver ověřuje relaci **živě při každém OBO volání** a nespoléhá na dobu platnosti tokenu.

| Sloupec | Typ | Poznámky |
|---|---|---|
| `id` | `UUID` PK | **přiděluje aplikace**, negeneruje se — viz poznámka k zápisové cestě níže |
| `subject` | `VARCHAR(255)` NOT NULL | principal zaměstnance, za kterého relace jedná |
| `role_ceiling` | `TEXT` NOT NULL | horní mez rolí, které relace smí uplatnit |
| `client_id` | `VARCHAR(255)` NOT NULL | OAuth klient, kterému byla relace vydána |
| `jti` | `VARCHAR(255)` | JWT ID vyměněného tokenu (V2) |
| `purpose` | `VARCHAR(500)` | volný text zadaný operátorem |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |
| `expires_at` | `TIMESTAMPTZ` NOT NULL | |
| `revoked_at` | `TIMESTAMPTZ` | NULL znamená aktivní |

## Indexy relací

| Index | Tvar |
|---|---|
| `idx_agent_session_subject` | `(subject) WHERE revoked_at IS NULL` — částečný, odpovídá čtení „aktivní relace tohoto operátora“ |
| `idx_agent_session_jti` | `UNIQUE (jti) WHERE jti IS NOT NULL` — jedna relace na vyměněný token; řádky starší než toto navázání nejsou nuceny kolidovat na NULL |

## Flyway migrace relací

| Verze | Soubor | Účel | Rollback |
|---|---|---|---|
| V1 | `V1__agent_sessions.sql` | `agent_session` + `idx_agent_session_subject` | `DROP TABLE agent_session;` (index zahodí spolu s tabulkou) |
| V2 | `V2__agent_session_jti.sql` | přidává `jti` + `idx_agent_session_jti` | `ALTER TABLE agent_session DROP COLUMN jti;` — PostgreSQL zahodí závislý index spolu se sloupcem, takže explicitní `DROP INDEX` předem je nadbytečný |

Oba rollbacky se liší dopadem a vyplatí se přesně vědět, který je který. **V1 zahodí všechny relace** — to je přijatelné, nikoli alarmující: relace je krátkodobé autorizační oprávnění, takže její ztráta stojí operátora novou autentizaci, nikoli data. **V2 zahodí pouze navázání na token**; relace přežijí, ale každý řádek přijde o svůj `jti`, takže resolver už nedokáže přiřadit vyměněný token k jeho relaci a každou dotčenou relaci je nutné založit znovu. **Nikdy nepřepisujte již aplikovanou migraci** — Flyway počítá kontrolní součet celého souboru včetně komentářů, takže úprava se při dalším startu projeví jako `checksum mismatch` (pravidlo platné pro celý repozitář).

## Další schémata spravovaná Flyway

Migrace V3 až V8 obsluhují hostované OAuth, od transakcí a správy grantů po dynamickou
registraci klienta, schválený rozsah a absolutní platnost souhlasu. V9 vytváří
`mcp_audit_chain_head` pro hlavu auditního řetězce a `mcp_audit_outbox` pro auditní události.

## Zápisová cesta

`id` přiděluje aplikace, nikoli `@GeneratedValue`. Hibernate nedokáže rozlišit transientní entitu od odpojené, pokud je id již nastaveno, takže `persist()` naplánuje INSERT pro **každé** uložení a jakýkoli přechod životního cyklu (navázání, odvolání) selže při flush s `duplicate key value violates ... _pkey`. `AgentSessionRepository` proto na aktualizační cestě používá `merge` a v místě volání to výslovně uvádí.

Test, který repozitář mockuje, tuto chybu nevidí — flotila tuto vadu vydala více než jednou a zachytil ji pouze integrační test proti skutečné databázi.

## Osobní údaje v relacích

| Pole | Klasifikace | Zacházení |
|---|---|---|
| `subject` | identifikátor zaměstnance | provozní; identifikuje zaměstnance banky, nikoli klienta |
| `client_id` | id OAuth klienta | nejde o osobní údaj |
| `jti` | identifikátor tokenu | krátkodobý přihlašovací materiál — nikdy jej nelogujte |
| `purpose` | potenciálně citlivý volný text | zadává operátor; může jmenovat klienta nebo případ, proto s ním zacházejte jako s důvěrným |

Nejsou zde uloženy žádné identifikátory klientů, zůstatky ani platební údaje: tabulka popisuje, **kdo smí jednat**, nikdy ne, co čte. Data, ke kterým relace uděluje přístup, žijí ve službách, které MCP nástroje volají.

## Autorizační kontext posílaný do OPA

Katalog MCP nástrojů a auditní rozhodnutí předávají `ConsentContext.serviceAccount` sdílenému OPA principalovi jako `service_account`. Kontexty agentů mají výchozí hodnotu `true`. Token zaměstnance jednajícího jménem (on-behalf-of) je přijat pouze s pozitivním důkazem interaktivního klienta a lidského uživatelského jména v ověřeném JWT, a navíc se stávajícími kontrolami aktivní relace, audience a omezených rolí. Tyto přijaté lidské kontexty nastaví příznak na `false`; každý jiný OBO kandidát je odmítnut. Tento příznak je autorizační vstup, nikoli pole uložené v `agent_session`. Sdílená politika jej čte přes `principal_is_machine`, které selhává bezpečně (fail closed): osobu z principala udělá pouze explicitní `false`, takže relace agenta nikdy nesplní pravidlo napsané pro zaměstnance pouze na základě role.

## Sdílený stav zákaznického kanálu (Valkey)

Je-li zákaznický MCP kanál zapnutý a `mcp.customer.shared-store=valkey` (povinné při produkčním spuštění; jinak služba odmítne nastartovat, stejně jako bez `quarkus.redis.hosts`, hesla k Valkey nebo `mcp.customer.key-hmac-secret`), žijí v tomto Valkey dva druhy krátkodobých klíčů. Ani jeden není systémem záznamu; jejich ztráta pouze znovu otevře ochrany, které nesou, a proto kanál selhává bezpečně (503), kdykoli úložiště nemůže odpovědět.

| Klíč | Hodnota | TTL | Účel |
|---|---|---|---|
| `mcp:customer:dpop:<H(jkt)>:<H(jti)>` | `1` | okno DPoP proofu (`DpopPolicy.replayTtl`, výchozí 365 s) | jednorázové použití DPoP proofu napříč všemi replikami (`SET NX PX`) |
| `mcp:customer:dpop-epoch` | `<master_replid>\|<milisekundy>\|<verze klíče>` | bez expirace (`noeviction`) | nová epocha ochrany před opakováním po změně primárního uzlu nebo startu s prázdným úložištěm |
| `mcp:customer:dpop-hw` | čas posledního přijetí (ms) | bez expirace (`noeviction`) | dolní mez začátku příští epochy, omezená časem úložiště a nastavenou rezervou |
| `mcp:customer:rl:<bucket>:<H(...)>:m:<minute>` / `:d:<day>` | čítač | okno + 10 s | rozpočty ADR-0383 D5.3 na klíč proofu, na klienta, na (subjekt, klient) |

`H` je HMAC-SHA-256 s nasazovacím tajemstvím `mcp.customer.key-hmac-secret` (alespoň 32 bajtů) nad poli s délkovým prefixem. Žádný klíč nenese v čitelné podobě `sub` ze zákaznického realmu, otisk klíče proofu ani id klienta, a výpis klíčů nelze bez tohoto tajemství spojit zpět s klientem. Identifikátor důkazu `jti` se také ukládá ve formě HMAC. Tajemství rotujte po odstavení zákaznického kanálu, aby vedle sebe neběžely repliky s různými verzemi klíče. Nová verze zahájí novou epochu.

**Povinná konfigurace Valkey:** `maxmemory-policy noeviction`. Při jakékoli politice s vyřazováním (eviction) plný Valkey tiše maže živé replay záznamy, čímž bez jakékoli chyby znovu otevře jejich replay okno; s `noeviction` plné úložiště odmítá zápisy a kanál místo toho odpovídá 503. Varianta `memory` drží stejný stav per pod a je určena pouze pro testy a vývoj.

Kontrola souhlasu používá seznam účtů z odpovědi `consent-service` na `/validate`. Přístup ke konkrétnímu účtu povolí jen tehdy, když je účet v `grantedAccounts`. Chybějící nebo prázdný seznam nepovoluje přístup k žádnému účtu stejně jako v `consent-service`, kde souhlas bez výslovného seznamu nepokrývá žádný účet (#16877).

Pole `detail` u položky výpisu obsahuje volný text zadaný plátcem. Maskování osobních údajů je proto skryje celé stejně jako pole `description` (#16620). Jméno osoby nemá ve volném textu formát, podle kterého by šlo spolehlivě zamaskovat jeho část. Klient pro `account-service` používá rozhraní `AccountReadApi` generovaného klienta, které obsahuje jen operace pro čtení (#16600). Nedeklaruje tedy žádnou zapisovací operaci ze skupiny `Accounts` a výchozí seznam zděděných zápisů kontroly propose-only je prázdný.
