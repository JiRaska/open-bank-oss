// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class BiaMigrationVersionTest {
    @Test
    fun `BIA migration version is above every earlier resilience migration`() {
        val directory = Path.of("src/main/resources/db/migration")
        val files = Files.list(directory).use { stream -> stream.map { it.fileName.toString() }.toList() }
        val versions = files.mapNotNull { VERSION.matchEntire(it)?.groupValues?.get(1)?.toInt() }
        val bia = files.single { it.endsWith("__create_business_impact_assessments.sql") }
        val biaVersion = requireNotNull(VERSION.matchEntire(bia)).groupValues[1].toInt()
        val earlierMax = versions.filter { it < biaVersion }.max()
        assertTrue(biaVersion > earlierMax) {
            "BIA migration V$biaVersion must be above the earlier max V$earlierMax"
        }
        val thirdParty = files.singleOrNull { it.endsWith("__third_party_registry.sql") }
        if (thirdParty != null) {
            val thirdPartyVersion = requireNotNull(VERSION.matchEntire(thirdParty)).groupValues[1].toInt()
            assertTrue(thirdPartyVersion > biaVersion) {
                "third-party migration V$thirdPartyVersion must be above BIA V$biaVersion"
            }
        }
        val contract = Path.of("../openbank-contracts/openbank-operational-resilience-service/asyncapi.yaml")
            .toFile().readText()
        assertTrue(contract.contains("bia.supersede")) {
            "stacked AsyncAPI enum must accept bia.supersede"
        }
    }

    companion object {
        private val VERSION = Regex("""V(\d+)__.+\.sql""")
    }
}
