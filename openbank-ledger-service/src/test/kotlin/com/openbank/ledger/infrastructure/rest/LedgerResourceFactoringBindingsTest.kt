// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.rest

import com.openbank.ledger.application.port.`in`.LedgerUseCase
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.domain.model.JournalBookingMode
import com.openbank.ledger.infrastructure.security.FactoringJournalBindings
import com.openbank.libs.web.SYNTHETIC_TAINT_PROPERTY
import com.openbank.libs.web.SyntheticTaintContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.container.ContainerRequestContext
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.util.Optional
import java.util.UUID

/** Every posting route runs the factoring check before the use case, and only for factoring. */
class LedgerResourceFactoringBindingsTest {

    private val seller = UUID.randomUUID()
    private val debtor = UUID.randomUUID()
    private val configured = FactoringJournalBindings(Optional.of(listOf("CREDIT:$seller", "DEBIT:$debtor")))
    private val unconfigured = FactoringJournalBindings(Optional.empty())
    private val ledger = mockk<LedgerUseCase>()
    private val posted = mutableListOf<PostJournalCommand>()

    /** The use case stops here: reaching it is the observable, not the response it would build. */
    private class Reached : RuntimeException()

    init {
        coEvery { ledger.postJournalWithOutcome(capture(posted)) } throws Reached()
    }

    private fun resource(client: String, bindings: FactoringJournalBindings): LedgerResource {
        val token = mockk<JsonWebToken>()
        every { token.name } returns "service-account-$client"
        every { token.subject } returns "subject-of-$client"
        every { token.getClaim<Any?>("azp") } returns client
        every { token.getClaim<Any?>("preferred_username") } returns "service-account-$client"
        val caller = mockk<SecurityIdentity>()
        every { caller.principal } returns token
        every { caller.isAnonymous } returns false
        return LedgerResource(Clock.systemUTC(), ledger, mockk(), mockk()).also {
            it.inject("callerIdentity", caller)
            it.inject("factoringBindings", bindings)
            it.inject("taintContext", SyntheticTaintContext())
        }
    }

    private fun LedgerResource.inject(field: String, value: Any) {
        LedgerResource::class.java.getDeclaredField(field).apply { isAccessible = true }.set(this, value)
    }

    private fun context(synthetic: Boolean): ContainerRequestContext {
        val context = mockk<ContainerRequestContext>()
        every { context.getProperty(SYNTHETIC_TAINT_PROPERTY) } returns synthetic
        return context
    }

    private fun line(side: String, account: UUID?) = PostJournalLineRequest(
        glAccountId = UUID.randomUUID(),
        side = side,
        amount = BigDecimal.ONE,
        currencyCode = "CZK",
        baseAmount = BigDecimal.ONE,
        baseCurrencyCode = "CZK",
        subAccountId = account,
    )

    private fun journal(debit: UUID?, credit: UUID?) = PostJournalRequest(
        idempotencyKey = "key",
        transactionId = UUID.randomUUID(),
        entryDate = "2026-12-18",
        valueDate = "2026-12-18",
        createdBy = UUID.randomUUID(),
        lines = listOf(line("DEBIT", debit), line("CREDIT", credit)),
    )

    private fun assertRefused(block: suspend () -> Unit) {
        assertThatThrownBy { runBlocking { block() } }.isInstanceOf(ForbiddenException::class.java)
        coVerify(exactly = 0) { ledger.postJournalWithOutcome(any()) }
    }

    private fun assertReached(block: suspend () -> Unit) {
        val before = posted.size
        assertThatThrownBy { runBlocking { block() } }.isInstanceOf(Reached::class.java)
        assertThat(posted).hasSize(before + 1)
    }

    @Test
    fun `factoring posts its configured accounts on both routes`() {
        val resource = resource("openbank-factoring", configured)
        assertReached { resource.postJournal(journal(null, seller), context(true)) }
        assertReached { resource.postSyntheticJournal(journal(debtor, null), context(true)) }
        assertThat(posted.map { it.synthetic }).containsOnly(true)
    }

    @Test
    fun `factoring is refused on both routes outside its accounts`() {
        val resource = resource("openbank-factoring", configured)
        assertRefused { resource.postJournal(journal(null, UUID.randomUUID()), context(true)) }
        assertRefused { resource.postSyntheticJournal(journal(seller, null), context(true)) }
    }

    @Test
    fun `factoring without a synthetic mark is refused`() {
        val resource = resource("openbank-factoring", configured)
        assertRefused { resource.postJournal(journal(null, seller), context(false)) }
    }

    @Test
    fun `factoring without configuration is refused`() {
        val resource = resource("openbank-factoring", unconfigured)
        assertRefused { resource.postJournal(journal(null, seller), context(true)) }
    }

    @Test
    fun `other callers post as before, whatever the factoring configuration says`() {
        listOf(configured, unconfigured).forEach { bindings ->
            val interest = resource("openbank-interest", bindings)
            assertReached { interest.postJournal(journal(UUID.randomUUID(), UUID.randomUUID()), context(false)) }
            assertThat(posted.last().synthetic).isFalse()
            val seed = resource("openbank-synthetic-ledger-seed", bindings)
            assertReached { seed.postSyntheticJournal(journal(null, UUID.randomUUID()), context(true)) }
            assertThat(posted.last().synthetic).isTrue()
        }
    }

    @Test
    fun `the attributed route of transaction-service is not affected`() {
        val booking = JournalBookingInput(UUID.randomUUID(), UUID.randomUUID(), JournalBookingMode.entries.first())
        val journal = journal(UUID.randomUUID(), UUID.randomUUID())
        val request = BookedJournalRequest(journal, booking, synthetic = false)
        val resource = resource("openbank-transaction", unconfigured)
        assertReached { resource.postBookedJournal(request, journal.idempotencyKey, context(false)) }
    }
}
