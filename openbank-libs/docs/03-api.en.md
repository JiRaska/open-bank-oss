# 03 — API & contracts

Shared domain APIs live in `openbank-libs-domain`; Quarkus adapters and HTTP resources live in `openbank-libs-runtime`. The root `openbank-libs` module re-exports them for compatibility. For a deployed service, read its own `/q/openbank/docs` and `/q/openapi` for the exact version in use.

How services consume each libs package. Examples are abbreviated but runnable.

## Scheduled jobs

Use `ScheduledJobKey(source, owner, name)` across replicas. Keep planned time, actual start, finish and business date independent. Populate `ScheduledJobAttempt.result` with aggregate evidence only. A success heartbeat can coexist with reconciliation drift. Leave unknown times null and the attempts list empty when only the heartbeat is available. Calculate duration and overlap from actual intervals.

## Four-eyes maker provenance

Pending approvals distinguish authenticated agents and named service accounts from people.
`HUMAN` and `CUSTOMER_PARTY` require a verified person token; client-credentials markers,
missing or unreadable person claims, and non-JWT identities are recorded as `UNKNOWN`.
Display names and customer roles alone do not establish person provenance. This classification
changes the approval record only; existing policy principal types and role evaluation are unchanged.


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

**When to use:** anywhere code operates on a monetary amount. Never use `BigDecimal amount + String currencyCode` pairs — `Money` prevents you from adding 100 EUR + 100 CZK.

### Inbound boundary — `Money.parseInbound`

Build `Money` from a request at the API edge, **before** the idempotency key is reserved or anything is written:

```kotlin
val amount = Money.parseInbound(req.amount, req.currency, requirePositive = true)
```

It trims and upper-cases the currency and throws `InvalidMoneyException` (still an `IllegalArgumentException`),
which libs-runtime's `InvalidMoneyExceptionMapper` renders as a 400 RFC 9457 `ProblemDetail` whose `violations[]`
names the field and never echoes the value:

| Reason | Code |
|---|---|
| more decimals than the currency allows (`1.005 EUR`) | `AMOUNT_SCALE_EXCEEDED` |
| not an ISO 4217 code with a minor unit (`XYZ`, `XAU`, blank) | `CURRENCY_UNSUPPORTED` |
| more than 19 integer digits / scale above 18 | `VALIDATION_ERROR` |
| zero or negative, when `requirePositive = true` | `AMOUNT_NOT_POSITIVE` |

`requirePositive` defaults to `false`, so existing callers behave exactly as before; payment, credit, debit and
hold amounts should pass `true`.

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

`Iban.isValid` follows ISO 13616: a country in the SWIFT IBAN registry, that country's exact
length, check digits 02..98, an `[A-Z0-9]` BBAN and mod-97 == 1. It returns `false` for
malformed input and never throws.

## identity — RodneCislo

`RodneCislo.parse` returns `Parsed` (canonical form, birthdate, gender) or `Invalid`. It
rejects numbers that were never issued: the 9-digit form after 1953, the remainder-10 → 0
checksum quirk after 1985, and the +20/+70 month overflow before 2004. Sources: zákon č. 133/2000 Sb. § 13 for the 9/10-digit split and the 2004 overflow; MV ČR practice for the remainder-10 quirk.

`parse(raw)` is structure only: it does not reject a birthdate in the future. Callers that accept a
person use `parse(raw, clock)` (and `isValid(raw, clock)`), passing their injected `Clock`: libs computes
"today" in `Europe/Prague` itself, because a birth number is a Czech civil date, and returns
`Invalid("birthdate is in the future")` for a later birthdate.

`parse(raw)` is structure only: it does not reject a birthdate in the future. Callers that accept a
person use `parse(raw, clock)` (and `isValid(raw, clock)`), passing their injected `Clock`: libs computes
"today" in `Europe/Prague` itself, because a birth number is a Czech civil date, and returns
`Invalid("birthdate is in the future")` for a later birthdate.

## domain/identifiers — typesafe IDs

```kotlin
import com.openbank.libs.domain.identifiers.AccountId
import com.openbank.libs.domain.identifiers.TransactionId

@Path("/api/v1/accounts/{id}")
class AccountResource(private val service: AccountService) {
    @GET
    suspend fun get(@PathParam("id") id: AccountId): Account = service.find(id)
    // AccountId.parse(String) called by Jackson via @JsonCreator
}

// Compile-time safety:
fun debit(account: AccountId, tx: TransactionId) { ... }
// debit(txId, accountId)  // compile error — wrong types
```

JPA persistence for entity columns (via `IdConverters.kt`):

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

In dev mode, libs provides `LoggingAuditEventPublisher` (a no-Kafka fallback). In prod a service overrides it:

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

### Shadow decision evidence

`DecisionRecord` encodes shadow evaluations as `SHADOW_V1` with the epoch, the artifact
hash, the approved evidence hash and the output hash. The epoch is a decimal string so
the codec retains exact values across JSON implementations. The enclosing record still
supplies its explicit evaluation time, input digest and subject reference. Existing
decision kinds retain their encoding.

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

A per-service producer wires `RedisIdempotencyStore` (see [02-architecture, principle 4](./02-architecture.md)):

```kotlin
@ApplicationScoped
class IdempotencyConfig {
    @Produces @ApplicationScoped
    fun idempotencyStore(redis: ReactiveRedisDataSource): IdempotencyStore =
        RedisIdempotencyStore(redis)
}
```

## persistence/outbox — shared outbox

