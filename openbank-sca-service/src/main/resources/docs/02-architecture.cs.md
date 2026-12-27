# Architektura

`openbank-sca-service` dodržuje hexagonální architekturu (ports & adapters) předepsanou [ADR 0002](../../../../docs/adr/0002-hexagonal-architecture.md). Doménová vrstva nemá **žádné** frameworkové importy.

## C4 — pohled na kontejner

```
        ┌──────────────────────────────────────────────────────────┐
        │                   openbank-sca-service                    │
        │                                                           │
  REST  │  ┌────────────┐   ┌────────────────┐   ┌──────────────┐  │
 ──────►│  │ ScaResource│──►│  ScaService    │──►│ doménový model│ │
 (8110) │  │ (adaptér)  │   │ (aplikace)     │   │ ScaChallenge │  │
        │  └────────────┘   └──────┬─────────┘   │ EnrolledDevice│ │
        │                          │              └──────────────┘  │
        │        ┌─────────────────┼───────────────────┐           │
        │        ▼                 ▼                   ▼           │
        │  ┌───────────┐   ┌──────────────┐   ┌────────────────┐  │
        │  │ Postgres  │   │ Redis        │   │ sca_outbox →   │  │
        │  │ (Panache  │   │ OTP /        │   │ ScaOutbox      │  │
        │  │ repos)    │   │ idempotence /│   │ Dispatcher →   │  │
        │  │           │   │ rozhodnutí   │   │ Kafka          │  │
        │  └───────────┘   └──────────────┘   └────────────────┘  │
        └──────────────────────────────────────────────────────────┘
```

## Hexagonální vrstvy

### Doména (`com.openbank.sca.domain.model`)
Čistý Kotlin, bez frameworku. Drží invarianty:
- `ScaChallenge` — pomocníci stavového automatu `isExpired()`, `canAttempt()`, `complete()`, `fail(reason)`, `deny()`. `deny` (zákazník na zařízení odmítl) znamená `FAILED` ihned. `fail` přepne na `FAILED` (a zapíše `failedAt`/`failureReason`) až když `attemptCount + 1 >= maxAttempts` (výchozí 3); dřívější selhání zůstávají `PENDING`.
- `EnrolledDevice`, `DeviceApprovalDecision`, `SignatureAlgorithm` (ES256 / ED25519), `DeviceDecisionType` (APPROVED / DENIED).
- `ScaChallenge.dynamicLinkingPayload(decision)` — přesné bajty, které zařízení musí podepsat (RTS čl. 5 dynamické provázání): `id | decision | amount | currency | creditorIban | reference`. Prázdná pole provázání kolabují na prázdné segmenty, aby výzvy typu login/souhlas měly stabilní formát.

### Aplikace (`com.openbank.sca.application`)
- **Vstupní porty** (`port.in`): `InitiateScaUseCase`, `VerifyScaUseCase`, `GetScaUseCase`, `EnrollDeviceUseCase`, `RecordDeviceDecisionUseCase`, `ListDevicesUseCase` se svými command/query záznamy.
- **Výstupní porty** (`port.out`): `ScaChallengeRepository`, `OtpGenerator`, `OtpStore`, `ScaIdempotencyStore`, `NotificationSender`, `EnrolledDeviceRepository`, `ScaDecisionStore`, `DeviceAssertionVerifier`, `ScaOutboxRepository` (rozšiřuje `OutboxRepository` z libs; publisher je `OutboxEventPublisher` z libs).
- **`ScaService`** implementuje všechny vstupní porty. Klíčová logika:
  - `initiate` — zvolí metodu (výchozí `PUSH_NOTIFICATION`), TTL 300 s, uloží výzvu, uloží idempotenční klíč odvozený z příkazu, pak buď vygeneruje+uloží OTP (SMS/TOTP), nebo odešle push (PUSH/BIOMETRIC).
  - `verify` — OTP metody kontrolují Redis OTP store; **decoupled metody konzultují zaznamenané rozhodnutí zařízení a nikdy neschválí automaticky** (ADR-0021). Žádné rozhodnutí ⇒ výzva zůstává `PENDING`, pokus se nespotřebuje.
  - `recordDecision` — rychle selže pokud je expirovaná / není PENDING / rozhodnutí už existuje (write-once), zkontroluje vlastnictví zařízení vůči party výzvy, ověří podpis nad `dynamicLinkingPayload`, pak uloží rozhodnutí s TTL omezeným expirací výzvy.

