# 03 — API & contracts

Sdílená doménová API jsou v `openbank-libs-domain`; adaptéry Quarkus a HTTP resource v `openbank-libs-runtime`. Kořenový `openbank-libs` je reexportuje kvůli kompatibilitě. Přesnou verzi v nasazené službě ukazují její `/q/openbank/docs` a `/q/openapi`.

Jak služby konzumují každý balíček libs. Příklady jsou zkrácené ale spustitelné.

## Plánované úlohy

Identitu `ScheduledJobKey(source, owner, name)` sdílejí všechny repliky. Plánovaný čas, skutečný začátek, konec a účetní datum evidujte zvlášť. Do `ScheduledJobAttempt.result` patří pouze souhrnné výsledky. I dokončená kontrola může najít rozdíly. Pokud máte jen signál úspěchu, ponechte neznámé časy jako `null` a seznam pokusů prázdný. Délku a překryvy počítejte ze skutečných intervalů.

## Původ zadavatele při schvalování čtyř očí

Čekající schválení rozlišuje ověřené agenty a konkrétní servisní účty od osob.
`HUMAN` a `CUSTOMER_PARTY` vyžadují ověřený token osoby; příznaky klientských přihlašovacích
údajů, chybějící nebo nečitelné údaje osoby a identity bez JWT se zaznamenají jako `UNKNOWN`.
Zobrazované jméno ani zákaznická role samy původ osoby neprokazují. Klasifikace mění pouze
záznam schválení; stávající typy principálů a vyhodnocení rolí v politikách zůstávají stejné.


## domain/money — Money + CurrencyCode

```kotlin
import com.openbank.libs.domain.money.Money
import com.openbank.libs.domain.money.CurrencyCode

val price = Money.of("199.99", "EUR")
val tax = price.multiply(0.21.toBigDecimal())
val total = price.add(tax)             // 241.99 EUR
val zero = Money.zero(CurrencyCode.EUR)
require(total.currency == price.currency)  // type-safe; cross-currency add throws
```

**Když použít:** všude, kde má kód operovat s monetary amount. Nikdy nepoužívej `BigDecimal amount + String currencyCode` páry — `Money` zabrání tomu, abys sečetl 100 EUR + 100 CZK.

### Vstupní hranice — `Money.parseInbound`

`Money` z požadavku stav na okraji API, **dřív** než se rezervuje idempotency key nebo se cokoli zapíše:

```kotlin
val amount = Money.parseInbound(req.amount, req.currency, requirePositive = true)
```

Měnu ořízne a převede na velká písmena a při chybě vyhodí `InvalidMoneyException` (pořád `IllegalArgumentException`).
`InvalidMoneyExceptionMapper` z libs-runtime z ní udělá 400 RFC 9457 `ProblemDetail`, jehož `violations[]` jmenuje
pole a nikdy neopakuje zaslanou hodnotu:

| Důvod | Kód |
|---|---|
| víc desetinných míst, než měna dovoluje (`1.005 EUR`) | `AMOUNT_SCALE_EXCEEDED` |
| není kód ISO 4217 s dílčí jednotkou (`XYZ`, `XAU`, prázdná hodnota) | `CURRENCY_UNSUPPORTED` |
| víc než 19 celých číslic / přesnost nad 18 | `VALIDATION_ERROR` |
| nula nebo záporná částka, je-li `requirePositive = true` | `AMOUNT_NOT_POSITIVE` |

`requirePositive` je ve výchozím stavu `false`, takže dosavadní volání se chovají stejně; částky plateb, kreditů,
debetů a blokací mají předávat `true`.

## domain/account — Iban

```kotlin
import com.openbank.libs.domain.account.Iban

val iban = Iban.of("CZ65 0800 0000 1920 0014 5399")
iban.value          // "CZ6508000000192000145399" (no spaces)
iban.formatted()    // "CZ65 0800 0000 1920 0014 5399"
iban.countryCode    // "CZ"
iban.bankCode       // "0800"
Iban.isValid("nonsense")  // false (no throw)
```

`Iban.isValid` ověřuje podle ISO 13616: země z registru SWIFT, přesná délka pro danou zemi,
kontrolní číslice 02..98, BBAN jen `[A-Z0-9]` a mod-97 == 1. Na chybný vstup vrací `false`,
nikdy nevyhodí výjimku.

## identity — RodneCislo

`RodneCislo.parse` vrací `Parsed` (kanonický tvar, datum narození, pohlaví) nebo `Invalid`.
Odmítá čísla, která nikdy nebyla vydána: 9místný tvar po roce 1953, výjimku „zbytek 10 → 0“
po roce 1985 a měsíc +20/+70 před rokem 2004. Zdroje: zákon č. 133/2000 Sb. § 13 pro 9/10místný tvar a přičtení měsíce od 2004; praxe MV ČR pro výjimku se zbytkem 10.

