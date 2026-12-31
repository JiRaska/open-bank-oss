// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID
import java.util.function.Supplier

/** Nothing is deleted: a loan and its application are credit records, and applications without a loan have no period. */
@ApplicationScoped
class LendingPartyDataErasure(private val sessions: Mutiny.SessionFactory) : PartyDataErasure {

    // Never change a caller's transaction. Each count must see the same side of a concurrent booking.
    override suspend fun erase(partyId: UUID): List<ErasureItem> = sessions.openSession().flatMap { session ->
        // Select Mutiny's asynchronous cleanup overload so close is subscribed on every outcome.
        session.withTransaction {
            session.createNativeQuery<Any>("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY").executeUpdate()
                .flatMap { STEPS.on(session, partyId) }
        }.eventually(Supplier { session.close() })
    }.awaitSuspending()

    private companion object {
        const val CREDIT =
            "lending-service 06-compliance: while active, 7 years after closure or write-off, longer for AML cases"
        const val NO_LOAN = "#15755: no retention period is decided for an application that never became a loan"
        const val HAS_LOAN = "EXISTS (SELECT 1 FROM loan l WHERE l.application_id = loan_application.id)"

        val STEPS = PartyErasureSteps(
            ErasureStep.retain("loan", "party_id = ?1", CREDIT),
            ErasureStep.retain(
                "loan_application",
                "party_id = ?1 AND $HAS_LOAN",
                CREDIT,
                dataset = "loan_application (with a loan)",
            ),
            ErasureStep.pending(
                "loan_application",
                "party_id = ?1 AND NOT $HAS_LOAN",
                NO_LOAN,
                dataset = "loan_application (no loan)",
            ),
            ErasureStep.pending("loan_decline_review", "party_id = ?1", NO_LOAN),
        )
    }
}
