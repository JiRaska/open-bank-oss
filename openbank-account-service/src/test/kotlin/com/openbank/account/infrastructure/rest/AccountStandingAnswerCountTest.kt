// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.rest

import com.openbank.account.application.port.`in`.AccountUseCase
import com.openbank.account.application.port.out.AccountRestrictionCoverage
import com.openbank.account.application.port.out.AccountRestrictionProjection
import com.openbank.account.application.port.out.AccountStandingAnswerMetrics
import com.openbank.account.application.usecase.AccountRestrictionStandingService
import com.openbank.account.domain.model.Account
import com.openbank.account.domain.model.AccountStatus
import com.openbank.account.domain.model.AccountType
import com.openbank.account.domain.model.restriction.AccountRestriction
import com.openbank.account.infrastructure.observability.MicrometerAccountStandingAnswerMetrics
import com.openbank.account.infrastructure.rest.dto.AccountResponse
import com.openbank.libs.api.pagination.CursorPage
import com.openbank.libs.api.pagination.PageInfo
import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.libs.domain.account.Iban
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.Restriction
import com.openbank.libs.restriction.RestrictionAmount
import com.openbank.libs.restriction.RestrictionDisposition
import com.openbank.libs.restriction.RestrictionIdentity
import com.openbank.libs.restriction.RestrictionScope
import com.openbank.libs.restriction.RestrictionSource
import com.openbank.libs.restriction.TippingOffClass
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.runtime.Startup
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.eclipse.microprofile.jwt.JsonWebToken
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** The counter says what a caller was told, so each case checks the answer and the count together. */
class AccountStandingAnswerCountTest {
    private val now = Instant.parse("2026-12-26T12:00:00Z")
    private val accountId = UUID.randomUUID()
    private val owner = UUID.randomUUID()
    private val registry = SimpleMeterRegistry()

    @Test
    fun `an active account without a restriction counts true and true`(): Unit = runBlocking {
        val r = resource()

        assertThat(r.read().standing.mayDebit).isTrue()
        assertThat((r.getAccountByIban("CZ1", null).entity as AccountResponse).standing.mayCredit).isTrue()

        assertThat(counted()).containsExactlyEntriesOf(mapOf("active/true/true" to 2.0))
    }

    @Test
    fun `a restricted account counts what was returned`(): Unit = runBlocking {
        val standing = resource(restrictions = listOf(fullRestriction())).read().standing

        assertThat(standing.mayDebit).isFalse()
        assertThat(standing.mayCredit).isTrue()
        assertThat(counted()).containsExactlyEntriesOf(mapOf("active/false/true" to 1.0))
    }

    @Test
    fun `an account that is not active counts its own standing`(): Unit = runBlocking {
        resource(status = AccountStatus.CLOSED).read()

        assertThat(counted()).containsExactlyEntriesOf(mapOf("closed/false/false" to 1.0))
    }

    @Test
    fun `standing that cannot be established counts as unavailable and not as false`(): Unit = runBlocking {
        assertThat(resource(verifiedAt = null).read().standing.mayDebit).isFalse()
        assertThat(resource(verifiedAt = now.minusSeconds(301)).read().standing.mayDebit).isFalse()
        assertThat(resource(projectionFails = true).read().standing.mayDebit).isFalse()

        assertThat(counted()).containsExactlyEntriesOf(mapOf("active/unavailable/unavailable" to 3.0))
    }

    @Test
    fun `a refused read and a failed read count nothing`(): Unit = runBlocking {
        assertThat(resource().getAccount(accountId, UUID.randomUUID()).status).isEqualTo(404)
        assertThatThrownBy { runBlocking { resource(accountReadFails = true).getAccount(accountId, null) } }
            .isInstanceOf(IllegalStateException::class.java)

        assertThat(counted()).isEmpty()
    }

    @Test
    fun `a list answers with standing and counts nothing`(): Unit = runBlocking {
        val response = resource().listAccounts(owner, 20, null, null)

        assertThat(response.status).isEqualTo(200)
        assertThat(counted()).isEmpty()
    }

    @Test
    fun `a failing metric does not fail the read`(): Unit = runBlocking {
        val r = resource(metrics = { _, _ -> error("registry is closed") })

        assertThat(r.getAccount(accountId, null).status).isEqualTo(200)
        assertThat(r.read().standing.mayDebit).isTrue()
    }