`parse(raw)` kontroluje jen strukturu: neodmítá datum narození v budoucnosti. Kdo přijímá osobu,
volá `parse(raw, clock)` (a `isValid(raw, clock)`) s vlastními hodinami `Clock`: „dnešek“ si libs počítá
v `Europe/Prague`, protože rodné číslo je české občanské datum, a pro pozdější datum narození vrací
`Invalid("birthdate is in the future")`.

`parse(raw)` kontroluje jen strukturu: neodmítá datum narození v budoucnosti. Kdo přijímá osobu,
volá `parse(raw, clock)` (a `isValid(raw, clock)`) s vlastními hodinami `Clock`: „dnešek“ si libs počítá
v `Europe/Prague`, protože rodné číslo je české občanské datum, a pro pozdější datum narození vrací
`Invalid("birthdate is in the future")`.

## domain/identifiers — typesafe IDs

```kotlin
import com.openbank.libs.domain.identifiers.AccountId
import com.openbank.libs.domain.identifiers.TransactionId

@Path("/api/v1/accounts/{id}")
class AccountResource(private val service: AccountService) {
    @GET
    suspend fun get(@PathParam("id") id: AccountId): Account = service.find(id)
    // AccountId.parse(String) volá Jackson via @JsonCreator
}

// Compile-time safety:
fun debit(account: AccountId, tx: TransactionId) { ... }
// debit(txId, accountId)  // compile error — wrong types
```

JPA persistence pro entity columns (přes `IdConverters.kt`):

```kotlin
@Entity
class AccountEntity {
    @Id
    @Convert(converter = AccountIdConverter::class)
    @Column(name = "id", nullable = false)
    lateinit var id: AccountId
}
```

## audit — AuditEvent + AuditEventPublisher

```kotlin
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.audit.AuditResult

@ApplicationScoped
class AccountService(private val auditPublisher: AuditEventPublisher) {
    suspend fun closeAccount(id: AccountId, actor: SecurityContext) {
        // ... business logic ...

        auditPublisher.publish(AuditEvent(
            actorId = actor.currentUserId?.toString() ?: "anonymous",
            actorType = actor.actorType,
            operation = "account.close",
            resourceType = "account",
            resourceId = id.toString(),
            result = AuditResult.SUCCESS,
            traceId = MDC.get("correlationId") as? String,
            payload = mapOf("reason" to "customer-request"),
        ))
    }
}
```

V dev mode libs poskytne `LoggingAuditEventPublisher` (no-Kafka fallback). V prod služba override:

```kotlin
@ApplicationScoped
@Alternative
@Priority(100)
class KafkaAuditEventPublisher(
    @Channel("audit-events-out") private val emitter: Emitter<Record<String, String>>,
    private val objectMapper: ObjectMapper,
) : AuditEventPublisher {
    override suspend fun publish(event: AuditEvent) {
        emitter.send(Record.of(event.eventId.toString(), objectMapper.writeValueAsString(event)))
    }
}
```

## idempotency — IdempotencyStore

```kotlin
import com.openbank.libs.idempotency.IdempotencyStore

@Path("/api/v1/accounts")
class AccountResource(private val idempotency: IdempotencyStore, private val service: AccountService) {
    @POST
    suspend fun open(req: OpenAccountRequest, @HeaderParam("Idempotency-Key") key: String): Account {
        idempotency.get(key)?.let { cached ->
            return objectMapper.readValue(cached.responseBody, Account::class.java)
        }
        val account = service.open(req)
        idempotency.save(key, 201, objectMapper.writeValueAsString(account), ttlSeconds = 86400)
        return account
    }
}
```

Per-service producer wires `RedisIdempotencyStore` (viz [02-architecture, princip 4](./02-architecture.md)):

```kotlin
@ApplicationScoped
class IdempotencyConfig {
    @Produces @ApplicationScoped
    fun idempotencyStore(redis: ReactiveRedisDataSource): IdempotencyStore =
        RedisIdempotencyStore(redis)
}
```

## persistence/outbox — sdílený outbox

