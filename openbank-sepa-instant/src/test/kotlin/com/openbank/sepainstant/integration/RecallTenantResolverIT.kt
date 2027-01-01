// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.integration

import com.openbank.libs.authz.ResourceTenantResolver
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.vertx.VertxContextSupport
import io.smallrye.mutiny.coroutines.uni
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(
    value = com.openbank.libs.testing.containers.PostgresRedpandaRedisTestResource::class,
    initArgs = [ResourceArg(name = "db", value = "openbank_sepa_instant_it")],
)
class RecallTenantResolverIT {
    @Inject lateinit var dataSource: DataSource

    @Inject lateinit var resolver: ResourceTenantResolver

    @Test
    fun `only the original payment identifies the tenant for recall`() {
        val payment = insert("org-01")
        val legacy = insert(null)
        assertThat(resolve(payment)).isEqualTo("org-01")
        assertThat(resolve(legacy)).isNull()
        assertThat(resolve(UUID.randomUUID().toString())).isNull()
        assertThat(resolve("1-2-3-4-5")).isNull()
        assertThat(resolve(payment, "transaction.reverse")).isNull()
        listOf(payment, legacy).forEach { id ->
            assertThatThrownBy { reassign(id) }
                .isInstanceOf(SQLException::class.java)
                .hasMessageContaining("SCT Inst tenant is fixed at creation")
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun resolve(id: String, action: String = "sctInstPayment.recall"): String? =
        VertxContextSupport.subscribeAndAwait {
            uni(CoroutineScope(Dispatchers.Unconfined)) { resolver.resolve(action, id) }
        }

    private fun insert(tenant: String?): String {
        val id = UUID.randomUUID()
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO sct_inst_payments
                    (payment_id, idempotency_key, status, debtor_account_id, debtor_iban, debtor_name,
                     creditor_iban, creditor_name, amount, end_to_end_id, originating_tenant)
                VALUES (?, ?, 'SETTLED', ?, 'CZ6508000000192000145399', 'Test Debtor',
                        'DE89370400440532013000', 'Test Creditor', 1.00, ?, ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setObject(1, id)
                statement.setString(2, id.toString())
                statement.setObject(3, UUID.randomUUID())
                statement.setString(4, id.toString())
                statement.setString(5, tenant)
                statement.executeUpdate()
            }
        }
        return id.toString()
    }

    private fun reassign(id: String) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                "UPDATE sct_inst_payments SET originating_tenant = 'org-02' WHERE payment_id = ?",
            ).use { statement ->
                statement.setObject(1, UUID.fromString(id))
                statement.executeUpdate()
            }
        }
    }
}
