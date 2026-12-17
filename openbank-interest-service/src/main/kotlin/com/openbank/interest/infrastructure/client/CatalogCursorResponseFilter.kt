// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientResponseContext
import jakarta.ws.rs.client.ClientResponseFilter
import jakarta.ws.rs.core.Response.Status

/** Records responses to the Catalog event poll separately from failures before dispatch. */
@ApplicationScoped
internal class CatalogCursorResponseFilter(registry: MeterRegistry) : ClientResponseFilter {
    private val unauthorized = registry.counter(RESPONSE_COUNTER, "status", "401")
    private val forbidden = registry.counter(RESPONSE_COUNTER, "status", "403")

    override fun filter(requestContext: ClientRequestContext, responseContext: ClientResponseContext) {
        if (requestContext.method != HttpMethod.GET ||
            requestContext.uri.rawPath != PRODUCT_CATALOG_PATH + PRODUCT_CATALOG_EVENTS_PATH
        ) {
            return
        }

        when (responseContext.status) {
            Status.UNAUTHORIZED.statusCode -> unauthorized.increment()
            Status.FORBIDDEN.statusCode -> forbidden.increment()
        }
    }

    private companion object {
        const val RESPONSE_COUNTER = "openbank.interest.catalog.cursor.auth.responses"
    }
}
