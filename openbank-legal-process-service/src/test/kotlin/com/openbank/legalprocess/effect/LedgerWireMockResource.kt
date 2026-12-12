// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.legalprocess.effect

import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.core.WireMockConfiguration.options
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager

/**
 * A ledger and a token endpoint on one WireMock. The token endpoint answers only the
 * client_credentials grant of `openbank-legal-process` with the test secret, so a call made under
 * any other client identity (the shared default client, a missing secret) never gets a bearer.
 */
class LedgerWireMockResource : QuarkusTestResourceLifecycleManager {
    private var configureSecret = true

    override fun init(initArgs: Map<String, String>) {
        configureSecret = initArgs["secret"] != "absent"
    }

    override fun start(): Map<String, String> {
        val server = WireMockServer(options().dynamicPort()).also { it.start() }
        SERVER = server
        server.stubFor(
            post(urlEqualTo("/token"))
                .withFormParam("grant_type", com.github.tomakehurst.wiremock.client.WireMock.equalTo("client_credentials"))
                .withBasicAuth("openbank-legal-process", TEST_SECRET)
                .willReturn(
                    aResponse().withHeader("Content-Type", "application/json")
                        .withBody("""{"access_token":"$TOKEN","token_type":"Bearer","expires_in":300}"""),
                ),
        )
        val base = "http://localhost:${server.port()}"
        return buildMap {
            put("quarkus.rest-client.ledger-service.url", base)
            put("quarkus.oidc-client.ledger-restriction.auth-server-url", base)
            put("quarkus.oidc-client.ledger-restriction.discovery-enabled", "false")
            put("quarkus.oidc-client.ledger-restriction.token-path", "/token")
            put("quarkus.oidc-client.ledger-restriction.credentials.secret", if (configureSecret) TEST_SECRET else "")
            // The relay is driven explicitly by the tests.
            put("legal.restriction.relay.every", "1h")
        }
    }

    override fun stop() {
        SERVER?.stop()
    }

    companion object {
        const val TEST_SECRET = "test-only-ledger-restriction-secret"
        const val TOKEN = "legal-process-ledger-token"

        @Volatile
        var SERVER: WireMockServer? = null
    }
}
