// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepa.infrastructure.client

import com.openbank.libs.iso20022.ChargeBearer
import com.openbank.libs.iso20022.CreditTransferInstruction
import com.openbank.libs.iso20022.Iso20022ValidationResult
import com.openbank.libs.iso20022.Iso20022Validator
import com.openbank.libs.iso20022.Pacs002Builder
import com.openbank.libs.iso20022.Pacs002Reader
import com.openbank.libs.iso20022.Pacs008Builder
import com.openbank.libs.iso20022.PaymentStatus
import com.openbank.libs.iso20022.PaymentTypeInformation
import com.openbank.libs.iso20022.ReceivedStatusReport
import com.openbank.libs.iso20022.SettlementMethod
import com.openbank.libs.xml.SecureXml
import com.openbank.sepa.application.port.out.SchemeGatewayPort
import com.openbank.sepa.application.port.out.SchemeGatewayUnavailableException
import com.openbank.sepa.application.port.out.SchemeSubmissionOutcome
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentType
import io.quarkus.oidc.client.OidcClient
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Submits a real ISO 20022 `pacs.008` to the scheme gateway and maps the `pacs.002` response to a
 * [SchemeSubmissionOutcome] (ADR-0104 D3). Builds the message with the shared `openbank-libs`
 * builder so the wire format is identical to what a real gateway would receive, validates it
 * against the XSD before it leaves the rail, and reads the verdict with the shared reader.
 *
 * Fails **closed** (ADR-0032 posture): if the gateway is unreachable it throws
 * [SchemeGatewayUnavailableException] so the caller holds the payment rather than releasing it.
 */
