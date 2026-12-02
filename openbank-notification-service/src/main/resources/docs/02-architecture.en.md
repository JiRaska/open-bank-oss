# Architecture

## C4 — System Context

```mermaid
graph LR
  acc[account-service]
  tx[transaction-service]
  kyc[kyc-service]
  consent[consent-service]
  app[customer app<br/>via edge]
  admin[admin-ui]
  slack[Slack / Teams]

  notif[(notification-service)]:::svc
  db[(PostgreSQL<br/>openbank_notifications)]
  kafka[(Kafka<br/>openbank.notification.requests)]
  smtp[(SMTP mailer)]
  push[(FCM / APNs)]

  acc -- "NotificationRequest" --> kafka
  tx -- "NotificationRequest" --> kafka
  kyc -- "NotificationRequest" --> kafka
  consent -- "NotificationRequest" --> kafka
  kafka --> notif

  app -- "POST /api/v1/devices" --> notif
  admin -- "read + dispatch-control" --> notif

  notif --> db
  notif -- "EMAIL" --> smtp
  notif -- "PUSH fan-out" --> push
  notif -. "anonymized oversight (ADR-0059)" .-> slack

  classDef svc fill:#dbeafe,stroke:#2563eb
```

## C4 — Container (internal structure)

```mermaid
graph TB
  subgraph "openbank-notification-service (Quarkus)"
    direction TB
    consumer["Consumer<br/>NotificationConsumer<br/>@Incoming notification-events-in"]
    rest[REST<br/>NotificationResource<br/>DeviceResource<br/>DispatchControlResource]
    app[Application<br/>DispatchControlService<br/>OversightWebhook]
    dom[Domain<br/>Notification / DeviceToken<br/>DispatchControlSnapshot]
    persist[Persistence<br/>Notification/DeviceToken/Outbox repos<br/>Hibernate Reactive Panache]
    outbox["Outbox<br/>NotificationOutboxDispatcher<br/>@Scheduled every 5s"]
    pushrt[Push<br/>PushSenderRouter → Fcm/Apns]
    webhook[Webhook<br/>SlackOversightWebhookPublisher]
  end

  consumer --> persist
  consumer --> pushrt
  consumer --> webhook
  rest --> app
  rest --> persist
  app --> dom
  app --> persist
  outbox --> persist

  persist -.-> db[(PostgreSQL)]
  pushrt -.-> prov[(FCM / APNs)]
  outbox -.-> kafka[(Kafka)]
  webhook -.-> slack[(Slack)]
```

## Hexagonal layers

The package layout reflects **ports-and-adapters** (ADR-0002):

```
com.openbank.notification/
├── domain/                    ◄── core — no framework dependencies
│   ├── model/                 Notification, NotificationRequest, DeviceToken, PushResult
│   └── ops/                   DispatchControlSnapshot, DispatchState, ResumeAction
│
├── application/               ◄── use-case orchestration
│   ├── NotificationConsumer   @Incoming handler: render → persist → deliver → oversight
│   ├── DispatchControlService break-glass halt + four-eyes resume (ADR-0047)
│   ├── OversightWebhook        anonymization core / allow-list (ADR-0059)
│   └── port/out/              DispatchControlStore, NotificationOutbox*, PushSender,
│                              OversightWebhookPublisher
│
└── infrastructure/            ◄── adapters
    ├── rest/                  NotificationResource, DeviceResource, DispatchControlResource
    ├── persistence/           entity/ + repository/ (Hibernate Reactive Panache)
    ├── kafka/                 KafkaNotificationOutboxEventPublisher
    ├── outbox/                NotificationOutboxDispatcher (@Scheduled)
    ├── push/                  PushSenderRouter, FcmPushSender, ApnsPushSender, PushCrypto
    └── webhook/               SlackOversightWebhookPublisher
```

**Dependency rule:** `domain` ← `application` ← `infrastructure`. Domain code never sees Kafka, REST DTOs or Hibernate.

## Inbound consume flow

```mermaid
sequenceDiagram
  participant K as Kafka (notification.requests)
  participant C as NotificationConsumer
  participant DB as PostgreSQL
  participant M as SMTP / FCM / APNs
  participant S as Slack (oversight)

  K->>C: NotificationRequest (JSON)
  Note over C: returns Uni (NOT suspend) so Hibernate Reactive<br/>gets a proper duplicated context — avoids silent drop
  C->>DB: INSERT notifications (status=PENDING) [TX]
  alt channel = EMAIL
    C->>M: mailer.send(html)
    C->>DB: UPDATE status = SENT / FAILED
  else channel = PUSH
    C->>DB: SELECT active device_tokens for party
    C->>M: fan-out FCM/APNs per token
    C->>DB: invalidate rejected tokens#59; status = SENT if any delivered else FAILED
  else SMS / IN_APP
    Note over C: logged stub (no egress)
  end
  opt template ∈ oversight allow-list
    C->>S: anonymized OversightSignal (best-effort, never fails dispatch)
  end
  C-->>K: ack (offset advances)
```

**Delivery semantics:** at-least-once. A redelivery re-persists a fresh notification row — acceptable because notifications are not on the money path. Poison (un-parseable) payloads are logged and acked so one bad record cannot wedge the partition.

## Outbox flow (relay)

The service also carries a generic transactional outbox (`notification_outbox` + `NotificationOutboxDispatcher`):

```mermaid
sequenceDiagram
  participant D as NotificationOutboxDispatcher
  participant DC as DispatchControlService
  participant DB as PostgreSQL
  participant K as Kafka

  loop every 5s (SKIP concurrent)
    D->>DC: isHalted()?
    alt HALTED (break-glass)
      Note over D: skip this tick
    else ENABLED
      D->>DB: listProcessable(batch=25)
      D->>K: publish(payload) with @CircuitBreaker @Retry @Bulkhead @Timeout
      D->>DB: markSent / markFailed
    end
  end
```

