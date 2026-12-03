// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.infrastructure.config

import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty

/**
 * ADR-0394 D3: refuses to boot when `openbank.catalog.home-country` is not an ISO 3166-1 alpha-2
 * code. The value is written onto every passport grant, and a malformed one would otherwise
 * surface only as a database CHECK violation on the first proposal, long after the deploy went green.
 */
@Startup
@ApplicationScoped
class HomeCountryGuard(
    @ConfigProperty(name = "openbank.catalog.home-country") homeCountry: String,
) {
    init {
        validate(homeCountry)
    }

    companion object {
        private val ALPHA2 = Regex("^[A-Z]{2}$")

        fun validate(homeCountry: String) {
            require(ALPHA2.matches(homeCountry)) {
                "openbank.catalog.home-country must be an ISO 3166-1 alpha-2 code (two uppercase letters), " +
                    "got '$homeCountry'"
            }
        }
    }
}
