// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sca.infrastructure.rest

import com.openbank.sca.domain.model.ConsumerScope
import com.openbank.sca.domain.model.ReservedNamespace

/**
 * Maps an authenticated consumer to its [ConsumerScope] (ADR-0335 D1). The principal id is the
 * Keycloak client_credentials identity `service-account-<clientId>` (rules.yaml: authz_policy).
 * Adding a scoped consumer is a reviewed code change here, pinned by ConsumerScopesTest, and must
 * match rules.yaml `scoped_sca_consumers` (ConsumerScopesRulesParityTest), which sca_rest_ext.rego reads.
 *
 * [ReservedNamespace.MCP_CONNECT] (ADR-0385 D3) is held by the authorization server's withheld-code
 * authenticator alone: Keycloak's `openbank-keycloak-mcp` client (openbank realm, ROLE_API only).
 * It may initiate and consume connect challenges and nothing else — the domain refuses it any
 * other purpose at initiate (ScaService.requireInitiateScope) and at consume (ConsumerScope).
 *
 * [ReservedNamespace.PSD2] (#15016) is held by psd2-service alone: it raises and consumes the
 * PSU's approval of a third party's consent or payment, and can touch no other challenge.
 */
object ConsumerScopes {
    private val reserved: Map<String, ReservedNamespace> = mapOf(
        "service-account-openbank-pension" to ReservedNamespace.PENSION,
        "service-account-openbank-keycloak-mcp" to ReservedNamespace.MCP_CONNECT,
        "service-account-openbank-psd2" to ReservedNamespace.PSD2,
    )

    /** The principals holding a reservation (held to rules.yaml by ConsumerScopesRulesParityTest). */
    fun reservedPrincipals(): Set<String> = reserved.keys

    fun forPrincipal(principalId: String?): ConsumerScope =
        reserved[principalId]?.let { ConsumerScope.Reserved(it) } ?: ConsumerScope.General
}
