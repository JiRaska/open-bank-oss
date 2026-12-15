// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.shadow

import com.openbank.billing.InMemoryPins
import com.openbank.billing.application.port.out.AccountingClassSource
import com.openbank.billing.application.port.out.CatalogRevisionIrPort
import com.openbank.billing.application.port.out.ProductRevisionPort
import com.openbank.billing.application.port.out.RevisionIrCopyPort
import com.openbank.billing.application.port.out.RevisionTerms
import com.openbank.billing.application.port.out.StoredRevisionIr
import com.openbank.billing.application.usecase.FeeAssessmentService
import com.openbank.billing.application.usecase.FeeShadowComparator
import com.openbank.billing.application.usecase.IrFeeDecider
import com.openbank.billing.application.usecase.ProductIrFeeRefusedException
import com.openbank.billing.application.usecase.VerifiedRevisionResolver
import com.openbank.billing.domain.BillableFee
import com.openbank.billing.infrastructure.adapter.RestAccountContextPort
import com.openbank.billing.infrastructure.adapter.RestCatalogRevisionIrPort
import com.openbank.billing.infrastructure.adapter.RestProductRevisionPort
import com.openbank.billing.infrastructure.client.AccountDto
import com.openbank.billing.infrastructure.client.AccountRestClient
import com.openbank.billing.infrastructure.client.BalanceDto
import com.openbank.billing.infrastructure.client.BalanceRestClient
import com.openbank.billing.infrastructure.client.ProductCatalogRestClient
import com.openbank.billing.infrastructure.client.RevisionContentDto
import com.openbank.billing.infrastructure.client.RevisionDto
import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductIrParser
import com.openbank.libs.productrevision.HmacIrSigner
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * `decision-mode: ir` driven through the REAL account-context adapter: a balance outage must be retried
 * (thrown, nothing persisted), never a final INPUT_UNKNOWN skip; a product reading a fact billing never
 * supplies is refused up front as FACT_UNSUPPORTED.
 */
class IrDecisionAdapterPathTest {

    private val signer = HmacIrSigner(ShadowFixtures.SECRET.toByteArray(), "product-ir-publish")
    private val revisionId = UUID.randomUUID().toString()
    private val meters = SimpleMeterRegistry()

    private val balanceMinIr = ShadowFixtures.IR.replace(
        "{\"type\":\"comparison\",\"attribute\":\"BALANCE\",\"operator\":\"GTE\",\"threshold\":\"1000.00\",\"currency\":\"EUR\"}",
        "{\"type\":\"balanceMin\",\"window\":{\"days\":30},\"operator\":\"GTE\",\"amount\":\"1000.00\"}",
    )

    private val postingGuardIr = ShadowFixtures.IR.replace(
        "\"trigger\":\"FEE_MAINT\",\"action\"",
        "\"trigger\":\"FEE_MAINT\",\"when\":" + POSTING + ",\"action\"",
    )

    private val postingWaiverIr = ShadowFixtures.IR.replace(
        "{\"type\":\"comparison\",\"attribute\":\"BALANCE\",\"operator\":\"GTE\",\"threshold\":\"1000.00\",\"currency\":\"EUR\"}",
        POSTING,
    )

    private val turnoverIr = ShadowFixtures.IR.replace(
        "\"attribute\":\"BALANCE\",\"operator\":\"GTE\",\"threshold\":\"1000.00\",\"currency\":\"EUR\"",
        "\"attribute\":\"MONTHLY_TURNOVER\",\"operator\":\"GTE\",\"threshold\":\"1000.00\",\"currency\":\"EUR\"",
    )

