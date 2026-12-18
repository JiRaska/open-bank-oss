// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.outbox

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.billing.infrastructure.client.RecordOnlyTransactionClient
import com.openbank.billing.infrastructure.client.RecordOnlyTransactionRequest
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.persistence.outbox.OutboxEntry
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response.Status
import org.eclipse.microprofile.rest.client.inject.RestClient

@ApplicationScoped
class BillingRecordOnlyOutbox(
    private val mapper: ObjectMapper,
    @RestClient private val client: RecordOnlyTransactionClient,
) {
    suspend fun record(entry: OutboxEntry) {
        val request = try {
            mapper.readValue<RecordOnlyTransactionRequest>(entry.payload)
        } catch (_: JsonProcessingException) {
            throw BillingRecordOnlyRefused("invalid payload")
        }
        val status = try {
            SyntheticTaintKafkaRail.withTaint(entry.synthetic) { client.record(request).awaitSuspending().status }
        } catch (failure: WebApplicationException) {
            failure.response.status
        }
        when (status) {
            Status.OK.statusCode, Status.CREATED.statusCode -> Unit

            Status.BAD_REQUEST.statusCode,
            Status.FORBIDDEN.statusCode,
            Status.CONFLICT.statusCode,
            HTTP_UNPROCESSABLE_ENTITY,
            -> throw BillingRecordOnlyRefused("HTTP $status")
            else -> error("Record-only transaction service returned HTTP $status")
        }
    }

    companion object {
        const val EVENT_TYPE = "billing.record-only.command.v1"
        private const val HTTP_UNPROCESSABLE_ENTITY = 422
    }
}

internal class BillingRecordOnlyRefused(reason: String) : IllegalStateException("$PREFIX$reason") {
    companion object {
        const val PREFIX = "Terminal record-only failure: "
    }
}