    @Test
    fun `every series exists at zero before the first read and carries only bounded labels`() {
        assertThat(MicrometerAccountStandingAnswerMetrics::class.java).hasAnnotation(Startup::class.java)
        MicrometerAccountStandingAnswerMetrics(registry)

        val series = registry.find(METRIC).counters()
        assertThat(series).hasSize(AccountStatus.entries.size * ANSWERS)
        assertThat(series).allSatisfy { counter ->
            assertThat(counter.count()).isZero()
            assertThat(counter.id.tags.map { it.key })
                .containsExactlyInAnyOrder("service", "account_status", "may_debit", "may_credit")
        }
    }

    private suspend fun AccountResource.read() = getAccount(accountId, null).entity as AccountResponse

    private fun counted(): Map<String, Double> = registry.find(METRIC).counters()
        .filter { it.count() > 0 }
        .associate { c -> LABELS.joinToString("/") { c.id.getTag(it).orEmpty() } to c.count() }

    @Suppress("LongParameterList")
    private fun resource(
        status: AccountStatus = AccountStatus.ACTIVE,
        restrictions: List<AccountRestriction> = emptyList(),
        verifiedAt: Instant? = now,
        projectionFails: Boolean = false,
        accountReadFails: Boolean = false,
        metrics: AccountStandingAnswerMetrics = MicrometerAccountStandingAnswerMetrics(registry),
    ): AccountResource {
        val account = account(status)
        val useCase = mockk<AccountUseCase>()
        if (accountReadFails) {
            coEvery { useCase.getAccount(any()) } throws IllegalStateException("no read")
        } else {
            coEvery { useCase.getAccount(any()) } returns account
        }
        coEvery { useCase.getAccountByIban(any()) } returns account
        coEvery { useCase.listAccounts(any()) } returns
            CursorPage(listOf(account), PageInfo(limit = 20, hasNextPage = false))
        val projection = mockk<AccountRestrictionProjection>()
        if (projectionFails) {
            coEvery { projection.findForAccounts(any()) } throws IllegalStateException("no projection")
        } else {
            coEvery { projection.findForAccounts(any()) } returns mapOf(accountId to restrictions)
        }
        val coverage = mockk<AccountRestrictionCoverage>()
        coEvery { coverage.verifiedAt() } returns verifiedAt
        val standing = AccountRestrictionStandingService(projection, coverage, Clock.fixed(now, ZoneOffset.UTC))
        return AccountResource(useCase, mockk(), mockk(), standing, Duration.ofMinutes(5)).also {
            it.identity = staff
            it.customerContext =
                CustomerContextResolver(staff, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
            it.standingAnswers = metrics
        }
    }

    private fun account(status: AccountStatus) = Account(
        id = accountId,
        accountNumber = Iban.of("CZ6508000000192000145399"),
        accountType = AccountType.CURRENT,
        partyId = owner,
        productId = UUID.randomUUID(),
        currency = CurrencyCode.CZK,
        status = status,
        openedAt = now,
        closedAt = null,
        version = 0L,
    )

    private fun fullRestriction() = AccountRestriction(
        restriction = Restriction(
            identity = RestrictionIdentity(
                restrictionId = UUID.randomUUID(),
                source = RestrictionSource.OPERATOR,
                scope = RestrictionScope.Account(accountId),
            ),
            revision = 1,
            disposition = RestrictionDisposition.HOLD,
            amount = RestrictionAmount.Full,
            protectedAmount = null,
            tippingOff = TippingOffClass.NONE,
            contentSha256 = "0".repeat(64),
        ),
        watermark = now,
        projectedAt = now,
    )

    private val staff: SecurityIdentity = QuarkusSecurityIdentity.builder()
        .setPrincipal(
            mockk<JsonWebToken> {
                every { name } returns "alice"
                every { subject } returns "5f0c2a8e"
                every { getClaim<Any?>("azp") } returns "openbank-admin-ui"
                every { getClaim<Any?>("preferred_username") } returns "alice"
            },
        ).build()

    private companion object {
        const val METRIC = MicrometerAccountStandingAnswerMetrics.ANSWERS_METRIC
        const val ANSWERS = 5
        val LABELS = listOf("account_status", "may_debit", "may_credit")
    }
}
