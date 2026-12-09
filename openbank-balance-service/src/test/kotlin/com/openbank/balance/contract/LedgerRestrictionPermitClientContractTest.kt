// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.contract

import com.openbank.balance.application.port.out.LedgerPermitRevocation
import com.openbank.balance.infrastructure.client.LedgerRestrictionPermitClient
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.lang.reflect.Method

/** Literal wire-contract assertions; this is not a consumer pact requiring provider replay. */
class LedgerRestrictionPermitClientContractTest {
    @Test
    fun `restriction client targets the Ledger routes literally`() {
        assertThat(LedgerRestrictionPermitClient::class.java.getAnnotation(Path::class.java)?.value)
            .isEqualTo("/api/v1/ledger/restrictions")
        assertEndpoint("account", GET::class.java, "/accounts/{accountId}")
        assertEndpoint("issue", POST::class.java, "/permits")
        assertEndpoint("revoke", POST::class.java, "/permits/{transactionId}/revocation")
    }

    @Test
    fun `issue and revocation send an idempotency key`() {
        listOf("issue", "revoke").forEach { name ->
            val method = LedgerRestrictionPermitClient::class.java.declaredMethods.single { it.name == name }
            val headers = method.parameters.flatMap { parameter ->
                parameter.annotations.filterIsInstance<HeaderParam>().map(HeaderParam::value)
            }
            assertThat(headers).describedAs("%s headers", name).containsExactly("Idempotency-Key")
        }
    }

    @Test
    fun `revocation vocabulary matches the Ledger provider`() {
        assertThat(LedgerPermitRevocation.entries.map { it.name })
            .containsExactlyInAnyOrder("BOOKED", "REVOKED", "OPEN", "NONE")
    }

    private fun <T : Annotation> assertEndpoint(name: String, verb: Class<T>, path: String) {
        val method: Method = LedgerRestrictionPermitClient::class.java.declaredMethods.single { it.name == name }
        assertThat(method.getAnnotation(verb)).describedAs("%s HTTP verb", name).isNotNull()
        assertThat(method.getAnnotation(Path::class.java)?.value).describedAs("%s path", name).isEqualTo(path)
    }
}
