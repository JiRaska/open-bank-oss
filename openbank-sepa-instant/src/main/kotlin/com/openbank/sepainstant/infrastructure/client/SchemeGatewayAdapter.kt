// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.client

import com.openbank.libs.iso20022.ChargeBearer
import com.openbank.libs.iso20022.CreditTransferInstruction
import com.openbank.libs.iso20022.Iso20022ValidationResult
import com.openbank.libs.iso20022.Iso20022Validator
import com.openbank.libs.iso20022.Pacs002Reader
import com.openbank.libs.iso20022.Pacs008Builder
import com.openbank.libs.iso20022.PaymentStatus
import com.openbank.libs.iso20022.PaymentTypeInformation
import com.openbank.libs.iso20022.SettlementMethod
import com.openbank.sepainstant.application.port.out.SchemeGatewayPort
import com.openbank.sepainstant.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepainstant.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepainstant.domain.model.SctInstPayment
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Submits a real ISO 20022 `pacs.008` to the scheme gateway and maps the `pacs.002` response to a
 * [SchemeSubmissionOutcome] (ADR-0104 D4, SCT Inst). Builds the message with the shared
 * `openbank-libs` builder (identical wire format to every other rail), validates it against the
 * XSD before it leaves the rail, and reads the verdict with the shared reader. Reactive (`Uni`).
 *
 * Fails **closed**: any gateway/transport/parse failure becomes a [SchemeGatewayUnavailableException]
 * so the caller holds the payment rather than settling it. The submit itself is not retried: a
 * timeout may already have left this process, and a second pacs.008 would be a second payment.
 */
@ApplicationScoped
class SchemeGatewayAdapter(
    @RestClient private val client: ClearingSimulatorClient,
    @ConfigProperty(name = "openbank.bank.bic") private val ownBankBic: String,
) : SchemeGatewayPort {

    private val builder = Pacs008Builder()
    private val validator = Iso20022Validator.forSchema(Pacs008Builder.SCHEMA_RESOURCE)
    private val statusReader = Pacs002Reader()

    // A local build or XSD failure must surface as the fail-closed gateway exception, not a raw
    // crash. RuntimeException is the type that check() and the ISO builder throw.
    @Suppress("TooGenericExceptionCaught")
    override fun submit(payment: SctInstPayment): Uni<SchemeSubmissionOutcome> {
        // No creditor agent BIC → the scheme would reject (RC01); surface it without a round-trip.
        val creditorAgentBic = payment.creditorBic
            ?: return Uni.createFrom().item(SchemeSubmissionOutcome(accepted = false, reasonCode = "RC01"))

        val pacs008 = try {
            val built = builder.build(instruction(payment, creditorAgentBic))
            check(validator.validate(built) is Iso20022ValidationResult.Valid) {
                "rail built a non-conforming pacs.008 for payment ${payment.paymentId}"
            }
            built
        } catch (ex: RuntimeException) {
            return Uni.createFrom().failure(
                SchemeGatewayUnavailableException(ex, requestLeftThisProcess = false),
            )
        }

        return submitWithResilience(pacs008)
            .map { pacs002 -> outcomeOf(pacs002) }
            .onFailure().transform { failure ->
                SchemeGatewayUnavailableException(
                    failure,
                    requestLeftThisProcess = !isPreTransmission(failure),
                )
            }
    }

    @Suppress("MagicNumber") // resilience tuning constants (mirror SanctionsScreeningAdapter)
    @CircuitBreaker(requestVolumeThreshold = 4, failureRatio = 0.5, delay = 10_000, successThreshold = 2)
    @Timeout(5_000)
    fun submitWithResilience(pacs008: String): Uni<String> = client.submitCreditTransfer(pacs008)

    private fun outcomeOf(pacs002: String): SchemeSubmissionOutcome {
        val status = statusReader.read(pacs002)
        return when (status.status) {
            PaymentStatus.ACSC -> SchemeSubmissionOutcome(accepted = true, reasonCode = status.reasonCode)
            PaymentStatus.RCVD, PaymentStatus.ACSP ->
                SchemeSubmissionOutcome(accepted = false, reasonCode = status.reasonCode, pending = true)
            PaymentStatus.RJCT -> SchemeSubmissionOutcome(accepted = false, reasonCode = status.reasonCode)
        }
    }

    private fun isPreTransmission(ex: Throwable): Boolean {
        var cause: Throwable? = ex
        val seen = mutableSetOf<Throwable>()
        while (cause != null && seen.add(cause)) {
            when (cause) {
                is java.net.ConnectException, is java.net.UnknownHostException -> return true
                is org.eclipse.microprofile.faulttolerance.exceptions.CircuitBreakerOpenException -> return true
                else -> cause = cause.cause
            }
        }
        return false
    }

    private fun instruction(payment: SctInstPayment, creditorAgentBic: String): CreditTransferInstruction {
        // SEPA Instant settles same-day via the clearing system (SttlmMtd CLRG) — there is no
        // scheme-supplied value date to carry, unlike SWIFT MT103's field 32A.
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        return CreditTransferInstruction(
            messageId = "MSG-${payment.endToEndId}".take(MAX_35),
            creationDateTime = now,
            interbankSettlementDate = now,
            endToEndId = payment.endToEndId,
            transactionId = null,
            amount = payment.amount.amount,
            currency = payment.currency,
            chargeBearer = ChargeBearer.SLEV,
            settlementMethod = SettlementMethod.CLRG,
            debtorName = payment.debtorName,
            debtorIban = payment.debtorIban,
            debtorAgentBic = ownBankBic,
            creditorAgentBic = creditorAgentBic,
            creditorName = payment.creditorName,
            creditorIban = payment.creditorIban,
            remittanceInfo = payment.remittanceInfo,
            // EPC SCT Inst rulebook (#13663): SvcLvl/Cd=SEPA and LclInstrm/Cd=INST. This rail only
            // ever sends SCT Inst, so the value is fixed rather than derived.
            paymentTypeInformation = PaymentTypeInformation.SEPA_INSTANT,
        )
    }

    private companion object {
        const val MAX_35 = 35
    }
}
