// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.pensionfund.integration

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.pensionfund.domain.model.ManagementFeeAccrual
import com.openbank.pensionfund.infrastructure.accounting.FeeDeliveryReceipt
import com.openbank.pensionfund.infrastructure.accounting.FeePosting
import com.openbank.pensionfund.infrastructure.accounting.PensionAccountingDispatcher
import com.openbank.pensionfund.infrastructure.accounting.PensionBookClients
import com.openbank.pensionfund.infrastructure.client.PensionBookClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusMock
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.config.ConfigProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.sql.DriverManager
import java.time.LocalDate
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * The real dispatcher, publisher and receipt store against Postgres; only the remote books are faked.
 * Receipts are written through Panache inside `publish`, so deliveries must not share a session.
 */
@QuarkusTest
@QuarkusTestResource(
    PostgresTestResource::class,
    restrictToAnnotatedClass = true,
    initArgs = [ResourceArg(name = "db", value = "pension_accounting_delivery_it")],
)
@TestProfile(PensionAccountingDeliveryIT.ManualDelivery::class)
class PensionAccountingDeliveryIT {
    /** The scheduler is off, so rows move only when a test calls the dispatcher. */
    class ManualDelivery : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "false",
            "openbank.pension-fund.accounting.delivery-enabled" to "true",
            "openbank.pension-fund.accounting.company-book-id" to "00000000-0000-0000-0000-000000000900",
            "openbank.pension-fund.accounting.company-url" to "http://company.example.test",
        ) + FUNDS.associate { "openbank.pension-fund.accounting.funds.\"$it\"" to "http://fund.example.test" }
    }

    @Inject
    lateinit var dispatcher: PensionAccountingDispatcher

    @Inject
    lateinit var mapper: ObjectMapper

    /** NAVs whose company leg is refused by the remote book. */
    private val refused = mutableSetOf<UUID>()

    @BeforeEach
    fun prepare() {
        sql(
            "DELETE FROM pension_fund_fee_receipts; DELETE FROM pension_fund_accounting_outbox; " +
                "DELETE FROM pension_fund_fee_destinations; DELETE FROM fund_navs; DELETE FROM funds",
        )
        FUNDS.forEachIndexed { index, id -> fund(id, "CZ%010d".format(index + 1)) }
        val book = mockk<PensionBookClient>()
        every { book.close() } returns Unit
        coEvery { book.post(any(), any(), any()) } coAnswers {
            val request = secondArg<FeePosting>()
            // Give up the event loop as a real call does, so another delivery could interleave here.
            yieldToEventLoop()
            check(request.bookId != COMPANY || request.navId !in refused) { "company book unavailable" }
            FeeDeliveryReceipt(
                request.bookId,
                request.navId,
                request.valuationDate,
                "POSTED",
                UUID.randomUUID(),
                false,
            )
        }
        val clients = mockk<PensionBookClients>()
        every { clients.open(any()) } returns book
        QuarkusMock.installMockForType(clients, PensionBookClients::class.java)
    }

    @Test
    fun `every due fee of every fund is delivered with every receipt`() {
        val navs = FUNDS.map { fee(it, day = 1) } + fee(FUNDS[0], day = 2)

        dispatchPending()

        navs.forEach {
            assertThat(status(it)).isEqualTo("SENT")
            assertThat(receipts(it)).containsExactly("PENSION_COMPANY", "PENSION_FUND")
        }
    }

    @Test
    fun `a failed delivery keeps its own acknowledged leg and does not touch another fund`() {
        val failing = fee(FUNDS[0], day = 1)
        val healthy = fee(FUNDS[1], day = 1)
        refused += failing

        dispatchPending()

        assertThat(status(failing)).isEqualTo("FAILED")
        assertThat(receipts(failing)).containsExactly("PENSION_FUND")
        assertThat(status(healthy)).isEqualTo("SENT")
        assertThat(receipts(healthy)).containsExactly("PENSION_COMPANY", "PENSION_FUND")
    }

    /**
     * A run stops at its time budget, so a slow machine may need several. Only PENDING rows justify another
     * one: a row left DISPATCHING was refused by the bulkhead, and retrying would hide that.
     */
    private fun dispatchPending() {
        var runs = 0
        do dispatch() while (++runs < MAX_RUNS && hasPending())
    }

    private fun hasPending() =
        column("SELECT 1 FROM pension_fund_accounting_outbox WHERE status = 'PENDING' LIMIT 1").isNotEmpty()

    private fun dispatch() {
        VertxContextSupport.subscribeAndAwait { uni(CoroutineScope(Dispatchers.Unconfined)) { dispatcher.dispatch() } }
    }

    private suspend fun yieldToEventLoop() = suspendCoroutine { continuation ->
        val context = Vertx.currentContext()
        context.owner().setTimer(REMOTE_DELAY_MS) { context.runOnContext { continuation.resume(Unit) } }
    }

    private fun fund(id: String, isin: String) = sql(
        "INSERT INTO funds (id, name, isin, lei, depositary_reference, custody_account_reference, currency, " +
            "risk_class, mandatory_conservative, management_fee_rate, launch_nav_per_unit, status, created_at, " +
            "updated_at) VALUES ('$id', 'Delivery fund', '$isin', '315700ABCDEF12345678', 'TEST-DEPOSITARY', " +
            "'TEST-CUSTODY', 'CZK', 3, false, 0.01, 1, 'ACTIVE', now(), now())",
    )

    private fun fee(fund: String, day: Int): UUID {
        val nav = UUID.randomUUID()
        val date = LocalDate.of(2026, 11, day)
        val payload = mapper.writeValueAsString(
            ManagementFeeAccrual(nav, UUID.fromString(fund), date, "CZK", BigDecimal("10.00"), null, "checker"),
        )
        sql(
            "INSERT INTO fund_navs (id, fund_id, valuation_date, gross_assets, accrued_management_fee, " +
                "other_liabilities, net_assets, units_outstanding, nav_per_unit, status, calculated_by, " +
                "calculated_at) VALUES ('$nav', '$fund', '$date', 1000, 10, 0, 990, 990, 1, 'CALCULATED', " +
                "'maker', now())",
        )
        sql(
            "INSERT INTO pension_fund_accounting_outbox (id, event_id, aggregate_id, event_type, payload, " +
                "created_at, updated_at) VALUES (nextval('pension_fund_accounting_outbox_seq'), '$nav', '$fund', " +
                "'PensionManagementFeeAccrued.v1', '$payload', now(), now())",
        )
        return nav
    }

    private fun status(nav: UUID) =
        column("SELECT status FROM pension_fund_accounting_outbox WHERE event_id = '$nav'").single()

    private fun receipts(nav: UUID) =
        column("SELECT book_kind FROM pension_fund_fee_receipts WHERE nav_id = '$nav' ORDER BY book_kind")

    private fun column(query: String): List<String> = connection().use { c ->
        c.createStatement().use { statement ->
            statement.executeQuery(query).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }
    }

    private fun sql(query: String) {
        connection().use { c -> c.createStatement().use { it.execute(query) } }
    }

    private fun connection(): java.sql.Connection {
        val config = ConfigProvider.getConfig()
        return DriverManager.getConnection(
            config.getValue("quarkus.datasource.jdbc.url", String::class.java),
            config.getValue("quarkus.datasource.username", String::class.java),
            config.getValue("quarkus.datasource.password", String::class.java),
        )
    }

    private companion object {
        // A claim takes one row per fund. `@Bulkhead(1)` runs one delivery and queues ten more, so with
        // eleven funds or fewer a larger claim would still be serialised and pass unnoticed.
        const val FUND_COUNT = 12
        val FUNDS = (1..FUND_COUNT).map { "00000000-0000-0000-0000-%012d".format(900 + it) }
        const val MAX_RUNS = 5
        const val REMOTE_DELAY_MS = 5L
        val COMPANY: UUID = UUID.fromString("00000000-0000-0000-0000-000000000900")
    }
}
