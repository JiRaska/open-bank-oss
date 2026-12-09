// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.customer

import io.quarkus.arc.Unremovable
import io.quarkus.oidc.common.OidcEndpoint
import io.quarkus.oidc.common.OidcRequestFilter
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped

/** A JWKS peer that connects but stops sending must not keep an authentication request waiting. */
@ApplicationScoped
@Unremovable
@OidcEndpoint(OidcEndpoint.Type.JWKS)
class JwksResponseTimeout : OidcRequestFilter {
    override fun filter(context: OidcRequestFilter.OidcRequestFilterContext): Uni<Void> {
        context.request().idleTimeout(JWKS_IDLE_TIMEOUT_MS)
        return Uni.createFrom().voidItem()
    }

    private companion object {
        const val JWKS_IDLE_TIMEOUT_MS = 5_000L
    }
}
