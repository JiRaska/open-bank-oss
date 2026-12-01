// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.rest

import com.openbank.libs.authz.Authorize
import com.openbank.libs.authz.ServiceAccountIdentity
import com.openbank.libs.security.Roles
import com.openbank.transaction.application.port.`in`.PocketSide
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionCommand
import com.openbank.transaction.application.port.`in`.RecordOnlyTransactionUseCase
import com.openbank.transaction.application.usecase.RecordOnlyRejectedException
import com.openbank.transaction.domain.model.RecordOnlyFailureReason
import com.openbank.transaction.domain.model.RecordOnlyProducer
import com.openbank.transaction.domain.model.Transaction
import com.openbank.transaction.domain.model.TransactionType
import jakarta.annotation.security.RolesAllowed
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.SecurityContext
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import org.eclipse.microprofile.openapi.annotations.Operation
import org.eclipse.microprofile.openapi.annotations.tags.Tag
import java.math.BigDecimal
import java.net.URI
import java.time.LocalDate
import java.util.UUID

/**
 * ADR-0392 — record a COMPLETED transaction for a journal the caller ALREADY posted to the ledger.
 * Posts nothing.
 *
 * Two independent gates on who may call it:
 *  - OPA: `transaction.record` is granted only to `service-account-openbank-interest` and
 *    `-billing` (transaction_rest_ext.rego); every other identity, the customer edge included, is
 *    denied once AUTHZ_ENFORCE is on.
 *  - In code, always: the producer is DERIVED from the verified client id, never read from the
 *    body, and an unknown client is 403 before anything is read. So even with OPA in shadow mode
 *    no other identity can record, and a producer cannot record under another producer's name.
 */
@Path("/api/v1/transactions/record-only")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Tag(name = "Transactions", description = "Transaction management")
class RecordOnlyTransactionResource(private val useCase: RecordOnlyTransactionUseCase) {

    @POST
    @RolesAllowed(Roles.API)
    @Authorize(action = "transaction.record", resource = "")
    @Operation(summary = "Record a transaction for a journal already posted to the ledger (ADR-0392)")
    suspend fun record(request: RecordOnlyTransactionRequest?, @Context securityContext: SecurityContext): Response {
        val producer = RecordOnlyProducer.ofClientId(ServiceAccountIdentity.verifiedClientId(securityContext.userPrincipal))
            ?: throw ForbiddenException("record-only is reserved for the named producer services")
        requireNotNull(request) { "request body is required" }
        val result = useCase.record(
            RecordOnlyTransactionCommand(
                producer = producer,
                transactionId = requireNotNull(request.transactionId) { "transactionId is required" },
                journalId = requireNotNull(request.journalId) { "journalId is required" },
                accountId = requireNotNull(request.accountId) { "accountId is required" },
                side = parse<PocketSide>("side", request.side),
                amount = requireNotNull(request.amount) { "amount is required" },
                currencyCode = requireNotNull(request.currencyCode) { "currencyCode is required" },
                type = parse<TransactionType>("type", request.type),
                description = requireNotNull(request.description) { "description is required" },
            ),
        )
        val body = result.transaction.toRecordOnlyResponse()
        return if (result.created) {
            Response.created(URI.create("/api/v1/transactions/${body.id}")).entity(body).build()
        } else {
            Response.ok(body).build()
        }
    }
}

private inline fun <reified E : Enum<E>> parse(name: String, raw: String?): E {
    requireNotNull(raw) { "$name is required" }
    return enumValues<E>().firstOrNull { it.name == raw }
        ?: throw IllegalArgumentException("$name must be one of ${enumValues<E>().joinToString { it.name }}")
}

data class RecordOnlyTransactionRequest(
    val transactionId: UUID? = null,
    val journalId: UUID? = null,
    val accountId: UUID? = null,
    val side: String? = null,
    val amount: BigDecimal? = null,
    val currencyCode: String? = null,
    val type: String? = null,
    val description: String? = null,
)

data class RecordOnlyTransactionResponse(
    val id: UUID,
    val referenceNumber: String,
    val type: String,
    val status: String,
    val sourceAccountId: UUID?,
    val targetAccountId: UUID?,
    val amount: BigDecimal,
    val currencyCode: String,
    val description: String?,
    val bookingDate: LocalDate,
    val valueDate: LocalDate,
    val producer: String,
    val journalId: UUID?,
)

private fun Transaction.toRecordOnlyResponse() = RecordOnlyTransactionResponse(
    id = id,
    referenceNumber = referenceNumber,
    type = type.name,
    status = status.name,
    sourceAccountId = sourceAccountId,
    targetAccountId = targetAccountId,
    amount = amount.amount,
    currencyCode = amount.currency.code,
    description = description,
    bookingDate = bookingDate,
    valueDate = valueDate,
    producer = recordOnlyProducer?.label ?: "",
    journalId = ledgerJournalId,
)

/**
 * ADR-0392 3a: retryable refusals are 503 + Retry-After (the producer's outbox backs off and
 * retries); a producer or fact conflict is 409 and a journal mismatch 422 (both terminal: dead-letter).
 */
@Provider
class RecordOnlyRejectedExceptionMapper : ExceptionMapper<RecordOnlyRejectedException> {
    override fun toResponse(exception: RecordOnlyRejectedException): Response {
        val status = when {
            exception.reason.retryable -> Response.Status.SERVICE_UNAVAILABLE.statusCode
            exception.reason == RecordOnlyFailureReason.JOURNAL_MISMATCH -> UNPROCESSABLE
            else -> Response.Status.CONFLICT.statusCode
        }
        val builder = Response.status(status)
            .entity(
                mapOf(
                    "error" to (exception.message ?: "record-only refused"),
                    "reason" to exception.reason.label,
                    "retryable" to exception.reason.retryable,
                ),
            )
            .type(MediaType.APPLICATION_JSON)
        if (exception.reason.retryable) builder.header("Retry-After", RETRY_AFTER_SECONDS)
        return builder.build()
    }
}

private const val UNPROCESSABLE = 422
private const val RETRY_AFTER_SECONDS = 30
