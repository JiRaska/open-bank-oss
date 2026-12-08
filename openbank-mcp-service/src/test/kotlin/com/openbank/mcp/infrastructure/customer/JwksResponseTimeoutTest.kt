// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.quarkus.oidc.common.OidcRequestFilter
import io.vertx.mutiny.core.buffer.Buffer
import io.vertx.mutiny.ext.web.client.HttpRequest
import org.junit.jupiter.api.Test

class JwksResponseTimeoutTest {
    @Test
    fun `a JWKS request has a bounded response-idle timeout`() {
        val request = mockk<HttpRequest<Buffer>>(relaxed = true)
        val context = mockk<OidcRequestFilter.OidcRequestFilterContext> {
            every { request() } returns request
        }

        JwksResponseTimeout().filter(context).await().indefinitely()

        verify(exactly = 1) { request.idleTimeout(5_000L) }
    }
}
