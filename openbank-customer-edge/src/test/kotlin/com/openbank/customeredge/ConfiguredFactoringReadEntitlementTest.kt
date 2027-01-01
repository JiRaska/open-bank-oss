// SPDX-License-Identifier: Apache-2.0
package com.openbank.customeredge

import com.openbank.customeredge.infrastructure.rest.ConfiguredFactoringReadEntitlement
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Optional
import java.util.UUID

class ConfiguredFactoringReadEntitlementTest {
    private val actor = UUID.randomUUID()
    private val business = UUID.randomUUID()

    private fun permits(grants: String?, person: UUID = actor, company: UUID = business) =
        ConfiguredFactoringReadEntitlement(Optional.ofNullable(grants)).permitsRead(person, company)

    @Test
    fun `only the exact person and company pair is entitled`() {
        assertThat(permits("$actor:$business, ")).isTrue()
        assertThat(permits(null)).isFalse()
        assertThat(permits("$actor:$business", person = UUID.randomUUID())).isFalse()
        assertThat(permits("$actor:$business", company = UUID.randomUUID())).isFalse()
        assertThat(permits("$business:$actor")).isFalse()
    }

    @Test
    fun `one malformed entry withdraws every entitlement`() {
        for (broken in listOf("x", "$actor", "$actor:$business:extra", "$business:$business")) {
            assertThat(permits("$actor:$business,$broken")).describedAs(broken).isFalse()
        }
    }
}