```kotlin
import com.openbank.libs.persistence.outbox.AbstractOutboxEntity
import com.openbank.libs.persistence.outbox.OutboxDispatch
import com.openbank.libs.persistence.outbox.OutboxRepository

// 1. Service-specific entity (rozšíří abstract base):
@Entity
@Table(name = "account_outbox")
class AccountOutboxEntity : AbstractOutboxEntity()

// 2. Service-specific repository (PanacheRepository<E>):
@ApplicationScoped
class AccountOutboxRepositoryImpl : OutboxRepository, PanacheRepository<AccountOutboxEntity> {
    override suspend fun listProcessable(limit: Int): List<OutboxEntry> = ...
    override suspend fun markSent(eventId: UUID, sentAt: Instant) { ... }
    override suspend fun markFailed(eventId: UUID, error: String, failedAt: Instant) { ... }
}

// 3. Service-specific dispatcher (zachovává @Scheduled + @CircuitBreaker):
@ApplicationScoped
class AccountOutboxDispatcher(
    private val repo: AccountOutboxRepositoryImpl,
    private val publisher: AccountOutboxEventPublisher,
) {
    @Scheduled(every = "5s", delayed = "5s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    suspend fun dispatchBatch() {
        OutboxDispatch.dispatchOnce(repo) { payload ->
            publisher.publish(payload)
        }
    }
}
```

**Proč služba pořád vlastní entity + repo + dispatcher:** Quarkus `@Scheduled` + Fault Tolerance annotations vyžadují CDI proxy per-service. Common dispatch *loop* je sdílený (`OutboxDispatch.dispatchOnce`), ne celý dispatcher.

## security — PiiMask

```kotlin
import com.openbank.libs.security.PiiMask
import com.openbank.libs.security.MaskStrategy

PiiMask.email("john.doe@example.com")         // "j******e@example.com"
PiiMask.iban("CZ6508000000192000145399")      // "CZ65****************5399"
PiiMask.pan("4532015112830366")               // "4532********0366"  (PCI-DSS)
PiiMask.phone("+420123456789")                // "+420*****6789"
PiiMask.name("Jiří Raška")                    // "J. R."
PiiMask.nationalId("8501010987")              // "850101****"
PiiMask.apply(MaskStrategy.EMAIL, anyEmail)   // dispatcher na strategy
```

Annotation pro DTO fields (used by admin-ui proxy + audit-event sanitizer):

```kotlin
// Masking is applied explicitly where the value is rendered or logged.
// There is no masking annotation and no serialization filter that would honour
// one — a field merely marked would serialise in full (#4011).
data class CustomerDto(
    val name: String,
    val email: String,
    val iban: String,
)

fun CustomerDto.masked() = copy(
    email = PiiMask.email(email),
    iban = PiiMask.iban(iban),
)
```

## security — Roles + SecurityContext

```kotlin
import com.openbank.libs.security.Roles
import com.openbank.libs.security.currentUserId
import com.openbank.libs.security.actorType
import com.openbank.libs.security.requireAnyRole

@Path("/api/v1/disputes")
class DisputeResource(@Context private val sc: SecurityContext) {
    @POST
    @RolesAllowed(Roles.OPERATOR, Roles.COMPLIANCE)
    fun open(req: OpenDisputeRequest): Dispute {
        // explicit secondary check beyond @RolesAllowed:
        sc.requireAnyRole(Roles.COMPLIANCE)  // throw SecurityException pokud chybí

        return service.open(
            req,
            actorId = sc.currentUserId ?: error("unauthenticated"),
            actorType = sc.actorType,  // "ROLE_COMPLIANCE", "ROLE_OPERATOR", ...
        )
    }
}
```

## security — BearerTokenClientHeadersFactory

S2S volání na jiný OpenBank service:

```kotlin
import com.openbank.libs.security.BearerTokenClientHeadersFactory
import org.eclipse.microprofile.rest.client.annotation.RegisterClientHeaders
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient

@RegisterRestClient(configKey = "ledger-api")
@RegisterClientHeaders(BearerTokenClientHeadersFactory::class)
@Path("/api/v1/journals")
interface LedgerClient {
    @POST
    suspend fun postJournalEntry(entry: JournalEntry): Response
}
```

Factory automaticky doplní:
- `Authorization: Bearer <service-token>` (z `ServiceTokenProvider` CDI bean)
- `X-Correlation-ID`, `X-Request-ID` (z incoming request)

## web — automaticky aktivní

Žádný kód nepotřebuješ. Auto-discovery přes Jandex:

| Filter / Resource | Co dělá |
|---|---|
| `CorrelationIdFilter` | Per-request `X-Correlation-ID` v MDC, na odpovědi |
| `RateLimitFilter` | Při překročení `openbank.rate-limit.max-concurrent-requests` (default 200) vrátí 429 |
| `ApiVersionResponseFilter` | `X-API-Version`, `X-Service-Name`, `Deprecation` headers |
| `GET /api/v1/info` | Service name, version, **`stack`** (Kotlin/Quarkus/JDK/Gradle/libs) — používá admin UI Tech Inventory |
| `GET /api/v1/config` | Live snapshot rate-limit + circuit-breaker + retry + timeout config |

## api.error — useknutá multipart těla

