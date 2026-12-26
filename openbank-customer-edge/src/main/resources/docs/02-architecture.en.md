# Architecture

## C4 — System Context

```mermaid
graph LR
  app[retail app<br/>KMP, ADR-0064]
  kc[(Keycloak<br/>customers + operator realms)]

  edge[(customer-edge)]:::svc

  party[party-service]
  acc[account-service]
  bal[balance-service]
  tx[transaction-service]
  stmt[statement-service]
  dom[domestic-payment]
  sepa[sepa-payment]
  sca[sca-service]
  notif[notification-service]

  app -- "HTTPS + customer JWT" --> edge
  edge -. "validate JWT (customers realm)" .-> kc
  edge -. "fetch M2M token (operator realm)" .-> kc

  edge -- "M2M token + X-Customer-Party-Id" --> party
  edge --> acc
  edge --> bal
  edge --> tx
  edge --> stmt
  edge --> dom
  edge --> sepa
  edge --> sca
  edge --> notif

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-customer-edge (Quarkus 3.x, stateless)"
    direction TB
    rest1["REST<br/>CustomerEdgeResource<br/>class @RolesAllowed ROLE_CUSTOMER"]
    rest2["REST<br/>OnboardingResource<br/>@PermitAll /onboarding/start"]
    idsvc[Domain<br/>CustomerIdentity<br/>party-id from JWT]
    client[Adapter<br/>UpstreamClient<br/>singleton JDK HttpClient]
    tok[M2M token cache<br/>client_credentials, 60s buffer]
  end

  rest1 --> idsvc
  rest1 --> client
  rest2 --> client
  client --> tok

  client -.-> up[(upstream services)]
  tok -.-> kc[(Keycloak operator realm)]
```

## Hexagonal layers

The package layout reflects **ports-and-adapters**, though the domain is intentionally thin — this is a gateway, not an aggregate owner:

```
com.openbank.customeredge/
├── domain/
│   └── model/                  CustomerIdentity (the authenticated party principal)
│
└── infrastructure/
    └── rest/                   CustomerEdgeResource  (authenticated allow-list proxy)
                                OnboardingResource    (anonymous start route)
                                UpstreamClient        (outbound HTTP + M2M token)
```

**Dependency rule:** the `domain` model carries no framework imports; the REST resources and the upstream client are infrastructure adapters. There is no `application/usecase` layer and no persistence adapter — the edge holds no state.

## Why two resource classes

`CustomerEdgeResource` carries a **class-level** `@RolesAllowed("ROLE_CUSTOMER")`. With Quarkus, that class-level annotation pre-empts a method-level `@PermitAll`: an OIDC 401 challenge is raised before the method annotation is evaluated, **even with lazy authentication** (`quarkus.http.auth.proactive=false`). Hosting the unauthenticated `POST /onboarding/start` in its own un-annotated class (`OnboardingResource`) is the only reliable way to make it truly public, so the app can register before it has a Keycloak session.

## Inbound vs. outbound auth (the token swap)

```mermaid
sequenceDiagram
  participant App as retail app
  participant Edge as customer-edge
  participant KC as Keycloak
  participant Up as upstream service

  App->>Edge: GET /customer/v1/accounts<br/>Authorization: Bearer <customer JWT>
  Edge->>Edge: Quarkus OIDC validates JWT<br/>(customers realm, issuer pinned)
  Edge->>Edge: customer() → partyId from party_id / sub
  alt M2M token cached & fresh
    Edge->>Edge: reuse cached service token
  else expired (<60s left)
    Edge->>KC: POST token (client_credentials, operator realm)
    KC-->>Edge: access_token (+expires_in)
  end
  Edge->>Up: GET .../accounts?partyId=…<br/>Authorization: Bearer <M2M token><br/>X-Customer-Party-Id: <partyId>
  Up-->>Edge: 200 (or 4xx/5xx)
  Edge-->>App: proxied response (502 on transport failure)
```

The customer (customers-realm) token is **never forwarded** — upstreams validate against the operator `openbank` realm. The edge mints its own M2M token and conveys the caller's identity only via the `X-Customer-Party-Id` header (the "B4 fix" in `UpstreamClient`).

## UpstreamClient — design notes

