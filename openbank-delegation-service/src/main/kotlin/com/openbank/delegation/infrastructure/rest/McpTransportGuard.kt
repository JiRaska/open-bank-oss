// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.rest

import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.vertx.core.http.HttpServerRequest
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import org.jboss.resteasy.reactive.server.ServerRequestFilter
import org.jboss.resteasy.reactive.server.SimpleResourceInfo
import java.security.cert.X509Certificate
import java.util.Optional

/**
 * Marks an operation only mcp-service may call. Such an operation is served only over the 8443
 * listener, and only to a caller whose VERIFIED client certificate carries the DNS SAN pinned in
 * `openbank.delegation.mcp-transport.caller-identity` ([McpTransportGuard]).
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class McpTransportOnly

/**
 * ADR-0383 D3: the mcp-service -> delegation-service hop is authenticated by mTLS IDENTITY, on top
 * of the bearer token and the in-code service-account checks, which stay as they are.
 *
 * The 8443 listener runs client auth `request`, not `required`, because balance-service and
 * customer-edge call other routes on it with server-only TLS. So a certificate is optional at the
 * handshake and mandatory HERE, for every [McpTransportOnly] operation:
 * - plain HTTP (8126)                    -> 403, reason `plaintext`
 * - TLS with no client certificate        -> 403, reason `no_certificate`
 * - verified certificate, any other SAN   -> 403, reason `identity_mismatch` (every fleet workload
 *   holds a fleet-CA certificate, so "it chains" is not enough)
 *
 * The certificate reaching this filter has already been verified by the listener against its
 * trust store (an untrusted chain fails the handshake). Only DNS SANs count; the CN never does —
 * the same rule mcp-service's `ClientAddressResolver` applies to the edge.
 *
 * Post-matching on purpose: the decision keys on the resource METHOD, not on a path string, so no
 * path spelling (trailing slash, encoding, case) can reach an annotated method around it.
 *
 * Fail closed: with enforcement on, a missing caller identity refuses to BOOT (this bean is
 * [Startup]), so a misconfigured pod never serves the routes at all. `%dev`/`%test` turn
 * enforcement off so the existing plain-HTTP suites keep running; McpTransportGuardIT turns it on.
 */
@Startup
@ApplicationScoped
class McpTransportGuard(
    @ConfigProperty(name = "openbank.delegation.mcp-transport.enforce", defaultValue = "true")
    private val enforce: Boolean,
    @ConfigProperty(name = "openbank.delegation.mcp-transport.caller-identity")
    callerIdentity: Optional<String>,
    private val registry: MeterRegistry,
) {
    private val identity: String? = callerIdentity.orElse("").trim().lowercase().takeIf { it.isNotEmpty() }

    init {
        check(!enforce || identity != null) {
            "openbank.delegation.mcp-transport.enforce is on but caller-identity is unset: " +
                "refusing to start rather than serve MCP-only routes without a pinned caller"
        }
        REASONS.forEach { counter(it) }
    }

    @ServerRequestFilter
    fun guard(resource: SimpleResourceInfo, request: HttpServerRequest): Response? {
        if (!enforce) return null
        val method = resource.resourceClass.methods.firstOrNull {
            it.name == resource.methodName && it.parameterTypes.contentEquals(resource.parameterTypes)
        } ?: resource.resourceClass.methods.firstOrNull { it.name == resource.methodName }
        if (method?.isAnnotationPresent(McpTransportOnly::class.java) != true) return null
        val reason = refusal(request) ?: return null
        counter(reason).increment()
        log.warnf("MCP-only operation refused on transport: reason=%s", reason)
        return Response.status(Response.Status.FORBIDDEN)
            .type(MediaType.APPLICATION_JSON)
            .entity(mapOf("code" to CODE, "message" to "this operation requires the mcp-service mTLS identity"))
            .build()
    }

    /** Null when admitted; otherwise the closed refusal reason. */
    internal fun refusal(request: HttpServerRequest): String? {
        if (!request.isSSL) return PLAINTEXT
        val leaf = runCatching { request.connection()?.peerCertificates()?.firstOrNull() }.getOrNull()
            as? X509Certificate ?: return NO_CERTIFICATE
        return if (carriesIdentity(leaf)) null else IDENTITY_MISMATCH
    }

    internal fun carriesIdentity(leaf: X509Certificate): Boolean {
        val sans = runCatching { leaf.subjectAlternativeNames }.getOrNull() ?: return false
        return sans.any { it.size >= 2 && it[0] == DNS_SAN && (it[1] as? String)?.lowercase() == identity }
    }

    private fun counter(reason: String) = registry.counter(METRIC, "reason", reason)

    companion object {
        const val METRIC = "openbank.delegation.mcp.transport.refused"
        const val CODE = "MCP_TRANSPORT_REFUSED"
        const val PLAINTEXT = "plaintext"
        const val NO_CERTIFICATE = "no_certificate"
        const val IDENTITY_MISMATCH = "identity_mismatch"
        private val REASONS = listOf(PLAINTEXT, NO_CERTIFICATE, IDENTITY_MISMATCH)
        private const val DNS_SAN = 2
        private val log: Logger = Logger.getLogger(McpTransportGuard::class.java)
    }
}