### Adaptéry (`com.openbank.sca.infrastructure`)
- **REST**: `ScaResource` (`@Path("/api/v1/sca")`) — coroutine handlery, `@Authorize` na mutujících endpointech, vynucení vlastnictví per-party přes `SecurityIdentity` a sada `ExceptionMapper`ů překládajících doménové výjimky na model `ApiError`.
- **Persistence**: Panache reactive repozitáře (`ScaChallengeRepositoryImpl`, `EnrolledDeviceRepositoryImpl`, `ScaOutboxRepositoryImpl`) + entity.
- **Redis adaptéry** (`ScaAdapters`): `SecureOtpGenerator`, `RedisOtpStore`, `RedisScaIdempotencyStore`, `LoggingNotificationSender`. Decoupled rozhodnutí a audit se ukládají společně v `PostgresScaDecisionStore`; podpis ověřuje `JcaDeviceAssertionVerifier`. Redis nadále uchovává OTP a idempotentní požadavky.
- **Messaging/outbox**: `ScaOutboxDispatcher` + `KafkaScaOutboxEventPublisher`.
- **authz**: `AuthzProducer` (zapojení OPA klienta, ADR-0034).

## Tok outbox → Kafka

```
zápis zařízení ──► EnrolledDeviceRepository.saveWithOutbox(device, DEVICE_ENROLLED)
                     └─ JEDNA Panache.withTransaction: řádek zařízení a jeho outbox řádek
                        commitnou společně, nebo vůbec (#8679; oba řádky sdílejí jeden `xmin`,
                        ověřeno v ScaEnrollOutboxAtomicityIT)

   každých 5s (odloženo 5s, SKIP pokud běží):
   ScaOutboxDispatcher.dispatchScheduledBatch()
        └─ listProcessable(25)
             └─ publishWithResilience(payload)   ──► Kafka topic
                  @Bulkhead(1) @CircuitBreaker @Retry(2) @Timeout(3s)
             └─ markSent(eventId) | markFailed(eventId, error)
```

Zápis do outboxu pro `DEVICE_ENROLLED` je záměrně **oddělená transakce** od uložení zařízení: pokud selže, zařízení stále existuje a read-model (onboarding cockpit, ADR-0068) se jen pozastaví — přijatelné pro projekci, nikdy ne tiché obejití bezpečnosti.

## Klíčové porty a průřezové aspekty

- **Idempotence** — dvě vrstvy: REST vrstva cachuje odpověď na initiate v `IdempotencyStore` (libs) pod klíčem `sca:initiate:{partyId}:{key}` (300 s); use case navíc odvodí idempotenční klíč z celého příkazu, takže identické re-inicializace vrací stejnou výzvu.
- **Fail-closed verifikátor** — implementace `DeviceAssertionVerifier` musí při jakémkoli vadném klíči/podpisu vrátit `false`, nikdy neprojít výjimkou do úspěšné cesty.
- **Odolnost** — publikace outboxu je obalena MicroProfile Fault Tolerance (bulkhead, circuit breaker, retry, timeout).
- **Pozorovatelnost** — Micrometer/Prometheus metriky, OpenTelemetry trasy (OTLP), strukturované JSON logy s `traceId`/`spanId`.

## Omezení spotřebitelé (ADR-0335 D1)

