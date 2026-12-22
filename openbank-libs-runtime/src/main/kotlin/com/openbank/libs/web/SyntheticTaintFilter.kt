// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.web

import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.synthetic.SyntheticTaint
import io.opentelemetry.api.baggage.Baggage
import io.opentelemetry.context.Context
import io.opentelemetry.context.Scope
import jakarta.inject.Inject
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.ContainerResponseContext
import jakarta.ws.rs.container.ContainerResponseFilter
import jakarta.ws.rs.container.ResourceInfo
import jakarta.ws.rs.ext.Provider
import org.eclipse.microprofile.config.Config
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import org.jboss.logging.MDC
import java.util.Optional
import jakarta.ws.rs.core.Context as RestContext

/** Request property key carrying the taint decision to anything downstream in the same request. */
const val SYNTHETIC_TAINT_PROPERTY: String = "openbank.synthetic"

/** MDC key, so every log line of a canary request is attributable without guessing. */
const val MDC_SYNTHETIC: String = "synthetic"

/** Request-scoped OTel context handle; closed by [SyntheticTaintResponseFilter]. */
private const val SYNTHETIC_TAINT_BAGGAGE_SCOPE_PROPERTY: String = "openbank.synthetic.baggage-scope"

/** Allows one verified service-account client to relay synthetic origin on this method. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class SyntheticTaintRelay(val clientId: String, val enabledProperty: String = "")

/**
 * Where the synthetic taint ENTERS the platform (ADR-0252 phase 1, issue #4348).
 *
 * A canary's request arrives carrying [SyntheticTaint.KAFKA_HEADER]; this filter decides whether
 * to believe it, and publishes the answer for the rest of the request.
 *
 * ## The header is a claim, not a fact — and believing it blindly is a hole
 *
 * The taint's whole purpose is to exclude activity from regulatory aggregates and the AML
 * baseline. So a header that any caller could set would let anyone mark their own payments as
 * synthetic and drop themselves out of AML scoring and the regulatory returns. That is a
 * self-service evasion primitive, and it would be introduced by the very mechanism built to
 * make the platform more honest.
 *
 * Hence: the header is honoured **only** from a verified service-account JWT named in
 * `openbank.synthetic.trusted-principals`, with matching `azp`, `preferred_username` and subject
 * claims, and that list is **empty by default**. Shipping this
 * filter therefore changes nothing anywhere until an operator names the canary principals in one
 * environment. A resource method may name a verified relay with [SyntheticTaintRelay]; this
 * applies only to the matched method and never changes the service-wide allowlist. An anonymous
 * request can never taint, no matter what it sends.
 *
 * ## Fail-to-real, everywhere
 *
 * Absent header, unparseable value, unauthenticated caller, unverified service account, empty
 * configuration — all mean REAL. The asymmetry is argued in [SyntheticTaint]: real-read-as-
 * synthetic silently removes real customer money from a regulatory return, which is unbounded
 * and invisible; synthetic-read-as-real is visible and bounded.
 *
 * ## An untrusted attempt is a security signal, not noise
 *
 * A caller that sends the header without being trusted gets ignored *and* logged at WARN. Nobody
 * sends that header by accident, so a single occurrence in production
 * is either a misconfigured canary or someone probing for exactly the hole described above.
 *
 * ## Blast radius
 *
 * `@Provider` means this runs on every request of every service that depends on libs-runtime, so
 * it reads the JAX-RS `SecurityContext` and injects configuration plus the CDI request holder.
 * It does not change the caller identity or trust list; the holder requires an active request context.
 */
@Provider
class SyntheticTaintRequestFilter : ContainerRequestFilter {

    /**
     * Comma-separated service-account names allowed to assert the taint — the canary service accounts,
     * nothing else. `Optional<String>` rather than a bare `String`: an unset property throws
     * `SRCFG00040` at boot for the latter, and this filter is on every service's request path.
     *
     * Empty by default, which means no caller can taint anything until someone deliberately
     * names one. A default that trusted anybody would be the hole this filter exists to close.
     */
    @ConfigProperty(name = "openbank.synthetic.trusted-principals")
    lateinit var trustedPrincipals: Optional<String>

    /**
     * The request-scoped carrier read by suspend resource methods. Every decision below is written
     * to both this Boolean and the JAX-RS request property. Controlled property-loss tests check
     * the holder read without claiming to reproduce the older image's dispatch mechanism.
     */
    @Inject
    lateinit var taintContext: SyntheticTaintContext

    @Inject
    private lateinit var config: Config

    @RestContext
    lateinit var resourceInfo: ResourceInfo

    private val log = Logger.getLogger(SyntheticTaintRequestFilter::class.java)

