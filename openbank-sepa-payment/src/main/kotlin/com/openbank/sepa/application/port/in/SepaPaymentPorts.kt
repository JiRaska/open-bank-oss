// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.application.port.`in`

import com.openbank.libs.domain.money.Money
import com.openbank.sepa.domain.model.InitiationOrigin
import com.openbank.sepa.domain.model.PaymentInitiator
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.domain.model.SepaRejectReason
import java.util.UUID

data class CreateSepaPaymentCommand(
    val idempotencyKey: String,
    val type: SepaPaymentType,
    val debtorAccountId: UUID,
    val debtorIban: String,
    val debtorName: String,
    val creditorIban: String,
    val creditorName: String,
    val creditorBic: String?,
    val amount: Money,
    val remittanceInfo: String?,
    val endToEndId: String?,
    /**
     * Fingerprint of the HTTP request this command came from (#10916). Persisted with the payment
     * so a replay by [idempotencyKey] can tell a retry from a key reused for a different payment
     * even after the Redis record has expired or been evicted. `null` for callers with no request.
     */
    val requestHash: String? = null,
    /** ADR-0400 D7: agent-origin reference, asserted only by the verified customer-edge workload. */
    val initiationOrigin: InitiationOrigin? = null,
    /** Who creates the payment, from the verified token. */
    val initiator: PaymentInitiator? = null,
)

data class ListSepaPaymentsQuery(
    val status: SepaPaymentStatus? = null,
    val debtorAccountId: UUID? = null,
    val limit: Int = 50,
    val offset: Int = 0,
)

data class TransitionSepaPaymentStatusCommand(
    val paymentId: UUID,
    val targetStatus: SepaPaymentStatus,
    val rejectReason: SepaRejectReason? = null,
    val rejectDetail: String? = null,
)

/**
 * An inbound pacs.004 return, together with the **server-derived** identity of the caller that
 * presented it (issue #6056).
 *
 * [actorId], [actorType] and [correlationId] are resolved in the REST adapter from the
 * `SecurityContext` and the request context that `CorrelationIdRequestFilter` populated — never
 * from the request body. A repudiation control whose actor is supplied by the party whose action
 * is in dispute records nothing (the shape #4754 found elsewhere in this fleet), so the pacs.004
 * XML deliberately carries no actor field and none is read from it.
 */
data class HandlePaymentReturnCommand(
    val pacs004Xml: String,
    val actorId: String,
    val actorType: String,
    val correlationId: String?,
)

interface SepaPaymentUseCase {
    suspend fun createPayment(command: CreateSepaPaymentCommand): SepaPayment
    suspend fun getPayment(paymentId: UUID): SepaPayment
    suspend fun listPayments(query: ListSepaPaymentsQuery): List<SepaPayment>
    suspend fun transitionStatus(command: TransitionSepaPaymentStatusCommand): SepaPayment
    suspend fun handlePaymentReturn(command: HandlePaymentReturnCommand): SepaPayment
}

/**
 * A rendered, never-persisted payment confirmation document (ADR-0248 #3) — rendered synchronously
 * at the moment the customer requests it and streamed straight back; nothing here is cached or
 * written to disk anywhere in this service or in document-service.
 */
class PaymentConfirmationDocument(val contentType: String, val fileName: String, val bytes: ByteArray)

interface PaymentConfirmationUseCase {
    /** Only meaningful for a `COMPLETED` payment; throws otherwise (`PaymentNotCompletedException`). */
    suspend fun getConfirmation(paymentId: UUID, locale: String): PaymentConfirmationDocument
}
