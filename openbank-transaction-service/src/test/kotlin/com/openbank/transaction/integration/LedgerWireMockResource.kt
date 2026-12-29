// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.integration

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.absent
import com.github.tomakehurst.wiremock.client.WireMock.delete
import com.github.tomakehurst.wiremock.client.WireMock.equalTo
import com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import com.openbank.libs.synthetic.SyntheticTaint
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import java.util.UUID

// Stands in for every synchronous downstream the PaymentSaga touches over HTTP — the ledger
// service (POST /api/v1/journals), the balance-service cover legs (hold/debit/credit on the
// pockets, ADR-0024/0025), and the Keycloak token endpoint the oidc-client reactive filter
// calls — so the full saga -> HTTP path runs in tests without any live infra beyond the
// per-JVM Postgres/Kafka (issue #578). Before the balance cover legs were stubbed here the
// success path tried to reach a real balance-service at localhost:8103 (refused), failing the
// saga into compensation; the shared compose stack never ran balance either, so this gap was
// latent until per-job isolation removed the noise around it.
class LedgerWireMockResource : QuarkusTestResourceLifecycleManager {

    override fun start(): Map<String, String> {
        server = WireMockServer(options().dynamicPort())
        server.start()

        server.stubFor(
            post(urlEqualTo("/token")).willReturn(
                okJson("""{"access_token":"test-token","token_type":"Bearer","expires_in":300}"""),
            ),
        )
        stubLedgerSuccess()
        stubBalanceCoverSuccess()
        server.stubFor(
            com.github.tomakehurst.wiremock.client.WireMock.get(urlPathMatching("/api/v1/accounts/[^/]+"))
                .willReturn(
                    okJson(
                        """{"id":"{{request.pathSegments.[3]}}","partyId":"{{request.pathSegments.[3]}}",""" +
                            """"bookingContext":null,"standing":{"mayCredit":true}}""",
                    )
                        .withTransformers("response-template"),
                ),
        )

        val base = server.baseUrl()
        return mapOf(
            "quarkus.rest-client.ledger-service.url" to base,
            "quarkus.rest-client.account-service.url" to base,
            "quarkus.rest-client.balance-service.url" to base,
            "openbank.transaction.record-only.factoring-bindings" to "CREDIT:$FACTORING_POCKET",
            "quarkus.oidc-client.auth-server-url" to base,
            "quarkus.oidc-client.discovery-enabled" to "false",
            "quarkus.oidc-client.token-path" to "/token",
            "quarkus.oidc-client.client-id" to "openbank-services",
            "quarkus.oidc-client.credentials.secret" to "test-secret",
            "quarkus.oidc-client.grant.type" to "client",
            // #10486 batch 2: the ledger and balance-cover clients now mint from the NAMED client
            // `m2m` (openbank-transaction), so it needs the same stubbed token endpoint.
            "quarkus.oidc-client.m2m.auth-server-url" to base,
            "quarkus.oidc-client.m2m.discovery-enabled" to "false",
            "quarkus.oidc-client.m2m.token-path" to "/token",
            "quarkus.oidc-client.m2m.client-id" to "openbank-transaction",
            "quarkus.oidc-client.m2m.credentials.secret" to "test-secret",
            "quarkus.oidc-client.m2m.grant.type" to "client",
        )
    }

    override fun stop() {
        if (isStarted()) server.stop()
    }

    companion object {
        lateinit var server: WireMockServer

        fun isStarted() = ::server.isInitialized

        /** The one pocket the test configuration lets factoring record a CREDIT against. */
        const val FACTORING_POCKET = "f0000000-0000-4000-8000-000000000001"

        const val JOURNALS_PATH = "/api/v1/journals"
        const val SYNTHETIC_JOURNALS_PATH = "/api/v1/journals/synthetic"

        // balance-service cover endpoints (BalanceCoverRestClient): the saga only places and releases
        // the cover hold now — booked debit/credit moved to the ledger projection (ADR-0039 Phase D-2).
        // Path params are matched by regex so any account/hold UUID stubs.
        private const val HOLDS_PATH = "/api/v1/balances/[^/]+/holds"
        private const val RELEASE_HOLD_PATH = "/api/v1/balances/holds/[^/]+"

        fun stubLedgerSuccess() {
            val posted =
                """{"id":"b0000000-0000-0000-0000-000000000001",""" +
                    """"transactionId":"00000000-0000-0000-0000-000000000000",""" +
                    """"status":"POSTED"}"""
            server.stubFor(
                post(urlEqualTo(JOURNALS_PATH)).willReturn(
                    okJson(posted).withStatus(201),
                ),
            )
            server.stubFor(
                post(urlEqualTo(SYNTHETIC_JOURNALS_PATH))
                    .withHeader(SyntheticTaint.KAFKA_HEADER, equalTo(SyntheticTaint.TRUE_VALUE))
                    .willReturn(okJson(posted).withStatus(201)),
            )
        }

        fun stubLedgerServerError() {
            server.stubFor(
                post(urlEqualTo(JOURNALS_PATH)).willReturn(
                    aResponse().withStatus(500).withHeader("Content-Type", "application/json").withBody("{}"),
                ),
            )
        }

        fun stubSyntheticCoverSuccess(accountId: UUID, referenceId: UUID) {
            val reference = referenceId.toString()
            server.stubFor(
                post(urlEqualTo("/api/v1/balances/$accountId/holds/synthetic"))
                    .withHeader("Idempotency-Key", equalTo(reference))
                    .withRequestBody(matchingJsonPath("$.referenceId", equalTo(reference)))
                    .willReturn(okJson("""{"id":"${UUID.randomUUID()}","synthetic":true}""").withStatus(201)),
            )
        }

        fun verifyScopedCoverRequest(accountId: UUID, referenceId: UUID, synthetic: Boolean) {
            val ordinary = "/api/v1/balances/$accountId/holds"
            val scoped = "$ordinary/synthetic"
            val reference = referenceId.toString()
            val body = matchingJsonPath("$.referenceId", equalTo(reference))
            server.verify(
                1,
                postRequestedFor(urlEqualTo(if (synthetic) scoped else ordinary))
                    .withHeader("Idempotency-Key", if (synthetic) equalTo(reference) else absent())
                    .withRequestBody(body),
            )
            server.verify(
                0,
                postRequestedFor(urlEqualTo(if (synthetic) ordinary else scoped)).withRequestBody(body),
            )
        }

        // Happy-path stubs for the balance-service cover legs: placeHold/releaseHold echo a hold id.
        fun stubBalanceCoverSuccess() {
            server.stubFor(
                post(urlPathMatching(HOLDS_PATH)).willReturn(
                    okJson("""{"id":"c0000000-0000-0000-0000-000000000001"}"""),
                ),
            )
            server.stubFor(
                delete(urlPathMatching(RELEASE_HOLD_PATH)).willReturn(
                    okJson("""{"id":"c0000000-0000-0000-0000-000000000001"}"""),
                ),
            )
        }
    }
}
