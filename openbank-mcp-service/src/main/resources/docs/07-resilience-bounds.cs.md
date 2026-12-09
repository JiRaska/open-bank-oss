# Meze odolnosti — openbank-mcp-service

Provozní reference k deklarativní konfiguraci odolnosti, kterou do
`application.yaml` zavedl plošný sweep flotily v 2026-10 (konvence billing #1682).
Níže uvedené hodnoty drží vynucené CI gaty `rest-client-timeouts` a
`datasource-pool-self-heal`; jejich uvolnění vyžaduje explicitní rozhodnutí vlastníka
v tomto souboru služby, nikoli tichou úpravu.

## Timeouty REST klientů

Neomezené čekání na volání upstreamu je samo o sobě vadou: jeden pomalý upstream
drží vlákna volajících, dokud se pool nevyčerpá, a selhání se projeví o několik
služeb dál od své příčiny.

| Klient | connect-timeout | read-timeout |
|---|---|---|
| `account-service` | 2000 | 5000 |
| `balance-service` | 2000 | 5000 |
| `consent-service` | 2000 | 5000 |
| `transaction-service` | 2000 | 5000 |

## Samoléčení reaktivního poolu datasource

Quarkus ve výchozím stavu nechává `idle-timeout` / `max-lifetime` / `max-size` vypnuté, takže
přechodný výpadek DB, který otráví spojení v poolu, zablokuje službu až do restartu podu
— přičemž všechny health proby jsou zelené (billing #1682: ~8 h nedostupnosti proti
zdravé DB). Tyto meze zajistí, že pool podezřelá spojení zahodí sám.

- `idle-timeout` vyřadí mrtvé nečinné spojení v rámci periody čističe.
- `max-lifetime` je pevný strop, jak dlouho může jakékoli zablokování přežít.
- `max-size` omezuje bouři opětovných připojení.

Nastavené hodnoty:

- `idle-timeout: 5M`
- `max-lifetime: 30M`
- `max-size: 20`



## Meze vstupu JSON-RPC

Každá hodnota dodaná volajícím na `POST /mcp` je omezena dříve, než je zrcadlena, auditována nebo
přeposlána (`McpInputBounds`, #16628):

- U+0000 kdekoli v dekódovaném těle (klíče nebo hodnoty, v libovolné hloubce) → HTTP 400, JSON-RPC
  `-32602`, ještě před dispatchem. Neaudituje se; loguje se bez payloadu.
- Názvy nástrojů, neznámé metody a neplatná id se zrcadlí nejvýše v délce 64 znaků, poté
  `...[truncated]`.
- `list_transactions.limit`: celé číslo v rozsahu `1..200`, při absenci výchozí `50`; cokoli jiného
  je `-32602`.
- Auditní `argument_keys`: nejvýše 32 klíčů, každý nejvýše 64 znaků.
- `accountRef` u těchto nástrojů musí odpovídat `^acr_[A-Za-z0-9_-]{43}$` a rozložit se v rámci vlastního rozsahu volajícího (#16678), jinak je volání `-32602`.
- `accountId` u `get_balance` / `list_transactions` / `get_statement` musí být kanonický IBAN (velká písmena, bez mezer; tvar a mod-97 z libs-domain)
  ještě před voláním consent-service; jinak `-32602`.
- Každé odmítnutí kvůli NUL inkrementuje `openbank.mcp.input_refused{reason="nul"}` (uzavřená množina tagů).

## Sdílené úložiště zákaznického kanálu

`mcp.customer.shared-store-timeout-ms` (250 ms) omezuje každý příkaz Valkey pro DPoP replay úložiště
zákaznického kanálu a rozpočty D5.3. Timeout, odmítnuté spojení nebo neočekávaná odpověď vede
na daném požadavku k **503** a požadavek nikdy nepřijme; úložiště se nikdy neobchází ve prospěch záložního řešení per pod. Klient
Valkey nemá kontrolu readiness (`quarkus.redis.health.enabled: false`), takže výpadek úložiště shodí
zákaznický kanál, aniž by staff cesta přestala být ready.

## Záznam aktivity připojení (#16650)

Každé zákaznické `tools/call` nabídne záznam o nástroji, schopnosti, výsledku, čase a připojení
nebo oprávnění komponentě `ConnectionActivityRecorder`. Nabídka neblokuje. Plná fronta záznam
zahodí (`mcp.customer.activity.queue-capacity`, výchozí kapacita 2000). Jedno pracovní vlákno
odesílá do delegation-service dávky po nejvýše 100 záznamech. Interval určuje
`mcp.customer.activity.flush-interval-ms` (výchozí 2000 ms) a platí běžné timeouty klienta.
Neúspěšná dávka se zahodí. Výsledek nástroje tím není dotčen.

Metrika `openbank_mcp_customer_connection_activity_total{result}` rozlišuje
`queued | dropped | accepted | failed`. Hodnota `accepted` znamená, že delegation-service přijala
dávku odpovědí 2xx. Metrika nemá štítky zákazníka, klienta, připojení ani klíče. Trvalý výskyt
`dropped` nebo `failed` znamená méně úplnou historii v aplikaci. Auditní stopa se nemění.

## Circuit breakery downstreamu (nález z chaos testů streamu I)

Každý downstream čtecí klient nese SmallRye `@CircuitBreaker` a `@Bulkhead` s hodnotami flotilového profilu `read` (ADR-0321): okno 10 volání, poměr selhání 50 %, 5 s otevřeno, 2 úspěchy k zavření, 50 souběžných. To pokrývá zákaznická čtení zůstatků a transakcí, resolve grantu v delegation, stav hostovaného návrhu platby, výpisy a potvrzení SEPA a domácích plateb.
- **Co jej spustí.** Počítají se pouze výpadky: 5xx (mapováno na `McpDownstreamFault`) nebo selhání transportu. 4xx je odpověď downstreamu a breaker nikdy neotevře.
- **Otevřený breaker.** Volání okamžitě selže s `CircuitBreakerOpenException`. Volající to již převádějí na odmítnutí UNAVAILABLE, nikdy na zamítnutí politikou.
- **Žádný retry a žádný FT timeout.** Nastavený read timeout zůstává beze změny a retry by čekání během výpadku znásobil. Místa volání proto deklarují `ResilienceProfiles.CUSTOM`.
- **Metriky.** SmallRye FT exportuje `ft_circuitbreaker_state_current{method,state}` a `ft_circuitbreaker_opened_total{method}`.
- **Zatím nepokryto.** Klient account-service dědí své operace z generovaného rozhraní, takže breaker dostane, jakmile přistane read-only `AccountReadApi` z #17983.

## Ověření chaos testy (#16617 vrstva 7)

`McpCustomerChaosIT` ověřuje tyto meze proti skutečným chybám vkládaným Toxiproxy mezi službu a jednotlivé
závislosti. Náhrada Keycloaku publikuje sadu klíčů realmů customers.

| Chyba | Očekávaná odpověď |
|---|---|
| Valkey nedostupný nebo pomalejší než timeout | 503 na každou zákaznickou metodu, bez challenge, v mezi timeoutu úložiště; po obnovení Valkey zotavení |
| Valkey nedostupný, hosted-OAuth client assertion | klient není autentizován |
| Keycloak nedostupný nebo visící, token podepsaný dosud neznámým klíčem | 401 na OIDC tenantu |
| Keycloak nedostupný, token podepsaný již uloženým klíčem | stále ověřen (použije se cache, podpis se stále kontroluje) |
| Keycloak po obnovení s rotovaným klíčem | chaos test umožní ověření rotovaného klíče do 45 s |
| balance-service pomalejší než read timeout | transportní chyba do 5 s, nikdy odmítnutí zákaznického tokenu |

Přerušení spojení Valkey uprostřed příkazu (Vert.x `CONNECTION_CLOSED`, což je `Throwable`, nikoli
`Exception`) vede jako každá jiná chyba úložiště na 503. Před zavedením chaos vrstvy unikla odpověď 500.
Požadavek byl i předtím odmítnut, ale s chybným statusem a tělo odhalovalo interní typ klienta.

## Vynucená obnova JWKS OIDC

`token.forced-jwk-refresh-interval` je 30 s u tenantů staff, customers a customers-hosted. Token podepsaný
klíčem, který resolver nemá v cache, může spustit vynucené načtení. Interval omezuje vynucené obnovy i po
selhání a zkracuje čekání na další pokus oproti výchozím 10 minutám. Nejde o pevný limit souběžných načtení
ani požadavků napříč replikami. JWKS požadavky mají 5s response-idle timeout, který omezuje dobu bez dat
po navázání spojení; nejde o limit celkové doby.

U klientů chráněných circuit breakerem platí timeouty pro volání, která breaker propustí. Otevřený breaker
selže okamžitě.