```kotlin
import com.openbank.libs.persistence.outbox.AbstractOutboxEntity
import com.openbank.libs.persistence.outbox.OutboxDispatch
import com.openbank.libs.persistence.outbox.OutboxRepository

// 1. Service-specific entity (extends the abstract base):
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

// 3. Service-specific dispatcher (keeps @Scheduled + @CircuitBreaker):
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

**Why the service still owns the entity + repo + dispatcher:** Quarkus `@Scheduled` + Fault Tolerance annotations require a CDI proxy per service. The common dispatch *loop* is shared (`OutboxDispatch.dispatchOnce`), not the entire dispatcher.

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
PiiMask.apply(MaskStrategy.EMAIL, anyEmail)   // strategy dispatcher
```

Annotation for DTO fields (used by the admin-ui proxy + audit-event sanitiser):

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
        sc.requireAnyRole(Roles.COMPLIANCE)  // throws SecurityException when missing

        return service.open(
            req,
            actorId = sc.currentUserId ?: error("unauthenticated"),
            actorType = sc.actorType,  // "ROLE_COMPLIANCE", "ROLE_OPERATOR", ...
        )
    }
}
```

## security — BearerTokenClientHeadersFactory

S2S call to another OpenBank service:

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

The factory automatically adds:
- `Authorization: Bearer <service-token>` (from the `ServiceTokenProvider` CDI bean)
- `X-Correlation-ID`, `X-Request-ID` (from the incoming request)

## web — automatically active

No code required. Auto-discovery via Jandex:

| Filter / Resource | What it does |
|---|---|
| `CorrelationIdFilter` | Per-request `X-Correlation-ID` in MDC, on the response |
| `RateLimitFilter` | Returns 429 when `openbank.rate-limit.max-concurrent-requests` (default 200) is exceeded |
| `ApiVersionResponseFilter` | `X-API-Version`, `X-Service-Name`, `Deprecation` headers |
| `GET /api/v1/info` | Service name, version, **`stack`** (Kotlin/Quarkus/JDK/Gradle/libs) — used by admin UI Tech Inventory |
| `GET /api/v1/config` | Live snapshot of rate-limit + circuit-breaker + retry + timeout config |

## api.error — truncated multipart bodies

The shared `GenericExceptionMapper` classifies a multipart request body that ends before its closing
boundary as a client error: 400 `VALIDATION_ERROR`, not 500. RESTEasy Reactive's parser reports this
as a plain `java.io.IOException` with the message "Connection terminated reading multipart data", so
the mapper recognises it only when BOTH that exact message and the throwing frame (the parser package
`org.jboss.resteasy.reactive.server.core.multipart.`) match, anywhere in the first eight links of the
cause chain. Any other `IOException`, including the parser's own temp-file or disk failures, stays
500. Every service with a multipart upload endpoint inherits this; party-service's
`PartyTruncatedMultipartIT` drives it over real HTTP.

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

`openbank-build-info.properties` is stamped by `openbank-libs-domain` (next to `BuildInfo`, its reader) from the version catalog. It used to live in the umbrella `openbank-libs` JAR, which services depending directly on domain/runtime do not have, so `/api/v1/info` reported Quarkus/Gradle/libs as `unknown`. No git commit or build time is stamped into `libs-domain` (the JAR stays identical across commits); `buildTime` is therefore `unknown` and the running service's commit comes from `openbank-service-build.properties`. `BuildInfoTest` asserts the values against the catalog, so a missing resource fails the build.

`ServiceInfoResource` automatically returns `toStack()` in the `/api/v1/info` response.

## Identifier primitives (#16748)

- `CurrencyCode.of` rejects ISO 4217 codes withdrawn from circulation (List Three: `DEM`, `FRF`, `HRK`, `SKK`, `VEF`, `ZWL`, ...) even though `java.util.Currency` still resolves them. `CurrencyCode.isCanonical(code)` answers "is this exact string an active, upper-case code" for validators that store the string.
- `IbanCheckDigits.compute/build` is the single ISO 7064 MOD 97-10 generator; validation stays in `Iban.isValid`.
- `CzechPaymentSymbol.VARIABLE|SPECIFIC|CONSTANT` with `isValid` / `normalise`: VS and SS are 1-10 ASCII digits, KS 1-4 (the domestic-payment column limit); blank counts as absent.

## authz — CustomerContext (customer scope from the verified caller, #17843)

`X-Customer-Party-Id` says WHICH customer a call is for; it cannot say WHETHER the call is for a
customer, because its absence is indistinguishable from "staff or machine". Resolve both together:

```kotlin
@Inject lateinit var customerContext: CustomerContextResolver

suspend fun get(@PathParam("id") id: UUID, @HeaderParam(CustomerContext.HEADER) party: UUID?): Response {
    customerContext.scope(party).requireOwnership(repo.ownerOf(id))   // 404 when refused
    ...
}
```

- Header present → `CustomerScope.Customer`: only the owner passes; an unknown owner is refused.
- No header, verified `azp` in `openbank.authz.customer-acting-clients` (default `openbank-edge`) →
  `MissingCustomer`: every ownership check fails closed.
- No header, any other caller → `Unscoped`: staff and named machines keep their OPA-decided reach.

`azp` alone decides; `preferred_username` and the principal name are never read, so a forged
service-account username buys nothing. A verified JWT without `azp` is customer-acting (closed); only a `%test` profile may set
`openbank.authz.customer-context.absent-azp-is-customer-acting=false`, because `@TestSecurity` mints a
claimless JWT (the resolver refuses that value in any other launch mode). A missing, anonymous or
non-JWT identity is customer-acting too (`MissingCustomer`, closed): "production always runs OIDC" is
an assumption, not a control. The same test-only switch makes it `Unscoped`, which is what OIDC-off
test profiles rely on. The resolver is `@Startup`,
so an empty client list fails the boot rather than silently making every caller `Unscoped`. Gate `customer-party-header-reads` ratchets the remaining
direct header reads.
