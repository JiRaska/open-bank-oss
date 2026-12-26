// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.security

import io.smallrye.config.SmallRyeConfigBuilder
import io.smallrye.config.SmallRyeConfigBuilderCustomizer

/**
 * Gives every Quarkus OIDC client, the default one and each named one, a refresh margin (#20421).
 *
 * Without `refresh-token-time-skew` Quarkus reuses an access token up to the second it expires, so a
 * token that is valid when the caller picks it can be expired when the callee verifies it: one 401
 * per token lifetime. With the margin the caller fetches a new token while the old one still works.
 *
 * Named clients do not inherit settings from the default client, so a literal key could only cover
 * names known in advance. SmallRye's default values accept wildcards, which cover any name. They
 * rank below every other config source, so a service can still set the property for one client.
 *
 * Discovered through `META-INF/services`; see `openbank-libs/docs/oidc-client-token-refresh.md`.
 */
internal class OidcClientRefreshMarginCustomizer : SmallRyeConfigBuilderCustomizer {
    override fun configBuilder(builder: SmallRyeConfigBuilder) {
        builder.withDefaultValue(NAMED_CLIENTS, MARGIN)
        builder.withDefaultValue(DEFAULT_CLIENT, MARGIN)
    }

    internal companion object {
        const val MARGIN = "30S"
        private const val NAMED_CLIENTS = "quarkus.oidc-client.*.refresh-token-time-skew"

        // Matches quarkus.oidc-client.refresh-token-time-skew. Deliberately not spelled out: a literal
        // default is listed as a property name, and Quarkus then logs it as an unrecognized key in
        // every service that does not have the oidc-client extension. A wildcard is never listed.
        private const val DEFAULT_CLIENT = "quarkus.*.refresh-token-time-skew"
    }
}
