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
import java.util.concurrent.ConcurrentHashMap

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
 * Two-phase rollout (`openbank.delegation.mcp-transport.mode`), because this hop carries a live
 * customer channel and the two services roll independently:
 * - `report`  — evaluate every MCP-only request, count what WOULD be refused
 *   (`decision=would_refuse`, by reason), log, and admit. Shipped first, so a delegation pod that
 *   rolls before mcp-service never refuses a customer call.
 * - `enforce` — refuse with 403 (`decision=refused`). Flipped by a one-line gitops change once
 *   both services have rolled and `would_refuse` has stayed at zero for 24 h.
 * The default when nothing configures it is `enforce` (fail closed). An unknown mode, or
 * `enforce` with no pinned identity, refuses to BOOT (this bean is [Startup]). `%dev`/`%test` run
 * `report` so plain-HTTP suites keep working; McpTransportGuardIT proves `enforce`, and
 * McpTransportReportModeIT proves `report` admits and counts.
 */
@Startup
@ApplicationScoped
class McpTransportGuard(
    @ConfigProperty(name = "openbank.delegation.mcp-transport.mode", defaultValue = ENFORCE)
    configuredMode: String,
    @ConfigProperty(name = "openbank.delegation.mcp-transport.caller-identity")
    callerIdentity: Optional<String>,
    private val registry: MeterRegistry,
) {
    private val identity: String? = callerIdentity.orElse("").trim().lowercase().takeIf { it.isNotEmpty() }

    private val mode: String = configuredMode.trim().lowercase()

    private val enforce: Boolean get() = mode == ENFORCE

    init {
        check(mode == ENFORCE || mode == REPORT) {
            "openbank.delegation.mcp-transport.mode must be '$REPORT' or '$ENFORCE'"
        }
        check(!enforce || identity != null) {
            "openbank.delegation.mcp-transport.mode is enforce but caller-identity is unset: " +
                "refusing to start rather than serve MCP-only routes without a pinned caller"
        }
        // Seed every series: Prometheus needs the zero for the 24 h would_refuse == 0 check.
        REASONS.forEach { reason -> DECISIONS.forEach { counter(reason, it) } }
    }

    @ServerRequestFilter
    fun guard(resource: SimpleResourceInfo, request: HttpServerRequest): Response? {
        if (!isMcpOnly(resource.resourceClass, resource.methodName)) return null
        val reason = refusal(request) ?: return null
        if (!enforce) {
            counter(reason, WOULD_REFUSE).increment()
            log.warnf("MCP-only operation WOULD be refused on transport (report mode, admitted): reason=%s", reason)
            return null
        }
        counter(reason, REFUSED).increment()
        log.warnf("MCP-only operation refused on transport: reason=%s", reason)
        return Response.status(Response.Status.FORBIDDEN)
            .type(MediaType.APPLICATION_JSON)
            .entity(mapOf("code" to CODE, "message" to "this operation requires the mcp-service mTLS identity"))
            .build()
    }

    /**
     * Fail closed on the method NAME: an operation is MCP-only when ANY public method of that name on
     * the resource class carries [McpTransportOnly]. Matching the exact invoked overload is not
     * reliable here: a Kotlin `suspend` method carries a trailing `Continuation` parameter the
     * resource info does not report, so an exact parameter match misses and a name-only fallback
     * then depends on reflection order, which an unannotated overload can win. Cached per class and
     * name; the set of resource classes is fixed at build time.
     */
    internal fun isMcpOnly(resourceClass: Class<*>, methodName: String): Boolean =
        mcpOnly.computeIfAbsent(resourceClass to methodName) { (cls, name) ->
            cls.methods.any { it.name == name && it.isAnnotationPresent(McpTransportOnly::class.java) }
        }

    private val mcpOnly = ConcurrentHashMap<Pair<Class<*>, String>, Boolean>()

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

    private fun counter(reason: String, decision: String) =
        registry.counter(METRIC, "reason", reason, "decision", decision)

    companion object {
        const val METRIC = "openbank.delegation.mcp.transport.refused"
        const val CODE = "MCP_TRANSPORT_REFUSED"
        const val PLAINTEXT = "plaintext"
        const val NO_CERTIFICATE = "no_certificate"
        const val IDENTITY_MISMATCH = "identity_mismatch"
        const val REPORT = "report"
        const val ENFORCE = "enforce"
        const val REFUSED = "refused"
        const val WOULD_REFUSE = "would_refuse"
        private val REASONS = listOf(PLAINTEXT, NO_CERTIFICATE, IDENTITY_MISMATCH)
        private val DECISIONS = listOf(REFUSED, WOULD_REFUSE)
        private const val DNS_SAN = 2
        private val log: Logger = Logger.getLogger(McpTransportGuard::class.java)
    }
}