Rezervace se odvozuje z OVĚŘENÉ identity servisního účtu
(`ServiceAccountIdentity.verifiedPrincipalName`: `azp` svázané s `preferred_username`), nikdy ze
zobrazovaného jména, a pravidlo OPA `service-sca-scoped-consumer` vyžaduje `service_account == true`
a svázané `client_id` — osoba nebo volající bez příznaku, pojmenovaný jako omezený spotřebitel,
nedostane nic.

Každé spotřebování odvodí z principálu `ConsumerScope`. `service-account-openbank-pension` je
`Reserved(PENSION)`: smí spotřebovat jen výzvu `APPROVAL`, jejíž zařízením podepsané
`approvalRequestId` začíná `pension-`. Každý jiný principál je `General` a smí spotřebovat cokoli
kromě tohoto jmenného prostoru. Odmítnutý pokus vrátí 403 ještě před compare-and-consume, takže výzvu
nespálí. Rozsah deklaruje `rules.yaml: scoped_sca_consumers` a `ConsumerScopesRulesParityTest` drží
kód v souladu. Flyway V17 rozšiřuje sloupec approval id.

## Souhlasy a platby třetích stran (#15016)

`service-account-openbank-psd2` je `Reserved(PSD2)`. Zakládá a spotřebovává výzvy svého jmenného
prostoru a na žádnou jinou nedosáhne: `psd2-consent:<id>` je `CONSENT_GRANT`, jehož `reference` id
opakuje, takže ho podpis zařízení kryje; `psd2-payment:<id>` je `APPROVAL` s částkou. Nesoulad id
a účelu služba odmítne 403 už při založení a nikdo jiný výzvu `psd2-` nezaloží ani nespotřebuje.

## Připojení MCP klienta (ADR-0385 D3)

`MCP_CLIENT_CONNECT` je schválení v aplikaci, kterým zákazník připojí MCP klienta. Je vázané na
jeden autorizační požadavek PAR.

- **Vlastnictví jmenného prostoru.** `ReservedNamespace.MCP_CONNECT` vlastní tento účel celý:
  každá výzva tohoto účelu patří do jmenného prostoru bez ohledu na podepsané id. `General` i
  pension jsou odmítnuti (403) a odmítnutí výzvu nespálí. Prefix `mcp-connect:` je při inicializaci
  odmítnut u všech ostatních účelů, takže žádný stávající účel do jmenného prostoru nevstoupí.
- **Vazba.** Inicializace vyžaduje `approvalRequestId` = `mcp-connect:<id požadavku PAR>` a
  `payloadSha256` nad kanonickým kontextem připojení (client_id, hostitel přesměrování, URL zdroje,
  scopes, hash request_uri, expirace) a odmítá platební, dokumentová i karetní pole (400). Obě pole
  jsou součástí idempotenčního klíče, takže dvě souběžná připojení dostanou dvě výzvy.
- **Podepsaný tvar.** Zařízení podepisuje
  `challengeId|decision|MCP_CLIENT_CONNECT|approvalRequestId|payloadSha256`, tedy tvar `APPROVAL`
  s vlastním segmentem účelu výzvy. Spotřebování znovu porovná obě pole i stranu před jednorázovým
  compare-and-set.
- **Minimální stáří zařízení 72 h.** Zařízení zapsané před méně než 72 h nemůže připojení schválit
  (403 při rozhodnutí, nic se nezaznamená). Zamítnutí je přijato. Polovina pravidla pro passkey patří
  do autentikátoru v Keycloaku, ne sem.
- **Jediný spotřebitel: autorizační server.** `service-account-openbank-keycloak-mcp` (autentikátor
  zadrženého kódu v Keycloaku, realm openbank, jen ROLE_API) drží `MCP_CONNECT`; OPA mu povoluje jen
  `scaChallenge.initiate` a `scaChallenge.consume`. Inicializaci `MCP_CLIENT_CONNECT` od JAKÉHOKOLI
  jiného volajícího (obecný iniciátor jako edge, nebo pension) služba odmítne 403
  `ScaInitiateScopeViolationException` a tento spotřebitel nesmí iniciovat nic jiného než
  `MCP_CLIENT_CONNECT` v `mcp-connect:`. Chyby tvaru jsou stále nejprve 400.
