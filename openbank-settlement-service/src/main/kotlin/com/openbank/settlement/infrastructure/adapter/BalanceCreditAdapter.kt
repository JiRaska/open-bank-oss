// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.settlement.infrastructure.adapter

import com.openbank.settlement.application.port.out.CreditPort
import com.openbank.settlement.application.port.out.SettlementRepository
import com.openbank.settlement.infrastructure.client.BalanceRestClient
import com.openbank.settlement.infrastructure.client.MoneyMovementRequest
import io.temporal.failure.ApplicationFailure
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.future.await
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.util.UUID

@ApplicationScoped
class BalanceCreditAdapter(
    @RestClient private val balanceClient: BalanceRestClient,
    private val settlementRepository: SettlementRepository,
) : CreditPort {

    private val log = Logger.getLogger(BalanceCreditAdapter::class.java)

    override suspend fun credit(settlementId: UUID) {
        val settlement = requireNotNull(settlementRepository.findById(settlementId)) {
            "Settlement $settlementId not found"
        }
        log.infof(
            "Crediting payee %s for settlement %s (%s %s)",
            settlement.payeeAccountId,
            settlementId,
            settlement.amount,
            settlement.currency,
        )
        try {
            balanceClient.credit(
                settlement.payeeAccountId,
                MoneyMovementRequest(
                    amount = settlement.amount,
                    currency = settlement.currency,
                    referenceId = "settlement-credit-$settlementId",
                    description = "Settlement credit $settlementId",
                ),
            ).subscribeAsCompletionStage().await()
        } catch (@Suppress("TooGenericExceptionCaught") ex: Exception) {
            if (refusedCredit(ex)) {
                // The credit did not land. Retrying cannot make a closed, frozen, or not-yet-active
                // payee creditable, and the workflow must reverse the debit rather than treat the
                // outcome as unknown (#19363).
                throw ApplicationFailure.newNonRetryableFailure(
                    "Payee ${settlement.payeeAccountId} cannot receive a credit",
                    PAYEE_NOT_CREDITABLE,
                )
            }
            throw ex
        }
    }

    private fun refusedCredit(failure: Throwable): Boolean {
        var current: Throwable? = failure
        while (current != null) {
            val response = (current as? WebApplicationException)?.response
            if (response?.status == HTTP_UNPROCESSABLE) {
                val body = try {
                    response.readEntity(String::class.java)
                } catch (_: Exception) {
                    ""
                }
                if (body.contains(PAYEE_NOT_CREDITABLE)) return true
            }
            current = current.cause
        }
        return false
    }

    companion object {
        const val PAYEE_NOT_CREDITABLE = "ACCOUNT_NOT_CREDITABLE"
        private const val HTTP_UNPROCESSABLE = 422
    }
}
