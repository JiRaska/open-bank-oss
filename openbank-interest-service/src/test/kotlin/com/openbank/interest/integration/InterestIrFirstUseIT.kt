// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.integration

import com.openbank.interest.application.port.`in`.AccrueInterestUseCase
import com.openbank.interest.application.port.out.PinnedRevisionRefPort
import com.openbank.interest.application.port.out.RevisionUse
import com.openbank.interest.application.usecase.InterestIrDecisionService
import com.openbank.interest.domain.model.AccrualRequest
import com.openbank.interest.infrastructure.catalog.CatalogInterestSyncRepository
import com.openbank.interest.infrastructure.scheduler.ProductShadowScheduler
import com.openbank.libs.testing.containers.PostgresRedisTestResource
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import io.vertx.core.Vertx
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executor
import javax.sql.DataSource

/** `decision-mode: ir` with everything else as in `%test`: HMAC verification, schedulers driven by the test. */
internal class IrDecisionProfile : QuarkusTestProfile {
    override fun getConfigOverrides() = mapOf("openbank.interest.product-ir.decision-mode" to "ir")
}

/**
 * #21164 against the real schema: the first account of a newly published revision writes its pin in the accrual
 * transaction. Refused there, the pin is rolled back, so the preload must find the revision without one.
 */
@QuarkusTest
@TestProfile(IrDecisionProfile::class)
@QuarkusTestResource(
    value = PostgresRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_interest_it")],
)
internal class InterestIrFirstUseIT {
    @Inject lateinit var sync: CatalogInterestSyncRepository

    @Inject lateinit var accrue: AccrueInterestUseCase

    @Inject lateinit var scheduler: ProductShadowScheduler

    @Inject lateinit var pins: PinnedRevisionRefPort

    @Inject lateinit var meters: MeterRegistry

    @Inject lateinit var dataSource: DataSource

    private val date = LocalDate.of(2027, 3, 1)

    private fun decided() =
        meters.find(InterestIrDecisionService.DECIDED).tag("kind", "accrual").counter()?.count() ?: 0.0

    @Test
    fun `the first account of a new revision is refused until the next preload, and then decided by the IR`() {
        val published = SignedRevisionFixture.publish(sync, dataSource, "0.0300000000")
        val account = UUID.randomUUID()
        val accrual = {
            VertxContextSupport.subscribeAndAwait {
                accrue.accrue(
                    AccrualRequest(account, published.specification.toString(), BigDecimal("1000.00"), "EUR", date),
                )
            }
        }
        assertThatThrownBy { accrual() }.hasStackTraceContaining(InterestIrDecisionService.NOT_PRELOADED)
        assertThat(pinCount(account)).isZero()

        val before = decided()
        onEventLoop { scheduler.preload() }

        assertThat(accrual().accruedAmount).isEqualByComparingTo("0.082192")
        assertThat(decided()).isEqualTo(before + 1)
        assertThat(pinCount(account)).isEqualTo(1)
    }

    @Test
    fun `an applied revision is open until its rate ends, with the terms of its config`() {
        val published = SignedRevisionFixture.publish(sync, dataSource, "0.0300000000")
        fun ref(on: LocalDate) =
            onEventLoop { pins.firstUseRevisions(LIMIT, on) }.single { it.revisionId == published.revisionId }
        assertThat(ref(date).use).isEqualTo(RevisionUse.OPEN)
        assertThat(ref(date).annualRate).isEqualByComparingTo("0.03")
        // Cut short the way a superseding revision does it: on the config, not on the snapshot.
        execute("UPDATE interest_rate_configs SET effective_to = DATE '2027-03-01' WHERE product_id = ?", published)
        assertThat(ref(date).use).isEqualTo(RevisionUse.OPEN)
        assertThat(ref(date.plusDays(1)).use).isEqualTo(RevisionUse.ENDED)
        execute("UPDATE interest_rate_configs SET active = false WHERE product_id = ?", published)
        assertThat(onEventLoop { pins.firstUseRevisions(LIMIT, date) }.map { it.revisionId })
            .doesNotContain(published.revisionId)
    }

    private fun execute(sql: String, published: SignedRevisionFixture.Published) = dataSource.connection.use { c ->
        c.prepareStatement(sql).use {
            it.setString(1, published.specification.toString())
            assertThat(it.executeUpdate()).isEqualTo(1)
        }
    }

    private fun pinCount(account: UUID): Int = dataSource.connection.use { c ->
        c.prepareStatement("SELECT count(*) FROM account_rate_revision_pins WHERE account_id = ?").use {
            it.setObject(1, account)
            it.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    /** Like a `suspend` @Scheduled method: every resumption returns to the Vert.x context (ProductShadowPersistenceIT). */
    private fun <T> onEventLoop(block: suspend () -> T): T = VertxContextSupport.subscribeAndAwait {
        val context = Vertx.currentContext()
        val onContext = Executor { command -> context.runOnContext { command.run() } }.asCoroutineDispatcher()
        uni(CoroutineScope(onContext)) { block() }
    }

    private companion object {
        const val LIMIT = 10_000
    }
}
