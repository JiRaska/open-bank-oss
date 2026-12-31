// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.DebtorLimitReviewService
import com.openbank.factoring.application.FactoringConflictException
import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitDecision.APPROVE
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus.APPROVED
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.infrastructure.rest.FactoringPostgresResource
import com.openbank.libs.governance.StaffIdentity
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.absoluteValue

@QuarkusTest
@QuarkusTestResource(FactoringPostgresResource::class)
class DebtorLimitReviewIT {
    @Inject
    lateinit var service: DebtorLimitReviewService

    @Inject
    lateinit var store: FactoringStore

    @Test
    fun `concurrent decisions on distinct proposals for a new debtor apply exactly one revision`() {
        val ico = (UUID.randomUUID().mostSignificantBits % 100000000).absoluteValue.toString().padStart(8, '0')
        val maker = StaffIdentity("maker", "staff-1", true)
        val proposals = listOf("100", "200").map {
            service.propose(ico, Money.czk(it), UUID.randomUUID().toString(), maker)
        }
        val ready = CyclicBarrier(proposals.size)
        val workers = Executors.newFixedThreadPool(proposals.size)
        try {
            val attempts = proposals.map { review ->
                workers.submit<Boolean> {
                    ready.await(10, TimeUnit.SECONDS)
                    try {
                        val checker = StaffIdentity("checker", "staff-2", true)
                        service.decide(review.id, APPROVE, "Checked", UUID.randomUUID().toString(), checker)
                        true
                    } catch (_: FactoringConflictException) {
                        false
                    }
                }
            }
            assertEquals(1, attempts.count { it.get(30, TimeUnit.SECONDS) })
            val winner = proposals.map { service.get(it.id) }.single { it.status == APPROVED }
            assertEquals("checker", winner.decidedBy)
            assertEquals("Checked", winner.reason)
            assertEquals(DebtorLimit(ico, winner.proposedLimit, 1), store.debtorLimit(ico))
            assertEquals(1, store.events(ico).count { it.type == "DEBTOR_LIMIT_APPROVED" })
        } finally {
            workers.shutdownNow()
        }
    }
}
