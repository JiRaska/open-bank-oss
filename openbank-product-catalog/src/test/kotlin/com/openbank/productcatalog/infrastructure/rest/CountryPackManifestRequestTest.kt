// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.openbank.productcatalog.CountryPackFixtureScope
import com.openbank.productcatalog.canonicalCountryPack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

class CountryPackManifestRequestTest {
    private val mapper = ObjectMapper().findAndRegisterModules().registerKotlinModule()

    @ParameterizedTest
    @ValueSource(strings = ["packs", "sources", "owners", "requiredControls", "evidence"])
    fun `a null array element is rejected with its field and index`(field: String) {
        val request = requestWithNullElement(field)

        val failure = assertThrows(IllegalArgumentException::class.java) { request.manifest() }

        val path = if (field == "packs") field else "envelope.$field"
        assertEquals("$path[0] must not be null", failure.message)
    }

    @Suppress("UNCHECKED_CAST")
    private fun requestWithNullElement(field: String): CountryPackManifestRequest {
        val scope = CountryPackFixtureScope(UUID.randomUUID(), UUID.randomUUID(), offering = UUID.randomUUID())
        val root = canonicalCountryPack(scope).request().toMutableMap()
        if (field == "packs") {
            root[field] = listOf(null)
        } else {
            val envelope = (root.getValue("envelope") as Map<String, Any?>).toMutableMap()
            envelope[field] = listOf(null)
            root["envelope"] = envelope
        }
        return mapper.convertValue(root, CountryPackManifestRequest::class.java)
    }
}