@ApplicationScoped
class SchemeGatewayAdapter(
    @RestClient private val client: ClearingSimulatorClient,
    @ConfigProperty(name = "openbank.bank.bic") private val ownBankBic: String,
    // Lazy Instance: the default OidcClient bean is absent when oidc-client is disabled (the %test
    // profile), so a direct injection would fail Arc validation for every @QuarkusTest that boots
    // this bean. Resolved on demand, only on the scheme-submission path (oidc-client enabled in prod).
    private val oidcClient: Instance<OidcClient>,
) : SchemeGatewayPort {

    @Inject
    lateinit var self: SchemeGatewayAdapter

    private val builder = Pacs008Builder()
    private val validator = Iso20022Validator.forSchema(Pacs008Builder.SCHEMA_RESOURCE)
    private val statusReader = Pacs002Reader()
    private val statusValidator = Iso20022Validator.forSchema(Pacs002Builder.SCHEMA_RESOURCE)
    private val log = Logger.getLogger(SchemeGatewayAdapter::class.java)

    /**
     * One call is at most one transmission (#19423). Everything that can fail is inside the fail-closed
     * boundary, and the exception says whether the pacs.008 may have left: see [SchemeTransmission].
     */
    @Suppress("TooGenericExceptionCaught")
    override suspend fun submit(payment: SepaPayment): SchemeSubmissionOutcome {
        // The creditor agent BIC is required to route the transfer; absent it the scheme would
        // reject (RC01 — bank identifier incorrect), so we surface that without a round-trip.
        val creditorAgentBic = payment.creditorBic
            ?: return SchemeSubmissionOutcome(accepted = false, reasonCode = "RC01", transmitted = false)

        val transmission = SchemeTransmission()
        return try {
            val instruction = instruction(payment, creditorAgentBic)
            val pacs008 = builder.build(instruction)
            check(validator.validate(pacs008) is Iso20022ValidationResult.Valid) {
                "rail built a non-conforming pacs.008 for payment ${payment.id}"
            }
            val status = readSingleStatus(self.submitWithResilience(pacs008, transmission))
            check(
                status.originalMessageId == instruction.messageId &&
                    status.originalEndToEndId == instruction.endToEndId,
            ) {
                "scheme response does not identify payment ${payment.id}"
            }
            when (status.status) {
                PaymentStatus.ACSC -> SchemeSubmissionOutcome(accepted = true, reasonCode = status.reasonCode)

                PaymentStatus.RJCT -> SchemeSubmissionOutcome(accepted = false, reasonCode = status.reasonCode)

                // Received or in process: the scheme has the payment and may still settle it.
                PaymentStatus.RCVD, PaymentStatus.ACSP -> error("scheme answered without a final status")
            }
        } catch (ex: CancellationException) {
            transmission.closeUnsent()
            throw ex
        } catch (ex: Exception) {
            val mayHaveLeft = !transmission.closeUnsent()
            log.warnf(
                ex,
                "Scheme gateway gave no final answer for payment %s; holding (requestLeftThisProcess=%s)",
                payment.id,
                mayHaveLeft,
            )
            throw SchemeGatewayUnavailableException(ex, requestLeftThisProcess = mayHaveLeft)
        }
    }

    /** The rail submits one credit transfer and can only act on one schema-conforming status report. */
    private fun readSingleStatus(xml: String): ReceivedStatusReport {
        check(statusValidator.validate(xml) is Iso20022ValidationResult.Valid) { "non-conforming pacs.002" }
        val document = SecureXml.parse(xml)
        check(document.getElementsByTagNameNS(Pacs002Builder.NAMESPACE, "TxInfAndSts").length == 1) {
            "scheme must return exactly one transaction status"
        }
        val messageName = document.getElementsByTagNameNS(Pacs002Builder.NAMESPACE, "OrgnlMsgNmId").item(0)?.textContent
        check(messageName == Pacs008Builder.NAMESPACE.substringAfterLast(':')) {
            "scheme response does not name a pacs.008 message"
        }
        return statusReader.read(xml)
    }

    // Resilience tuning constants (mirrors the established SanctionsScreeningAdapter values).
    // Retries ONLY an attempt that proved nothing was sent. A timeout, reset or HTTP error is not
    // retried, because the scheme may already hold the first pacs.008 (#19423).
    @Suppress("MagicNumber", "TooGenericExceptionCaught")
    @CircuitBreaker(requestVolumeThreshold = 4, failureRatio = 0.5, delay = 10_000, successThreshold = 2)
    @Retry(maxRetries = 2, delay = 300, jitter = 150, retryOn = [SchemeNotReachedException::class])
    @Timeout(5_000)
    open suspend fun submitWithResilience(pacs008Xml: String, transmission: SchemeTransmission): String {
        val token = serviceToken()
        transmission.begin()
        return try {
            client.submitCreditTransfer("Bearer $token", pacs008Xml).awaitSuspending()
        } catch (ex: Exception) {
            if (!connectionNeverOpened(ex)) throw ex
            transmission.provenNotSent()
            throw SchemeNotReachedException(ex)
        }
    }

    /**
     * Acquire the service token explicitly and pass it as the Authorization header. The
     * OidcClientRequestReactiveFilter does not attach a token when this call runs on a
     * Temporal-activity Vert.x duplicated context (production path) → 401 (ADR-0104 BUG #3).
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun serviceToken(): String = try {
        oidcClient.get().tokens.awaitSuspending().accessToken
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        throw SchemeNotReachedException(ex)
    }

    /**
     * True only for a refused or never completed TCP connection and an unresolved host. Everything else
     * may have happened after the request was written.
     */
    private fun connectionNeverOpened(ex: Throwable): Boolean =
        generateSequence(ex) { it.cause }.take(MAX_CAUSES).any { it is ConnectException || it is UnknownHostException }

    private fun instruction(payment: SepaPayment, creditorAgentBic: String): CreditTransferInstruction {
        // SEPA Credit Transfer settles same-day via the clearing system (SttlmMtd CLRG) — there
        // is no scheme-supplied value date to carry, unlike SWIFT MT103's field 32A.
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        return CreditTransferInstruction(
            // The customer reference may repeat; the full payment UUID in hex is unique and fits Max35Text.
            messageId = payment.id.toString().replace("-", ""),
            creationDateTime = now,
            interbankSettlementDate = now,
            endToEndId = payment.endToEndId,
            transactionId = null,
            amount = payment.amount.amount,
            currency = payment.currency,
            // SEPA SCT rulebook: charges shared at service level, settled via the clearing system.
            chargeBearer = ChargeBearer.SLEV,
            settlementMethod = SettlementMethod.CLRG,
            debtorName = payment.debtorName,
            debtorIban = payment.debtorIban,
            debtorAgentBic = ownBankBic,
            creditorAgentBic = creditorAgentBic,
            creditorName = payment.creditorName,
            creditorIban = payment.creditorIban,
            remittanceInfo = payment.remittanceInfo,
            paymentTypeInformation = paymentTypeInformation(payment.type),
        )
    }

    internal companion object {
        /** Bounds the walk over a cause chain, which can be cyclic. */
        const val MAX_CAUSES = 20

        /**
         * EPC rulebooks (#13663): every SEPA credit transfer carries `PmtTpInf/SvcLvl/Cd=SEPA`, and an
         * SCT Inst additionally `LclInstrm/Cd=INST` — the only thing on the wire that tells a scheme
         * the payment is instant. Exhaustive `when`: a new [SepaPaymentType] must decide its own.
         */
        fun paymentTypeInformation(type: SepaPaymentType): PaymentTypeInformation = when (type) {
            SepaPaymentType.SCT -> PaymentTypeInformation.SEPA_CREDIT_TRANSFER
            SepaPaymentType.SCT_INST -> PaymentTypeInformation.SEPA_INSTANT
        }
    }
}
