// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.openbank.psd2.application.port.out.ConsentSnapshot
import com.openbank.psd2.application.port.out.NewConsent
import com.openbank.psd2.application.port.out.UpstreamUnavailableException
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The adapter reports consent-service's own answer, or that there is none. It never invents one. */
class RestConsentServiceClientTest {

    private val rest = mockk<ConsentServiceRestClient>()
    private val adapter = RestConsentServiceClient(ConsentServiceGateway(rest))

    private val response = ConsentRestResponse(
        id = "consent-1",
        partyId = "party-9",
        granteeId = "tpp-1",
        granteeType = "TPP",
        status = "REVOKED",
        scopes = setOf("ACCOUNTS_READ"),
        accountIbans = null,
        validTo = OffsetDateTime.parse("2026-03-01T00:00:00Z"),
    )

    @Test
    fun `getConsent maps the grantee, the scopes and the validity`(): Unit = runBlocking {
        every { rest.getById("consent-1") } returns Uni.createFrom().item(response)

        val snapshot = checkNotNull(adapter.getConsent("consent-1"))

        assertThat(snapshot.partyId).isEqualTo("party-9")
        assertThat(snapshot.granteeId).isEqualTo("tpp-1")
        assertThat(snapshot.granteeType).isEqualTo("TPP")
        assertThat(snapshot.status).isEqualTo("REVOKED")
        assertThat(snapshot.scopes).containsExactly("ACCOUNTS_READ")
        // No IBAN list means no account, never "all accounts".
        assertThat(snapshot.accountIbans).isEmpty()
        assertThat(snapshot.validTo).isEqualTo(response.validTo)
    }

    @Test
    fun `an unknown consent is null and every other error status is an outage`() {
        every { rest.getById("consent-1") } returns Uni.createFrom().failure(WebApplicationException(404))
        assertThat(runBlocking { adapter.getConsent("consent-1") }).isNull()

        listOf(401, 403, 500, 503).forEach { status ->
            every { rest.getById("consent-1") } returns Uni.createFrom().failure(WebApplicationException(status))
            assertThatThrownBy { runBlocking { adapter.getConsent("consent-1") } }
                .describedAs("HTTP %d", status)
                .isInstanceOf(UpstreamUnavailableException::class.java)
        }
    }

    @Test
    fun `validateConsent forwards the question and returns the provider's verdict`(): Unit = runBlocking {
        val body = slot<ValidateConsentRestRequest>()
        listOf(true, false).forEach { verdict ->
            every { rest.validate("consent-1", capture(body)) } returns
                Uni.createFrom().item(ConsentValidationRestResponse(valid = verdict, reason = null, code = null))

            assertThat(adapter.validateConsent("consent-1", "tpp-7", "BALANCES_READ", "CZ6508000000192000145399"))
                .isEqualTo(verdict)
        }
        assertThat(body.captured)
            .isEqualTo(ValidateConsentRestRequest("tpp-7", "BALANCES_READ", "CZ6508000000192000145399"))
    }

    @Test
    fun `an unanswered validation is an outage, not a refusal by the PSU`() {
        val gateway = mockk<ConsentServiceGateway>()
        coEvery { gateway.validate(any(), any()) } throws IllegalStateException("circuit open")

        assertThatThrownBy {
            runBlocking { RestConsentServiceClient(gateway).validateConsent("c", "t", "ACCOUNTS_READ", null) }
        }.isInstanceOf(UpstreamUnavailableException::class.java)
    }

    private val asked = NewConsent(
        partyId = "party-9",
        granteeId = "tpp-1",
        granteeName = "Synthetic Pay",
        scopes = setOf("ACCOUNTS_READ"),
        accountIbans = listOf("CZ6508000000192000145399"),
        validUntil = LocalDate.of(2026, 3, 1),
        redirectUri = null,
        requestId = "req-1",
    )

    @Test
    fun `a new consent names the owner, the grantee and the request it answers`(): Unit = runBlocking {
        val body = slot<CreateConsentRestRequest>()
        every { rest.create(capture(body)) } returns Uni.createFrom().item(response.copy(status = "PENDING_SCA"))

        assertThat(adapter.createConsent(asked)).isEqualTo("consent-1")

        assertThat(body.captured.partyId).isEqualTo("party-9")
        assertThat(body.captured.granteeType).isEqualTo("TPP")
        assertThat(body.captured.tppTransactionId).isEqualTo("req-1")
        // The last day counts in full, and is still the day that is shown.
        assertThat(body.captured.validTo).isEqualTo(OffsetDateTime.parse("2026-03-01T23:59:59Z"))
    }

    @Test
    fun `a consent that is born valid is an outage, not a receipt`() {
        every { rest.create(any()) } returns Uni.createFrom().item(response.copy(status = "ACTIVE"))

        assertThatThrownBy { runBlocking { adapter.createConsent(asked) } }
            .isInstanceOf(UpstreamUnavailableException::class.java)
    }

    @Test
    fun `a refused activation is an answer, any other error is an outage`() {
        val challenge = UUID.randomUUID()
        listOf(409, 422).forEach { status ->
            every { rest.activate("consent-1", challenge) } returns
                Uni.createFrom().failure(WebApplicationException(status))
            assertThatCode { runBlocking { adapter.activateConsent("consent-1", challenge) } }
                .doesNotThrowAnyException()
        }
        listOf(403, 404, 500, 503).forEach { status ->
            every { rest.activate("consent-1", challenge) } returns
                Uni.createFrom().failure(WebApplicationException(status))
            assertThatThrownBy { runBlocking { adapter.activateConsent("consent-1", challenge) } }
                .describedAs("HTTP %d", status)
                .isInstanceOf(UpstreamUnavailableException::class.java)
        }
    }

    @Test
    fun `a revocation that consent-service did not confirm is never reported as done`() {
        val snapshot = ConsentSnapshot(
            consentId = "consent-1",
            partyId = "party-9",
            granteeId = "tpp-1",
            granteeType = "TPP",
            status = "ACTIVE",
            scopes = emptySet(),
            accountIbans = emptyList(),
            validTo = response.validTo,
        )
        listOf(403, 409, 500).forEach { status ->
            every { rest.revoke("consent-1", "party-9", "tpp-1", any()) } returns
                Uni.createFrom().failure(WebApplicationException(status))
            assertThatThrownBy { runBlocking { adapter.revokeConsent(snapshot) } }
                .describedAs("HTTP %d", status)
                .isInstanceOf(UpstreamUnavailableException::class.java)
        }
    }
}
