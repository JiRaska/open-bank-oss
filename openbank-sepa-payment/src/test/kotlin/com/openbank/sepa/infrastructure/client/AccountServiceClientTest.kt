// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import com.openbank.libs.fincrime.admission.UnavailableCause
import com.openbank.sepa.application.port.out.AccountStandingLookup
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.oidc.client.OidcClient
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.ProcessingException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

class AccountServiceClientTest {

    private fun lookupFailingWith(failure: Throwable): AccountServiceClient {
        val oidc = mockk<OidcClient> { every { tokens } returns Uni.createFrom().failure(failure) }
        val instance = mockk<Instance<OidcClient>> { every { get() } returns oidc }
        return AccountServiceClient(instance, "http://localhost:1")
    }

    @Test
    fun `a failed lookup leaves the party unresolved`(): Unit = runBlocking {
        assertThat(lookupFailingWith(IOException("down")).findPartyByAccountId(UUID.randomUUID())).isNull()
    }

    @Test
    fun `only the account lookup's own code says that the account does not exist`() {
        fun response(status: Int, body: () -> AccountErrorDto?) = mockk<Response> {
            every { this@mockk.status } returns status
            every { readEntity(AccountErrorDto::class.java) } answers { body() }
        }
        assertThat(response(404) { AccountErrorDto("ACCOUNT_NOT_FOUND") }.saysAccountNotFound()).isTrue()
        assertThat(response(404) { AccountErrorDto("NOT_FOUND") }.saysAccountNotFound()).isFalse()
        assertThat(response(404) { null }.saysAccountNotFound()).isFalse()
        assertThat(response(404) { throw ProcessingException("not json") }.saysAccountNotFound()).isFalse()
        assertThat(response(403) { AccountErrorDto("ACCOUNT_NOT_FOUND") }.saysAccountNotFound()).isFalse()
    }

    @Test
    fun `a failed standing lookup is no answer and a cancelled one stays cancelled`(): Unit = runBlocking {
        assertThat(lookupFailingWith(IOException("down")).debtorStanding(UUID.randomUUID()))
            .isEqualTo(AccountStandingLookup.Unavailable(UnavailableCause.DEPENDENCY_DOWN))
        val cancelled = runCatching {
            lookupFailingWith(CancellationException("stopping")).debtorStanding(UUID.randomUUID())
        }
        assertThat(cancelled.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `a cancelled lookup opens no case with the account id as the party`() {
        val aml = mockk<AmlServiceClient>()
        val adapter = AmlCaseAdapter(aml).also {
            it.self = it
            it.accounts = lookupFailingWith(CancellationException("stopping"))
        }
        val command = com.openbank.sepa.application.port.out.OpenAmlCaseCommand(
            idempotencyKey = "aml-cancelled",
            paymentId = UUID.randomUUID(),
            debtorAccountId = UUID.randomUUID(),
            customerReference = "Synthetic payer",
            riskLevel = com.openbank.libs.fincrime.AmlCaseSeverity.HIGH,
            alertCode = "SANCTIONS_HIT",
            alertDetail = "synthetic",
            matchedEntity = null,
        )

        assertThatThrownBy { runBlocking { adapter.openCase(command) } }
            .isInstanceOf(CancellationException::class.java)
        verify(exactly = 0) { aml.createCase(any(), any()) }
    }
}
