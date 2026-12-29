// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.integration

import com.openbank.swift.application.port.`in`.SwiftUseCase
import com.openbank.swift.application.port.out.DebtorStanding
import com.openbank.swift.domain.model.SwiftStatus
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.TestProfile
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

/**
 * The shipped default of `openbank.swift.customer-notice.enabled` (#15724): with the switch off the
 * outbox holds the status event and nothing else. [SwiftCustomerNoticeIT] is the same payment with
 * the switch on.
 */
@QuarkusTest
@TestProfile(SwiftDebtorStandingRetryIT.Profile::class)
@QuarkusTestResource(SwiftOperatorTransitionOutboxIT.InMemoryKafkaResource::class)
@QuarkusTestResource(com.openbank.swift.it.PostgresRedisTestResource::class)
class SwiftCustomerNoticeOffIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var useCase: SwiftUseCase

    @AfterEach
    fun reset() = StubAccountStandingPort.answers.clear()

    @Test
    fun `by default a rejected customer payment writes its status event only and keeps the customer`() {
        val account = UUID.randomUUID().also { StubAccountStandingPort.answers[it] = { DebtorStanding.REFUSED } }
        val command = customerPayment(account)
        val rejected = VertxContextSupport.subscribeAndAwait {
            uni(CoroutineScope(Dispatchers.Unconfined)) { useCase.send(command) }
        }
        assertThat(rejected.status).isEqualTo(SwiftStatus.REJECTED)
        assertThat(strings("select event_type from swift_outbox where aggregate_id = ?", rejected.id))
            .containsExactly("swift.message.status-changed")
        assertThat(strings("select customer_party_id::text from swift_messages where id = ?", rejected.id))
            .containsExactly(command.customerPartyId.toString())
    }

    private fun strings(sql: String, id: UUID): List<String?> = dataSource.connection.use { c ->
        c.prepareStatement(sql).use { s ->
            s.setObject(1, id)
            s.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
        }
    }
}
