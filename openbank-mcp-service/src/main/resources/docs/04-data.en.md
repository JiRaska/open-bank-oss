# Data

## Datastore

- **Engine:** PostgreSQL (reactive `pg-client` for runtime, JDBC for Flyway).
- **Database:** `openbank_mcp`.
- **Generation:** `quarkus.hibernate-orm.schema-management.strategy: none` — the schema is owned by Flyway, never by Hibernate DDL. `flyway.migrate-at-start: true`, so a deployed pod applies pending migrations on boot.
- **Classification:** `confidential` (`governance.yaml`). **Staff-session audit trail retention:** 13 months.

## Staff sessions (`agent_session`)

ADR-0224 D2: a staff on-behalf-of session issued after step-up, bounding the operator's roles to a ceiling with a purpose and an expiry. Revocation must be instant, so the resolver validates the session **live on every OBO call** rather than trusting a token's lifetime.

| Column | Type | Notes |
|---|---|---|
| `id` | `UUID` PK | **application-assigned**, not generated — see the write-path note below |
| `subject` | `VARCHAR(255)` NOT NULL | the staff principal the session acts for |
| `role_ceiling` | `TEXT` NOT NULL | upper bound on the roles the session may exercise |
| `client_id` | `VARCHAR(255)` NOT NULL | the OAuth client the session was issued to |
| `jti` | `VARCHAR(255)` | JWT ID of the exchanged token (V2) |
| `purpose` | `VARCHAR(500)` | free text, operator-supplied |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |
| `expires_at` | `TIMESTAMPTZ` NOT NULL | |
| `revoked_at` | `TIMESTAMPTZ` | NULL means active |

## Staff-session indexes

| Index | Shape |
|---|---|
| `idx_agent_session_subject` | `(subject) WHERE revoked_at IS NULL` — partial, matching the "active sessions for this operator" read |
| `idx_agent_session_jti` | `UNIQUE (jti) WHERE jti IS NOT NULL` — one session per exchanged token, and rows predating the binding are not forced to collide on NULL |

## Staff-session Flyway migrations

| Version | File | Purpose | Rollback |
|---|---|---|---|
| V1 | `V1__agent_sessions.sql` | `agent_session` + `idx_agent_session_subject` | `DROP TABLE agent_session;` (drops the index with it) |
| V2 | `V2__agent_session_jti.sql` | adds `jti` + `idx_agent_session_jti` | `ALTER TABLE agent_session DROP COLUMN jti;` — PostgreSQL drops the dependent index with the column, so an explicit `DROP INDEX` first is redundant |

The two rollbacks differ in blast radius, and it is worth being precise about which is which. **V1 discards every session** — acceptable rather than alarming: a session is a short-lived authorization grant, so losing one costs an operator a re-authentication, not data. **V2 discards only the token binding**; the sessions survive, but every row loses its `jti`, so the resolver can no longer tie an exchanged token to its session and each affected session must be re-established. **Never rewrite an applied migration** — Flyway checksums the whole file, comments included, so an edit turns into a `checksum mismatch` at the next boot (repository-wide rule).

## Other Flyway-managed schemas

V3 through V8 cover hosted OAuth transactions, grant custody and vendor binding, dynamic
client registration, approved scope, and absolute consent expiry. V9 creates
`mcp_audit_chain_head` for the audit chain head and `mcp_audit_outbox` for audit events.

## Write path

`id` is assigned by the application, not by `@GeneratedValue`. Hibernate cannot tell a transient entity from a detached one when the id is already set, so `persist()` schedules an INSERT for **every** save and any lifecycle transition (bind, revoke) fails at flush with `duplicate key value violates ... _pkey`. `AgentSessionRepository` therefore uses `merge` on the update path, and says so at the call site.

This is invisible to a test that mocks the repository — the fleet has shipped exactly this defect more than once and only a real-database integration test caught it.

## Personal data in staff sessions

| Field | Classification | Handling |
|---|---|---|
| `subject` | staff identifier | operational; identifies a bank employee, not a customer |
| `client_id` | OAuth client id | not personal data |
| `jti` | token identifier | short-lived credential material — never log it |
| `purpose` | potentially sensitive free text | operator-entered; may name a customer or a case, so treat as confidential |

No customer identifiers, balances or payment data are stored here: this table describes **who may act**, never what they read. The data the session grants access to lives in the services the MCP tools call.

## Authorization context sent to OPA

The MCP tool catalog and audit decision pass `ConsentContext.serviceAccount` to the shared OPA principal as `service_account`. Agent contexts default to `true`. A staff on-behalf-of token is admitted only with positive evidence of an interactive client and a human username in the verified JWT, as well as the existing active-session, audience and bounded-role checks. Those admitted human contexts set the flag to `false`; every other OBO candidate is refused. This flag is an authorization input, not a field stored in `agent_session`. The shared policy reads it through `principal_is_machine`, which fails closed: only an explicit `false` makes a person, so an agent session never satisfies a rule written for staff on role alone.

## Customer-channel shared state (Valkey)

With the customer MCP channel on and `mcp.customer.shared-store=valkey` (required in a production launch; the service refuses to boot otherwise, and also without `quarkus.redis.hosts`, a Valkey password or `mcp.customer.key-hmac-secret`), two kinds of short-lived key live in that Valkey. Neither is a system of record; losing them only reopens the protections they carry, which is why the channel fails closed (503) whenever the store cannot answer.

| Key | Value | TTL | Purpose |
|---|---|---|---|
| `mcp:customer:dpop:<H(jkt)>:<H(jti)>` | `1` | the DPoP proof window (`DpopPolicy.replayTtl`, 365 s by default) | one-time use of a DPoP proof across every replica (`SET NX PX`) |
| `mcp:customer:dpop-epoch` | `<master_replid>\|<millis>\|<key version>` | none (noeviction) | the replay epoch fence: a new epoch on every promotion or empty restart |
| `mcp:customer:dpop-hw` | latest accept time (millis) | none (noeviction) | high-water mark the next epoch must start after; clamped to the store clock + margin |
| `mcp:customer:rl:<bucket>:<H(...)>:m:<minute>` / `:d:<day>` | counter | window + 10 s | ADR-0383 D5.3 budgets per proof key, per client, per (subject, client) |

`H` is HMAC-SHA-256 under the deployment secret `mcp.customer.key-hmac-secret` (at least 32 bytes), over length-prefixed fields. No key carries the customer-realm `sub`, the proof-key thumbprint or the client id in clear, and a key dump cannot be joined back to a customer without that secret. The proof identifier `jti` is also HMAC-hashed. Drain the customer channel before rotating the secret so that replicas with different key versions do not serve concurrently. The new key version starts a new epoch.

**Required Valkey configuration:** `maxmemory-policy noeviction`. Under any evicting policy a full Valkey silently deletes live replay entries, which reopens their replay window without any error; with `noeviction` a full store refuses writes and the channel answers 503 instead. `memory` keeps the same state per pod and is for tests and dev only.

The consent gate treats the account list in a consent-service `/validate` answer as authoritative. A named account is admitted only when it appears in `grantedAccounts`; an absent or empty list admits no account, matching consent-service's own rule that a consent without an explicit account list covers none (#16877).

A statement entry's `detail` is payer-typed free text, so the PII masker redacts it wholesale, like `description` (#16620): a person's name inside free text has no shape a substring mask could match. The account-service client this service uses extends the read-only `AccountReadApi` subset of the generated client (#16600), so it does not declare any of the `Accounts` tag's write operations, and the propose-only gate's inherited-write baseline is empty.
