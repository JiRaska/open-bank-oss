// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.anacredit.contract

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import jakarta.ws.rs.Path
import kotlin.reflect.KClass

internal const val ANACREDIT = "openbank-anacredit-service"

/** Parses like the service's REST clients: exact decimals, and fields nobody declared are ignored. */
internal val sourceMapper: ObjectMapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

/** The path the client really calls, to compare with the literal the pact expects. */
internal fun clientPath(client: KClass<*>, method: String): String = client.java.getAnnotation(Path::class.java).value +
    client.java.methods.single { it.name == method }.getAnnotation(Path::class.java).value