- **Čekání má vlastní odpověď.** Consume výzvy, o které zařízení ještě nerozhodlo, vrací 400 s
  `code = SCA_CHALLENGE_PENDING`; zamítnutá, neúspěšná nebo zrušená výzva vrací dál
  `VALIDATION_ERROR`. Autentikátor na první čeká a při čemkoli jiném relaci ukončí.
- **Kanonický kontext.** `McpConnectContext` určuje bajty, nad kterými se počítá `payloadSha256`;
  je bajt po bajtu vázán na fixture, kterou čtou i testy rozšíření Keycloaku.
### Push k připojení asistenta

Výzva k připojení MCP odesílá bezpečnostní push `MCP_CONNECT_APPROVAL`.
U kanonické žádosti V2 odkaz identifikuje konkrétní žádost. Push neobsahuje
předávací token ani podepisovaný kontext. Aplikace načte kontext přes
autentizovanou trasu vlastníka. Kompatibilní službu Notification nasaďte dříve
než odesílatele v SCA.

## Odebrání zařízení zákazníkem (step-up)

Zákazník se k sca-service dostane jen přes customer-edge, který volá pod vlastní strojovou identitou.
Ta o zákazníkovi nic nedokazuje, proto odebrání z edge nese v hlavičce `X-SCA-Challenge-Id` výzvu
`DEVICE_REVOCATION`, kterou zákazník schválil.

- **Kdo.** Volajícího služba určí z ověřených claimů tokenu. Zaměstnanec (ověřená osoba s rolí
  operátora nebo admina) odebírá jako dosud; hlavičku služba ignoruje, neověřuje ji ani nespotřebuje.
  Ověřená identita customer-edge musí výzvu předložit. Všichni ostatní, včetně zákaznických tokenů
  a jiných služeb, dostanou 403 přímo od služby, i když je vynucování politiky vypnuté.
- **Důkaz oprávnění.** Party je v cestě. Výzva musí být založená pro tuto party, schválená jejím
  vlastním credentialem a svázaná s tímto zařízením. Zařízení podepisuje
  `challengeId|decision|DEVICE_REVOCATION|deviceId`, takže schválení pro jedno zařízení neodebere
  jiné. Inicializace vyžaduje `dynamicLinkingData.deviceId` a nic dalšího; žádný jiný účel ho nepřijme.
- **Jedna transakce.** Odebrání zamkne credentialy party v pořadí podle id, potom výzvu, znovu ji
  ověří, spotřebuje a credential odebere. Když kterákoli část selže, nic se neodebere ani
  nespotřebuje. Odebírané zařízení může své odebrání samo podepsat.
- **Minimální stáří zařízení 72 h.** Platí stejné pravidlo jako pro `MCP_CLIENT_CONNECT`: zařízení
  zapsané před méně než 72 h nemůže odebrání schválit.
- **Bez schvalovatele z řad zaměstnanců.** Politika vyjímá ověřený edge z four-eyes, a to jen pro
  tuto akci.
- **Auditní stopa.** `DEVICE_REVOKED`, zapsaná spolu s odebráním, uvádí výzvu a schvalující credential
  (u zaměstnance null). audit-service odebírá její topic
  `openbank.sca.events`, ale že `DEVICE_REVOKED` skutečně uloží, žádný test neověřuje: test odběru
  tam používá jen `SCA_DEVICE_DECIDED`.
- **Žádný jiný spotřebitel.** `POST /challenges/{id}/consume` tento účel odmítne (403).

Trasa v edge ani obrazovka v aplikaci zatím neexistují. Až vzniknou, musí edge brát party z ověřeného
tokenu volajícího, nikdy z požadavku.