    private fun service(balances: BalanceRestClient, json: String = ShadowFixtures.IR): FeeAssessmentService {
        val accounts = mockk<AccountRestClient>()
        every { accounts.getAccount("acc-1") } returns
            Uni.createFrom().item(AccountDto("acc-1", "prod-1", "EUR", "ACTIVE", openedAt = "2025-01-01T00:00:00Z"))
        val identity = ShadowFixtures.identity(revisionId, json)
        val stored = StoredRevisionIr(
            revisionId,
            true,
            ProductIrParser.parse(json).revisionHash,
            json,
            signer.sign(ShadowFixtures.pin(revisionId, json)),
            identity,
        )
        val copies = object : RevisionIrCopyPort {
            val rows = mutableMapOf<String, StoredRevisionIr>()
            override suspend fun find(revisionId: String) = rows[revisionId]
            override suspend fun store(copy: StoredRevisionIr) = rows.getOrPut(copy.revisionId) { copy }
        }
        val revisions = object : ProductRevisionPort {
            override suspend fun publishedRevisionIdFor(productId: String, effectiveAt: Instant?) = revisionId
            override suspend fun terms(revisionId: String, currency: String) = RevisionTerms(
                revisionId = revisionId,
                accountingClass = "CUSTOMER_DEPOSIT_DEMAND",
                accountingClassSource = AccountingClassSource.REVISION,
                fees = listOf(BillableFee("MAINT", "Maintenance", "MONTHLY", BigDecimal("4.90"), "EUR", true, null)),
                feeBearing = true,
                shadowRevision = identity,
            )
        }
        val decider = IrFeeDecider(
            VerifiedRevisionResolver(
                copies,
                object : CatalogRevisionIrPort {
                    override suspend fun fetch(revisionId: String) = stored
                },
                signer,
            ),
            FeeShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        )
        return FeeAssessmentService(
            RestAccountContextPort(accounts, balances),
            revisions,
            InMemoryPins(),
            meters,
            Clock.fixed(Instant.parse("2026-10-20T12:00:00Z"), ZoneOffset.UTC),
            irDecision = decider,
        )
    }

    private fun rowAbsent() = WebApplicationException(
        Response.status(Response.Status.NOT_FOUND)
            .entity("""{"error":"NOT_FOUND","code":"BALANCE_ROW_ABSENT"}""").build(),
    )

    private fun skipCount(reason: String) =
        meters.find("openbank.billing.assessment.skipped").tag("reason", reason).counter()?.count() ?: 0.0

    @Test
    fun `a balance-service outage throws BALANCE_UNAVAILABLE and persists no skip`(): Unit = runBlocking {
        val balances = mockk<BalanceRestClient>()
        every { balances.getBalance(any(), any()) } returns Uni.createFrom().failure(RuntimeException("balance down"))
        val thrown = runCatching {
            service(balances).assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
        }.exceptionOrNull()
        assertThat((thrown as ProductIrFeeRefusedException).reason).isEqualTo("PRODUCT_IR_BALANCE_UNAVAILABLE")
        assertThat(skipCount("PRODUCT_IR_BALANCE_UNAVAILABLE")).isZero()
        assertThat(skipCount("PRODUCT_IR_INPUT_UNKNOWN")).isZero()
    }

    @Test
    fun `a bare or routing 404 is an outage, retried, never a persisted skip`(): Unit = runBlocking {
        val balances = mockk<BalanceRestClient>()
        every { balances.getBalance(any(), any()) } returns Uni.createFrom().failure(NotFoundException("no route"))
        val thrown = runCatching {
            service(balances).assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
        }.exceptionOrNull()
        assertThat((thrown as ProductIrFeeRefusedException).reason).isEqualTo("PRODUCT_IR_BALANCE_UNAVAILABLE")
        assertThat(skipCount("PRODUCT_IR_INPUT_UNKNOWN")).isZero()
    }

    @Test
    fun `balance-service's BALANCE_ROW_ABSENT 404 stays a persisted INPUT_UNKNOWN skip`(): Unit = runBlocking {
        val balances = mockk<BalanceRestClient>()
        every { balances.getBalance(any(), any()) } returns Uni.createFrom().failure(rowAbsent())
        val a = service(balances).assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
        assertThat(a.skipReason).isEqualTo("PRODUCT_IR_INPUT_UNKNOWN")
        assertThat(skipCount("PRODUCT_IR_INPUT_UNKNOWN")).isEqualTo(1.0)
    }

    @Test
    fun `a product reading monthly turnover is refused up front as FACT_UNSUPPORTED and counted`(): Unit = runBlocking {
        val balances = mockk<BalanceRestClient>()
        every { balances.getBalance(any(), any()) } returns Uni.createFrom().failure(NotFoundException("none"))
        val a = service(balances, turnoverIr).assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
        assertThat(a.skipped).isTrue()
        assertThat(a.skipReason).isEqualTo("PRODUCT_IR_FACT_UNSUPPORTED")
        assertThat(a.journalCommands()).isEmpty()
        assertThat(skipCount("PRODUCT_IR_FACT_UNSUPPORTED")).isEqualTo(1.0)
        assertThat(meters.find("openbank.billing.assessment.ir_fact_unsupported").counter()?.count())
            .isEqualTo(1.0)
    }