    override fun filter(ctx: ContainerRequestContext) {
        val claimed = SyntheticTaint.isTainted(ctx.getHeaderString(SyntheticTaint.KAFKA_HEADER))
        if (!claimed) {
            markReal(ctx)
            return
        }
        val principal = ctx.securityContext?.userPrincipal
        val trusted = ServiceAccountIdentity.verifiedClientId(principal)?.let { clientId ->
            "${ServiceAccountIdentity.PRINCIPAL_PREFIX}$clientId" in trustedNames() ||
                clientId == matchedRelayClient()
        } ?: false
        if (!trusted) {
            // Never raise a 4xx: the request itself is legitimate, only its claim is not. Rejecting
            // it would turn a monitoring nicety into an availability risk on every service's
            // request path, which is a bad trade for a claim we can simply decline to believe.
            log.warn(
                "synthetic taint REFUSED: caller is not a verified service account in " +
                    "openbank.synthetic.trusted-principals or the matched resource relay; " +
                    "treating the request as real. Nobody sends this header by accident.",
            )
            markReal(ctx)
            return
        }
        ctx.setProperty(SYNTHETIC_TAINT_PROPERTY, true)
        taintContext.tainted = true
        MDC.put(MDC_SYNTHETIC, "true")
        // This is the observability rail, not an authorization input. Only the trusted decision
        // above may set it; every other path removes an inbound value in [markReal].
        val baggage = Baggage.current().toBuilder()
            .put(SyntheticTaint.BAGGAGE_KEY, SyntheticTaint.headerValue())
            .build()
        ctx.setProperty(
            SYNTHETIC_TAINT_BAGGAGE_SCOPE_PROPERTY,
            baggage.storeInContext(Context.current()).makeCurrent(),
        )
    }

    /**
     * Records the request as real. The OTel server instrumentation has already made the caller's
     * W3C `baggage` current, and [SyntheticTaint.BAGGAGE_KEY] in it is read downstream
     * ([com.openbank.libs.messaging.SyntheticTaintKafkaRail.currentlyTainted],
     * [SyntheticTaintClientFilter]) — so an inbound entry the trust decision did not set is removed
     * here, for the rest of the request. The scope is closed by [SyntheticTaintResponseFilter].
     */
    private fun markReal(ctx: ContainerRequestContext) {
        ctx.setProperty(SYNTHETIC_TAINT_PROPERTY, false)
        taintContext.tainted = false
        val inbound = Baggage.current()
        if (inbound.getEntryValue(SyntheticTaint.BAGGAGE_KEY) == null) return
        val cleaned = inbound.toBuilder().remove(SyntheticTaint.BAGGAGE_KEY).build()
        ctx.setProperty(
            SYNTHETIC_TAINT_BAGGAGE_SCOPE_PROPERTY,
            cleaned.storeInContext(Context.current()).makeCurrent(),
        )
    }

    private fun matchedRelayClient(): String? = if (::resourceInfo.isInitialized) {
        runCatching { resourceInfo.resourceMethod }.getOrNull()
            ?.getAnnotation(SyntheticTaintRelay::class.java)
            ?.takeIf { relayEnabled(it.enabledProperty) }
            ?.clientId
    } else {
        null
    }

    private fun relayEnabled(property: String): Boolean {
        if (property.isEmpty()) return true
        return runCatching { config.getOptionalValue(property, Boolean::class.javaObjectType).orElse(false) }
            .getOrDefault(false)
    }

    // `isInitialized` rather than a Kotlin default on the field. A Kotlin default on a
    // @ConfigProperty generates a synthetic constructor that ArC builds the bean through, and the
    // annotation is then never consulted — the field keeps its fallback whatever the environment
    // says, with no error anywhere (the lending intake case, #4348's sibling gate
    // check-configproperty-kotlin-defaults.py). For THIS field that failure is silent in the worst
    // direction: the trusted list would be permanently empty, the taint could never be honoured,
    // and the canaries would look like they were simply not configured yet.
    //
    // Uninitialized therefore means "trust nobody", which is the same answer as an empty list —
    // fail-to-real, consistent with everything else here.
    private fun trustedNames(): Set<String> =
        (if (::trustedPrincipals.isInitialized) trustedPrincipals.orElse("") else "")
            .split(",")
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
}

/**
 * Clears the MDC key the request filter set. Symmetric with [CorrelationIdResponseFilter], and
 * necessary for the same reason: worker threads are pooled, so an MDC entry left behind marks
 * the NEXT request on that thread as synthetic — which would put a real customer's log lines,
 * and anything keyed off them, on the wrong side of the taint.
 */
@Provider
class SyntheticTaintResponseFilter : ContainerResponseFilter {
    override fun filter(req: ContainerRequestContext, resp: ContainerResponseContext) {
        // The scope is created after a trusted assertion, or when an inbound baggage entry had to
        // be removed. Closing it is as important as the
        // MDC cleanup: OTel Context is thread-local, and a leak would mark the next request's
        // trace as synthetic. A malformed/missing property is intentionally ignored; it means
        // the request was real or an earlier filter failed before context setup.
        (req.getProperty(SYNTHETIC_TAINT_BAGGAGE_SCOPE_PROPERTY) as? Scope)?.close()
        MDC.remove(MDC_SYNTHETIC)
    }
}
