// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.domain.credit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class CreditOfficerDomainContractTest {
    @Test
    fun `credit officer domain remains free of JSON framework types`() {
        val source = File("src/main/kotlin/com/openbank/agent/domain/credit/CreditOfficerBrief.kt").readText()

        assertThat(source).doesNotContain("com.fasterxml.jackson", "JsonNode")
    }
}
