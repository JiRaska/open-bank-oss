# MalformedAcceptHeaderFilter: a bad `Accept` header is a 400, never a 500

`com.openbank.libs.web.MalformedAcceptHeaderFilter` (libs-runtime) sanitizes the request
`Accept` header before Quarkus REST negotiates a response content type. It is auto-registered
as a `@Provider` into every service that depends on libs-runtime (issue #17597).

## The defect it closes

An `Accept` header carrying no parseable media range — `;`, `@@@`, a bare `,` — made every
route answer HTTP 500, regardless of method and regardless of whether the route existed (a 404
or a 401 path 500'd too). RESTEasy Reactive's `MediaTypeHeaderDelegate` throws
`IllegalArgumentException: Failed to parse media type` from inside **response serialization**
(`ServerMediaType.negotiateProduces` reached through `ResponseWriterHandler`) — a stage that
runs *after* the JAX-RS `ExceptionMapper` phase. So the shared `IllegalArgumentExceptionMapper`
(which maps to 400 everywhere else) never sees it, and RESTEasy's last-resort handler emits a
bare 500 with an `Error id …` body. A typed `ExceptionMapper` cannot catch this; only a request
filter that runs before negotiation can.

## Behaviour

- It splits the `Accept` header into comma-separated ranges and tests each with
  `MediaType.valueOf`, which delegates to the same runtime delegate the server negotiates with.
- If every range parses, the header is left untouched — a legitimate but unsatisfiable `Accept`
  (for example `application/pdf` on a JSON-only route) still produces the correct 406.
- If some ranges parse and some do not, it keeps only the parseable ones.
- If none parse, or the header carries no range at all (`,`), it removes the `Accept` header.
  An absent `Accept` means "accept any media type" (RFC 7231 §5.3.2), so negotiation proceeds
  and the route answers normally.
- A malformed `Content-Type` is out of scope: that path already answers a clean 415.

## Why it must stay `@PreMatching`

A post-matching `ContainerRequestFilter` runs only after a resource method has matched, so an
unparseable `Accept` on a 404 or an auth-rejected path would still reach negotiation and 500.
`@PreMatching` runs before routing and authentication, so every surface — matched, unmatched,
or unauthenticated — is covered.

## How it is proven and kept proven

- `MalformedAcceptHeaderFilterTest` (libs-runtime) pins the sanitization decisions.
- `ContentNegotiationRobustnessIT` (openbank-clearing-simulator) drives real HTTP end to end:
  it reproduces the 500 on the pre-fix code and asserts 200 for malformed `Accept`, while 406
  (unsatisfiable `Accept`) and 415 (malformed `Content-Type`) stay intact.
- The fleet probe in `.github/scripts/fuzz-services.sh` (`cneg_probe`, the ADR-0386 Tier A
  deterministic layer) sends `Accept: ;`, `@@@` and `,` against each service and fails on any
  5xx. Schemathesis only generates spec-declared content types, so it cannot send a malformed
  `Accept` — this probe is the thing that stops the class from silently returning.