- **Singleton `HttpClient`** for the application lifetime — one shared connection pool, no per-request thread/fd leak.
- **HTTP/1.1 forced** — the JDK default (HTTP/2 over cleartext h2c) breaks POST-with-body during the upgrade handshake against the in-cluster servers, surfacing as spurious 502s.
- **Explicit timeouts** — connect timeout on the builder (`connect-timeout-ms`, default 5000), per-request timeout (`request-timeout-ms`, default 10000).
- **Unified notification inbox deadline** — the merged party feed shares one 10 s aggregate deadline; each upstream read gets only the time still remaining, so sequential synthetic reads shrink their per-call timeout instead of running in fresh waves. The deadline reads an injected monotonic ticker (`System::nanoTime` in production), which lets tests drive it in virtual time. The strict mandate-inventory lookup shares the caller’s deadline for its upstream read and profile parsing. It refuses an already expired budget before sending a request; an unavailable lookup fails the whole inbox closed rather than returning a personal-only result. Its internal test overload also accepts a monotonic ticker, while the public overloads continue using `System::nanoTime`.
- **`@ConfigProperty` field injection (not constructor params)** — Kotlin constructor default values shadow Arc injection, which silently left the client secret `""` → every token fetch 401. Field injection runs after construction and applies config reliably.
- **M2M token cache** — `client_credentials` token cached until 60 s before expiry; refresh is `@Synchronized`.
- **Operation variants** — `get` (JSON), `getRaw` (preserves upstream Content-Type for camt.053 XML / MT940 / PDF, read as `ByteArray` to avoid charset corruption), `post` (idempotency-aware), `postAnonymous` (onboarding, no party header).
- **Failure mode** — any transport exception degrades to a JSON `502 {"error":"upstream unavailable"}`.
- **Synthetic taint (ADR-0252)** — every upstream request is built by `upstreamRequest()`, which adds `x-openbank-synthetic: true` when the edge's own inbound filter accepted the request as synthetic (MDC or OTel baggage, both set only for a principal in `openbank.synthetic.trusted-principals`). A client-supplied header is never copied. The token request is the one exception. `UpstreamClientSyntheticTaintTest` pins both the behaviour and the single entry point.

## Unified notification inbox deadline

The combined notification inbox (`UnifiedNotificationInbox`) uses one monotonic aggregate deadline of 10 seconds (`UNIFIED_NOTIFICATION_TIMEOUT_SECONDS`) for all party feeds. Synthetic requests stay sequential on the caller thread to preserve taint; each upstream request receives only the remaining deadline budget. Ordinary requests read party feeds concurrently (at most 16 in flight per replica, 128 queued) under the same deadline. When the deadline expires, no later party call starts and the inbox fails closed with `502 {"code":"NOTIFICATIONS_UNAVAILABLE"}` and no partial results.

## Ownership / IDOR model

Several upstreams scope only by `accountId` (the party header is advisory there), so the edge is the IDOR boundary:

- `getAccount`, `getBalance`, `listTransactions`, `listStatements`, `renderStatement`, payment initiation — the edge resolves the account from account-service and confirms `account.partyId == JWT party` (`ownsAccount`) before proxying; a non-owned/non-existent id returns **403** (deliberately not 404, to avoid an existence oracle).
- `getProfile`, `listNotifications`, `listDevices` — implicitly party-scoped (the upstream query uses the JWT party, never a client id).
- `enrollDevice` — the `partyId` path param must equal the JWT party.
- `registerDevice`, `initiateChallenge`, `openAccount` — `partyId` is injected from the JWT (via Jackson, overwriting any client value) so the caller cannot supply it.
- `CustomerHoldingsResource` (`/holdings/{holdingId}`) — wealth-service acts on a holding id alone, so the edge reads the holding and confirms `ownerPartyId == resolved party` before every read, revaluation or withdrawal. A non-owned, unknown or malformed id returns **404** for all three, so the answer is the same and reveals nothing; only the canonical UUID goes upstream. The valuation source is set by the edge (`CUSTOMER_DECLARED`), never read from the body.
- Payment debtor id is parsed with Jackson (last-wins, matching the upstream) to close a double-key IDOR bypass; `cursor` is URL-encoded so it cannot inject extra query params.

### A merged party

