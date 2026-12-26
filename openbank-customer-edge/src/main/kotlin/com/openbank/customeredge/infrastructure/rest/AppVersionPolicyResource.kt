// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import jakarta.annotation.security.PermitAll
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response

/**
 * `GET /customer/v1/app/version-policy`: which app versions are still supported. Public, because the app
 * asks before sign-in, and the same for every caller. It reads nothing from the request.
 *
 * The full path is on the class: a request goes to the class with the longest matching path, so a method
 * on a shorter one can be unreachable (#20394).
 */
@Path("/customer/v1/app/version-policy")
@Produces(MediaType.APPLICATION_JSON)
@PermitAll
class AppVersionPolicyResource(private val policy: AppVersionPolicy) {

    @GET
    fun versionPolicy(): Response =
        Response.fromResponse(EdgeJson.ok(policy.toWire())).header("Cache-Control", CACHE_CONTROL).build()

    companion object {
        const val CACHE_CONTROL = "public, max-age=300"
    }
}
