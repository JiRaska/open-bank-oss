// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.tax

import com.openbank.interest.domain.tax.TaxProfile
import com.openbank.interest.domain.tax.TaxResidency
import com.openbank.interest.domain.tax.TaxpayerType
import com.openbank.interest.infrastructure.client.AccountServiceClient
import com.openbank.interest.infrastructure.client.PartyAmlProfileClientResponse
import com.openbank.interest.infrastructure.client.PartyDetailClientResponse
import com.openbank.interest.infrastructure.client.PartyServiceClient
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import jakarta.enterprise.inject.Instance
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID

/**
 * Unit tests for [PartyTaxProfileProvider] — the ADR-0033 §C fast-follow that resolves the
 * withholding profile from party-owned facts (ADR-0339 B). The contract under test is the
 * port's: **never propagate a resolution failure** — every 404/422/timeout/5xx resolves to
 * the fiscally conservative default, because an over-withholding is correctable by the
 * taxpayer and an under-withholding is a bank liability.
 *
 * The account leg answers at the GENERATED client's boundary (ADR-0319): the mocked
 * `getAccount` returns the raw JAX-RS `Response` the generated `AccountsApi` declares, and the
 * ADR-0319 facade classifies it — a 404 `Response` is [com.openbank.clients.account.AccountLookup.NotFound],
 * which the provider resolves to the fail-safe exactly like any other account-service failure.
 */
class PartyTaxProfileProviderTest {

    private val accountClient = mockk<AccountServiceClient>()
    private val partyClient = mockk<PartyServiceClient>()
    private val registry = SimpleMeterRegistry()
    private val registryInstance = mockk<Instance<MeterRegistry>> {
        every { isResolvable } returns true
        every { get() } returns registry
    }

    private val provider = PartyTaxProfileProvider(accountClient, partyClient, registryInstance)

    private val accountId: UUID = UUID.randomUUID()
    private val partyId: UUID = UUID.randomUUID()

    @BeforeEach
    fun reset() {
        clearMocks(accountClient, partyClient)
        registry.clear()
    }

    // --- The three resolution paths --------------------------------------------------------------

    @Test
    fun `CZ-only residencies resolve to a resident individual`() {
        stubAccount(partyId)
        stubParty("INDIVIDUAL")
        every { partyClient.getAmlProfile(partyId) } returns Uni.createFrom().item(
            PartyAmlProfileClientResponse(taxResidencies = listOf("CZ"), usPerson = false),
        )

        val profile = provider.resolve(accountId).await().indefinitely()

        assertThat(profile.taxpayerType).isEqualTo(TaxpayerType.INDIVIDUAL)
        assertThat(profile.residency).isEqualTo(TaxResidency.RESIDENT)
        assertThat(profile.treatyRate).isNull()
        assertThat(profile.exemptCode).isNull()
        assertThat(failSafeCount()).isZero()
    }

    @Test
    fun `any non-CZ residency resolves to a non-resident individual`() {
        stubAccount(partyId)
        stubParty("INDIVIDUAL")
        every { partyClient.getAmlProfile(partyId) } returns Uni.createFrom().item(
            PartyAmlProfileClientResponse(taxResidencies = listOf("CZ", "DE"), usPerson = false),
        )

        val profile = provider.resolve(accountId).await().indefinitely()

        assertThat(profile.residency).isEqualTo(TaxResidency.NON_RESIDENT)
        assertThat(failSafeCount()).isZero()
    }

    @Test
    fun `a non-individual party resolves to legal entity without touching the AML profile`() {
        stubAccount(partyId)
        stubParty("COMPANY")

        val profile = provider.resolve(accountId).await().indefinitely()

        assertThat(profile.taxpayerType).isEqualTo(TaxpayerType.LEGAL_ENTITY)
        verify(exactly = 0) { partyClient.getAmlProfile(any()) }
        assertThat(failSafeCount()).isZero()
    }

    @Test
    fun `sole trader and trust follow the legal-entity path`() {
        for (type in listOf("SOLE_TRADER", "TRUST")) {
            clearMocks(accountClient, partyClient)
            stubAccount(partyId)
            stubParty(type)

            val profile = provider.resolve(accountId).await().indefinitely()

            assertThat(profile.taxpayerType).isEqualTo(TaxpayerType.LEGAL_ENTITY)
            verify(exactly = 0) { partyClient.getAmlProfile(any()) }
        }
    }

    // --- Fail-safe: every failure resolves to the conservative default ---------------------------

    @Test
    fun `account without a partyId fails safe`() {
        stubAccount(null)

        val profile = provider.resolve(accountId).await().indefinitely()

        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
        assertThat(failSafeCount()).isEqualTo(1.0)
        verify(exactly = 0) { partyClient.getParty(any()) }
        verify(exactly = 0) { partyClient.getAmlProfile(any()) }
    }

