// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import io.smallrye.common.annotation.Blocking
import jakarta.annotation.Priority
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.ResourceInfo
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.ext.Provider
import org.eclipse.microprofile.jwt.JsonWebToken

/** A route that a closed party may still call. Every use needs a reason next to it. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class ClosedPartyAllowed

/**
 * Applies [ClosedPartyGuard] to every route, so that a new route is covered without doing anything.
 * The party is read exactly as the routes read it: the `party_id` claim, otherwise `sub`.
 *
 * A request without a customer token has no party here. Those routes serve public content, except
 * the passkey ones, which ask the guard themselves before they hand out a session.
 *
 * It runs after `RateLimitFilter`, so a refused caller cannot cause unlimited lookups.
 */
@Provider
@Blocking
@Priority(Priorities.USER + AFTER_RATE_LIMIT)
class ClosedPartyFilter(private val guard: ClosedPartyGuard, private val jwt: JsonWebToken) : ContainerRequestFilter {

    @Context
    lateinit var resourceInfo: ResourceInfo

    override fun filter(ctx: ContainerRequestContext) {
        if (resourceInfo.resourceMethod?.isAnnotationPresent(ClosedPartyAllowed::class.java) == true) return
        guard.refusalFor(claimedParty())?.let(ctx::abortWith)
    }

    // On a route that needs no token, an absent or unusable one is not an error.
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun claimedParty(): String? = try {
        CustomerEdgeResource.resolvePartyIdClaim(jwt.getClaim<String>("party_id"), jwt.subject)
    } catch (e: Exception) {
        null
    }
}

private const val AFTER_RATE_LIMIT = 100
