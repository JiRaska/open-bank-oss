// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.util.UUID

/**
 * Reads the ordering customer's account at `openbank-account-service` before an MT103 is released
 * (#15724). The bearer is swift's own principal (named oidc-client `m2m`), which account-service's
 * policy grants `account.read` and nothing else.
 */
@RegisterRestClient(configKey = "account-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/accounts")
@Produces(MediaType.APPLICATION_JSON)
interface AccountServiceClient {

    @GET
    @Path("/{accountId}")
    fun getById(@PathParam("accountId") accountId: UUID): Uni<AccountStandingResponse>
}

/** The only account fields this service reads. All nullable: a missing one means "no answer". */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AccountStandingResponse(val id: UUID? = null, val status: String? = null, val standing: StandingDto? = null)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StandingDto(val mayDebit: Boolean? = null, val restrictionReason: String? = null)
