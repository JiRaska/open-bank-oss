// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.client

import com.openbank.finrep.application.port.out.AllowanceMovementLine
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovementPort
import com.openbank.finrep.application.port.out.AllowanceMovements
import com.openbank.finrep.application.port.out.LoanStage
import com.openbank.finrep.application.port.out.StageTransferLine
import com.openbank.finrep.infrastructure.client.UpstreamSource.LENDING
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Outbound, read-only client for lending-service's recorded allowance movements (#9889). Same
 * identity and same grant as [LendingExposureQualityRestClient].
 */
@RegisterRestClient(configKey = "lending-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/lending/reporting/allowance-movements")
@Produces(MediaType.APPLICATION_JSON)
interface LendingAllowanceMovementRestClient {

    @GET
    fun allowanceMovements(
        @QueryParam("from") from: String,
        @QueryParam("to") to: String,
    ): Uni<AllowanceMovementResponse>
}

data class AllowanceMovementLineResponse(
    val currency: String,
    val stage: String,
    val opening: BigDecimal,
    val origination: BigDecimal,
    val firstAssessment: BigDecimal,
    val creditRiskChange: BigDecimal,
    val derecognition: BigDecimal,
    val writeOff: BigDecimal,
    val closing: BigDecimal,
)

data class StageTransferLineResponse(
    val currency: String,
    val fromStage: String,
    val toStage: String,
    val outstandingPrincipal: BigDecimal,
)

/** The counts are nullable so that an absent one fails instead of reading as "no such loan". */
data class AllowanceMovementResponse(
    val from: String,
    val to: String,
    val cycleStatus: String?,
    val unassessedLoans: Long?,
    val endedLoansWithoutRelease: Long?,
    val loansWithModelChange: Long?,
    val loansModified: Long?,
    val loansOnDemonstrationModel: Long?,
    val lines: List<AllowanceMovementLineResponse>,
    val transfers: List<StageTransferLineResponse>,
)

/** Behind the same `openbank.finrep.lending.enabled` switch as [LendingExposureQualityAdapter]. */
@ApplicationScoped
class LendingAllowanceMovementAdapter(
    @RestClient private val client: LendingAllowanceMovementRestClient,
    @ConfigProperty(name = "openbank.finrep.lending.enabled", defaultValue = "false")
    private val enabled: Boolean,
) : AllowanceMovementPort {

    override suspend fun allowanceMovements(from: LocalDate, to: LocalDate): AllowanceMovementLookup {
        if (!enabled) return AllowanceMovementLookup.unavailable(DISABLED_REASON)
        val response = LENDING.read { client.allowanceMovements(from.toString(), to.toString()).awaitSuspending() }
        if (response.from != from.toString() || response.to != to.toString()) {
            throw LENDING.unusable("the answer covers ${response.from} to ${response.to}, not the reporting period")
        }
        return AllowanceMovementLookup.found(
            AllowanceMovements(
                from = from,
                to = to,
                cycleStatus = response.cycleStatus,
                unassessedLoans = LENDING.required(response.unassessedLoans, "unassessedLoans"),
                endedLoansWithoutRelease =
                LENDING.required(response.endedLoansWithoutRelease, "endedLoansWithoutRelease"),
                loansWithModelChange = LENDING.required(response.loansWithModelChange, "loansWithModelChange"),
                loansModified = LENDING.required(response.loansModified, "loansModified"),
                loansOnDemonstrationModel =
                LENDING.required(response.loansOnDemonstrationModel, "loansOnDemonstrationModel"),
                lines = response.lines.map(::toLine),
                transfers = response.transfers.map(::toTransfer),
            ),
        )
    }

    /** A line whose movements do not explain its closing balance contradicts itself, so nothing is reported. */
    private fun toLine(line: AllowanceMovementLineResponse): AllowanceMovementLine {
        val explained = listOf(
            line.opening,
            line.origination,
            line.firstAssessment,
            line.creditRiskChange,
            line.derecognition,
            line.writeOff,
        ).fold(BigDecimal.ZERO, BigDecimal::add)
        if (explained.compareTo(line.closing) != 0) {
            throw LENDING.unusable("the ${line.currency} ${line.stage} movements do not sum to the closing balance")
        }
        return AllowanceMovementLine(
            currency = line.currency,
            stage = stage(line.stage),
            opening = line.opening,
            origination = line.origination,
            firstAssessment = line.firstAssessment,
            creditRiskChange = line.creditRiskChange,
            derecognition = line.derecognition,
            writeOff = line.writeOff,
            closing = line.closing,
        )
    }

    private fun toTransfer(line: StageTransferLineResponse): StageTransferLine {
        val transfer = StageTransferLine(
            currency = line.currency,
            fromStage = stage(line.fromStage),
            toStage = stage(line.toStage),
            outstandingPrincipal = line.outstandingPrincipal,
        )
        if (transfer.fromStage == transfer.toStage) {
            throw LENDING.unusable("a stage transfer from ${line.fromStage} to itself")
        }
        return transfer
    }

    private fun stage(name: String): LoanStage =
        LoanStage.entries.find { it.name == name } ?: throw LENDING.unusable("unknown IFRS 9 stage $name")

    private companion object {
        const val DISABLED_REASON =
            "The lending read is not enabled for finrep (openbank.finrep.lending.enabled), so no recorded " +
                "allowance movements are available."
    }
}
