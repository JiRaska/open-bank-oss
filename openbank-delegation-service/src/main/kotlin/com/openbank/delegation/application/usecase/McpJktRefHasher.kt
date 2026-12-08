// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.domain.event.McpClientGrantFacts
import com.openbank.delegation.domain.model.DelegationGrant
import io.quarkus.logging.Log
import io.quarkus.runtime.Startup
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.nio.charset.StandardCharsets
import java.util.HexFormat
import java.util.Optional
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * ADR-0384 D2 `jktRef`: HMAC-SHA256 of the DPoP key thumbprint under a delegation-service key.
 *
 * A thumbprint is a 256-bit value, but an UNKEYED hash would still be a stable global identifier
 * any holder of the raw `jkt` (the client, mcp-service logs) could recompute and join on. Keyed,
 * only this service can link a `jktRef` back to a key. With no key configured the ref is `null` —
 * never a fallback digest — and the gap is announced once at boot (`@Startup`, so it is not deferred
 * to the first connection). Where `openbank.delegation.mcp-jkt-ref-key-required` is set (%prod), a
 * missing or short key (counted in UTF-8 bytes) stops the service from starting.
 */
@Startup
@ApplicationScoped
class McpJktRefHasher(
    @ConfigProperty(name = "openbank.delegation.mcp-jkt-ref-key") key: Optional<String>,
    @ConfigProperty(name = "openbank.delegation.mcp-jkt-ref-key-required", defaultValue = "false") required: Boolean,
) {
    private val keySpec: SecretKeySpec? = key
        .map { it.toByteArray(StandardCharsets.UTF_8) }
        .filter { it.size >= MIN_KEY_BYTES }
        .map { SecretKeySpec(it, ALGORITHM) }
        .orElse(null)

    init {
        if (keySpec == null) {
            // %prod sets `required`: a deployed service without the key refuses to boot rather than
            // publish lifecycle events whose jktRef nobody can ever correlate.
            check(!required) {
                "openbank.delegation.mcp-jkt-ref-key is unset or shorter than $MIN_KEY_BYTES bytes (ADR-0384 D2)"
            }
            Log.warn(
                "openbank.delegation.mcp-jkt-ref-key is unset or shorter than $MIN_KEY_BYTES bytes: " +
                    "MCP lifecycle events carry jktRef=null (ADR-0384 D2)",
            )
        }
    }

    fun refOf(thumbprint: String?): String? {
        val spec = keySpec ?: return null
        if (thumbprint.isNullOrBlank()) return null
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(spec)
        return HexFormat.of().formatHex(mac.doFinal(thumbprint.toByteArray(StandardCharsets.US_ASCII)))
    }

    fun factsOf(grant: DelegationGrant): McpClientGrantFacts = McpClientGrantFacts(
        grantId = grant.id,
        connectionId = grant.mcpConnectionId,
        grantorPartyId = grant.grantorPartyId,
        clientId = requireNotNull(grant.granteeClientId) { "MCP_CLIENT grant ${grant.id} has no client id" },
        resourceType = grant.resourceType,
        resourceId = grant.resourceId,
        capabilities = grant.capabilities,
        expiresAt = grant.validTo,
        jktRef = refOf(grant.granteeKeyThumbprint),
    )

    companion object {
        const val ALGORITHM = "HmacSHA256"
        const val MIN_KEY_BYTES = 32
    }
}
