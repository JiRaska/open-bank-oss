// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.notification.infrastructure.rest

import com.openbank.libs.authz.CustomerContext
import com.openbank.libs.authz.CustomerContextResolver
import com.openbank.notification.infrastructure.persistence.repository.NotificationRepository
import io.mockk.every
import io.mockk.mockk
import io.quarkus.security.identity.SecurityIdentity
import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.eclipse.microprofile.jwt.JsonWebToken

/**
 * Callers as Keycloak issues their tokens, for tests that call [NotificationResource] directly.
 *
 * Each read builds a new caller: MockK clears every stub after each test, so a shared one would
 * lose its claims.
 */
internal object TestCallers {
    val STAFF get() = caller("openbank-admin-ui", "alice")
    val EDGE get() = caller("openbank-edge", "service-account-openbank-edge")
    val MACHINE get() = caller("openbank-services", "service-account-openbank-services")

    fun caller(azp: String?, username: String?): SecurityIdentity {
        val claims = mapOf("azp" to azp, "preferred_username" to username)
        return QuarkusSecurityIdentity.builder().setPrincipal(
            mockk<JsonWebToken> {
                every { name } returns (username ?: "anon")
                every { subject } returns "5f0c2a8e"
                every { getClaim<Any?>(any<String>()) } answers { claims[firstArg<String>()] }
            },
        ).build()
    }

    /** The resource as [who] reaches it, with the resolver's production settings. */
    fun resource(repo: NotificationRepository, who: SecurityIdentity = STAFF) = NotificationResource().also {
        it.repo = repo
        it.identity = who
        it.customerContext = CustomerContextResolver(who, CustomerContext.DEFAULT_CUSTOMER_ACTING_CLIENTS, true)
    }
}