    @Test
    fun `account lookup 404 fails safe`() {
        every { accountClient.getAccount(accountId) } returns Uni.createFrom().item(notFoundResponse())

        val profile = assertDoesNotThrow { provider.resolve(accountId).await().indefinitely() }

        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
        assertThat(failSafeCount()).isEqualTo(1.0)
        verify(exactly = 0) { partyClient.getParty(any()) }
        verify(exactly = 0) { partyClient.getAmlProfile(any()) }
    }

    @Test
    fun `party lookup 404 fails safe`() {
        stubAccount(partyId)
        every { partyClient.getParty(partyId) } returns httpFailure(404)

        val profile = provider.resolve(accountId).await().indefinitely()

        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
        assertThat(failSafeCount()).isEqualTo(1.0)
    }

    @Test
    fun `undeclared AML profile fails safe to withholding`() {
        stubAccount(partyId)
        stubParty("INDIVIDUAL")
        every { partyClient.getAmlProfile(partyId) } returns httpFailure(404)

        val profile = provider.resolve(accountId).await().indefinitely()

        // Never under-withhold: no declaration means the conservative CZ-resident-individual default,
        // not a pass-through.
        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
        assertThat(failSafeCount()).isEqualTo(1.0)
    }

    @Test
    fun `AML profile 422 fails safe`() {
        stubAccount(partyId)
        stubParty("INDIVIDUAL")
        every { partyClient.getAmlProfile(partyId) } returns httpFailure(422)

        val profile = provider.resolve(accountId).await().indefinitely()

        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
    }

    @Test
    fun `an upstream transport failure fails safe without throwing`() {
        stubAccount(partyId)
        stubParty("INDIVIDUAL")
        every { partyClient.getAmlProfile(partyId) } returns
            Uni.createFrom().failure(RuntimeException("connection reset"))

        val profile = assertDoesNotThrow { provider.resolve(accountId).await().indefinitely() }

        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
        assertThat(failSafeCount()).isEqualTo(1.0)
    }

    @Test
    fun `a missing or unrecognised party type fails safe to withholding, never to legal entity`() {
        for (type in listOf(null, "", "PARTNERSHIP")) {
            clearMocks(accountClient, partyClient)
            registry.clear()
            stubAccount(partyId)
            every { partyClient.getParty(partyId) } returns Uni.createFrom().item(
                PartyDetailClientResponse(id = partyId, partyType = type),
            )

            val profile = provider.resolve(accountId).await().indefinitely()

            assertThat(profile).describedAs("partyType=%s", type).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
            assertThat(failSafeCount()).isEqualTo(1.0)
        }
    }

    @Test
    fun `a resolution that never answers fails safe within the deadline instead of propagating`() {
        stubAccount(partyId)
        stubParty("INDIVIDUAL")
        every { partyClient.getAmlProfile(partyId) } returns Uni.createFrom().nothing()

        val profile = assertDoesNotThrow {
            provider.resolve(accountId).await().atMost(java.time.Duration.ofSeconds(10))
        }

        assertThat(profile).isEqualTo(TaxProfile.FAIL_SAFE_DEFAULT)
        assertThat(failSafeCount()).isEqualTo(1.0)
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private fun stubAccount(partyId: UUID?) {
        val party = partyId?.let { """"partyId":"$it"""" } ?: """"partyId":null"""
        every { accountClient.getAccount(accountId) } returns Uni.createFrom().item(
            okResponse("""{"id":"$accountId",$party,"status":"ACTIVE"}"""),
        )
    }

    private fun stubParty(type: String) {
        every { partyClient.getParty(partyId) } returns Uni.createFrom().item(
            PartyDetailClientResponse(id = partyId, partyType = type),
        )
    }

    private fun <T> httpFailure(status: Int): Uni<T> = Uni.createFrom().failure(
        WebApplicationException(Response.status(status).build()),
    )

    /** A 2xx `Response` whose body the ADR-0319 facade reads off the stream. */
    private fun okResponse(body: String): Response {
        val response = mockk<Response>()
        every { response.status } returns 200
        every { response.hasEntity() } returns true
        every { response.readEntity(InputStream::class.java) } returns ByteArrayInputStream(body.toByteArray())
        every { response.close() } returns Unit
        return response
    }

    /** A plain 404 `Response` — the facade classifies it as NotFound. */
    private fun notFoundResponse(): Response {
        val response = mockk<Response>()
        every { response.status } returns 404
        every { response.close() } returns Unit
        return response
    }

    private fun failSafeCount(): Double =
        registry.find("openbank.interest.tax_profile_resolution.fail_safe.total").counter()?.count() ?: 0.0
}
