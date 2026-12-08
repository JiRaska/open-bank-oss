// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.clients.account.read

import io.smallrye.mutiny.Uni
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.Response
import java.util.UUID

/**
 * The READ-ONLY subset of the generated `AccountsApi` (#16600): the two lookups a read-side consumer
 * needs, and nothing that can write. A consumer that only reads (the customer MCP channel, ADR-0383
 * D6) extends this instead of the generated interface, so its M2M-authenticated client does not even
 * DECLARE the tag's create/close/freeze/authorization/pocket/goal operations.
 *
 * Hand-written but contract-bound: `AccountReadApiContractTest` requires every method here to match
 * the generated operation of the same name (verb, full path, parameter types, return type), so a
 * provider spec change that moves either route fails this module's build, not a consumer at runtime.
 * Do not add a method that is not a GET — the MCP propose-only gate reads this interface too.
 */
interface AccountReadApi {

    /** `GET /api/v1/accounts/{accountId}` — `@Authorize(account.read)` downstream. */
    @GET
    @Path("/api/v1/accounts/{accountId}")
    @Produces("application/json")
    fun getAccount(@PathParam("accountId") accountId: UUID): Uni<Response>

    /** `GET /api/v1/accounts/iban/{iban}` — `@Authorize(account.read)` downstream. */
    @GET
    @Path("/api/v1/accounts/iban/{iban}")
    @Produces("application/json")
    fun getAccountByIban(@PathParam("iban") iban: String): Uni<Response>
}
