// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.client

import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.junit.jupiter.api.Test

class FraudProposalAssessmentClientWiringTest {

    @Test
    fun `fraud scoring uses delegation identity and relays synthetic taint`() {
        val client = FraudServiceRestClient::class.java

        assertThat(client.getAnnotation(OidcClientFilter::class.java).value).isEqualTo("m2m")
        assertThat(client.getAnnotationsByType(RegisterProvider::class.java).map { it.value.java })
            .contains(SyntheticTaintClientFilter::class.java)
    }
}
