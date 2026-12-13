// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.interest.infrastructure.outbox

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.openbank.interest.domain.model.InterestCapitalization
import com.openbank.interest.infrastructure.client.CapitalizationJournalFactory
import com.openbank.interest.infrastructure.client.RecordOnlyTransactionClient
import com.openbank.interest.infrastructure.client.RecordOnlyTransactionRequest
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.messaging.SyntheticTaintKafkaRail
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxMessage
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response.Status
import org.eclipse.microprofile.rest.client.inject.RestClient

@ApplicationScoped
class InterestRecordOnlyOutbox(
    private val objectMapper: ObjectMapper,
    @RestClient private val client: RecordOnlyTransactionClient,
) {
    fun command(cap: InterestCapitalization, synthetic: Boolean): OutboxMessage? {
        val journalId = cap.ledgerEntryId ?: return null
        if (cap.netAmount.signum() <= 0) return null
        val request = RecordOnlyTransactionRequest(
            transactionId = CapitalizationJournalFactory.transactionId(cap.accountId, cap.productId, cap.periodTo),
            journalId = journalId,
            accountId = cap.accountId,
            amount = cap.netAmount,
            currencyCode = cap.currency,
            description = "Interest capitalization ${cap.periodFrom} to ${cap.periodTo}",
        )
        return OutboxMessage(
            eventId = Ids.newId(),
            aggregateId = cap.id,
            eventType = EVENT_TYPE,
            payload = objectMapper.writeValueAsString(request),
            createdAt = cap.createdAt.toInstant(),
            synthetic = synthetic,
        )
    }

    suspend fun record(entry: OutboxEntry) {
        val request = try {
            objectMapper.readValue<RecordOnlyTransactionRequest>(entry.payload)
        } catch (_: JsonProcessingException) {
            throw TerminalRecordOnlyFailure("invalid payload")
        }
        val status = try {
            SyntheticTaintKafkaRail.withTaint(entry.synthetic) {
                client.record(request).awaitSuspending().status
            }
        } catch (failure: WebApplicationException) {
            failure.response.status
        }
        when (status) {
            Status.OK.statusCode, Status.CREATED.statusCode -> Unit

            Status.BAD_REQUEST.statusCode,
            Status.FORBIDDEN.statusCode,
            Status.CONFLICT.statusCode,
            HTTP_UNPROCESSABLE_ENTITY,
            -> throw TerminalRecordOnlyFailure("HTTP $status")

            else -> error("Record-only transaction service returned HTTP $status")
        }
    }

    companion object {
        const val EVENT_TYPE = "interest.record-only.command.v1"
        private const val HTTP_UNPROCESSABLE_ENTITY = 422
    }
}

internal class TerminalRecordOnlyFailure(reason: String) : IllegalStateException("$PREFIX$reason") {
    companion object {
        const val PREFIX = "Terminal record-only failure: "
    }
}
