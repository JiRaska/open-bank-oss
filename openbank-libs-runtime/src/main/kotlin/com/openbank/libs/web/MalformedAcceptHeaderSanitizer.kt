// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.web

import io.quarkus.vertx.http.runtime.filters.Filters
import io.vertx.ext.web.RoutingContext
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.event.Observes
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType

/**
 * Drops unparseable media ranges from the inbound `Accept` header, fleet-wide (issue #17597).
 *
 * ## The defect this exists to remove
 * An `Accept` header whose media ranges are ALL unparseable (`Accept: ;`, `Accept: @@@`) makes the
 * server answer **500** on every endpoint and every path — the matched 200, the routing 404, the
 * method-mismatch 405 and the auth 401 alike. The parse throws `IllegalArgumentException: Failed to
 * parse media type` deep in RESPONSE SERIALISATION (`ServerMediaType.negotiateProduces`), past the
 * `ExceptionMapper` stage, so no mapper can catch it; RESTEasy falls to its last-resort handler and
 * emits a bare `Error id ...` 500.
 *
 * ## Why a Vert.x request filter, not a JAX-RS `@PreMatching` filter
 * The first fix (#17658) was a JAX-RS `@Provider @PreMatching ContainerRequestFilter` that mutated
 * the `ContainerRequestContext` headers. Measured LIVE on openbank-delegation-service 2026-12-01,
 * that reached the negotiation of a MATCHED resource's response (the 200/406 cases) but NOT the
 * framework error-response paths: a routing 404 and a method-mismatch 405 under `Accept: ;` still
 * answered 500, because those responses negotiate their media type off the RAW request headers, not
 * the JAX-RS context the `@PreMatching` filter mutates. (Reproduced as a RED test first:
 * openbank-clearing-simulator's `ContentNegotiationRobustnessIT` error-path cases 500 on the old
 * filter.)
 *
 * Sanitising at the Vert.x HTTP layer — before routing, authentication and any negotiation — fixes
 * the RAW headers every later stage reads, so it covers every path uniformly. Registered at
 * `Int.MAX_VALUE` priority so it runs before the security handlers (same mechanism and priority as
 * `openbank-mcp-service`'s path-canonical filter), which is what lets it also defuse the 401 path.
 *
 * ## Why sanitise-and-proceed, not 400/406
 * A completely unparseable `Accept` is treated as ABSENT, which RFC 7231 §5.3.2 defines as "accept
 * any media type". That keeps a garbage header from being more fatal than a missing one and, unlike
 * a 400, adds no new client-facing rejection on the ~63 modules that share this library (28
 * money-path). It also cannot re-enter the bug: a 400/406 body would itself be serialised against
 * the same broken `Accept` and 500 again unless the header were fixed first — so fixing the header
 * is the whole job. Only UNPARSEABLE ranges are dropped: a header with at least one valid range
 * keeps that range, so a legitimate `Accept: application/pdf` against a JSON-only endpoint still
 * negotiates to a correct **406** — never turned into a 2xx.
 */
@ApplicationScoped
class MalformedAcceptHeaderSanitizer {

    fun register(@Observes filters: Filters) {
        filters.register(::sanitize, PRIORITY)
    }

    internal fun sanitize(ctx: RoutingContext) {
        val headers = ctx.request().headers()
        val present = headers.getAll(HttpHeaders.ACCEPT)
        if (present.isNotEmpty()) {
            when (val decision = decide(present)) {
                Decision.Keep -> Unit
                // Nothing usable: an all-garbage header (`;`, `@@@`) OR one carrying no range at all
                // (`,`, empty). Remove it so negotiation reads it as absent (accept any media type).
                Decision.Drop -> headers.remove(HttpHeaders.ACCEPT)
                // Keep the valid subset verbatim so the q-values and ordering the client did send
                // survive. `set` replaces every existing `Accept` line with the single clean value.
                is Decision.Replace -> headers.set(HttpHeaders.ACCEPT, decision.value)
            }
        }
        ctx.next()
    }

    internal sealed interface Decision {
        data object Keep : Decision
        data object Drop : Decision
        data class Replace(val value: String) : Decision
    }

    companion object {
        // Int.MAX_VALUE: run before every other filter AND before the security handlers, so the
        // 401 challenge is negotiated against the already-sanitised header. Mirrors the fleet's
        // McpPathCanonicalFilter, which documents this priority as "before the security handlers".
        private const val PRIORITY = Int.MAX_VALUE

        /**
         * Classifies the raw `Accept` header lines (each possibly carrying several comma-separated
         * ranges) into leave-as-is, drop-entirely, or replace-with-the-valid-subset. Pure, so the
         * decision is unit-tested without a running server; [sanitize] applies it to the live
         * Vert.x header map.
         */
        internal fun decide(acceptLines: List<String>): Decision {
            val ranges = acceptLines.asSequence()
                .flatMap { it.split(',').asSequence() }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
            val parseable = ranges.filter(::isParseable)
            return when {
                // All present ranges parse — leave the header exactly as the client sent it.
                ranges.isNotEmpty() && parseable.size == ranges.size -> Decision.Keep
                parseable.isEmpty() -> Decision.Drop
                else -> Decision.Replace(parseable.joinToString(", "))
            }
        }

        // MediaType.valueOf delegates to the SAME RuntimeDelegate (MediaTypeHeaderDelegate) the
        // server's content negotiation uses, so "parseable here" == "parseable there" by
        // construction — not a second, drifting parser.
        private fun isParseable(range: String): Boolean = try {
            MediaType.valueOf(range)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
