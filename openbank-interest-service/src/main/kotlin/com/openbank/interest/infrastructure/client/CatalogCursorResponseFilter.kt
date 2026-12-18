// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.client

import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.client.ClientRequestContext
import jakarta.ws.rs.client.ClientResponseContext
import jakarta.ws.rs.client.ClientResponseFilter
import jakarta.ws.rs.core.Response.Status

/** Records responses to the Catalog event poll separately from failures before dispatch. */
@ApplicationScoped
internal class CatalogCursorResponseFilter(private val metrics: CatalogCursorResponseMetrics) : ClientResponseFilter {
    override fun filter(requestContext: ClientRequestContext, responseContext: ClientResponseContext) {
        if (requestContext.method != HttpMethod.GET ||
            !requestContext.uri.rawPath.orEmpty().endsWith(EVENTS_PATH_SUFFIX)
        ) {
            return
        }

        when (responseContext.status) {
            Status.UNAUTHORIZED.statusCode -> metrics.unauthorized.increment()
            Status.FORBIDDEN.statusCode -> metrics.forbidden.increment()
        }
    }

    private companion object {
        // A suffix, not an exact path: the configured base URL may carry a path prefix.
        const val EVENTS_PATH_SUFFIX = PRODUCT_CATALOG_PATH + PRODUCT_CATALOG_EVENTS_PATH
    }
}
