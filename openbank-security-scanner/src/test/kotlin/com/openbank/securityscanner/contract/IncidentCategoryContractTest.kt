// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.securityscanner.contract

import com.openbank.libs.testing.containers.PostgresTestResource
import com.openbank.securityscanner.domain.IncidentCategory
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.security.TestSecurity
import io.restassured.module.kotlin.extensions.Given
import io.restassured.module.kotlin.extensions.Then
import io.restassured.module.kotlin.extensions.When
import io.smallrye.reactive.messaging.memory.InMemoryConnector
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** Keeps v1's legacy response enum alongside the complete v2 request/response contract. */
@QuarkusTest
@QuarkusTestResource(IncidentCategoryContractTest.InMemoryKafkaResource::class)
@QuarkusTestResource(PostgresTestResource::class)
class IncidentCategoryContractTest {

    class InMemoryKafkaResource : QuarkusTestResourceLifecycleManager {
        override fun start(): Map<String, String> =
            InMemoryConnector.switchOutgoingChannelsToInMemory("ict-incident-outbox-out")

        override fun stop() = InMemoryConnector.clear()
    }

    @Test
    fun `v2 incidents reject a missing identity before routing to the resource`() {
        Given { this } When {
            get("/api/v2/ict-incidents")
        } Then {
            statusCode(401)
        }
    }

    @Test
    @TestSecurity(user = "viewer", roles = ["ROLE_VIEWER"])
    fun `v2 incidents reject an insufficient role rather than hiding it as not found`() {
        Given { this } When {
            get("/api/v2/ict-incidents/${UUID.randomUUID()}")
        } Then {
            statusCode(403)
        }
    }

    @Test
    @TestSecurity(user = "operator", roles = ["ROLE_OPERATOR"])
    fun `v2 incidents return not found only after an allowed identity reaches routing`() {
        Given { this } When {
            get("/api/v2/ict-incidents/${UUID.randomUUID()}")
        } Then {
            statusCode(404)
        }
    }

    @Test
    fun `v2 category enums are complete and v1 response retains its legacy enum`() {
        val specification = checkNotNull(javaClass.getResource("/openapi.yaml")).readText()
        val enumBlocks = Regex(
            """category:\s*\n\s*type: string\s*\n\s*enum:\s*\n((?:\s+- [A-Z_]+\s*\n)+)""",
        ).findAll(specification).map { block ->
            block.groupValues[1].lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("- ") }
                .map { it.removePrefix("- ") }
                .toList()
        }.toList()
        val domainValues = IncidentCategory.entries.map { it.name }
        val completeEnums = enumBlocks.filter { IncidentCategory.OPERATIONAL_OUTAGE.name in it }
        val legacyEnums = enumBlocks.filter { IncidentCategory.OPERATIONAL_OUTAGE.name !in it }

        assertThat(enumBlocks).hasSize(3)
        assertThat(completeEnums).hasSize(2)
        completeEnums.forEach { values ->
            assertThat(values).containsExactlyInAnyOrderElementsOf(domainValues)
        }
        assertThat(legacyEnums).hasSize(1)
        assertThat(legacyEnums.single()).containsExactlyInAnyOrderElementsOf(
            domainValues - IncidentCategory.OPERATIONAL_OUTAGE.name,
        )
    }
}