> **Status:** the outgoing Kafka channel is named `notification-events-out` in `KafkaNotificationOutboxEventPublisher`, but the topic binding is **not yet declared** in `application.yaml` (`mp.messaging.outgoing.*`). The outbox relay is therefore present in code but its egress topic is **TBD**. The primary delivery path today is the inbound consumer.

## Break-glass dispatch control (ADR-0047)

Governance asymmetry — the fail-safe direction is cheap, the risk-increasing one is gated:

- **`halt`** — single-actor break-glass; stopping outbound notifications is safe, so it takes effect immediately and sets a mandatory `deferredReviewRequired` flag.
- **`proposeResume` + `approveResume`** — re-enabling needs **four-eyes**: the approver must differ from the proposer, enforced in `openbank-libs` governance (`Proposal` / `MakerCheckerViolation`), not by convention.

State is an append-only, versioned desired-state log (`dispatch_control_log`); every replica reads the latest snapshot per `control_key` and converges — no per-pod RPC. Every transition emits an `AuditEvent` (DORA Art. 17, GDPR Art. 30).

## Oversight anonymization (ADR-0059)

`OversightWebhook` is the single anonymization core. Only a fixed, PII-free `OversightSignal` (template enum name, channel, status, timestamp) may egress, and only for an explicit allow-list of risk templates (`TRANSACTION_FAILED`, `KYC_REJECTED`, `ACCOUNT_FROZEN`, `CONSENT_REVOKED`). A defense-in-depth scrubber additionally masks IBAN/PAN/email-shaped tokens so two independent controls must fail to leak.

## Components from `openbank-libs`

| Module | Use here |
|---|---|
| `libs.audit.AuditEventPublisher` | audit events for every dispatch-control transition |
| `libs.governance.Proposal` / `MakerCheckerViolation` | four-eyes resume of dispatch |
| `libs.security.PiiMask` | mask push tokens / PII before logging |
| `libs.web.ServiceInfoResource` | `/api/v1/info` (build metadata) |
| `libs.docs.DocsResource` | **this documentation** (`/q/openbank/docs`) |

## Principles

1. **Reactive `Uni`, not `suspend`** in the Kafka consumer — Hibernate Reactive needs a duplicated Vert.x context; a `suspend @Incoming` would stall before acking (silent drop). Same convention as statement-service.
2. **Token is write-only** — provider push tokens are accepted but never returned over REST or logged in full.
3. **Off-by-default egress** — push adapters and the oversight webhook are disabled unless explicitly enabled; a disabled adapter is a successful no-op.
4. **Privacy by construction** — oversight egress is built from a positive allow-list schema plus a scrubber.
5. **No money path** — at-least-once delivery, redelivery re-persists; no inbound idempotency layer.

## Template copy catalog

`NotificationCopyCatalog` maps every `NotificationTemplate` to its cs/en copy in one exhaustive `when`
with no `else`, so a template without copy fails to compile. The six `PENSION_*` templates render
through `PensionCopy`: subjects are constant per template and language, values are HTML-escaped, and
`PENSION_PAYOUT_ACCOUNT_CHANGED` is a SECURITY notice that cannot be muted.

### AI assistant connection approval

`MCP_CONNECT_APPROVAL` is a security push with fixed connection-specific copy
and no caller-supplied variables. Its optional deep link must be
`openbank://mcp/connect/<64 lowercase hexadecimal characters>`. The reference
only routes the user to a review. The app fetches the request with the personal
session and verifies the bound challenge before the user can approve it. Deploy
this Notification consumer before the SCA producer starts sending the template.

### AI assistant channel notices

Four templates tell the customer what their connected AI assistants do. All are PUSH plus an
in-app inbox row (every notification is a persisted row the app lists):

| Template | Source event | Category |
| --- | --- | --- |
| `MCP_ASSISTANT_CONNECTED` | grant activated on `openbank.delegation.mcp-client-events` | SECURITY, never muted |
| `MCP_ASSISTANT_DISCONNECTED` | grant revoked, expired or suspended on the same topic (`cause`: customer, expiry, bank, security, paused; the kill switch and bulk revoke map to `bank`) | SECURITY, never muted |
| `MCP_PAYMENT_DRAFT` | `PaymentProposalCreated` on `openbank.delegation.payment-proposal-events` | PAYMENTS |
| `MCP_PROPOSAL_EXPIRED` | `PaymentProposalExpired` on the same topic | PAYMENTS |

Data minimisation: the push title is constant and the push body generic (ADR-0135 section 3). The
inbox body, fetched after the customer authenticates, shows the allow-listed client id and, for a
proposal, the amount and currency, because an unexpected amount is the customer's best signal that a
proposal is not theirs. The payee is not on the event and is shown only at the SCA approval screen.
Every value is shape-checked and omitted, never rendered, when it does not fit.

Idempotency: each consumer derives the deduplication key from (kind, grant or proposal, party), not
from the event id, so a redelivered event creates no second notification. Proposal pushes are
coalesced to one per party per 15 minutes (ADR-0383 D6): a held-back push is `SUPPRESSED` with reason
`push_coalesced_rate_limited` and its inbox row remains. A disabled push adapter is likewise
`SUPPRESSED` (`push_adapter_disabled`), never `SENT`. The grant-lifecycle channel has its own
dead-letter topic `openbank.dlq.notification.mcp-assistant-events-in`. The party-grant consumer drops
any record whose `granteeType` is not `PARTY`.
