// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.client

import io.quarkus.oidc.client.filter.OidcClientFilter
import io.quarkus.oidc.client.reactive.filter.OidcClientRequestReactiveFilter
import org.assertj.core.api.Assertions.assertThat
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml

/**
 * ADR-0397 D2 (#16324): ledger admits ledger.restriction.inspect / .permit / .revoke for
 * `service-account-openbank-balance` ONLY (ledger_rest_ext.rego). Two artefacts must agree, and
 * nothing at runtime says so when they do not - the permit path simply answers 403:
 *
 *  - [LedgerRestrictionPermitClient] must select the NAMED oidc-client `ledger-restriction` and
 *    must NOT also register the default-client filter, or the bearer is the shared
 *    `openbank-services` principal again, which ledger denies;
 *  - `quarkus.oidc-client.ledger-restriction` must exist and name client `openbank-balance` with
 *    its own secret variable. A missing named client does not fail the build; it fails the call.
 */
class LedgerRestrictionOidcClientIdentityWiringTest {

    private val oidcClient: Map<*, *> = run {
        val doc = Yaml().load<Map<String, Any>>(
            javaClass.classLoader.getResourceAsStream("application.yaml")!!,
        )
        (doc["quarkus"] as Map<*, *>)["oidc-client"] as Map<*, *>
    }

    @Test
    fun `the restriction client selects the named oidc-client and not the default one`() {
        val named = LedgerRestrictionPermitClient::class.java.getAnnotation(OidcClientFilter::class.java)
        assertThat(named).describedAs("@OidcClientFilter on LedgerRestrictionPermitClient").isNotNull
        assertThat(named.value).isEqualTo(RESTRICTION_CLIENT)

        val providers = LedgerRestrictionPermitClient::class.java
            .getAnnotationsByType(RegisterProvider::class.java)
            .map { it.value.java }
        assertThat(providers)
            .describedAs("the default-client filter would re-attach the shared principal's token")
            .doesNotContain(OidcClientRequestReactiveFilter::class.java)
    }

    @Test
    fun `the named oidc-client authenticates as openbank-balance with its own secret`() {
        val client = oidcClient[RESTRICTION_CLIENT] as Map<*, *>
        assertThat(client["client-id"]).isEqualTo("openbank-balance")
        assertThat((client["grant"] as Map<*, *>)["type"]).isEqualTo("client")

        val secret = (client["credentials"] as Map<*, *>)["secret"] as String
        assertThat(secret).startsWith("\${OIDC_M2M_CLIENT_SECRET:")
        assertThat(secret).doesNotStartWith("\${OIDC_CLIENT_SECRET:")
    }

    @Test
    fun `the default oidc-client stays the shared one for every other outbound call`() {
        assertThat(oidcClient["client-id"]).isEqualTo("openbank-services")
    }

    private companion object {
        const val RESTRICTION_CLIENT = "ledger-restriction"
    }
}
