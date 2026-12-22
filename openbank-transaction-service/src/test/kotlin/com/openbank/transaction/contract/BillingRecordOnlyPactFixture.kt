// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.contract

import com.github.tomakehurst.wiremock.client.WireMock.get
import com.github.tomakehurst.wiremock.client.WireMock.okJson
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.openbank.transaction.integration.LedgerWireMockResource
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken

// Public on purpose: `providerPactTest` compiles the *ProviderVerificationTest classes as their own
// Kotlin module and sees this file only as compiled test output, where `internal` is inaccessible.
const val BILLING_RECORD_ONLY_STATE = "a posted billing fee journal is available"

/** Shared by the git-pact and broker replay so both test the same verified producer identity. */
object BillingRecordOnlyPactFixture {
    fun identity(): QuarkusSecurityIdentity {
        val name = "service-account-openbank-billing"
        val jwt = object : JsonWebToken {
            private val claims = mapOf(
                "azp" to "openbank-billing",
                "preferred_username" to name,
                "sub" to "pact-billing",
            )

            override fun getName(): String = name

            override fun getClaimNames(): Set<String> = claims.keys

            @Suppress("UNCHECKED_CAST")
            override fun <T : Any?> getClaim(claimName: String): T = claims[claimName] as T
        }
        return QuarkusSecurityIdentity.builder().setPrincipal(jwt).addRole("ROLE_API").build()
    }

    fun postedJournal() {
        LedgerWireMockResource.server.stubFor(
            get(urlEqualTo("/api/v1/journals/12300000-0000-0000-0000-000000000002")).willReturn(
                okJson(
                    """
                    {
                      "id":"12300000-0000-0000-0000-000000000002",
                      "transactionId":"12300000-0000-0000-0000-000000000001",
                      "status":"POSTED","entryDate":"2026-07-26","valueDate":"2026-07-26",
                      "createdAt":"2026-07-26T00:00:00Z","synthetic":true,
                      "origin":{"submitter":"service-account-openbank-billing"},
                      "lines":[
                        {"id":"12300000-0000-0000-0000-000000000004","sequence":1,
                         "glAccountId":"12300000-0000-0000-0000-000000000005","side":"DEBIT",
                         "amount":4.20,"currencyCode":"CZK","baseAmount":4.20,"baseCurrencyCode":"CZK",
                         "subAccountId":"12300000-0000-0000-0000-000000000003"},
                        {"id":"12300000-0000-0000-0000-000000000006","sequence":2,
                         "glAccountId":"12300000-0000-0000-0000-000000000007","side":"CREDIT",
                         "amount":4.20,"currencyCode":"CZK","baseAmount":4.20,"baseCurrencyCode":"CZK"}
                      ]
                    }
                    """.trimIndent(),
                ),
            ),
        )
    }
}
