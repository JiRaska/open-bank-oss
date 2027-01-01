// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.sepa.application.port.out.AccountStandingLookup
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** How the rail reads account-service's standing. `AccountStandingPactConsumerTest` pins the wire shape. */
class AccountStandingMappingTest {
    private val mapper = jacksonObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    private val unavailable = AccountStandingLookup.Unavailable(UnavailableCause.MISSING_DATA)

    private fun lookup(standing: String?, id: UUID = ACCOUNT_ID, status: String = "ACTIVE"): AccountStandingLookup {
        val field = standing?.let { ""","standing":$it""" }.orEmpty()
        val json = """{"id":"$id","partyId":"${UUID.randomUUID()}","status":"$status"$field}"""
        return mapper.readValue(json, AccountDto::class.java).toStandingLookup(ACCOUNT_ID)
    }

    @Test
    fun `an account in good standing may be debited`() {
        assertThat(lookup("""{"mayDebit":true,"mayCredit":true,"reason":null,"restrictionReason":null}"""))
            .isEqualTo(AccountStandingLookup.Known(mayDebit = true))
    }

    @Test
    fun `a frozen, closed, dormant, pending or restricted account may not be debited`() {
        val refused = listOf("FROZEN", "CLOSED", "DORMANT", "PENDING_ACTIVATION").map {
            """{"mayDebit":false,"mayCredit":false,"reason":"ACCOUNT_$it","restrictionReason":null}"""
        } + """{"mayDebit":false,"mayCredit":true,"reason":"ACCOUNT_FROZEN","restrictionReason":"ACCOUNT_RESTRICTED"}"""

        assertThat(refused.map { lookup(it) }).containsOnly(AccountStandingLookup.Known(mayDebit = false))
    }

    @Test
    fun `a standing that could not be established is no answer`() {
        assertThat(lookup(NOT_ESTABLISHED)).isEqualTo(unavailable)
    }

    @Test
    fun `an account that is not active is refused although its restrictions are unknown`() {
        for (status in listOf("FROZEN", "CLOSED", "DORMANT", "PENDING_ACTIVATION")) {
            assertThat(lookup(NOT_ESTABLISHED, status = status))
                .isEqualTo(AccountStandingLookup.Known(mayDebit = false))
        }
        assertThat(lookup(NOT_ESTABLISHED, id = UUID.randomUUID(), status = "CLOSED")).isEqualTo(unavailable)
    }

    @Test
    fun `an answer without standing or for another account is no answer`() {
        assertThat(lookup(null)).isEqualTo(unavailable)
        assertThat(lookup("{}")).isEqualTo(unavailable)
        assertThat(lookup("""{"mayCredit":true}""")).isEqualTo(unavailable)
        assertThat(lookup("""{"mayDebit":true}""", id = UUID.randomUUID())).isEqualTo(unavailable)
    }

    private companion object {
        const val NOT_ESTABLISHED =
            """{"mayDebit":false,"reason":"ACCOUNT_FROZEN","restrictionReason":"ACCOUNT_RESTRICTION_UNKNOWN"}"""
        val ACCOUNT_ID: UUID = UUID.fromString("11111111-2222-4333-8444-555555555555")
    }
}
