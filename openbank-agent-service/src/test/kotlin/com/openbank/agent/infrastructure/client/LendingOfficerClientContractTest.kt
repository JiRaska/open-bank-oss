// SPDX-License-Identifier: AGPL-3.0-only
package com.openbank.agent.infrastructure.client

import com.openbank.libs.web.SyntheticTaintClientFilter
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.junit.jupiter.api.Test

class LendingOfficerClientContractTest {
    @Test
    fun `lending client propagates the authenticated synthetic taint marker`() {
        val providers = LendingOfficerClient::class.java.getAnnotationsByType(RegisterProvider::class.java)

        assertThat(providers.map { it.value.java }).contains(SyntheticTaintClientFilter::class.java)
    }
}
