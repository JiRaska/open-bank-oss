// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.infrastructure.client

import com.openbank.finrep.application.port.out.ExposureQuality
import com.openbank.finrep.application.port.out.ExposureQualityLine
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.ExposureQualityPort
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
 * Outbound, read-only client for lending-service's recorded credit quality (#9888), as finrep's own
 * identity (`openbank-finrep`), which lending grants `lending.exposureQuality.read` by principal id.
 */
@RegisterRestClient(configKey = "lending-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
@Path("/api/v1/lending/reporting/exposure-quality")
@Produces(MediaType.APPLICATION_JSON)
interface LendingExposureQualityRestClient {

    @GET
    fun exposureQuality(@QueryParam("asOf") asOf: String): Uni<ExposureQualityResponse>
}

/** Every classification field is required: an absent one must fail, not read as "performing". */
data class ExposureQualityLineResponse(
    val currency: String,
    val stage: String,
    val daysPastDue: Int?,
    val forborne: Boolean?,
    val nonPerformingBeforeForbearance: Boolean?,
    val nonPerformingSinceForbearance: Boolean?,
    val demonstrationModel: Boolean?,
    val outstandingPrincipal: BigDecimal,
    val expectedCreditLoss: BigDecimal,
    val collateralReceived: BigDecimal,
    val guaranteesReceived: BigDecimal,
)

data class ExposureQualityResponse(
    val asOf: String,
    val cycleStatus: String?,
    val unassessedLoans: Long?,
    val loansWithForeignCurrencySecurity: Long?,
    val reschedulesWithoutMeasure: Long?,
    val lines: List<ExposureQualityLineResponse>,
)

/**
 * Behind `openbank.finrep.lending.enabled` (default off): while off, F 18.00 and F 19.00 are data
 * gaps, never a 5xx.
 */
@ApplicationScoped
class LendingExposureQualityAdapter(
    @RestClient private val client: LendingExposureQualityRestClient,
    @ConfigProperty(name = "openbank.finrep.lending.enabled", defaultValue = "false")
    private val enabled: Boolean,
) : ExposureQualityPort {

    override suspend fun exposureQualityAt(asOf: LocalDate): ExposureQualityLookup {
        if (!enabled) return ExposureQualityLookup.unavailable(DISABLED_REASON)
        val response = client.exposureQuality(asOf.toString()).awaitSuspending()
        check(response.asOf == asOf.toString()) { "lending answered for ${response.asOf}, not the report date" }
        return ExposureQualityLookup.found(
            ExposureQuality(
                asOf = asOf,
                cycleStatus = response.cycleStatus,
                unassessedLoans = requireNotNull(response.unassessedLoans) { "lending omitted unassessedLoans" },
                loansWithForeignCurrencySecurity = requireNotNull(response.loansWithForeignCurrencySecurity) {
                    "lending omitted loansWithForeignCurrencySecurity"
                },
                reschedulesWithoutMeasure = requireNotNull(response.reschedulesWithoutMeasure) {
                    "lending omitted reschedulesWithoutMeasure"
                },
                lines = response.lines.map(::toLine),
            ),
        )
    }

    private fun toLine(line: ExposureQualityLineResponse): ExposureQualityLine {
        check(line.stage in KNOWN_STAGES) { "lending answered an unknown IFRS 9 stage: ${line.stage}" }
        return ExposureQualityLine(
            currency = line.currency,
            stage = line.stage,
            daysPastDue = requireNotNull(line.daysPastDue) { "lending omitted daysPastDue" },
            forborne = requireNotNull(line.forborne) { "lending omitted forborne" },
            nonPerformingBeforeForbearance = line.nonPerformingBeforeForbearance,
            nonPerformingSinceForbearance = requireNotNull(line.nonPerformingSinceForbearance) {
                "lending omitted nonPerformingSinceForbearance"
            },
            demonstrationModel = requireNotNull(line.demonstrationModel) { "lending omitted demonstrationModel" },
            outstandingPrincipal = line.outstandingPrincipal,
            expectedCreditLoss = line.expectedCreditLoss,
            collateralReceived = line.collateralReceived,
            guaranteesReceived = line.guaranteesReceived,
        )
    }

    private companion object {
        val KNOWN_STAGES = setOf("STAGE_1", "STAGE_2", ExposureQualityLine.NON_PERFORMING_STAGE)
        const val DISABLED_REASON =
            "The lending read is not enabled for finrep (openbank.finrep.lending.enabled), so no recorded " +
                "credit quality is available."
    }
}
