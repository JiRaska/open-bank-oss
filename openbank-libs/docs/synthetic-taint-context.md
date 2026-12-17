# Synthetic taint filter and request-scoped holder

`openbank-libs-runtime` owns the inbound synthetic classification (ADR-0252,
issue #4348). `SyntheticTaintRequestFilter` accepts `x-openbank-synthetic: true`
only from a verified service-account JWT. The derived principal must appear
in `openbank.synthetic.trusted-principals`, or the verified client ID must
match the relay declared on the matched resource method. The filter writes
the decision to the JAX-RS `ContainerRequestContext` property and to `SyntheticTaintContext`,
a `@RequestScoped` CDI bean with a non-null Boolean initially `false`.
It does not write to `SecurityIdentity`. Declined and absent claims write
`false` to both carriers.

## Why both carriers

Issue #14058 reports trusted synthetic postings recorded as real on an older
deployed image. That observation does not independently isolate the request-
property loss or coroutine-dispatch mechanism. The CDI holder gives suspended
resource methods another carrier for the filter's existing trusted decision.
Ledger combines holder and request property with OR: either trusted value
being true marks a posting synthetic. A false value in one does not override
true in the other. The property is a fallback when the holder is false, not
when its CDI context is absent or inactive.

False-real classification can include synthetic activity in financial views;
unjustified true can exclude real activity. Fail-to-real is not universally
safe for an already trusted canary. Request isolation and propagation are
correctness obligations, not guarantees established by naming a CDI scope.

## Rules for a new synthetic caller

1. Give it a dedicated Keycloak service account with only the endpoint's
   necessary roles.
2. Admit only the required actions through verified named-machine policy
   grants, not a caller-supplied principal name or broad role alone.
3. Pick the appropriate trust scope. Configure the target service's
   trusted-principals list and applicable identity guard allowlist for a
   service-wide grant. Put `@SyntheticTaintRelay(clientId)` on the dedicated
   resource method for a relay that needs to assert origin on one endpoint.
   Provisioning, activation and actual seed postings require their own
   operational authorization.

## Method-scoped relays

`@SyntheticTaintRelay` binds one verified client ID to one JAX-RS resource
method. The filter resolves the caller from the verified token and reads the
annotation on the matched method. A missing annotation, unavailable method
metadata or different client ID contributes no relay grant. The method still
runs its normal application authorization checks.

The optional `enabledProperty` annotation member adds a configuration gate for
relays that must remain off until a dedicated fixture is configured. The
property must resolve to `true`; missing, false or unreadable values grant no
relay. Leaving `enabledProperty` empty preserves the original annotation
behavior for existing callers. The gate only controls taint classification
for the matched method: it does not bypass route roles, OPA, workload identity
checks or any request-specific fixture validation.

Ledger uses this scope for Transaction on the dedicated synthetic branch
payment method. The handler requires a positive decision from either request
carrier before it writes a journal. The Ledger fixture seed uses its existing
service-wide grant. Ordinary Transaction journal requests continue to be
classified as business. `BranchPaymentIT` covers the matched method with each
carrier, origin-bound replay and business classification of both the ordinary
journal and its outbox row.

## Transfer fixture idempotency

`SyntheticTransferDirection.idempotencyKey` binds each transfer leg to the
fixture party and the Europe/Prague booking date. The Edge sends that key in
`Idempotency-Key`. Transaction derives the same value from the request and
rejects mismatches before starting the workflow. Retries keep the same key
for that date and direction.

## Evidence and limits

Filter unit tests construct holders manually and check trusted and declined
decisions. Ledger HTTP/JDBC tests check persisted flags and population views.
A test-only fixture removes the legacy property after the actual trust
decision; a bounded asynchronous barrier overlaps trusted and ordinary POSTs
and a fresh ordinary follow-up checks request isolation. Removing only the
CDI read fails the sequential and concurrent synthetic-row assertions.
This establishes the read's role under controlled property loss, not the
older image's loss mechanism, absent-holder fallback, live token signatures,
enforced OPA or deployed acceptance. Issue #14058 retains that delivery tail.