`PartyMergeResolver` reads from party-service whether the party in the token was merged and uses the surviving party on every route. Per replica, a merge is kept for an hour, "not merged" for five minutes and a failed read for thirty seconds. When party-service does not answer, a merge that an earlier read established is still followed; without one the party in the token is used. If two reads in a row fail, the one that got further in a chain of merges counts. Parallel requests of one party share one lookup, and each read gives up after two seconds.

### A closed party

`ClosedPartyFilter` runs on every route and refuses a caller whose party is `CLOSED` with 403 `SERVICE_NOT_AVAILABLE`. Passkey enrolment, sign-in and session refresh carry no customer token, so they ask `ClosedPartyGuard` themselves before they hand out a session. Only ending a session stays possible. A merge is followed first, also from a duplicate that was closed after the merge, so the surviving party decides. A closed company cannot be acted for under `X-Acting-For`. Any status other than `CLOSED` passes, and so does a caller without a party record.

The lookup gives up after one second. When it fails, the request goes on and `openbank_edge_closed_party_lookup_failed_total` grows; `CustomerEdgeClosedPartyLookupFailing` fires after ten minutes. `CLOSED` is cached for good, any other status for five minutes per replica.

**Known limitation:** `getChallenge` is not ownership-checked at the edge (opaque challenge id, no sensitive data beyond status/method/expires) — tracked in the threat model. Full OPA-sidecar enforcement is an ADR-0034 fleet-sweep follow-up (ADR-0065 §3).

## Principles

1. **Deny-by-default allow-list** — only the routes in this service exist; anything else is 404.
2. **Realm separation** — inbound customers-realm token validated; outbound operator-realm M2M token minted; never the same token.
3. **Edge is the IDOR boundary** — ownership enforced here whenever an upstream scopes only by id.
4. **Stateless** — no DB, no outbox, no domain state; horizontally scalable, cheap to scale to zero.
5. **Enrich at the edge** — keep banking detail (IBAN/BBAN split, legal name, payment defaults) out of the mobile client.

## Delegated card actions ask for the action's own capability (ADR-0375 D7)

A shared card is reached through `mayControlCard(id, party, capability)`: the holder and the account
owner pass outright, anyone else needs an ACTIVE delegation grant carrying **that action's**
capability. Which capability each action asks for is the whole control, and it used to be the same
one for everything:

| action | capability asked |
|---|---|
| list a shared card, read its details | `CARD_VIEW` |
| `PUT /cards/{id}/limits` | `CARD_MANAGE_LIMITS` |
| `POST /cards/{id}/freeze`, `/unfreeze`, `/block` | `CARD_MANAGE_STATUS` |
| `PUT /cards/{id}/controls` (contactless, online, ATM, abroad) | `CARD_MANAGE_CHANNELS` |

Before ADR-0375 D7 the last two rows also asked for `CARD_MANAGE_LIMITS`, so two capabilities the
grant vocabulary offers were grantable and read by nothing, and a delegate given limits alone could
freeze a card and switch its channels off. Both card role presets grant all five card capabilities,
so a preset-based delegate is unaffected; a hand-built limits-only grant is the case that changes.

There is no per-card transaction route here, which is why `CARD_VIEW_TRANSACTIONS` still has no
enforcer — it has nothing to gate rather than the wrong gate.

### Account reads follow the same rule (ADR-0375 D7)

| read | capability asked |
|---|---|
| `GET /accounts/{id}` — the account record | `ACCOUNT_VIEW_DETAILS` |
| `GET /balances/{id}` | `ACCOUNT_READ_BALANCES` |
| `GET /accounts/{id}/transactions` | `ACCOUNT_READ_TRANSACTIONS` |
| `GET /statements/{id}` and the single-statement render | `ACCOUNT_DOWNLOAD_STATEMENTS` |

The detail read asked for `ACCOUNT_READ_BALANCES` until 2026-11-12, so the account record was
reachable on the balances authority. Both statement routes asked ownership alone, so a delegate
holding the statements capability was refused every time they used it; they now share one
`mayReadStatements` helper, because the list and the render are the same authority and two copies
of that test are two things that drift.

Note the asymmetry with the card correction: **this one is not free.** The `Účetní` and `Pokladník`
presets grant `ACCOUNT_READ_BALANCES` without `ACCOUNT_VIEW_DETAILS` — which is exactly why they
could drill into the record. The preset catalog is corrected forward by a migration; grants already
minted keep what they were given and lose the drill-down until the grantor re-shares.
