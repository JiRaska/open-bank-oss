# Kernel-owned error model

ADR-0326 gives services one typed exception hierarchy and one shared mapper for
client-visible failures. A service throws a `DomainException` subclass with a
catalogued `ErrorCode`; it does not add a service-local JAX-RS mapper to obtain a
different response envelope.

## Stable error-code catalogue

A service-owned code is a closed enum implementing `ErrorCode`. Its enum name is
its wire code, its category determines the HTTP status, and its title is stable,
client-safe prose. Published code metadata is append-only: renaming or removing a
code, changing its category or title, or changing retryability requires an
explicit contract decision rather than a baseline refresh.

The catalogue checker scans production Kotlin sources and compares them with
`.github/scripts/error-code-catalogue-baseline.tsv`. Existing duplicate wire-code
owners are individually recorded in
`.github/scripts/error-code-duplicate-owners.tsv`; a new duplicate is not made
acceptable by adding it to that legacy inventory.

After adding a code, regenerate the derived reference and shared OpenAPI schema:

```bash
python3 .github/scripts/gen-error-code-catalogue.py
python3 .github/scripts/check-error-code-catalogue.py --root .
python3 .github/scripts/gen-error-code-catalogue.py --check
```

The generated files are `docs/reference/error-codes.md` and
`openbank-libs/governance/error-model.openapi.yaml`. Edit the enum and baseline,
not the generated documents.

Party service adds `UNSUPPORTED_DOCUMENT_CONTENT` (`RULE_VIOLATION`): a stored
document awaiting its first malware scan is not released when its bytes are not
PDF, JPEG or PNG.

## Typed responses and legacy compatibility

`DomainExceptionMapper` renders a consistent typed exception as `ProblemDetail`.
The response retains the existing `ApiError` members while adding the RFC 9457
representation. `clientMessage` is safe for the caller; `internalDetail` remains
in logs. An exception whose code and category disagree is rendered as an internal
error instead of exposing either inconsistent value.

Phase b adds an optional `legacyError` value to `DomainException`, `NotFound` and
`Conflict`. When a migrated legacy endpoint previously returned `{"error": …}`,
the exception passes that exact client-safe value as `legacyError`. The mapper
then emits the optional `error` member alongside the typed body. Ordinary typed
exceptions leave it null and Jackson omits it. This compatibility path is not a
reason to preserve a service-local mapper, and the internal-error misuse path
never copies the legacy value.

`ValidationFailure` has the same opt-in through a separate overload,
`ValidationFailure(clientMessage, legacyError, legacyViolations?, ...)`, for a
legacy 400 body of the form `{"error": …, "violations": ["…", …]}`. The legacy
strings are rendered as the `violations` member, still a string array, with no
`details` and no invented field names; without them `violations` is omitted.
Typed violations keep their object form. An exception that carries both typed
and legacy violations is inconsistent and is answered by the internal-error path,
which renders neither. The legacy strings are carried outside the `ProblemDetail`
constructor, so `copy()` does not carry them over. The shared OpenAPI schema
describes `violations` items as either a `ProblemViolation` or a string.

## Service-local mapper ratchet

The `service-local-exceptionmapper-ratchet` gate enumerates named and anonymous
service-local `ExceptionMapper` declarations. New declarations fail. Removing a
legacy mapper requires deleting its exact baseline row in the same change; a
stale row also fails, so the inventory cannot drift silently.

A migration must preserve the established status and legacy body where clients
depend on them, extend the service OpenAPI contract with the actual response
members, and replay the affected contract tests. Phase b does not authorize a
fleet-wide replacement of `require`/`requireNotNull` or money-path migration.

## Phase c: measured generic-JDK mapper demotion

The shared mappers for `IllegalArgumentException`, `IllegalStateException`, and
`NoSuchElementException` accept the per-service configuration property
`openbank.api.errors.generic-jdk-mappers.demote`. Its default is `false`; no
service configuration enables it in the phase-c foundation. While disabled, the
legacy status, code, message, and response headers remain unchanged.

A service may opt in only after its raw
`openbank_api_generic_exception_mapper_fired_total` series have been inspected
and every concrete `thrown` class has been triaged. With the property set to
`true`, these three mappers return HTTP 500 with code `INTERNAL_ERROR`, the
constant message `Internal server error`, and a JSON content type. The original
exception message is not exposed. The counter retains the `mapped`, concrete
`thrown`, and actual returned `status` labels.

The `openbank:api_generic_exception_mapper_fired:rate5m` recording rule
aggregates the rate by `service`, `mapped`, `thrown`, and `status`. The fleet
PodMonitor creates `service` from the pod's `app.kubernetes.io/name` label, and
the scrape-coverage gate rejects removal of that mapping. The
`openbank-error-model` Grafana dashboard shows that rate, the one-hour increase,
and the services with raw counter series. No series means **not measured**, not
zero. A later service opt-in must also assess its availability-SLO effect;
neither a live counter reading nor an SLO change is part of the foundation.

The configuration is constructor-injected without a Kotlin default value. Each
mapper retains a public no-argument constructor that selects the legacy behavior
for direct unit-test construction, while Quarkus uses the annotated constructor
and its `defaultValue = "false"` in a real service. Both paths are covered by
unit and real-HTTP tests.

## Downstream REST client failures

A REST client exception that a service does not catch reaches the shared
`WebApplicationException` mapper. The mapper logs it (warning for 4xx, error for
5xx) and returns the constant message `Downstream request failed`; the client's
own message is not returned. Other failures with status 500 or above that reach
the mapper are logged too. An exception that already carries a response entity
does not reach the mapper.

A client failure is recognised by the Quarkus REST client's marker interface, so
an exception built by a service's own `ResponseExceptionMapper` is not covered;
that service must map it.

The downstream status is relayed to the caller by default. A service can set
`openbank.api.errors.downstream.as-bad-gateway=true` to answer 502 instead.
Before enabling it, check whether the service's callers depend on the relayed
status.
