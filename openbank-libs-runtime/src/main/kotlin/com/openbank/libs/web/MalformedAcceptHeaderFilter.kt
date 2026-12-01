// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.web

import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.PreMatching
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.ext.Provider

/**
 * Drops unparseable media ranges from the inbound `Accept` header, fleet-wide (issue #17597).
 *
 * ## The defect this exists to remove
 * An `Accept` header whose media ranges are ALL unparseable (`Accept: ;`, `Accept: @@@`) makes the
 * server answer **500** on every endpoint and every path — the matched 200, the routing 404, and
 * the auth 401 alike. Measured on openbank-clearing-simulator at Quarkus REST 3.38:
 *
 * ```
 * Accept: ;                    -> 500   (bug)
 * Accept: @@@                  -> 500   (bug)
 * Accept: application/json, ;  -> 200   (one valid range already tolerated)
 * Accept: application/json;q=  -> 200
 * Accept: application/pdf      -> 406   (legitimate "cannot produce" — correct, must be preserved)
 * ```
 *
 * The 500 is NOT reachable by an `ExceptionMapper`, which is why there is a filter here and not a
 * mapper. The parse throws `IllegalArgumentException: Failed to parse media type` deep in RESPONSE
 * SERIALISATION — `ServerMediaType.negotiateProduces` <- `ServerSerialisers.findBestMatchingServerWriter`
 * <- `DynamicEntityWriter.write` <- `ResponseWriterHandler` — i.e. while writing a response the
 * resource (or a mapper) has already produced. RESTEasy cannot route that back through the mapper
 * chain (it would loop on the same broken `Accept` writing the mapped error), so it falls to the
 * built-in last-resort handler and emits a bare `Error id ...` 500. The fleet's shared
 * `IllegalArgumentExceptionMapper` (-> 400) is therefore bypassed, measured by effect: the mapper
 * exists and the response was still 500.
 *
 * ## Why sanitise-and-proceed, not 400/406
 * A completely unparseable `Accept` is treated as ABSENT, which RFC 7231 §5.3.2 defines as
 * "accept any media type" (a wildcard range). That keeps a garbage header from being more fatal than a missing
 * one, and — unlike returning 400 — introduces no new client-facing rejection on the ~63 modules
 * that share this library (28 money-path). It also cannot re-enter the bug: a 400/406 body would
 * itself be serialised against the same broken `Accept` and 500 again unless the header were fixed
 * first, so fixing the header is the whole job.
 *
 * Only unparseable ranges are dropped. A header with at least one valid range keeps that range, so
 * a legitimate `Accept: application/pdf` against a JSON-only endpoint still negotiates to a correct
 * **406** — this filter never turns an unsatisfiable-but-valid preference into a 2xx.
 *
 * `@PreMatching` so it runs before routing and authentication: the 404 and 401 paths 500 too, and
 * only a pre-matching filter is permitted to mutate the request headers that later negotiation reads.
 */
@Provider
@PreMatching
class MalformedAcceptHeaderFilter : ContainerRequestFilter {

    override fun filter(ctx: ContainerRequestContext) {
        val headers = ctx.headers ?: return
        val raw = headers[HttpHeaders.ACCEPT] ?: return
        // One header line may carry several comma-separated ranges; a client may also send several
        // Accept lines. Flatten both into individual ranges.
        val ranges = raw.asSequence()
            .filterNotNull()
            .flatMap { it.split(',').asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val parseable = ranges.filter(::isParseable)
        when {
            // All present ranges parse — leave the header exactly as the client sent it.
            ranges.isNotEmpty() && parseable.size == ranges.size -> return
            // Nothing usable: an all-garbage header (`;`, `@@@`) OR a header carrying no range at
            // all (`,`, empty). Treat as absent (RFC 7231 §5.3.2 — accept any media type).
            parseable.isEmpty() -> headers.remove(HttpHeaders.ACCEPT)
            // Keep the valid subset verbatim so q-values and ordering the client did send survive.
            else -> headers.putSingle(HttpHeaders.ACCEPT, parseable.joinToString(", "))
        }
    }

    // MediaType.valueOf delegates to the SAME RuntimeDelegate (MediaTypeHeaderDelegate) that the
    // server's content negotiation uses, so "parseable here" == "parseable there" by construction —
    // not a second, drifting parser.
    private fun isParseable(range: String): Boolean = try {
        MediaType.valueOf(range)
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}