Sdílený `GenericExceptionMapper` klasifikuje multipart tělo požadavku, které skončí před uzavírací
hranicí, jako chybu klienta: 400 `VALIDATION_ERROR`, ne 500. Parser RESTEasy Reactive to hlásí jako
obyčejnou `java.io.IOException` se zprávou "Connection terminated reading multipart data", proto ji
mapper rozpozná jen tehdy, když se shoduje ZÁROVEŇ přesná zpráva i rámec, který ji vyhodil (balíček
parseru `org.jboss.resteasy.reactive.server.core.multipart.`), kdekoli v prvních osmi článcích řetězu
příčin. Každá jiná `IOException`, včetně chyb dočasného souboru nebo disku v samotném parseru, zůstává
500. Dědí to každá služba s multipart uploadem; `PartyTruncatedMultipartIT` v party-service to ověřuje
přes skutečné HTTP.

## util — BuildInfo

```kotlin
import com.openbank.libs.util.BuildInfo

BuildInfo.kotlinVersion       // "2.4.10"
BuildInfo.quarkusVersion      // "3.40.1.1"
BuildInfo.quarkusLts          // true
BuildInfo.quarkusSupportUntil // "2027-09-30"
BuildInfo.gradleVersion       // "9.8.2"
BuildInfo.buildTime           // "unknown" (not stamped)
BuildInfo.gitCommit           // service commit from openbank-service-build.properties, else "unknown"
BuildInfo.libsVersion         // "0.1.0-SNAPSHOT"
BuildInfo.javaVersion         // "25.0.3+9-LTS"
BuildInfo.javaVendor          // "Eclipse Adoptium"
BuildInfo.osArch              // "aarch64"
BuildInfo.cpuCount            // 12
BuildInfo.maxHeapMib          // 3994

BuildInfo.toStack()  // returns LinkedHashMap suitable for JSON serialization
```

`openbank-build-info.properties` generuje `openbank-libs-domain` (vedle `BuildInfo`, který ho čte) z version catalogu. Dřív žil v umbrella JARu `openbank-libs`, který služby závislé přímo na domain/runtime nemají, a `/api/v1/info` proto hlásilo Quarkus/Gradle/libs jako `unknown`. Git commit ani čas buildu se do `libs-domain` nerazítkují (JAR zůstává mezi commity stejný); `buildTime` je proto `unknown` a commit běžící služby pochází z `openbank-service-build.properties`. `BuildInfoTest` porovnává hodnoty s catalogem, takže chybějící resource build shodí.

`ServiceInfoResource` automaticky vrací `toStack()` v `/api/v1/info` response.

## Primitiva identifikátorů (#16748)

- `CurrencyCode.of` odmítá kódy ISO 4217 stažené z oběhu (List Three: `DEM`, `FRF`, `HRK`, `SKK`, `VEF`, `ZWL`, ...), přestože je `java.util.Currency` stále zná. `CurrencyCode.isCanonical(code)` říká, zda je řetězec přesně platný kód velkými písmeny.
- `IbanCheckDigits.compute/build` je jediný generátor kontrolních číslic ISO 7064 MOD 97-10; validace zůstává v `Iban.isValid`.
- `CzechPaymentSymbol.VARIABLE|SPECIFIC|CONSTANT` s `isValid` / `normalise`: VS a SS mají 1-10 číslic ASCII, KS 1-4 (limit sloupce v domestic-payment); prázdná hodnota znamená, že symbol chybí.

## authz — CustomerContext (zákaznický rozsah z ověřeného volajícího, #17843)

`X-Customer-Party-Id` říká, ZA KTERÉHO zákazníka volání jde; neříká, ZDA jde za zákazníka, protože
chybějící hlavička se nedá odlišit od volání personálu či stroje. `CustomerContextResolver.scope(party)`
rozhoduje obojí z ověřeného tokenu: s hlavičkou projde jen vlastník; bez hlavičky a s `azp` ze seznamu
`openbank.authz.customer-acting-clients` (výchozí `openbank-edge`) je výsledek `MissingCustomer` a každá
kontrola vlastnictví selže uzavřeně (404); ostatní volající bez hlavičky jsou `Unscoped` a jejich dosah
určuje OPA. Rozhoduje jen `azp`, nikdy `preferred_username`; ověřený JWT bez `azp` je zákaznický (uzavřeně; jen profil `%test` smí nastavit `openbank.authz.customer-context.absent-azp-is-customer-acting=false` kvůli `@TestSecurity`, jinde to resolver odmítne); chybějící, anonymní či ne-JWT identita je rovněž zákaznická (`MissingCustomer`, uzavřeně), protože „produkce vždy běží s OIDC“ je předpoklad, ne kontrola, a `Unscoped` je jen za stejným testovacím přepínačem; bean je `@Startup`, takže prázdný seznam klientů shodí start služby. Zbývající přímá čtení hlavičky hlídá gate
`customer-party-header-reads`.
