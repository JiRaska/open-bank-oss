# MalformedAcceptHeaderSanitizer: a bad `Accept` header is never a 500

`com.openbank.libs.web.MalformedAcceptHeaderSanitizer` (libs-runtime) sanitizes the request
`Accept` header before Quarkus negotiates a response content type. It registers a **Vert.x HTTP
request filter** (via `io.quarkus.vertx.http.runtime.filters.Filters`, at `Int.MAX_VALUE` priority)
into every service that depends on libs-runtime (issue #17597).

## The defect it closes

An `Accept` header carrying no parseable media range — `;`, `@@@`, a bare `,` — made every
route answer HTTP 500, regardless of method and regardless of whether the route existed (a 404,
a 405 and a 401 path 500'd too). Quarkus REST's `MediaTypeHeaderDelegate` throws
`IllegalArgumentException: Failed to parse media type` from inside **response serialization**
(`ServerMediaType.negotiateProduces` reached through `ResponseWriterHandler`) — a stage that runs
*after* the JAX-RS `ExceptionMapper` phase. So the shared `IllegalArgumentExceptionMapper` (which
maps to 400 everywhere else) never sees it, and RESTEasy's last-resort handler emits a bare 500
with an `Error id …` body. A typed `ExceptionMapper` cannot catch this; only a filter that runs
before negotiation can.

## Why a Vert.x filter, not a JAX-RS `@PreMatching` filter

The first fix (#17658) was a JAX-RS `@Provider @PreMatching ContainerRequestFilter` that mutated
the `ContainerRequestContext` headers. It was documented as covering "the routing 404 and the auth
401 alike" — **that claim was wrong**, and it shipped because the only end-to-end test drove a
matched 200 route. Measured live on openbank-delegation-service (2026-12-01) once the fix deployed:

```
/api/v1/info          (matched, @PermitAll)   Accept: ;  -> 200   (the @PreMatching filter worked here)
/api/v1/delegations   (secured)               Accept: ;  -> 500   (defect persisted)
/api/v1/anything      (routing 404)           Accept: ;  -> 500   (defect persisted)
```

A matched resource's response negotiates off the mutated JAX-RS request context, so the
`@PreMatching` mutation reached it. The **framework error responses** (404, 405, 401) negotiate off
the raw request headers, which that mutation never touched — so they still 500'd. Sanitizing at the
Vert.x HTTP layer, before routing, authentication and any negotiation, fixes the raw headers every
later stage reads, so it covers every path uniformly. It is registered at `Int.MAX_VALUE` priority
so it runs before the security handlers (the same mechanism and priority as
`openbank-mcp-service`'s path-canonical filter), which is what lets it also defuse the 401 path.

## Behaviour

- It splits the `Accept` header lines into comma-separated ranges and tests each with
  `MediaType.valueOf`, which delegates to the same runtime delegate the server negotiates with.
- If every range parses, the header is left untouched — a legitimate but unsatisfiable `Accept`
  (for example `application/pdf` on a JSON-only route) still produces the correct 406.
- If some ranges parse and some do not, it keeps only the parseable ones (verbatim, preserving
  q-values and ordering).
- If none parse, or the header carries no range at all (`,`), it removes the `Accept` header.
  An absent `Accept` means "accept any media type" (RFC 7231 §5.3.2), so negotiation proceeds
  and the route answers normally.
- A malformed `Content-Type` is out of scope: that path already answers a clean 415.

## How it is proven and kept proven

- `MalformedAcceptHeaderSanitizerTest` (libs-runtime) pins the sanitization decisions.
- `ContentNegotiationRobustnessIT` (openbank-clearing-simulator) drives real HTTP end to end and
  asserts no 5xx on **every** surface — the matched 200, a valid-but-unsatisfiable 406, a malformed
  `Content-Type` 415, AND the error paths that the first fix missed: a routing 404, a method-mismatch
  405 and a secured route without credentials. Those error-path cases are a RED regression against the
  old `@PreMatching`-only fix.
- The fleet probe in `.github/scripts/fuzz-services.sh` (`cneg_probe`, the ADR-0386 Tier A
  deterministic layer) sends `Accept: ;`, `@@@` and `,` against each service — against both a health
  route and a routing-404 path — and fails on any 5xx. Schemathesis only generates spec-declared
  content types, so it cannot send a malformed `Accept`; this probe is the thing that stops the class
  from silently returning.
