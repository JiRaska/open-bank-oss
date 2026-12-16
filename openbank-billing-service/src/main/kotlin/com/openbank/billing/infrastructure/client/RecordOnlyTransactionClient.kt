// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.client

import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.jboss.resteasy.reactive.RestResponse
import java.math.BigDecimal
import java.util.UUID

/** The same named identity is used for posting and recording while record-only mode is enabled. */
@RegisterRestClient(configKey = "transaction-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/transactions/record-only")
@Consumes(MediaType.APPLICATION_JSON)
interface RecordOnlyTransactionClient {
    @POST
    fun record(request: RecordOnlyTransactionRequest): Uni<RestResponse<Void>>
}

data class RecordOnlyTransactionRequest(
    val transactionId: UUID,
    val journalId: UUID,
    val accountId: UUID,
    val amount: BigDecimal,
    val currencyCode: String,
    val description: String,
    val side: String,
    val type: String,
)
