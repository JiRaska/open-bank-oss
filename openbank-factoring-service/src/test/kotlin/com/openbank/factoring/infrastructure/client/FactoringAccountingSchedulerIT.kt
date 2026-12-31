// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.client

import com.openbank.factoring.application.DebtorLimitReviewService
import com.openbank.factoring.application.FactoringService
import com.openbank.factoring.application.approveFixtureLimit
import com.openbank.factoring.application.port.out.FactoringWorkflowPort
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.infrastructure.rest.FactoringPostgresResource
import com.openbank.libs.observability.WorkflowLivenessMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.arc.Arc
import io.quarkus.test.InjectMock
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.transaction.UserTransaction
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.never
import org.mockito.Mockito.timeout
import org.mockito.Mockito.verify
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
@TestProfile(FactoringAccountingSchedulerIT.Profile::class)
class FactoringAccountingSchedulerIT {
    @Inject
    lateinit var service: FactoringService

    @Inject
    lateinit var reviews: DebtorLimitReviewService

    @InjectMock
    lateinit var workflow: FactoringWorkflowPort

    @Inject
    lateinit var worker: FactoringAccountingWorker

    @Inject
    lateinit var em: EntityManager

    @Inject
    lateinit var transaction: UserTransaction

    @Inject
    lateinit var metrics: MeterRegistry

    @Test
    fun `recovery dispatcher exposes the fleet workflow liveness signal`() {
        assertNotNull(
            metrics.find(WorkflowLivenessMetrics.LAST_SUCCESS_AGE_SECONDS)
                .tag("workflow", "factoring-accounting-dispatch").gauge(),
        )
    }

    @Test
    fun `production accounting bean and real scheduler dispatch a durable operation`() {
        assertTrue(Arc.container().instance(FactoringAccountingActivitiesImpl::class.java).isAvailable)
        val receivable = fundPending()

        verify(workflow, timeout(10000).atLeastOnce()).accountingRequested(receivable.id, receivable.id)
    }

    @Test
    fun `a second replica does not dispatch while the database lock is held`(): Unit = runBlocking {
        fundPending()
        clearInvocations(workflow)
        transaction.begin()
        try {
            val acquired = em.createNativeQuery(
                "SELECT pg_try_advisory_xact_lock(hashtext('factoring-accounting-dispatch'))",
            ).singleResult as Boolean
            assertTrue(acquired)

            worker.run()

            verify(workflow, never()).accountingRequested(anyString(), anyString())
        } finally {
            transaction.rollback()
        }
    }

    private fun fundPending(): com.openbank.factoring.domain.model.Receivable {
        val seed = UUID.randomUUID().toString()
        val debtorIco = Math.floorMod(seed.hashCode(), 100000000).toString().padStart(8, '0')
        val facility = service.createFacility(
            "scheduler-$seed",
            Money.czk("100000"),
            BigDecimal("0.8"),
            BigDecimal.ZERO,
            "facility-$seed",
            "alice",
        )
        reviews.approveFixtureLimit(debtorIco, Money.czk("100000"), "limit-$seed", "alice")
        val receivable = service.submitReceivable(
            facility.id,
            debtorIco,
            "SCHEDULER-$seed",
            Money.czk("100000"),
            LocalDate.parse("2027-01-31"),
            "submit-$seed",
            "alice",
        )
        service.verify(receivable.id, "alice", "verify-$seed")
        service.approve(receivable.id, "bob", "approve-$seed")
        service.fund(receivable.id, "alice", "fund-$seed")
        return receivable
    }

    class Profile : QuarkusTestProfile {
        override fun getConfigOverrides(): Map<String, String> = mapOf(
            "quarkus.scheduler.enabled" to "true",
            "openbank.factoring.accounting.enabled" to "true",
            "openbank.factoring.accounting.interval" to "1s",
            "openbank.factoring.worker.enabled" to "false",
        )
    }
}
