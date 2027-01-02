# Clearing Simulator API

NON-PRODUCTION scheme/clearing counterparty (ADR-0104 D2).

## Interface

The committed `src/main/resources/openapi.yaml` defines the API contract. Read `/q/openapi` on the running service for the exact paths, request bodies, responses, and contract version of its image.

Both pacs.008 and pacs.009 go through `validateAndRead` before the simulator makes a clearing
decision. The reader validates the full document against its XSD in one SAX pass and requires
a single transaction. A malformed tail or schema violation yields `RJCT` with reason `FF01`,
even if the first transaction was complete.

## Customer credit transfers (pacs.008)

`POST /api/v1/clearing/credit-transfers` returns a pacs.002 status report. For a valid, parsed
pacs.008, both settlement (`ACSC`) and rejection (`RJCT`) identify the submitted message in
`OrgnlGrpInf/OrgnlMsgId`, with `OrgnlMsgNmId=pacs.008.001.08`. `OrgnlEndToEndId` echoes the
original transaction reference, which can be shared by different transfers. Match the original
message identity as well as the transaction reference before acting on the status.

An invalid or unparseable pacs.008 receives `RJCT` with reason `FF01` and no original references:
that response does not establish which transfer was rejected. Upgrade and verify the simulator
before enabling callers that require the original message identity in every correlated answer.

## Bank-own credit transfers (pacs.009)

`POST /api/v1/clearing/fi-credit-transfers/{route}` accepts a bank-own financial-institution credit
transfer on the CERTIS, TARGET2 or SWIFT route. A repeated UETR is deduplicated and answers the
original acceptance. A transfer accepted for deferred settlement is settled later by the simulator.
`GET /api/v1/clearing/fi-credit-transfers/status/{uetr}` answers the current status; an unknown UETR
returns a typed not-found body that names the original message, so a caller can tell "never
received" from "not settled yet".

## Build identity

The generated `00-build` page in this same documentation index reports the release version, full source commit, and API contract version packaged in the running image. The index is available at `/q/openbank/docs`.

## Shared build dependencies

This service's `build.gradle.kts` does not list the dependencies every Quarkus service shares: the Quarkus BOM, quarkus-kotlin, RESTEasy Reactive with Jackson, SmallRye Health and OpenAPI, OIDC, the Micrometer Prometheus registry and config-yaml, plus the quarkus-junit5, AssertJ and REST Assured test libraries. The `openbank.quarkus-service` convention plugin in `build-logic` declares them. The resolved classpath is unchanged. `build.gradle.kts` lists only what this service adds.