    @Test
    fun `a product with a balance-history predicate is refused up front as FACT_UNSUPPORTED`(): Unit = runBlocking {
        assertThat(balanceMinIr).contains("balanceMin")
        val balances = mockk<BalanceRestClient>()
        every { balances.getBalance(any(), any()) } returns
            Uni.createFrom().item(BalanceDto("acc-1", "EUR", BigDecimal("5000")))
        val a = service(balances, balanceMinIr).assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
        assertThat(a.skipReason).isEqualTo("PRODUCT_IR_FACT_UNSUPPORTED")
        assertThat(meters.find("openbank.billing.assessment.ir_fact_unsupported").counter()?.count()).isEqualTo(1.0)
    }

    private fun unmigratedService(catalogRevisionJson: String): FeeAssessmentService {
        val accounts = mockk<AccountRestClient>()
        every { accounts.getAccount("acc-1") } returns
            Uni.createFrom().item(AccountDto("acc-1", "prod-1", "EUR", "ACTIVE", openedAt = "2025-01-01T00:00:00Z"))
        val balances = mockk<BalanceRestClient>()
        every { balances.getBalance(any(), any()) } returns
            Uni.createFrom().item(BalanceDto("acc-1", "EUR", BigDecimal("5000")))
        // The real catalog shapes: the terms read and the IR read of a revision with no behaviour.
        val catalog = mockk<ProductCatalogRestClient>()
        every { catalog.getRevision(revisionId) } returns Uni.createFrom().item(
            RevisionDto(
                revisionId,
                "PUBLISHED",
                RevisionContentDto(mapOf("accountingClass" to "CUSTOMER_DEPOSIT_DEMAND")),
            ),
        )
        every { catalog.getRevisionJson(revisionId) } returns Uni.createFrom().item(catalogRevisionJson)
        val copies = object : RevisionIrCopyPort {
            val rows = mutableMapOf<String, StoredRevisionIr>()
            override suspend fun find(revisionId: String) = rows[revisionId]
            override suspend fun store(copy: StoredRevisionIr) = rows.getOrPut(copy.revisionId) { copy }
        }
        val decider = IrFeeDecider(
            VerifiedRevisionResolver(copies, RestCatalogRevisionIrPort(catalog), signer),
            FeeShadowComparator(ProductInterpreter(FinanceProductArithmetic)),
        )
        return FeeAssessmentService(
            RestAccountContextPort(accounts, balances),
            RestProductRevisionPort(catalog, meters),
            InMemoryPins().also { it.pins["acc-1"] = revisionId },
            meters,
            Clock.fixed(Instant.parse("2026-10-20T12:00:00Z"), ZoneOffset.UTC),
            irDecision = decider,
        )
    }

    @Test
    fun `an account pinned to an unmigrated revision is a persisted NO_IR skip, through the real ports`(): Unit =
        runBlocking {
            val a = unmigratedService("""{"id":"$revisionId","content":{}}""")
                .assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
            assertThat(a.skipReason).isEqualTo("PRODUCT_IR_NO_IR")
            assertThat(skipCount("PRODUCT_IR_NO_IR")).isEqualTo(1.0)
        }

    @Test
    fun `an unmigrated pin the catalog's IR read contradicts is retried, never a final NO_IR`(): Unit = runBlocking {
        val thrown = runCatching {
            unmigratedService("""{"id":"$revisionId","content":{"behaviour":${ShadowFixtures.IR}}}""")
                .assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
        }.exceptionOrNull()
        assertThat((thrown as ProductIrFeeRefusedException).reason).isEqualTo("PRODUCT_IR_VERIFICATION_FAILED")
        assertThat(skipCount("PRODUCT_IR_NO_IR")).isZero()
    }

    @Test
    fun `a posting predicate in a scheduled guard or a fee waiver is refused as FACT_UNSUPPORTED`(): Unit =
        runBlocking {
            assertThat(postingGuardIr).contains("postingComparison")
            assertThat(postingWaiverIr).contains("postingComparison")
            for (json in listOf(postingGuardIr, postingWaiverIr)) {
                val balances = mockk<BalanceRestClient>()
                every { balances.getBalance(any(), any()) } returns
                    Uni.createFrom().item(BalanceDto("acc-1", "EUR", BigDecimal("5000")))
                val a = service(balances, json).assess("2026-10", "acc-1", "EUR", scheduledCadence = "MONTHLY")
                assertThat(a.skipReason).withFailMessage(json).isEqualTo("PRODUCT_IR_FACT_UNSUPPORTED")
            }
        }

    private companion object {
        const val POSTING =
            "{\"type\":\"postingComparison\",\"attribute\":\"POSTING_AMOUNT\",\"operator\":\"GTE\",\"threshold\":\"1.00\"}"
    }
}
