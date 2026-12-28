// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.libs.authz

import io.quarkus.security.runtime.QuarkusSecurityIdentity
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.Principal

class AdminElevationAttributesTest {
    private fun identity(attribute: Any?) = QuarkusSecurityIdentity.builder()
        .setPrincipal(Principal { "admin" })
        .addRole("ROLE_ADMIN")
        .apply { if (attribute != null) addAttribute(ADMIN_ELEVATION_IDENTITY_ATTRIBUTE, attribute) }
        .build()

    @Test
    fun `no elevation attribute adds no keys`() {
        assertEquals(emptyMap<String, Any?>(), adminElevationAttributes(identity(null)))
        assertEquals(emptyMap<String, Any?>(), adminElevationAttributes(null))
    }

    @Test
    fun `a live elevation is forwarded with id expiry roles and access`() {
        val attrs = adminElevationAttributes(
            identity(
                mapOf(
                    "id" to "e-1",
                    "expires_at" to 1_900_000_000L,
                    "roles" to listOf("ROLE_LEGAL_OFFICER"),
                    "access" to "READ",
                ),
            ),
        )
        assertEquals("e-1", attrs["admin_elevation_id"])
        assertEquals(1_900_000_000L, attrs["admin_elevation_expires_at"])
        assertEquals(listOf("ROLE_LEGAL_OFFICER"), attrs["admin_elevation_roles"])
        assertEquals("READ", attrs["admin_elevation_access"])
    }

    @Test
    fun `a malformed attribute still marks the request elevated but carries no expiry, so policy denies`() {
        val attrs = adminElevationAttributes(identity(mapOf("expires_at" to "soon")))
        assertTrue(attrs.containsKey("admin_elevation_id"))
        assertFalse(attrs.containsKey("admin_elevation_expires_at"))
    }

    @Test
    fun `malformed elevation values remain invalid when forwarded to policy`() {
        val nonMap = adminElevationAttributes(identity("bad"))
        assertTrue(nonMap.containsKey("admin_elevation_id"))
        assertEquals(null, nonMap["admin_elevation_id"])

        val malformed = adminElevationAttributes(
            identity(mapOf("id" to 123, "expires_at" to 1_900_000_000.5, "roles" to listOf(42), "access" to true)),
        )
        assertEquals(mapOf("admin_elevation_id" to null), malformed)
    }

    @Test
    fun `a restricted elevation forwards its restricted, approved and granted_at facts`() {
        val attrs = adminElevationAttributes(
            identity(
                mapOf(
                    "id" to "e-1",
                    "expires_at" to 1_900_001_800L,
                    "roles" to listOf("ROLE_LEGAL_SUPERVISOR"),
                    "access" to "READ",
                    "restricted" to true,
                    "restricted_case_id" to "11111111-2222-4333-8444-555555555555",
                    "approved" to true,
                    "granted_at" to 1_900_000_000L,
                ),
            ),
        )
        assertEquals(true, attrs["admin_elevation_restricted"])
        assertEquals("11111111-2222-4333-8444-555555555555", attrs["admin_elevation_restricted_case_id"])
        assertEquals(true, attrs["admin_elevation_approved"])
        assertEquals(1_900_000_000L, attrs["admin_elevation_granted_at"])
    }

    @Test
    fun `a missing malformed or contradictory case scope invalidates the elevation`() {
        val caseId = "11111111-2222-4333-8444-555555555555"
        for (scope in listOf(
            mapOf("restricted" to true),
            mapOf("restricted" to true, "restricted_case_id" to "invalid"),
            mapOf("restricted" to false, "restricted_case_id" to caseId),
        )) {
            val attrs = adminElevationAttributes(
                identity(scope + mapOf("id" to "e-1", "expires_at" to 1_900_000_000L)),
            )
            assertEquals(mapOf("admin_elevation_id" to null), attrs)
        }
    }

    @Test
    fun `malformed restricted facts are dropped, never coerced to true`() {
        val attrs = adminElevationAttributes(
            identity(mapOf("id" to "e-1", "restricted" to "true", "approved" to 1, "granted_at" to "now")),
        )
        assertFalse(attrs.containsKey("admin_elevation_restricted"))
        assertFalse(attrs.containsKey("admin_elevation_approved"))
        assertFalse(attrs.containsKey("admin_elevation_granted_at"))
    }

    @Test
    fun `an identity that cannot answer getAttribute is treated as not elevated`() {
        val strict = io.mockk.mockk<io.quarkus.security.identity.SecurityIdentity>()
        assertEquals(emptyMap<String, Any?>(), adminElevationAttributes(strict))
    }
}
