// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.rest

import jakarta.annotation.security.PermitAll
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Regression guard (C7/ADR-0030): no lending endpoint must be opened without role-gating.
 * Lending is a money-path service — unauthorised access would expose loan lifecycle actions.
 * Pure reflection — no Quarkus boot needed. Threat model: docs/threat-models/openbank-lending-service.md
 */
class LendingSecurityTest {

    @Test
    fun `no LendingResource endpoint is @PermitAll`() = assertNoPermitAll(LendingResource::class.java)

    @Test
    fun `no CreditRiskResource endpoint is @PermitAll`() = assertNoPermitAll(CreditRiskResource::class.java)

    @Test
    fun `no LoanBookResource endpoint is @PermitAll`() = assertNoPermitAll(LoanBookResource::class.java)

    @Test
    fun `LoanBookResource is read-only - GET only, nothing that writes`() {
        val verbs = LoanBookResource::class.java.declaredMethods.flatMap { m ->
            listOf(POST::class.java, PUT::class.java, DELETE::class.java, PATCH::class.java)
                .filter { m.getAnnotation(it) != null }
        }
        assertThat(verbs).isEmpty()
    }

    @Test
    fun `ExposureQualityResource is role-gated and read-only`() {
        assertNoPermitAll(ExposureQualityResource::class.java)
        val verbs = ExposureQualityResource::class.java.declaredMethods.flatMap { m ->
            listOf(POST::class.java, PUT::class.java, DELETE::class.java, PATCH::class.java)
                .filter { m.getAnnotation(it) != null }
        }
        assertThat(verbs).isEmpty()
    }

    private fun assertNoPermitAll(resource: Class<*>) {
        val methods = resource.declaredMethods.filter { m ->
            m.getAnnotation(GET::class.java) != null ||
                m.getAnnotation(POST::class.java) != null ||
                m.getAnnotation(PUT::class.java) != null ||
                m.getAnnotation(DELETE::class.java) != null ||
                m.getAnnotation(PATCH::class.java) != null
        }
        assertThat(methods).isNotEmpty()
        methods.forEach { m ->
            assertThat(m.getAnnotation(PermitAll::class.java))
                .describedAs("${m.name} must not be @PermitAll — money-path: use @RolesAllowed")
                .isNull()
        }
    }
}
